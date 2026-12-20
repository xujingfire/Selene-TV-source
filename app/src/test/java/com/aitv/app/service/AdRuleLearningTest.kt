package com.aitv.app.service

import com.aitv.app.server.LocalM3u8Server
import com.aitv.app.service.AdRuleLibrary.State
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** 合成点播清单经实际回环服务器加载。无需下载分片、联网或配置视觉服务。 */
class AdRuleLearningTest {
    private val library get() = AdFingerprintStore.rules
    private val base = "https://media.example/movie.m3u8"
    private val dir = "https://media.example/promo/Summer"
    private val boundary = "#EXT-X-DISCONTINUITY"

    @Before fun reset() = runBlocking { AdSkipService.clearFingerprints() }

    @After fun cleanup() {
        reset()
        LocalM3u8Server.stop()
    }

    // 同站的五次完整重复（含片尾），或单次间隔。素材名随影片变化。
    private fun film(movie: String, clip: String = movie, repeatAd: Boolean = false) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:6")
        val path = "https://media.example/main/$movie"
        repeat(if (repeatAd) 5 else 2) { block ->
            if (block > 0) appendLine(boundary)
            appendLine("""#EXT-X-KEY:METHOD=AES-128,URI="$path/key",IV=0x00000000000000000000000000000001""")
            repeat(50) { appendLine("#EXTINF:6,\n$path/$block-$it.ts") }
            if (repeatAd || block == 0) {
                appendLine(boundary)
                appendLine("#EXT-X-KEY:METHOD=NONE")
                appendLine("#EXTINF:4,\n$dir/$clip-a.ts?sig=abc")
                appendLine("#EXTINF:3,\n$dir/$clip-b.ts?sig=abc")
            }
        }
        appendLine("#EXT-X-ENDLIST")
    }

    private val normal get() = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:6")
        repeat(100) { appendLine("#EXTINF:6,\n$dir/film-$it.ts") }
        appendLine("#EXT-X-ENDLIST")
    }

    private fun register(text: String) = requireNotNull(LocalM3u8Server.register(text))

    private suspend fun play(url: String, title: String) =
        AdSkipService.prepareAdFreePlayUrl(url, title).also { assertNull(it.failure) }

    private suspend fun train() {
        for (i in 1..10) {
            assertEquals(10, play(register(film("v$i", repeatAd = true)), "电影$i").removedSegmentCount)
            val row = library.rows().single()
            assertEquals(i, row.works)
            assertEquals(i, row.confirmations)
            assertEquals(when (i) {
                1, 2 -> State.OBSERVING
                10 -> State.ACTIVE
                else -> State.VERIFYING
            }, row.state)
        }
    }

    @Test fun renamed_creatives_match_only_complete_scoped_breaks_without_feeding_either_library() = runBlocking {
        train()
        val text = film("new")
        val url = register(text)
        val before = library.rows()
        val skipped = play(url, "新片")
        assertEquals(2, skipped.removedSegmentCount)
        assertEquals(7000, skipped.removedDurationMs)
        assertEquals(300000, skipped.corrections.single().startMs)
        assertEquals(307000, skipped.corrections.single().endMs)
        val movie = HlsAdAnalyzer.parseTimelineSegments(text, base).filter { "/main/" in it.url }
        val kept = HlsAdAnalyzer.parseTimelineSegments(URL(skipped.playUrl).readText(), base)
        assertEquals(movie.map { it.url to it.keyUri }, kept.map { it.url to it.keyUri })
        assertEquals(before, library.rows())
        assertEquals(10, AdFingerprintStore.breakCount())
        assertEquals(0, AdFingerprintStore.count())
        assertSame(skipped, play(url, "新片"))
        assertEquals(0, play(url, "").removedSegmentCount)
        val changes = listOf(
            text.replace(dir, dir.lowercase()),
            text.replace(dir, "$dir/nested"),
            text.replace(dir, dir.replace("https:", "http:")),
            text.replace(dir, dir.replace(".example", ".example:9443")),
            text.replace("media.example/main", "other.example/main"),
            text.replace("#EXTINF:4,", "#EXTINF:3.999,"),
            text.replaceFirst("/new/key", "/new/rotated"),
            text.lineSequence().filterNot { it.startsWith("#EXT-X-KEY") }.joinToString("\n"),
            text.replace(boundary + "\n", ""),
        )
        for ((i, change) in changes.withIndex()) {
            assertEquals("变更 $i", 0, play(register(change), "新片").removedSegmentCount)
        }
    }

    @Test fun ordinary_movie_without_candidates_revokes_cached_rule_and_exact_reuse() = runBlocking {
        train()
        val newUrl = register(film("new"))
        val exact = register(film("other", "v1"))
        assertEquals(2, play(exact, "老素材").removedSegmentCount)
        assertEquals(2, play(newUrl, "新片").removedSegmentCount)
        val movie = register(normal)
        AdSkipService.prefetch(movie, "长片")
        assertEquals(State.ACTIVE, library.rows().single().state)
        assertEquals(0, play(movie, "长片").removedSegmentCount)
        assertEquals(State.DISABLED, library.rows().single().state)
        assertEquals(0, play(newUrl, "新片").removedSegmentCount)
        assertEquals(0, play(exact, "老素材").removedSegmentCount)
        assertEquals(0, play(register(film("many", repeatAd = true)), "同目录重复片").removedSegmentCount)
    }

    @Test fun explicit_feedback_revokes_the_selected_directory_and_invalidates_pending_cache() = runBlocking {
        val first = register(film("v1", repeatAd = true))
        val second = register(film("v2", "v1"))
        AdSkipService.prefetch(first, "电影一")
        assertTrue(library.rows().isEmpty())
        assertEquals(0, AdFingerprintStore.breakCount())
        val prepared = play(first, "电影一")
        assertEquals(5, prepared.corrections.size)
        assertEquals(1, library.rows().single().confirmations)
        assertEquals(1, AdFingerprintStore.breakCount())
        AdSkipService.prefetch(second, "电影二")
        assertTrue(AdSkipService.reportFalsePositive(prepared.corrections[1]))
        assertEquals(State.DISABLED, library.rows().single().state)
        assertEquals(0, AdFingerprintStore.breakCount())
        assertEquals(0, play(first, "电影一").removedSegmentCount)
        assertEquals(0, play(second, "电影二").removedSegmentCount)
        val unrelated = film("independent", repeatAd = true).replace(dir, "$dir-Other")
        assertEquals(10, play(register(unrelated), "电影三").removedSegmentCount)
        AdSkipService.clearLearnedRules()
        assertTrue(library.rows().isEmpty())
        assertEquals(1, AdFingerprintStore.breakCount())
        assertFalse(AdSkipService.reportFalsePositive(prepared.corrections.first()))
        assertEquals(10, play(first, "电影一").removedSegmentCount)
    }

    @Test fun same_title_and_query_signature_changes_cannot_multiply_confirmations() = runBlocking {
        for (i in 1..3) {
            val text = film("v$i", "shared", repeatAd = true).replace("sig=abc", "sig=$i")
            assertEquals(10, play(register(text), "电影$i").removedSegmentCount)
        }
        assertEquals(1, library.rows().single().confirmations)
        play(register(film("v4", repeatAd = true)), "电影 1")
        assertEquals(3, library.rows().single().works)
        assertEquals(1, library.rows().single().confirmations)
        assertEquals(0, play(register(film("new")), "新片").removedSegmentCount)
    }

    @Test fun recheck_requires_complete_verdicts_and_even_a_late_negative_overrides_other_hits() = runBlocking {
        train()
        val id = library.rows().single().rule
        val title = generateSequence(0) { it + 1 }.map { CrossFilmAds.titleDigest("复核$it")!! }
            .first { (id + it).hashCode() % 10 == 0 }
        val text = film("new")
        val segments = HlsAdAnalyzer.parseTimelineSegments(text, base)
        fun checked(): AdRuleLearning {
            val plan = CrossFilmAds(title, AdFingerprintStore.breaks)
            val learning = AdRuleLearning(library, canAudit = true)
            val report = HlsAdAnalyzer.analyze(text, base, plan.candidates, learning.mainDirectories)
            val safe = learning.protect(report.suspectedAdRanges, segments)
            val ranges = plan.applyTo(safe, segments, learning)
            assertEquals(AdConfidence.MEDIUM, ranges.single().confidence)
            assertEquals(setOf(50, 51), learning.priority)
            assertEquals(1, learning.audits)
            return learning
        }
        val partial = checked()
        assertTrue(partial.reviewed(AdReview.Result(setOf(50), null, mapOf(50 to true)), segments).removed.isEmpty())
        val audit = checked()
        val mixed = AdReview.Result(setOf(50), AdReview.Timeout.PROBES, mapOf(50 to true, 51 to false))
        assertTrue(audit.reviewed(mixed, segments).removed.isEmpty())
        val update = audit.update(false)
        assertTrue(update.observations.isEmpty())
        library.rememberAll(update.observations, update.rejected, update.version)
        assertEquals(State.DISABLED, library.rows().single().state)
    }

    @Test fun full_review_confirms_a_break_but_partial_timeout_and_rewrite_failure_do_not() {
        val text = film("test")
        val segments = HlsAdAnalyzer.parseTimelineSegments(text, base)
        fun inspect(result: AdReview.Result, complete: Boolean, local: Set<Int> = emptySet()): List<AdRuleLibrary.Observation> {
            val plan = CrossFilmAds(CrossFilmAds.titleDigest("电影")!!, AdFingerprintStore.breaks)
            val learning = AdRuleLearning(library, canAudit = true)
            val report = HlsAdAnalyzer.analyze(text, base, plan.candidates, learning.mainDirectories)
            plan.applyTo(learning.protect(report.suspectedAdRanges, segments), segments, learning)
            learning.reviewed(result, segments, local)
            return learning.update(complete).observations
        }
        val ad = AdReview.Result(setOf(50, 51), null, mapOf(50 to true, 51 to true))
        assertNotNull(inspect(ad, true).single().confirmation)
        assertNull(inspect(ad, true, local = setOf(50)).single().confirmation)
        assertNull(inspect(ad.copy(copiedFrom = mapOf(50 to 12)), true, local = setOf(12)).single().confirmation)
        assertNull(inspect(ad.copy(removed = setOf(51)), true).single().confirmation)
        assertTrue(inspect(ad.copy(timeout = AdReview.Timeout.CANDIDATES), true).isEmpty())
        assertTrue(inspect(ad.copy(exceedsLimit = true), true).isEmpty())
        assertTrue(inspect(ad, false).isEmpty())
    }

    @Test fun a_veto_cancels_another_automatic_hit_from_the_same_directory_in_this_playlist() = runBlocking {
        train()
        val first = film("new")
        val replacement = first.substringAfter("$boundary\n").substringBefore(boundary)
            .replace("-a.ts", "-other-a.ts").replace("#EXTINF:4,", "#EXTINF:5,")
        val tail = first.substringAfterLast("$boundary\n")
        val text = first.substringBefore("#EXT-X-ENDLIST") + "$boundary\n" + replacement + "$boundary\n" + tail
        val plan = CrossFilmAds(CrossFilmAds.titleDigest("电影")!!, AdFingerprintStore.breaks)
        val learning = AdRuleLearning(library, canAudit = false)
        val ranges = HlsAdAnalyzer.analyze(text, base, plan.candidates, learning.mainDirectories).suspectedAdRanges
        val segments = HlsAdAnalyzer.parseTimelineSegments(text, base)
        val applied = plan.applyTo(learning.protect(ranges, segments), segments, learning)
        assertEquals(1, learning.hits)
        val raw = AdReview.decide(segments, applied, timeoutMs = 1000) { false }
        assertEquals(setOf(50, 51), raw.removed)
        val result = learning.reviewed(raw, segments)
        assertTrue(result.removed.isEmpty())
        plan.reviewed(result, learning)
        assertTrue(plan.pending!!.observations.isEmpty())
        val update = learning.update(true)
        library.rememberAll(update.observations, update.rejected, update.version)
        assertEquals(State.DISABLED, library.rows().single().state)
    }

    @Test fun a_correction_of_a_reused_piece_also_withdraws_its_original_sample_and_prevents_hidden_reuse() = runBlocking {
        val segments = HlsAdAnalyzer.parseTimelineSegments(film("v1", repeatAd = true), base)
        val start = listOf(50, 102)
        val ranges = start.map { AdTimeRange(segments[it].startMs, segments[it + 1].endMs, "候选", it, it + 1) }
        val learning = AdRuleLearning(library, canAudit = false)
        val safe = learning.protect(ranges, segments)
        val result = AdReview.decide(segments, safe, timeoutMs = 1000) { true }
        val sample = requireNotNull(AdFingerprint.fromHashes(listOf(0x55555555L, 0x33333333L, 0x0f0f0f0fL), null, 4000))
        AdFingerprintStore.remember(sample, segments[50].url)
        val correction = learning.corrections(segments, result, emptyList(), mapOf(50 to sample), 1).last()
        assertEquals(listOf(sample), correction.signatures)
        AdFingerprintStore.forget(correction.signatures)
        assertFalse(AdFingerprintStore.match(sample))
        library.rememberAll(emptyList(), correction.rejected)
        val other = AdRuleLearning(library, canAudit = false)
        val reviewed = AdReview.decide(segments, emptyList(), probes = listOf(49), timeoutMs = 1000) { index ->
            if (other.isProtected(index, segments)) null else index in 49..50
        }
        assertTrue(reviewed.removed.isEmpty())
        assertTrue(other.protect(ranges, segments).all { it.confidence == AdConfidence.LOW })
    }

    @Test fun reporting_the_tail_of_a_recurring_insert_also_forgets_its_midroll() = runBlocking {
        val prepared = play(register(film("v1", repeatAd = true)), "电影一")
        assertEquals(1, AdFingerprintStore.breakCount())
        assertTrue(AdSkipService.reportFalsePositive(prepared.corrections.last()))
        assertEquals(0, AdFingerprintStore.breakCount())
        assertEquals(State.DISABLED, library.rows().single().state)
    }

    @Test fun waiting_rules_receive_priority_in_the_existing_budget() = runBlocking {
        val segments = HlsAdAnalyzer.parseTimelineSegments(film("new"), base)
        val ranges = listOf(AdTimeRange(0, 180_000, "一般候选", 0, 29), AdTimeRange(300_000, 307_000, "待验证", 50, 51))
        val checked = mutableListOf<Int>()
        AdReview.decide(segments, ranges, timeoutMs = 1000, concurrency = 1, priority = setOf(50, 51)) {
            checked += it
            null
        }
        assertEquals(listOf(50, 51), checked.take(2))
        assertEquals(AdReview.MAX_CHECKS, checked.size)
    }

    @Test fun directory_identity_requires_an_unambiguous_non_generic_path() {
        val invalid = listOf("/a.ts", "/media/hls/1080p/a.ts", "/abc/../x.ts", "/abc/%2Fz/a.ts", "/abc//a.ts")
        for (path in invalid) assertNull(AdRuleLearning.directory("https://media.example$path"))
        assertNull(AdRuleLearning.directory("https://user:pass@media.example/creative/a.ts"))
        assertEquals(AdRuleLearning.directory("$dir/a.ts"), AdRuleLearning.directory("$dir/b.ts?sig=test"))
        assertNotEquals(AdRuleLearning.directory("$dir/a.ts"), AdRuleLearning.directory("$dir/alt/a.ts"))
    }
}
