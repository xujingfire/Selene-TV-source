package com.aitv.app.service

import com.aitv.app.server.LocalM3u8Server
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun skip_only_inside_the_confirmed_range_with_enough_time_remaining() {
        val range = AdTimeRange(10_000, 25_000, "插播")
        val skipped = SkippedAds(15_000)
        assertFalse(skipped.canSkip(range, 9_999))
        assertTrue(skipped.canSkip(range, 10_000))
        assertFalse(skipped.canSkip(range, 23_501))
        assertFalse(skipped.canSkip(range, 25_000))
        assertFalse(skipped.canSkip(AdTimeRange(30_000, 31_000, "短片"), 30_000))
        skipped.record(range)
        assertFalse(skipped.canSkip(range, 12_000))
    }

    @Test
    fun formats_skip_message_correctly() {
        val r = AdTimeRange(10_000L, 25_000L, "插播")
        assertEquals("已自动跳过插播广告 15s", AdSkipService.formatSkipMessage(r, 10_000L))
        // 起点之前的进度最多显示完整广告时长 15s
        assertEquals("已自动跳过插播广告 15s", AdSkipService.formatSkipMessage(r, 9_400L))
        assertEquals("已自动跳过插播广告 1s", AdSkipService.formatSkipMessage(r, 24_600L))
    }

    @Test
    fun rearms_only_after_seeking_well_before_the_ad() {
        val r = AdTimeRange(20_000L, 35_000L, "插播")
        val skipped = SkippedAds(15_000)
        skipped.record(r)
        // 回退在 3 秒以内（17_500ms）保持不重布防
        skipped.rearm(17_500L)
        assertFalse(skipped.canSkip(r, 20_000))

        // 回退到起点前超过 3 秒（16_500ms）-> 重新布防，再次播到该位置会再跳过
        skipped.rearm(16_500L)
        assertTrue(skipped.canSkip(r, 20_000))
    }

    @Test
    fun a_longer_confirmation_only_seeks_again_once_the_new_tail_is_reached() {
        val skipped = SkippedAds(6_000)
        val first = AdTimeRange(0, 3_000, "插播")
        val full = first.copy(endMs = 6_000)
        skipped.record(first, listOf(0 to "a"))
        assertTrue(skipped.covered(0, "a"))
        assertFalse(skipped.covered(0, "b"))
        assertFalse(skipped.covered(1, "a"))
        assertFalse(skipped.canSkip(full, 1_000))
        assertTrue(skipped.canSkip(full, 3_000))
        skipped.record(full, listOf(0 to "a", 1 to "b"))
        assertFalse(skipped.canSkip(full, 3_000))
        assertFalse(skipped.canSkip(full.copy(startMs = 2_000), 3_000))
        skipped.rearm(0L)
        assertTrue(skipped.canSkip(full, 0L))
        assertFalse(skipped.covered(1, "b"))
    }

    @Test
    fun rolling_budget_counts_only_new_time_across_rewind_extensions_and_reordered_candidates() {
        val skipped = SkippedAds(9_000)
        val end = AdTimeRange(60_000, 63_000, "较晚命中")
        val middle = AdTimeRange(30_000, 33_000, "较早命中")
        assertTrue(skipped.record(end))
        skipped.rearm(0)
        assertTrue(skipped.record(middle))
        assertTrue(skipped.record(end.copy(endMs = 66_000)))
        skipped.rearm(0)
        // 余量为零时仍可重播同一段，但更早的新命中和新增尾部不能再触发跳转。
        assertTrue(skipped.record(end))
        assertTrue(skipped.record(middle))
        assertFalse(skipped.record(AdTimeRange(6_000, 9_000, "开场后")))
        assertFalse(skipped.record(end.copy(endMs = 69_000)))
        assertTrue(skipped.record(end.copy(endMs = 66_000)))
    }
}
