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
