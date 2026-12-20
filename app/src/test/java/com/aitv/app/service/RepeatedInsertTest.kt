package com.aitv.app.service

import com.aitv.app.server.LocalM3u8Server
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

class RepeatedInsertTest {
    private val base = "https://play.example/master/media.m3u8"

    // 保留出问题的清单中正片各段的片数和总毫秒数，用合成地址重建时间轴。
    private val sections = listOf(
        42 to 128_800, 585 to 1_753_120, 179 to 538_760,
        509 to 1_524_760, 301 to 905_360, 563 to 1_683_840,
    )
    private val clip = buildString {
        appendLine("#EXT-X-KEY:METHOD=NONE")
        listOf(3, 3, 5, 3, 3, 0.64).forEachIndexed { i, seconds ->
            appendLine("#EXTINF:$seconds,")
            appendLine("/extra/s$i.ts")
        }
    }

    private fun playlist(
        parts: List<Pair<Int, Int>> = sections,
        insert: (Int) -> String = { clip },
    ) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:6")
        parts.forEachIndexed { group, (count, totalMs) ->
            if (group > 0) appendLine("#EXT-X-DISCONTINUITY")
            repeat(count) { i ->
                val ms = totalMs / count + if (i < totalMs % count) 1 else 0
                appendLine("#EXTINF:${ms / 1000.0},")
                appendLine("https://cdn.example/movie/$group-$i.ts")
            }
            appendLine("#EXT-X-DISCONTINUITY")
            append(insert(group))
        }
        appendLine("#EXT-X-ENDLIST")
    }

    @Test
    fun filters_all_six_copies_through_master_and_preserves_resume_position() = runBlocking {
        val text = playlist()
        try {
            val variant = LocalM3u8Server.register(text)!!
            val master = LocalM3u8Server.register("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=4457000\n$variant\n")!!
            val result = AdSkipService.prepareAdFreePlayUrl(master)
            assertEquals(6, result.removedRangeCount)
            assertEquals(36, result.removedSegmentCount)
            assertEquals(105_840L, result.removedDurationMs)
            assertEquals(6_640_480L, result.originalDurationMs)
            // 原片 1:22:01.36 至 1:22:19 的第五处插播在续播时折叠到同一个接缝。
            assertEquals(4_850_800L, result.timeline.toFilteredMs(4_921_360L))
            assertEquals(4_850_800L, result.timeline.toFilteredMs(4_930_000L))
            assertEquals(4_939_000L, result.timeline.toOriginalMs(4_850_800L))

            val filtered = URL(result.playUrl).readText()
            val kept = HlsAdAnalyzer.parseTimelineSegments(filtered, result.playUrl)
            val original = HlsAdAnalyzer.parseTimelineSegments(text, variant)
            assertEquals(2_179, kept.size)
            assertEquals(6_534_640L, kept.last().endMs)
            assertEquals(original.filter { "/movie/" in it.url }.map { it.url to it.endMs - it.startMs },
                kept.map { it.url to it.endMs - it.startMs })
            assertEquals(5, filtered.lineSequence().count { it == "#EXT-X-DISCONTINUITY" })
            assertTrue(filtered.trim().endsWith("#EXT-X-ENDLIST"))
        } finally {
            AdSkipService.invalidate()
            LocalM3u8Server.stop()
        }
    }

    @Test
    fun exact_copy_after_six_seconds_of_movie_is_removed_before_playback() = runBlocking {
        // 开场已有两片正片，第三片才开始第一次插播。
        val text = playlist(listOf(
            2 to 6_000, 463 to 1_389_760, 519 to 1_556_640, 437 to 1_312_920,
            352 to 1_055_720, 289 to 865_200, 515 to 1_544_040,
        ))
        val original = HlsAdAnalyzer.parseTimelineSegments(text, base)
        val ranges = HlsAdAnalyzer.analyze(text, base).suspectedAdRanges
        val review = AdReview.decide(original, ranges)
        val filtered = HlsAdAnalyzer.stripSegments(text, base, review.removed)
        assertEquals(7, filtered.removedRangeCount)
        assertEquals(42, filtered.removedSegmentCount)
        assertEquals(123_480L, filtered.removedDurationMs)
        val kept = HlsAdAnalyzer.parseTimelineSegments(filtered.playlist, base)
        assertEquals(original.filter { "/movie/" in it.url }.map { it.url }, kept.map { it.url })
        val timeline = AdTimeline.fromRemoved(original, review.removed)
        assertEquals(5_999L, timeline.toOriginalMs(5_999L))
        assertEquals(23_640L, timeline.toOriginalMs(6_000L))
        assertEquals(6_000L, timeline.toFilteredMs(15_000L))
    }

    @Test
    fun short_opening_needs_an_exact_copy_and_independent_midrolls() {
        val opening = 2 to 6_000
        val text = playlist(listOf(opening) + sections)
        val cases = listOf(
            text.replaceFirst("s1.ts", "s1.ts?v=2"),
            text.replaceFirst("0.64,", "0.642001,"), // 比原始切片长 2.001 毫秒
            text.replaceFirst("#EXTINF:5,", "#EXTINF:4,"),
            text.replaceFirst("#EXT-X-KEY:METHOD=NONE\n", ""),
            text.replaceFirst("/movie/0-1.ts", "/trailer/0-1.ts"),
            playlist(listOf(opening, 5 to 15_000) + sections),
            playlist(listOf(opening) + sections.takeLast(2)), // 片头不能凑足两次中插
        )
        for ((i, sample) in cases.withIndex()) {
            val ranges = HlsAdAnalyzer.analyze(sample, base).suspectedAdRanges
            assertFalse("case $i", ranges.any { it.startSegmentIndex == 2 && it.repeatedInsert })
        }
    }

    @Test
    fun extra_opening_copy_cannot_push_confirmed_breaks_over_the_limits() = runBlocking {
        // 第四段会超过全片的 5%，第十一段会超过 180 秒。
        for ((count, duration) in listOf(3 to 360_000, 10 to 420_000)) {
            val text = playlist(listOf(2 to 6_000) + List(count) { 100 to duration })
            val ranges = HlsAdAnalyzer.analyze(text, base).suspectedAdRanges
            val review = AdReview.decide(HlsAdAnalyzer.parseTimelineSegments(text, base), ranges)
            assertEquals(count * 6, review.removed.size)
            assertTrue(review.removed.none { it < 8 })
        }
    }

    @Test
    fun opening_copy_shares_the_limit_with_other_ads() = runBlocking {
        // 10 次重复插播共 176.4 秒，另有一个 5 秒的明确广告。
        val text = playlist(listOf(2 to 6_000) + List(9) { 100 to 500_000 })
            .replace("/movie/1-20.ts", "/movie/1-20.ts\n#EXT-X-DISCONTINUITY\n" +
                "#EXTINF:5,\nhttps://cdn.example/ads/other.ts\n#EXT-X-DISCONTINUITY")
        val original = HlsAdAnalyzer.parseTimelineSegments(text, base)
        val ranges = HlsAdAnalyzer.analyze(text, base).suspectedAdRanges
        val review = AdReview.decide(original, ranges)
        assertFalse(review.exceedsLimit)
        assertEquals(9 * 6 + 1, review.removed.size)
        assertTrue(original.single { "/ads/" in it.url }.index in review.removed)
        assertTrue(review.removed.none { it < 8 })
    }

    @Test
    fun each_short_film_needs_its_own_evidence_even_when_the_movie_has_no_tail_ad() = runBlocking {
        val other = clip.replace("/extra/", "/second/")
        val twoAds = playlist { i -> if (i % 2 == 0) clip else other }
        val withoutTail = playlist { i -> if (i == sections.lastIndex) "" else clip }
        val differentTail = playlist { i -> if (i == sections.lastIndex) other else clip }
        val postCredits = playlist().replace("#EXT-X-ENDLIST",
            "#EXT-X-DISCONTINUITY\n#EXTINF:6,\nhttps://cdn.example/movie/ending.ts\n#EXT-X-ENDLIST")
        for ((text, expected) in listOf(twoAds to 6, withoutTail to 5, differentTail to 5, postCredits to 6)) {
            val original = HlsAdAnalyzer.parseTimelineSegments(text, base)
            val ranges = HlsAdAnalyzer.analyze(text, base).suspectedAdRanges
            val review = AdReview.decide(original, ranges)
            assertEquals(expected * 6, review.removed.size)
            assertTrue(review.removed.none { "/movie/" in original[it].url })
            if (text == differentTail) assertTrue(review.removed.none { "/second/" in original[it].url })
        }
    }

    @Test
    fun split_opening_split_ad_and_millisecond_rounding_preserve_all_movie_segments() = runBlocking {
        val boundary = "#EXT-X-DISCONTINUITY\n"
        val text = playlist(listOf(2 to 6_000) + sections) { i ->
            val split = clip.replace("#EXTINF:5,", boundary + "#EXTINF:5,")
            if (i == 0) split.replace("0.64,", "0.641,") else split
        }.replace("/movie/0-0.ts\n", "/movie/0-0.ts\n$boundary")
        val original = HlsAdAnalyzer.parseTimelineSegments(text, base)
        val ranges = HlsAdAnalyzer.analyze(text, base).suspectedAdRanges
        val review = AdReview.decide(original, ranges)
        assertEquals(7 * 6, review.removed.size)
        assertEquals(original.filter { "/extra/" in it.url }.map { it.index }.toSet(), review.removed)
        assertEquals(123_481L, HlsAdAnalyzer.stripSegments(text, base, review.removed).removedDurationMs)
    }

    @Test
    fun rotating_signatures_are_review_candidates_only_and_do_not_trust_the_path() {
        val text = playlist { i -> clip.replace(".ts\n", ".ts?token=$i\n") }
        val breaks = mutableListOf<CrossFilmAds.Break>()
        val ranges = HlsAdAnalyzer.analyze(text, base, breaks).suspectedAdRanges
        assertEquals(6, ranges.size)
        assertTrue(ranges.all { it.confidence == AdConfidence.MEDIUM && !it.repeatedInsert })
        assertEquals(6, breaks.map { it.fingerprint }.distinct().size)
        assertEquals(1, breaks.count { it.lookupOnly })
    }

    @Test
    fun repeated_movie_loops_and_aliases_of_a_single_file_are_not_independent_evidence() {
        val loop = playlist(List(6) { 100 to 420_000 })
            .replace(Regex("/movie/[0-5]-"), "/movie/loop-")
        val candidates = mutableListOf<CrossFilmAds.Break>()
        val ranges = HlsAdAnalyzer.analyze(loop, base, candidates).suspectedAdRanges
        assertTrue(ranges.none { it.repeatedInsert })
        assertEquals(1, candidates.count { !it.lookupOnly })

        val aliases = playlist { clip.replace(Regex("/extra/s([0-5]).ts"), "/extra/s.ts?token=$1") }
        assertTrue(HlsAdAnalyzer.analyze(aliases, base).suspectedAdRanges.none { it.repeatedInsert })
        val frequent = playlist(List(20) { 20 to 60_000 }) // 重复素材占比超过 20%
        assertTrue(HlsAdAnalyzer.analyze(frequent, base).suspectedAdRanges.none { it.repeatedInsert })
    }

    @Test
    fun structural_and_library_candidates_share_one_five_percent_allowance() {
        val parts = List(6) { 50 to 200_000 }
        val signed = playlist(parts) { i -> clip.replace(".ts\n", ".ts?token=$i\n") }
        for (text in listOf(playlist(parts), signed)) {
            val candidates = mutableListOf<CrossFilmAds.Break>()
            val ranges = HlsAdAnalyzer.analyze(text, base, candidates).suspectedAdRanges
            val repeated = ranges.filter { it.repeatedInsert }.map { it.startSegmentIndex }
            assertEquals(3, candidates.size)
            assertEquals(3, (repeated + candidates.map { it.start }).distinct().size)
        }
    }

    @Test
    fun wholly_clear_playlist_needs_four_independent_midrolls_when_key_markers_are_absent() {
        val clear = clip.substringAfter('\n')
        val enough = HlsAdAnalyzer.analyze(playlist { clear }, base).suspectedAdRanges
        assertEquals(6, enough.count { it.repeatedInsert })
        val few = HlsAdAnalyzer.analyze(playlist(sections.take(4)) { clear }, base).suspectedAdRanges
        assertTrue(few.none { it.repeatedInsert })
    }

    @Test
    fun eleven_copies_keep_ten_whole_breaks_under_the_three_minute_cap() = runBlocking {
        val text = playlist(List(11) { 100 to 420_000 })
        val original = HlsAdAnalyzer.parseTimelineSegments(text, base)
        val ranges = HlsAdAnalyzer.analyze(text, base).suspectedAdRanges
        val review = AdReview.decide(original, ranges)
        val filtered = HlsAdAnalyzer.stripSegments(text, base, review.removed)
        assertEquals(10, filtered.removedRangeCount)
        assertEquals(60, filtered.removedSegmentCount)
        assertEquals(176_400L, filtered.removedDurationMs)
        assertFalse(review.exceedsLimit)
        assertTrue(review.removed.none { "/movie/" in original[it].url })
    }

    @Test
    fun exact_copies_do_not_consume_review_slots_or_promote_similar_groups() = runBlocking {
        val text = playlist { i ->
            when (i) {
                0 -> clip.replace("s1.ts", "s1.ts?version=2")
                1 -> clip.replace("s2.ts", "S2.ts")
                2 -> clip.replaceFirst("#EXTINF:3,", "#EXTINF:4,").replace("#EXTINF:5,", "#EXTINF:4,")
                else -> clip
            }
        }
        val ranges = HlsAdAnalyzer.analyze(text, base).suspectedAdRanges
        assertEquals(listOf(false, false, false, true, true, true), ranges.map { it.repeatedInsert })
        val attempted = mutableSetOf<Int>()
        val result = AdReview.decide(HlsAdAnalyzer.parseTimelineSegments(text, base), ranges,
            probes = listOf(1640), timeoutMs = 2000, concurrency = 1) {
            attempted += it
            false
        }
        assertEquals((42..47).toSet() + (633..638) + (818..823), attempted)
        assertEquals((1333..1338).toSet() + (1640..1645) + (2209..2214), result.removed)
    }

    @Test
    fun same_host_repeats_between_encrypted_sections_preserve_every_movie_segment() = runBlocking {
        val text = sameHostPlaylist()
        val ranges = HlsAdAnalyzer.analyze(text, base).suspectedAdRanges
        assertEquals(5, ranges.size)
        assertTrue(ranges.all { it.repeatedInsert && it.endMs - it.startMs == 17_567L })
        val original = HlsAdAnalyzer.parseTimelineSegments(text, base)
        assertEquals(3883, original.size)
        var checks = 0
        val decision = AdReview.decide(original, ranges, timeoutMs = 1000) { checks++; null }
        assertEquals(0, checks)
        val filtered = HlsAdAnalyzer.stripSegments(text, base, decision.removed)
        assertEquals(20, filtered.removedSegmentCount)
        assertEquals(87_835L, filtered.removedDurationMs)
        val kept = HlsAdAnalyzer.parseTimelineSegments(filtered.playlist, base)
        val expected = original.filter { it.keyMethod == HlsDecryptor.Method.AES_128 }
        assertEquals(3863, kept.size)
        assertEquals(expected.map { listOf(it.url, it.endMs - it.startMs, it.keyMethod, it.keyUri, it.ivHex) },
            kept.map { listOf(it.url, it.endMs - it.startMs, it.keyMethod, it.keyUri, it.ivHex) })
    }

    private val movieKey = """#EXT-X-KEY:METHOD=AES-128,URI="/movie/key",IV=0x00000000000000000000000000000001"""

    private fun sameHostPlaylist(copies: Int = 5) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:5")
        listOf(485, 857, 1135, 607, 779).take(copies).forEachIndexed { i, count ->
            if (i > 0) appendLine("#EXT-X-DISCONTINUITY")
            appendLine(movieKey)
            repeat(count) { j ->
                appendLine("#EXTINF:2,")
                appendLine(if (i == 4 && j == 10) "/movie/gG74tqvh.ts" else "/movie/$i-$j.ts")
            }
            appendLine("#EXT-X-DISCONTINUITY")
            appendLine("#EXT-X-KEY:METHOD=NONE")
            listOf("5", "5", "5", "2.567").forEachIndexed { j, seconds ->
                appendLine("#EXTINF:$seconds,")
                appendLine("/insert/$j.ts")
            }
        }
        appendLine("#EXT-X-ENDLIST")
    }

    @Test
    fun an_identical_preroll_can_join_the_four_other_copies_but_not_replace_a_midroll() {
        val separator = "#EXT-X-DISCONTINUITY\n"
        val text = sameHostPlaylist().split(separator)
        val header = text[0].substringBefore(movieKey)
        val preroll = header + text.drop(1).joinToString(separator)
        val ranges = HlsAdAnalyzer.analyze(preroll, base).suspectedAdRanges
        assertEquals(0, ranges.first().startSegmentIndex)
        assertEquals(5, ranges.count { it.repeatedInsert })
        val different = preroll.replaceFirst("/insert/0.ts", "/insert/other.ts")
        assertFalse(HlsAdAnalyzer.analyze(different, base).suspectedAdRanges.any { it.repeatedInsert })
        val few = header + text.takeLast(5).joinToString(separator).replace("/insert/", "https://other.example/insert/")
        assertFalse(HlsAdAnalyzer.analyze(few, base).suspectedAdRanges.any { it.repeatedInsert })
    }

    @Test
    fun same_host_needs_every_copy_and_an_unbroken_encryption_pattern() {
        val text = sameHostPlaylist()
        val cases = listOf(
            sameHostPlaylist(4),
            text.replace(movieKey, ""),
            text.replace(movieKey, movieKey.substringBefore(",IV=")),
            text.replace(movieKey, movieKey.substringBefore(",IV=") + ",IV=invalid"),
            text.replaceFirst("/movie/key", "/movie/rotated"),
            text.replaceFirst("/movie/0-1.ts", "$movieKey\n/movie/0-1.ts"),
            text.replaceFirst("METHOD=NONE", "METHOD=AES-128"),
            text.replaceFirst("/insert/2.ts", "/insert/2.ts?v=2"),
            text.replaceFirst("#EXTINF:5,", "#EXTINF:4,"),
            text.replace("/insert/", "/movie/"),
            text.replace("#EXT-X-ENDLIST", "#EXT-X-DISCONTINUITY\n#EXTINF:4,\n/movie/end.ts\n#EXT-X-ENDLIST"),
        )
        for ((index, playlist) in cases.withIndex()) {
            val ranges = HlsAdAnalyzer.analyze(playlist, base).suspectedAdRanges
            assertFalse("case $index", ranges.any { it.repeatedInsert || it.confidence == AdConfidence.HIGH })
        }
    }

    @Test
    fun repeated_transitions_without_strong_evidence_still_require_review() {
        val sample = playlist(sections.take(3))
        val cases = listOf(
            playlist(sections.take(2)),
            sample.replace("#EXT-X-KEY:METHOD=NONE\n", ""),
            sample.replace("/extra/", "/movie/"),
            sample.replace("/extra/", "https://cdn.example/extra/"),
            sample.replace(Regex("/extra/s[0-5]"), "/extra/s0"),
            sample.replace("#EXT-X-ENDLIST", "#EXT-X-DISCONTINUITY\n#EXTINF:4,\n/movie/end.ts\n#EXT-X-ENDLIST"),
            playlist(List(3) { 25 to 100_000 }), // 重复段占比过大
            playlist(listOf(10 to 40_000) + sections.takeLast(2)), // 正片段过短
        )
        for ((index, text) in cases.withIndex()) {
            val ranges = HlsAdAnalyzer.analyze(text, base).suspectedAdRanges
            assertFalse("case $index", ranges.any { it.confidence == AdConfidence.HIGH })
        }
    }
}
