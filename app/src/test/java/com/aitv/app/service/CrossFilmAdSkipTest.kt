package com.aitv.app.service

import com.aitv.app.server.LocalM3u8Server
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CrossFilmAdSkipTest {
    @Before fun resetLibrary() {
        runBlocking { AdSkipService.clearFingerprints() }
    }

    @After fun cleanup() {
        resetLibrary()
        LocalM3u8Server.stop()
    }

    // 正片在同一站点的不同目录下，四个明文切片跨片重复。只访问本机清单，无需下载视频或调用 AI。
    private fun playlist(
        asset: String,
        repeated: Boolean = false,
        encrypted: Boolean = true,
        lengths: List<String> = List(4) { "4" },
    ) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:5")
        val movie = "https://cdn.example/movie/$asset"
        repeat(if (repeated) 5 else 2) { group ->
            if (group > 0) appendLine("#EXT-X-DISCONTINUITY")
            if (encrypted) {
                appendLine("""#EXT-X-KEY:METHOD=AES-128,URI="$movie/key",IV=0x00000000000000000000000000000001""")
            }
            repeat(110) { i ->
                appendLine("#EXTINF:4,")
                appendLine("$movie/$group-$i.ts")
            }
            if (repeated || group == 0) {
                appendLine("#EXT-X-DISCONTINUITY")
                appendLine("#EXT-X-KEY:METHOD=NONE")
                lengths.forEachIndexed { i, seconds ->
                    appendLine("#EXTINF:$seconds,")
                    appendLine("https://cdn.example/insert/$i.ts")
                }
            }
        }
        appendLine("#EXT-X-ENDLIST")
    }

    private fun register(text: String) = requireNotNull(LocalM3u8Server.register(text))

    private fun edgeBreaks(name: String): List<String> {
        val boundary = "#EXT-X-DISCONTINUITY\n"
        val text = playlist(name)
        val header = text.substringBefore("#EXT-X-KEY:")
        val (left, insert, right) = text.removePrefix(header).substringBefore("#EXT-X-ENDLIST").split(boundary)
        val opening = left.substringBefore("#EXTINF:") + "#EXTINF:4,\nhttps://cdn.example/movie/$name/opening.ts\n"
        return listOf(
            listOf(insert, left, right),
            listOf(opening, insert, left, right),
            listOf(left, right, insert, opening),
            listOf(left, right, insert),
        ).map { header + it.joinToString(boundary) + "#EXT-X-ENDLIST\n" }
    }

    private suspend fun expectOriginal(url: String, title: String) {
        val result = AdSkipService.prepareAdFreePlayUrl(url, title)
        assertNull(result.failure)
        assertEquals(url, result.playUrl)
        assertEquals(0, result.removedSegmentCount)
    }

    @Test fun same_single_break_across_one_hundred_movies_stays_one_structural_record() = runBlocking {
        // 复现此前片源中的 17.567 秒短片，每部电影只插入一次。
        val lengths = listOf("5", "5", "5", "2.567")
        for (movie in 1..100) {
            val text = playlist("asset-$movie", lengths = lengths)
            val result = AdSkipService.prepareAdFreePlayUrl(register(text), "影片$movie")
            assertNull(result.failure)
            assertEquals(if (movie < 3) 0 else 4, result.removedSegmentCount)
            assertEquals(if (movie < 3) 0L else 17_567L, result.removedDurationMs)
        }
        assertEquals(1, AdFingerprintStore.breakCount())
        assertEquals(0, AdFingerprintStore.count())
    }

    @Test fun third_independent_movie_skips_the_whole_break_and_clear_invalidates_the_cache() = runBlocking {
        expectOriginal(register(playlist("winter")), "冬日")
        expectOriginal(register(playlist("spring")), "春风")
        assertEquals(1, AdFingerprintStore.breakCount())

        val text = playlist("summer")
        val url = register(text)
        val result = AdSkipService.prepareAdFreePlayUrl(url, "夏夜")
        assertNull(result.failure)
        assertEquals(1, result.removedRangeCount)
        assertEquals(4, result.removedSegmentCount)
        assertEquals(16_000L, result.removedDurationMs)
        assertEquals(896_000L, result.originalDurationMs)
        assertEquals(440_000L, result.timeline.toFilteredMs(448_000L))
        assertEquals(456_000L, result.timeline.toOriginalMs(440_000L))
        val expected = HlsAdAnalyzer.parseTimelineSegments(text, url).filter { it.keyMethod == HlsDecryptor.Method.AES_128 }
        val kept = HlsAdAnalyzer.parseTimelineSegments(URL(result.playUrl).readText(), result.playUrl)
        fun identity(s: HlsTimelineSegment) = listOf(s.url, s.endMs - s.startMs, s.keyMethod, s.keyUri, s.ivHex)
        assertEquals(220, kept.size)
        assertEquals(expected.map(::identity), kept.map(::identity))

        AdSkipService.clearFingerprints()
        assertEquals(0, AdFingerprintStore.breakCount())
        expectOriginal(url, "夏夜")
    }

    @Test fun replays_aliases_and_source_or_episode_changes_are_not_additional_works() = runBlocking {
        expectOriginal(register(playlist("first")), "星 海")
        expectOriginal(register(playlist("first")), "另一个片名")
        expectOriginal(register(playlist("other-source")), "星　海")
        expectOriginal(register(playlist("next-episode")), "星海")
        expectOriginal(register(playlist("second")), "高山")
        assertEquals(4, AdSkipService.prepareAdFreePlayUrl(register(playlist("third")), "远方").removedSegmentCount)
    }

    @Test fun a_break_in_an_unencrypted_movie_needs_five_independent_titles() = runBlocking {
        val titles = listOf("冬日", "春风", "夏夜", "秋雨")
        titles.forEachIndexed { i, title ->
            expectOriginal(register(playlist("film-$i", encrypted = false)), title)
        }
        val fifth = register(playlist("film-4", encrypted = false))
        assertEquals(4, AdSkipService.prepareAdFreePlayUrl(fifth, "高山").removedSegmentCount)
    }

    @Test fun a_clear_movie_cannot_supply_one_of_the_two_required_encrypted_priors() = runBlocking {
        expectOriginal(register(playlist("winter", encrypted = false)), "冬日")
        expectOriginal(register(playlist("spring")), "春风")
        expectOriginal(register(playlist("summer")), "夏夜")
        val fourth = register(playlist("autumn"))
        assertEquals(4, AdSkipService.prepareAdFreePlayUrl(fourth, "秋雨").removedSegmentCount)
    }

    @Test fun newly_learned_break_is_applied_on_replay_even_when_the_original_url_is_cached() = runBlocking {
        val first = register(playlist("winter"))
        expectOriginal(first, "冬日")
        expectOriginal(register(playlist("spring")), "春风")
        val third = register(playlist("summer"))
        assertEquals(4, AdSkipService.prepareAdFreePlayUrl(third, "夏夜").removedSegmentCount)
        assertEquals(4, AdSkipService.prepareAdFreePlayUrl(first, "冬日").removedSegmentCount)
    }

    @Test fun a_blank_title_bypasses_an_existing_cross_film_hit_for_the_same_url() = runBlocking {
        expectOriginal(register(playlist("winter")), "冬日")
        expectOriginal(register(playlist("spring")), "春风")
        val url = register(playlist("summer"))
        assertEquals(4, AdSkipService.prepareAdFreePlayUrl(url, "夏夜").removedSegmentCount)
        expectOriginal(url, "")
    }

    @Test fun absent_title_does_not_supply_or_consume_cross_film_evidence() = runBlocking {
        expectOriginal(register(playlist("unknown")), "")
        expectOriginal(register(playlist("spaces")), "　 ")
        assertEquals(0, AdFingerprintStore.breakCount())
        expectOriginal(register(playlist("winter")), "冬日")
        expectOriginal(register(playlist("spring")), "春风")
        expectOriginal(register(playlist("summer")), "")
    }

    @Test fun prefetch_only_reads_but_foreground_cache_hits_count_once() = runBlocking {
        val first = register(playlist("winter"))
        val second = register(playlist("spring"))
        AdSkipService.prefetch(first, "冬日")
        AdSkipService.prefetch(second, "春风")
        assertEquals(0, AdFingerprintStore.breakCount())
        expectOriginal(first, "冬日")
        expectOriginal(first, "冬日")
        expectOriginal(second, "春风")
        val third = register(playlist("summer"))
        AdSkipService.prefetch(third, "夏夜")
        assertEquals(4, AdSkipService.prepareAdFreePlayUrl(third, "夏夜").removedSegmentCount)
    }

    @Test fun previously_confirmed_repetition_only_matches_an_intact_break() = runBlocking {
        val confirmed = AdSkipService.prepareAdFreePlayUrl(register(playlist("winter", repeated = true)), "冬日")
        assertEquals(20, confirmed.removedSegmentCount)
        val text = playlist("summer")
        expectOriginal(register(text.replace("/insert/1.ts", "/insert/1.ts?v=2")), "夏夜")
        expectOriginal(register(text.replace("/insert/1.ts", "/insert/1.TS")), "夏夜")
        expectOriginal(register(text.replace("/insert/1.ts", "/insert/4.ts")
            .replace("/insert/0.ts", "/insert/1.ts").replace("/insert/4.ts", "/insert/0.ts")), "夏夜")
        expectOriginal(register(text.replace("#EXTINF:4,\nhttps://cdn.example/insert/0.ts",
            "#EXTINF:3.99,\nhttps://cdn.example/insert/0.ts")), "夏夜")
        expectOriginal(register(text.replace("cdn.example/movie", "another.example/movie")), "夏夜")
        expectOriginal(register(text.replaceFirst("/summer/key", "/summer/rotated")), "夏夜")
        expectOriginal(register(text.replace("#EXT-X-KEY:METHOD=NONE\n", "")), "夏夜")
        val single = AdSkipService.prepareAdFreePlayUrl(register(text), "夏夜")
        assertEquals(4, single.removedSegmentCount)
    }

    @Test fun opening_credits_outro_and_single_segment_are_not_cross_film_evidence() = runBlocking {
        val boundary = "#EXT-X-DISCONTINUITY\n"
        val text = playlist("movie")
        val intro = text.substringBefore("#EXT-X-KEY:")
        val blocks = text.removePrefix(intro).substringBefore("#EXT-X-ENDLIST").split(boundary)
        val examples = listOf(
            listOf(blocks[1], blocks[0], blocks[2]),
            listOf(blocks[0], blocks[2], blocks[1]),
        )
        for (groups in examples) {
            expectOriginal(register(intro + groups.joinToString(boundary) + "#EXT-X-ENDLIST\n"), "电影")
        }
        expectOriginal(register(playlist("single", lengths = listOf("4"))), "电影")
        assertEquals(0, AdFingerprintStore.breakCount())
    }

    @Test fun exact_confirmed_break_at_either_edge_is_read_only_even_for_another_episode() = runBlocking {
        val known = AdSkipService.prepareAdFreePlayUrl(register(playlist("known", repeated = true)), "同一部剧")
        assertEquals(20, known.removedSegmentCount)
        val library = AdFingerprintStore.breaks
        val version = library.version
        for (text in edgeBreaks("episode")) {
            val url = register(text)
            val result = AdSkipService.prepareAdFreePlayUrl(url, "同一部剧")
            assertNull(result.failure)
            assertEquals(4, result.removedSegmentCount)
            val kept = HlsAdAnalyzer.parseTimelineSegments(URL(result.playUrl).readText(), url)
            assertEquals(HlsAdAnalyzer.parseTimelineSegments(text, url).filter { "/movie/" in it.url }.map { it.url },
                kept.map { it.url })
            assertTrue(kept.all { it.keyMethod == HlsDecryptor.Method.AES_128 })
            assertEquals(version, library.version)
            expectOriginal(register(text.replace("insert/0.ts", "insert/0.ts?v=other")), "新剧")
        }
        val marked = AdSkipService.prepareAdFreePlayUrl(register(edgeBreaks("episode").first()), "新剧")
        assertTrue(AdSkipService.reportFalsePositive(marked.corrections.single()))
        assertEquals(0, library.count())
        for (text in edgeBreaks("changed")) expectOriginal(register(text), "另一部电影")
    }

    @Test fun unconfirmed_votes_cannot_skip_the_intro_or_earn_an_extra_vote() = runBlocking {
        expectOriginal(register(playlist("first")), "第一部")
        expectOriginal(register(playlist("second")), "第二部")
        val version = AdFingerprintStore.breaks.version
        for (text in edgeBreaks("edge")) expectOriginal(register(text), "第三部")
        assertEquals(version, AdFingerprintStore.breaks.version)
        assertEquals(4, AdSkipService.prepareAdFreePlayUrl(register(playlist("third")), "第三部").removedSegmentCount)
    }

    @Test fun explicit_veto_survives_probe_timeout_and_partial_reviews_never_confirm_a_group() {
        val text = playlist("movie")
        val library = AdBreakLibrary(null)
        val plan = CrossFilmAds(requireNotNull(CrossFilmAds.titleDigest("电影")), library)
        val base = "https://cdn.example/manifest.m3u8"
        val ranges = HlsAdAnalyzer.analyze(text, base, plan.candidates).suspectedAdRanges
        val segments = HlsAdAnalyzer.parseTimelineSegments(text, base)
        plan.applyTo(ranges, segments)
        val clip = plan.candidates.single()
        val all = (clip.start..clip.end).toSet()
        plan.reviewed(AdReview.Result(all, null, all.associateWith { true }))
        assertTrue(requireNotNull(plan.pending).observations.single().confirmed)
        plan.reviewed(AdReview.Result(setOf(clip.start), null, mapOf(clip.start to true)))
        assertFalse(requireNotNull(plan.pending).observations.single().confirmed)
        plan.reviewed(AdReview.Result(emptySet(), null, exceedsLimit = true))
        assertTrue(requireNotNull(plan.pending).observations.isEmpty())
        plan.reviewed(AdReview.Result(emptySet(), AdReview.Timeout.PROBES, mapOf(clip.start to false)))
        assertTrue(requireNotNull(plan.pending).observations.isEmpty())
        assertEquals(setOf(clip.fingerprint), requireNotNull(plan.pending).rejected)
    }
}
