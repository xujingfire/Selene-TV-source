package com.aitv.app.service

import com.aitv.app.server.LocalM3u8Server
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdSkipServiceTest {
    private fun playlist(marker: String, end: Boolean = true) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:6")
        repeat(203) { i ->
            if (marker == "break" && (i == 100 || i == 103)) appendLine("#EXT-X-DISCONTINUITY")
            val path = if (i !in 100..102 || marker == "break") "movie/" else marker
            appendLine("#EXTINF:6.0,")
            appendLine("${path}s$i.ts")
        }
        if (end) appendLine("#EXT-X-ENDLIST")
    }

    @Test
    fun prefetch_and_foreground_share_filtered_playlist_with_time_mapping() = runBlocking {
        val url = LocalM3u8Server.register(playlist("ads/"))!!
        try {
            val requests = List(3) { async { AdSkipService.prefetch(url) } }
            requests.awaitAll()
            val prepared = AdSkipService.prepareAdFreePlayUrl(url)
            assertEquals(3, prepared.removedSegmentCount)
            assertEquals(18_000L, prepared.removedDurationMs)
            assertEquals(618_000L, prepared.timeline.toOriginalMs(600_000L))
            assertEquals(602_000L, prepared.timeline.toFilteredMs(620_000L))
            assertTrue(prepared === AdSkipService.prepareAdFreePlayUrl(url))
            val text = URL(prepared.playUrl).readText()
            assertFalse(text.contains("ads/"))
            assertTrue(text.contains("movie/s99.ts"))
            assertTrue(text.contains("movie/s103.ts"))
            LocalM3u8Server.stop()
            assertEquals(url, AdSkipService.prepareAdFreePlayUrl(url).playUrl)
        } finally {
            AdSkipService.invalidate()
            LocalM3u8Server.stop()
        }
    }

    @Test
    fun no_ai_preserves_same_directory_break_cdn_switch_and_live_playlist() = runBlocking {
        try {
            for (text in listOf(playlist("break"), playlist("https://mirror.example/movie/"),
                playlist("gg/"), playlist("ads/", end = false))) {
                val url = LocalM3u8Server.register(text)!!
                val prepared = AdSkipService.prepareAdFreePlayUrl(url)
                assertEquals(url, prepared.playUrl)
                assertEquals(0L, prepared.removedDurationMs)
            }
        } finally {
            AdSkipService.invalidate()
            LocalM3u8Server.stop()
        }
    }

    @Test
    fun detects_direct_video_urls_and_ignores_m3u8_or_proxy_urls() {
        assertTrue(AdSkipService.isDirectVideoUrl("https://cdn.example.com/movie.mp4"))
        assertTrue(AdSkipService.isDirectVideoUrl("https://cdn.example.com/movie.MKV?token=abc#part1"))
        assertTrue(AdSkipService.isDirectVideoUrl("https://cdn.example.com/clip.webm"))

        assertFalse(AdSkipService.isDirectVideoUrl("https://cdn.example.com/index.m3u8"))
        assertFalse(AdSkipService.isDirectVideoUrl("https://proxy.example.com/stream?url=movie.mp4"))
        assertFalse(AdSkipService.isDirectVideoUrl("https://cdn.example.com/playlist"))
    }

    @Test
    fun picks_ad_range_to_skip_and_respects_skipped_and_short_remaining() {
        val r1 = AdTimeRange(10_000L, 25_000L, "插播1")
        val r2 = AdTimeRange(60_000L, 70_000L, "插播2")
        val shortInvalid = AdTimeRange(30_000L, 31_000L, "不足1.5s")
        val badReverse = AdTimeRange(50_000L, 45_000L, "无效反转")
        val ranges = listOf(r1, shortInvalid, badReverse, r2)

        // 正常命中 r1
        assertEquals(r1, AdSkipService.pickAdRangeToSkip(ranges, 12_000L, 120_000L, emptySet()))
        // 已跳过 r1 时不再重复触发，允许用户手动拖回观看
        assertNull(AdSkipService.pickAdRangeToSkip(ranges, 12_000L, 120_000L, setOf(10_000L)))
        // 距离区间结束不足 1.5s 不跳
        assertNull(AdSkipService.pickAdRangeToSkip(ranges, 23_800L, 120_000L, emptySet()))
        // 无效短区间（时长 < 1.5s）或反转区间忽略
        assertNull(AdSkipService.pickAdRangeToSkip(ranges, 30_100L, 120_000L, emptySet()))
        assertNull(AdSkipService.pickAdRangeToSkip(ranges, 47_000L, 120_000L, emptySet()))
        // 顺序命中第二个区间 r2
        assertEquals(r2, AdSkipService.pickAdRangeToSkip(ranges, 61_000L, 120_000L, setOf(10_000L)))
    }

    @Test
    fun computes_skip_target_with_lead_margin_and_clamps_to_duration() {
        val r = AdTimeRange(10_000L, 25_000L, "插播")
        assertEquals(25_300L, AdSkipService.computeSkipTargetMs(r, 100_000L))
        assertEquals(25_100L, AdSkipService.computeSkipTargetMs(r, 25_100L))
        assertEquals(25_300L, AdSkipService.computeSkipTargetMs(r, 0L))
    }

    @Test
    fun formats_skip_message_correctly() {
        val r = AdTimeRange(10_000L, 25_000L, "插播")
        assertEquals("已自动跳过插播广告 15s", AdSkipService.formatSkipMessage(r, 10_000L))
        // 提前 600ms 跳过（9_400ms）仍显示完整广告时长 15s
        assertEquals("已自动跳过插播广告 15s", AdSkipService.formatSkipMessage(r, 9_400L))
        assertEquals("已自动跳过插播广告 1s", AdSkipService.formatSkipMessage(r, 24_600L))
    }

    @Test
    fun triggers_pre_skip_lead_and_rearms_when_user_seeks_back() {
        val r = AdTimeRange(20_000L, 35_000L, "插播")
        val skipped = mutableSetOf<Long>()

        // 距离起点还有 700ms -> 未到 600ms 提前窗口
        assertNull(AdSkipService.pickAdRangeToSkip(listOf(r), 19_300L, 120_000L, skipped))
        // 距离起点 550ms -> 进入提前窗口，无闪帧立即跳过
        assertEquals(r, AdSkipService.pickAdRangeToSkip(listOf(r), 19_450L, 120_000L, skipped))

        skipped.add(r.startMs)
        // 跳后留在附近不重复触发
        assertNull(AdSkipService.pickAdRangeToSkip(listOf(r), 19_500L, 120_000L, skipped))

        // 回退在 3 秒以内（17_500ms）保持不重布防
        AdSkipService.rearmSkippedRanges(skipped, 17_500L)
        assertTrue(r.startMs in skipped)

        // 回退到起点前超过 3 秒（16_500ms）-> 重新布防，再次播到该位置会再跳过
        AdSkipService.rearmSkippedRanges(skipped, 16_500L)
        assertFalse(r.startMs in skipped)
        assertEquals(r, AdSkipService.pickAdRangeToSkip(listOf(r), 19_500L, 120_000L, skipped))
    }
}
