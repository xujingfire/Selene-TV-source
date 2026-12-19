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
