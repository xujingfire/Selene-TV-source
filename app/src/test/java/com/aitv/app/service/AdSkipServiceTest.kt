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
        assertFalse(range.canSkipAt(9_999, emptySet()))
        assertTrue(range.canSkipAt(10_000, emptySet()))
        assertFalse(range.canSkipAt(12_000, setOf(10_000L)))
        assertFalse(range.canSkipAt(23_501, emptySet()))
        assertFalse(range.canSkipAt(25_000, emptySet()))
        assertFalse(AdTimeRange(30_000, 31_000, "短片").canSkipAt(30_000, emptySet()))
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
        val skipped = mutableSetOf(r.startMs)
        // 回退在 3 秒以内（17_500ms）保持不重布防
        AdSkipService.rearmSkippedRanges(skipped, 17_500L)
        assertTrue(r.startMs in skipped)

        // 回退到起点前超过 3 秒（16_500ms）-> 重新布防，再次播到该位置会再跳过
        AdSkipService.rearmSkippedRanges(skipped, 16_500L)
        assertFalse(r.startMs in skipped)
        assertTrue(r.canSkipAt(20_000L, skipped))
    }
}
