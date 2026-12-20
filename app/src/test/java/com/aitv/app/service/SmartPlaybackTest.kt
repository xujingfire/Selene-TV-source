package com.aitv.app.service

import com.aitv.app.server.LocalM3u8Server
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 真实 HTTP 请求串联预分析、预热、复核、两种内核共同使用的代理和播放时钟。 */
class SmartPlaybackTest {
    @get:Rule val temp = TemporaryFolder()
    private val calls = CopyOnWriteArrayList<String>()
    private val source = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val url = "http://127.0.0.1:${source.localPort}/vod/index.m3u8"
    private val sessions = mutableListOf<SmartAdSession>()
    private val contents = ConcurrentHashMap<String, String>()

    private fun playlist(precut: Boolean = false, medium: Boolean = false, count: Int = 50) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:3")
        repeat(count) { i ->
            if (medium && (i == 9 || i == 11)) appendLine("#EXT-X-DISCONTINUITY")
            val path = when {
                precut && i == 2 -> "ads"
                medium && i in 9..10 -> "inserts"
                else -> "main"
            }
            appendLine("#EXTINF:3,\n$path/$i.ts?token=test")
        }
        appendLine("#EXT-X-ENDLIST")
    }

    @Before fun start() {
        runBlocking { AdSkipService.clearFingerprints() }
        contents["/vod/index.m3u8"] = playlist()
        thread(isDaemon = true) {
            while (!source.isClosed) {
                try {
                    source.accept().use {
                        it.soTimeout = 3000
                        val input = it.getInputStream().bufferedReader()
                        val path = input.readLine()?.split(" ")?.get(1)?.substringBefore('?') ?: return@use
                        while (!input.readLine().isNullOrEmpty()) Unit
                        calls.add(path)
                        val value = contents[path] ?: path.substringAfterLast("/")
                        val status = if (value == "fail") "404 Not Found" else "200 OK"
                        val header = "HTTP/1.1 $status\r\nContent-Length: ${value.toByteArray().size}\r\nConnection: close\r\n\r\n"
                        it.getOutputStream().write((header + value).toByteArray())
                    }
                } catch (_: SocketException) {
                    // 预取、切集和关闭测试服务都可能主动断开。
                }
            }
        }
    }

    @After fun stop() {
        sessions.forEach { it.close() }
        runBlocking { AdSkipService.clearFingerprints() }
        source.close()
        LocalM3u8Server.stop()
    }

    private suspend fun prepare(address: String = url): PreparedPlayUrl {
        val prepared = AdSkipService.prepare(address, "示例电影", false, temp.root)
        assertNull(prepared.failure)
        sessions += checkNotNull(prepared.smart)
        return prepared
    }

    private fun seed(vararg filenames: String) {
        val samples = filenames.mapIndexed { i, name ->
            val frames = listOf(0x55555555L, 0x33333333L, 0x0f0f0f0fL)
            val fp = checkNotNull(AdFingerprint.fromHashes(if (i == 0) frames else frames.reversed(), null, 3000))
            val hash = MessageDigest.getInstance("SHA-256").digest(name.toByteArray()).toByteString().hex()
            AdFingerprintStore.sample(fp, "https://training.example/old-name.ts", hash)
        }
        AdFingerprintStore.rememberSamples(samples) { true }
    }

    private fun SmartAdSession.tick(ms: Long) = update(ms, true, false, 1f)

    @Test fun manual_mark_uses_only_cached_clips_and_revokes_the_exact_replay() = runBlocking {
        contents["/vod/index.m3u8"] = playlist(precut = true, medium = true)
        val session = prepare().smart!!
        val manual = checkNotNull(session.manual)
        assertNull(manual.selection(24_000))
        session.warmUp(24_000)
        val choice = checkNotNull(manual.selection(24_500))
        assertEquals(0..1, choice.suggested)
        assertFalse(choice.allows(1, 2))
        assertFalse(choice.allows(0, 4))
        val before = calls.toList()
        val mark = checkNotNull(manual.mark(choice, 0, 1))
        assertEquals(before, calls.toList())
        assertEquals(27_000L, mark.startMs)
        assertEquals(33_000L, mark.endMs)
        assertEquals(2, mark.digests.size)
        assertEquals(2, AdFingerprintStore.count())
        assertEquals(mark, session.corrections.single())
        session.close()
        // 换文件名、换目录、换签名，仍能复用手动确认的精确内容。
        contents["/vod/index.m3u8"] = playlist()
        contents["/vod/main/0.ts"] = "9.ts"
        contents["/vod/main/1.ts"] = "10.ts"
        val other = prepare().smart!!
        other.warmUp(0)
        assertEquals(6_000L, other.awaitSkip(0).endMs)
        assertTrue(AdSkipService.reportFalsePositive(other.corrections.single()))
        assertEquals(0, AdFingerprintStore.count())
        assertNull(manual.mark(choice, 0, 1))
    }

    @Test fun manual_single_clip_refreshes_negative_scan_and_cannot_relearn_after_clear() = runBlocking {
        contents["/vod/main/3.ts"] = "0.ts"
        val session = prepare().smart!!
        session.warmUp(0)
        val marker = checkNotNull(session.manual)
        val picked = checkNotNull(marker.selection(500))
        assertEquals(0..0, picked.suggested)
        repeat(3) { assertNull(session.tick(100)); delay(40) }
        session.update(100, false, false, 1f)
        assertNotNull(marker.mark(picked, 0, 0))
        assertEquals(12_000L, session.awaitSkip(9_000).endMs)
        AdSkipService.clearFingerprints()
        assertNull(marker.mark(picked, 0, 0))
        assertEquals(0, AdFingerprintStore.count())
    }

    @Test fun smart_startup_never_pulls_distant_candidates_even_with_matching_sample_durations() = runBlocking {
        seed("other.ts")
        contents["/vod/index.m3u8"] = playlist(medium = true)
        val smart = prepare().smart!!
        assertTrue(calls.none { it.endsWith(".ts") })
        smart.warmUp(0)
        assertEquals(4, calls.count { it.endsWith(".ts") })
        assertTrue(calls.none { "/inserts/" in it })
    }

    @Test fun next_episode_heat_is_reused_without_a_second_download() = runBlocking {
        AdSkipService.prepare(url, "示例电影", true, temp.root)
        val prepared = prepare()
        prepared.smart!!.warmUp(0)
        val base = prepared.playUrl.substringBeforeLast('/')
        for (i in 0..3) {
            assertEquals("$i.ts", URL("$base/$i.ts").readText())
            assertEquals(1, calls.count { it == "/vod/main/$i.ts" })
        }
        assertEquals(1, calls.count { it.endsWith(".m3u8") })
    }

    @Test fun only_enabled_rolling_review_checks_a_hidden_neighbor_after_an_async_hit() = runBlocking {
        val segments = HlsAdAnalyzer.parseTimelineSegments(playlist(), url)
        SmartSegmentCache(temp.root, MediaHttp.httpClient).use { cache ->
            val analyzed = mutableListOf<Int>()
            val engine = AdRecognitionEngine(cache, true, true, { true }, {},
                vision = { true }, sampler = { segment, _, _ ->
                    analyzed += segment.index
                    AdRecognitionEngine.Features(null, "test")
                })
            fun detector(enabled: Boolean) = SmartAdDetector(
                segments, AdReview.Result(emptySet(), null), emptyList(), AdTimeline(), null, null,
                -1, cache, engine, hidden = true, playbackVision = enabled,
            )
            for (i in 4..5) checkNotNull(cache.open(segments[i].url)).close()
            assertTrue(detector(false).scan(4..5, emptyMap()) { error("播放中 AI 已关闭") }.isEmpty())
            val active = detector(true)
            repeat(2) {
                var queued: (suspend () -> Unit)? = null
                assertTrue(active.scan(4..5, emptyMap()) { work -> queued = work }.isEmpty())
                checkNotNull(queued).invoke()
            }
            val skip = active.scan(4..5, emptyMap()) { error("不应再次抽帧") }.single()
            assertEquals(12_000L, skip.range.startMs)
            assertEquals(18_000L, skip.range.endMs)
            assertEquals(listOf(4, 5), analyzed)
        }
    }

    @Test fun hidden_probe_revisits_the_preceding_cached_clip_after_an_async_hit() = runBlocking {
        val segments = HlsAdAnalyzer.parseTimelineSegments(playlist(), url)
        SmartSegmentCache(temp.root, MediaHttp.httpClient).use { cache ->
            val checked = mutableListOf<Int>()
            val engine = AdRecognitionEngine(cache, true, true, { true }, {},
                vision = { true }, sampler = { segment, _, _ ->
                    checked += segment.index
                    AdRecognitionEngine.Features(null, "test")
                })
            val detector = SmartAdDetector(segments, AdReview.Result(emptySet(), null), emptyList(),
                AdTimeline(), null, null, -1, cache, engine, hidden = true, playbackVision = true)
            for (i in 3..4) checkNotNull(cache.open(segments[i].url)).close()
            repeat(3) {
                var queued: (suspend () -> Unit)? = null
                assertTrue(detector.scan(3..4, emptyMap()) { work -> queued = work }.isEmpty())
                queued?.invoke()
            }
            val skip = detector.scan(3..4, emptyMap()) { error("不应重复抽帧") }.single()
            assertEquals(9_000L, skip.range.startMs)
            assertEquals(15_000L, skip.range.endMs)
            assertEquals(listOf(4, 3), checked)
        }
    }

    @Test fun weak_signals_accept_confirmed_pairs_and_respect_correction_without_ai() = runBlocking {
        val segments = HlsAdAnalyzer.parseTimelineSegments(playlist(), url)
        val weak = listOf(AdTimeRange(27_000, 33_000, "同源转场", 9, 10, AdConfidence.LOW))
        seed("9.ts", "10.ts")
        SmartSegmentCache(temp.root, MediaHttp.httpClient).use { cache ->
            val engine = AdRecognitionEngine(cache, true, true, { true }, {},
                vision = { error("不应发送弱线索") }, sampler = { _, _, _ -> error("已知摘要不应抽帧") })
            val library = AdRuleLibrary(null)
            fun detector(): SmartAdDetector {
                val learning = AdRuleLearning(library, canAudit = true)
                return SmartAdDetector(segments, AdReview.Result(emptySet(), null), learning.protect(weak, segments),
                    AdTimeline(), null, learning, -1, cache, engine, hidden = true, playbackVision = true)
            }
            val active = detector()
            for (i in 9..10) checkNotNull(cache.open(segments[i].url)).close()
            assertTrue(active.scan(9..9, emptyMap()) { error("不应复核") }.isEmpty())
            val skip = active.scan(9..10, emptyMap()) { error("不应复核") }.single()
            assertEquals(27_000L, skip.range.startMs)
            val correction = requireNotNull(skip.correction)
            assertEquals(2, correction.digests.size)
            library.rememberAll(emptyList(), correction.rejected)
            assertTrue(detector().scan(9..10, emptyMap()) { error("正片应受保护") }.isEmpty())
        }
    }

    @Test fun manual_single_clip_and_its_revocation_refresh_an_existing_scan_without_rule_learning() = runBlocking {
        val segments = HlsAdAnalyzer.parseTimelineSegments(playlist(), url)
        val weak = listOf(AdTimeRange(27_000, 33_000, "同源转场", 9, 10, AdConfidence.LOW))
        SmartSegmentCache(temp.root, MediaHttp.httpClient).use { cache ->
            val engine = AdRecognitionEngine(cache, true, false, { true }, {})
            val detector = SmartAdDetector(segments, AdReview.Result(emptySet(), null), weak,
                AdTimeline(), null, null, -1, cache, engine, hidden = false)
            val digest = "cd".repeat(32)
            suspend fun scan() = detector.scan(9..9, mapOf(9 to digest)) { error("无需抽帧") }
            assertTrue(scan().isEmpty())
            AdFingerprintStore.rememberSamples(listOf(AdFingerprintLibrary.Entry(null, 0, digest, 3_000L))) { true }
            val correction = requireNotNull(scan().single().correction)
            assertEquals(setOf(AdRuleLearning.fileKey(segments[9].url)), correction.rejected)
            assertEquals(setOf(digest), correction.digests)
            AdFingerprintStore.forget(correction.signatures, correction.digests)
            assertTrue(scan().isEmpty())
        }
    }

    @Test fun signed_clear_breaks_match_complete_ordered_bytes_only_and_edges_cannot_supply_votes() = runBlocking {
        val text = buildString {
            appendLine("#EXTM3U\n#EXT-X-TARGETDURATION:6")
            repeat(4) { group ->
                if (group > 0) appendLine("#EXT-X-DISCONTINUITY")
                repeat(25) { i -> appendLine("#EXTINF:6,\nmain/$group-$i.ts") }
                appendLine("#EXT-X-DISCONTINUITY\n#EXT-X-KEY:METHOD=NONE")
                val seconds = if (group == 1) "3.001" else "3"
                appendLine("#EXTINF:$seconds,\npromo/a.ts?token=$group")
                appendLine("#EXTINF:3,\npromo/b.ts?token=$group")
            }
            appendLine("#EXT-X-ENDLIST")
        }
        val plan = CrossFilmAds(CrossFilmAds.titleDigest("测试")!!, AdBreakLibrary(null))
        val report = HlsAdAnalyzer.analyze(text, url, plan.candidates)
        val segments = HlsAdAnalyzer.parseTimelineSegments(text, url)
        val ranges = plan.applyTo(report.suspectedAdRanges, segments)
        val review = AdReview.decide(segments, ranges)
        assertTrue(review.removed.isEmpty())
        assertEquals(3, plan.candidates.count { !it.lookupOnly })
        val (first, second, third, tail) = plan.candidates
        assertTrue(tail.lookupOnly)
        SmartSegmentCache(temp.root, MediaHttp.httpClient).use { cache ->
            val detector = SmartAdDetector(segments, review, ranges, AdTimeline(), plan, null, -1, cache,
                AdRecognitionEngine(cache, true, false, { true }, {}), hidden = false)
            suspend fun check(group: CrossFilmAds.Break, a: String = "first", b: String = "second") =
                detector.scan(group.start..group.end, mapOf(group.start to a, group.end to b)) { error("不应发起复核") }
            for (group in listOf(first, second, tail)) assertTrue(check(group).isEmpty())
            assertTrue(check(third, "second", "first").isEmpty())
            assertTrue(check(third, "first", "other").isEmpty())
            assertEquals(4, check(third).size)
            assertTrue(check(third, "new", "other").isEmpty())
            assertEquals(0, AdFingerprintStore.count())
            assertTrue(calls.isEmpty())
        }
    }

    private fun smallSession(bytes: Long): SmartBuffer {
        val cache = SmartSegmentCache(temp.root, MediaHttp.httpClient, bytes)
        val original = HlsAdAnalyzer.parseTimelineSegments(playlist(), url)
        val detector = SmartAdDetector(
            original, AdReview.Result(emptySet(), null), emptyList(), AdTimeline(), null, null, 0, cache,
            AdRecognitionEngine(cache, true, false, { true }, {}), hidden = false,
        )
        return checkNotNull(SmartBuffer.create(HlsAdAnalyzer.absolutePlaylist(playlist(), url), cache, detector) {
            true
        }).also { sessions += it }
    }

    private suspend fun SmartAdSession.awaitSkip(ms: Long): AdTimeRange = withTimeout(4000) {
        var result = tick(ms)
        while (result == null) {
            delay(20)
            result = tick(ms)
        }
        result
    }

    @Test fun late_tail_confirmation_survives_eviction_of_already_skipped_prefix() = runBlocking {
        val text = playlist(medium = true)
        val segments = HlsAdAnalyzer.parseTimelineSegments(text, url)
        val cache = SmartSegmentCache(temp.root, MediaHttp.httpClient, 17)
        val releaseTail = CompletableDeferred<Unit>()
        val engine = AdRecognitionEngine(cache, true, true, { true }, {},
            vision = { if (it == "10") releaseTail.await(); true },
            sampler = { part, _, _ -> AdRecognitionEngine.Features(null, part.index.toString()) })
        val detector = SmartAdDetector(
            segments, AdReview.Result(emptySet(), null), listOf(AdTimeRange(27_000, 33_000, "插播", 9, 10)),
            AdTimeline(), null, AdRuleLearning(AdFingerprintStore.rules, false), -1,
            cache, engine, hidden = false, playbackVision = true,
        )
        val smart = checkNotNull(SmartBuffer.create(HlsAdAnalyzer.absolutePlaylist(text, url), cache, detector) { true })
        sessions += smart
        smart.warmUp(27_000)
        assertEquals(30_000L, smart.awaitSkip(27_000).endMs)
        assertNull(smart.tick(27_000))
        for (i in 11..12) checkNotNull(cache.open(segments[i].url)).close()
        assertFalse(cache.contains(segments[9].url))
        releaseTail.complete(Unit)
        assertEquals(33_000L, smart.awaitSkip(30_000).endMs)
        assertNull(smart.tick(30_000))
        val correction = smart.corrections.single()
        assertEquals(27_000L, correction.startMs)
        assertEquals(33_000L, correction.endMs)
        assertEquals(1, calls.count { it == "/vod/inserts/9.ts" })
    }

    @Test fun prefetch_only_warms_the_head_and_foreground_seeks_directly_to_the_resume_point() = runBlocking {
        seed("other.ts")
        contents["/vod/index.m3u8"] = playlist(medium = true)
        AdSkipService.prepare(url, "示例电影", true, temp.root)
        withTimeout(3000) { while ("/vod/main/3.ts" !in calls) delay(20) }
        assertEquals(0, calls.count { it == "/vod/inserts/9.ts" })
        val prepared = prepare()
        assertEquals(1, calls.count { it == "/vod/index.m3u8" })
        assertEquals(0, prepared.removedSegmentCount)
        val session = prepared.smart!!
        val manifest = URL(prepared.playUrl).readText()
        val clips = HlsAdAnalyzer.parseTimelineSegments(manifest, prepared.playUrl)
        assertFalse(manifest.contains("?token="))
        session.warmUp(27_000)
        assertEquals(1, calls.count { it == "/vod/main/0.ts" })
        repeat(2) { assertEquals("9.ts", URL(clips[9].url).readText()) }
        assertEquals(1, calls.count { it == "/vod/inserts/9.ts" })
        assertEquals(1, calls.count { it == "/vod/inserts/10.ts" })
        session.close()
        assertFalse(LocalM3u8Server.isEntryActive(prepared.playUrl))
        withTimeout(2000) { while (temp.root.listFiles().orEmpty().isNotEmpty()) delay(20) }
    }

    @Test fun hidden_pair_skips_on_filtered_clock_and_feedback_protects_the_original_interval() = runBlocking {
        seed("9.ts", "10.ts")
        contents["/vod/index.m3u8"] = playlist(precut = true)
        val prepared = prepare()
        assertEquals(1, prepared.removedSegmentCount)
        val smart = prepared.smart!!
        smart.warmUp(0)
        assertNull(smart.tick(0))
        withTimeout(3000) { while ("/vod/main/14.ts" !in calls) delay(20) }
        assertNull(smart.update(24_000, false, false, 1f))
        assertNull(smart.update(24_000, true, true, 1f))
        assertTrue(smart.corrections.isEmpty())
        val skip = smart.awaitSkip(24_000)
        assertEquals(24_000L, skip.startMs)
        assertEquals(30_000L, skip.endMs)
        assertNull(smart.tick(24_000))
        val correction = smart.corrections.single()
        assertEquals(27_000L, correction.startMs)
        assertEquals(33_000L, correction.endMs)
        assertEquals(1, calls.count { it == "/vod/main/9.ts" })
        assertNull(smart.tick(12_000))
        assertEquals(skip, smart.awaitSkip(25_000))
        assertEquals(1, smart.corrections.size)
        assertTrue(AdSkipService.reportFalsePositive(correction))
        assertEquals(0, AdFingerprintStore.count())
        assertNull(smart.tick(10_000))
        assertNull(smart.tick(24_000))
        smart.close()
        // 即使重新插入命中的旧画面证据，纠错的文件保护仍优先。
        seed("9.ts", "10.ts")
        val next = prepare().smart!!
        next.warmUp(24_000)
        repeat(10) { assertNull(next.tick(24_000)); delay(20) }
    }

    @Test fun single_unmarked_hit_does_not_skip_and_prefetch_failure_is_not_retried_each_tick() = runBlocking {
        seed("9.ts")
        contents["/vod/main/12.ts"] = "fail"
        val prepared = prepare()
        val smart = prepared.smart!!
        smart.warmUp(27_000)
        repeat(16) { assertNull(smart.tick(27_000)); delay(20) }
        assertTrue(smart.corrections.isEmpty())
        assertEquals(1, calls.count { it == "/vod/main/12.ts" })
        assertFalse(smart.failed)
        val path = prepared.playUrl.substringBeforeLast('/') + "/12.ts"
        val connection = URL(path).openConnection() as java.net.HttpURLConnection
        assertEquals(502, connection.responseCode)
        connection.disconnect()
        withTimeout(1000) { while (!smart.failed) delay(10) }
        assertEquals(2, calls.count { it == "/vod/main/12.ts" })
    }

    @Test fun start_uses_time_not_count_and_disabled_mode_live_and_map_are_untouched() = runBlocking {
        val off = AdSkipService.prepareAdFreePlayUrl(url, "示例电影")
        assertNull(off.smart)
        assertEquals(url, off.playUrl)
        val smart = prepare().smart!!
        smart.warmUp(0)
        assertEquals(4, calls.count { it.endsWith(".ts") })
        assertTrue(calls.none { it.endsWith("/4.ts") })
        smart.close()
        for (value in listOf(playlist().substringBefore("#EXT-X-ENDLIST"),
            playlist().replace("#EXTM3U", "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\""))) {
            contents["/vod/index.m3u8"] = value
            val result = AdSkipService.prepare(url, "示例电影", false, temp.root)
            assertNull(result.smart)
            assertEquals(url, result.playUrl)
        }
    }

    @Test fun continuous_playback_finds_a_later_break_outside_initial_lookahead_without_cutting_the_previous_scene() = runBlocking {
        contents["/vod/index.m3u8"] = playlist(count = 3883)
        seed("1640.ts", "1641.ts")
        val prepared = prepare()
        val smart = prepared.smart!!
        val adStart = 4_920_000L
        smart.warmUp(adStart - 60_000)
        for (second in 60 downTo 15) {
            assertNull(smart.tick(adStart - second * 1000L))
            delay(10)
        }
        withTimeout(3000) {
            while ("/vod/main/1641.ts" !in calls) {
                assertNull(smart.tick(adStart - 15_000))
                delay(20)
            }
        }
        val base = prepared.playUrl.substringBeforeLast('/')
        for (i in 1640..1641) assertEquals("$i.ts", URL("$base/$i.ts").readText())
        for (second in 14 downTo 1) {
            assertNull(smart.tick(adStart - second * 1000L))
            delay(10)
        }
        assertNull(smart.tick(adStart - 1))
        assertEquals(adStart + 6000, smart.awaitSkip(adStart).endMs)
        assertNull(smart.tick(adStart + 6000))
        for (i in 1640..1641) assertEquals(1, calls.count { it == "/vod/main/$i.ts" })
    }

    @Test fun small_cache_shortens_lookahead_without_evicting_the_next_clip() = runBlocking {
        val smart = smallSession(16)
        smart.warmUp(0)
        repeat(5) { smart.tick(0); delay(20) }
        assertEquals(listOf("/vod/main/0.ts", "/vod/main/1.ts", "/vod/main/2.ts"), calls.toList())
        val base = smart.playUrl.substringBeforeLast('/')
        assertEquals("0.ts", URL("$base/0.ts").readText())
        assertEquals(1, calls.count { it == "/vod/main/0.ts" })
    }

    @Test fun already_delivered_ad_can_still_be_matched_after_file_eviction_without_redownload() = runBlocking {
        seed("9.ts", "10.ts")
        val smart = smallSession(10)
        val base = smart.playUrl.substringBeforeLast('/')
        for (i in 9..12) assertEquals("$i.ts", URL("$base/$i.ts").readText())
        assertEquals(33_000L, smart.awaitSkip(27_000).endMs)
        for (i in 9..12) assertEquals(1, calls.count { it == "/vod/main/$i.ts" })
    }

    @Test fun changed_names_need_three_distinct_complete_breaks_in_encrypted_main_video() = runBlocking {
        contents["/vod/index.m3u8"] = buildString {
            appendLine("#EXTM3U\n#EXT-X-TARGETDURATION:6")
            repeat(4) { group ->
                if (group > 0) appendLine("#EXT-X-DISCONTINUITY")
                appendLine("""#EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x00000000000000000000000000000001""")
                repeat(25) { i -> appendLine("#EXTINF:6,\nmain/$group-$i.ts") }
                if (group < 3) {
                    appendLine("#EXT-X-DISCONTINUITY\n#EXT-X-KEY:METHOD=NONE")
                    repeat(2) { i ->
                        contents["/vod/promo/$group-$i.ts"] = "creative-$i"
                        appendLine("#EXTINF:3,\npromo/$group-$i.ts")
                    }
                }
            }
            appendLine("#EXT-X-ENDLIST")
        }
        val prepared = prepare()
        val smart = prepared.smart!!
        assertEquals(0, prepared.removedSegmentCount)
        assertTrue(URL(prepared.playUrl).readText().contains(url.substringBeforeLast("/") + "/key.bin"))
        smart.warmUp(150_000L)
        for ((group, time) in listOf(150_000L, 306_000L).withIndex()) {
            withTimeout(3000) {
                while ("/vod/promo/$group-1.ts" !in calls) {
                    assertNull(smart.tick(time))
                    delay(20)
                }
            }
            repeat(8) { assertNull(smart.tick(time)); delay(20) }
        }
        val skip = smart.awaitSkip(462_000)
        assertEquals(468_000L, skip.endMs)
        assertEquals(0, AdFingerprintStore.count())
        assertEquals(1, smart.corrections.size)
    }
}
