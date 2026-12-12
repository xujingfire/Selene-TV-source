package com.aitv.app.service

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

    @Test
    fun refine_ad_segment_indices_trims_movie_boundary_segments_and_drops_false_positives() = runBlocking {
        // 区间1: [10..14] 中 10 和 14 是正片，11..13 是真广告 -> 应精准收缩为 {11, 12, 13}
        // 区间2: [30..32] 中点 31 是正片 -> 整段丢弃
        // 区间3: [50..52] 中点抽帧失败(null) -> 保守保留 {50, 51, 52}
        val ranges = listOf(
            AdTimeRange(100_000L, 150_000L, "段1", startSegmentIndex = 10, endSegmentIndex = 14),
            AdTimeRange(300_000L, 330_000L, "段2", startSegmentIndex = 30, endSegmentIndex = 32),
            AdTimeRange(500_000L, 530_000L, "段3", startSegmentIndex = 50, endSegmentIndex = 52),
        )

        val verdicts = mapOf(
            10 to false,
            11 to true,
            12 to true,
            13 to true,
            14 to false,
            31 to false,
            51 to null,
        )

        val indices = AdSkipService.refineAdSegmentIndices(ranges) { segIdx -> verdicts[segIdx] }
        assertEquals(setOf(11, 12, 13, 50, 51, 52), indices)
    }
}
