package org.moontechlab.selenetv.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdSkipServiceTest {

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
        assertEquals("已自动跳过插播广告 1s", AdSkipService.formatSkipMessage(r, 24_600L))
    }

    @Test
    fun filters_verified_ranges_with_ai_verdict_and_caps_ai_calls() = runBlocking {
        val ranges = (0 until 10).map { i ->
            AdTimeRange(i * 10_000L, i * 10_000L + 5_000L, "段$i")
        }
        var callCount = 0
        val filtered = AdSkipService.filterVerifiedRanges(ranges) { range ->
            callCount++
            when (range.startMs) {
                0L -> true     // 确认为广告 -> 保留
                10_000L -> false // AI 判定为正片 -> 丢弃防误跳
                else -> null   // 抽帧/网络异常 -> 降级保留
            }
        }

        // 仅校验前 MAX_AI_VERIFY_RANGES(8) 个，第 9、10 个不调 AI 且直接保留
        assertEquals(AdSkipService.MAX_AI_VERIFY_RANGES, callCount)
        assertEquals(9, filtered.size)
        assertFalse(filtered.any { it.startMs == 10_000L })
        assertTrue(filtered.any { it.startMs == 0L })
        assertTrue(filtered.any { it.startMs == 80_000L })
        assertTrue(filtered.any { it.startMs == 90_000L })
    }
}
