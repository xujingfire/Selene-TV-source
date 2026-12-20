package com.aitv.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import com.aitv.app.model.SearchResult
import com.aitv.app.model.SourcePurity
import com.aitv.app.model.SourceSpeed
import com.aitv.app.model.SpeedTestState

class SpeedTestRankBadgeTest {

    private fun order(vararg speeds: SourceSpeed?): List<Int> {
        val sources = speeds.indices.map { SearchResult(source = "site", id = it.toString()) }
        val results = speeds.mapIndexedNotNull { i, speed -> speed?.let { "site+$i" to it } }.toMap()
        return SpeedTestService.rankedSources(sources, results).map { it.id.toInt() }
    }

    @Test
    fun faster_source_wins_even_if_resolution_is_unknown_or_lower() {
        val faster = SourceSpeed(SpeedTestState.DONE, widthPx = 1280, speedKbps = 2048.0)
        val slower = SourceSpeed(SpeedTestState.DONE, widthPx = 3840, speedKbps = 1900.0)
        assertEquals(listOf(1, 0), order(slower, faster))
        assertEquals(listOf(1, 0), order(slower, faster.copy(widthPx = 0)))
    }

    @Test
    fun rank_orders_done_above_testing_above_failed() {
        val done = SourceSpeed(SpeedTestState.DONE, widthPx = 1920, speedKbps = 1000.0)
        val testing = SourceSpeed(SpeedTestState.TESTING)
        val failed = SourceSpeed(SpeedTestState.FAILED)
        assertEquals(listOf(3, 1, 2, 0), order(failed, testing, null, done))
    }

    @Test
    fun compare_raw_speed_before_resolution_even_when_display_labels_match() {
        val hd = SourceSpeed(SpeedTestState.DONE, widthPx = 1920, speedKbps = 2048.0, speedLabel = "2.0MB/s")
        val sd = hd.copy(widthPx = 640)
        assertEquals(listOf(2, 1, 0), order(sd, hd, sd.copy(speedKbps = 2048.1)))
    }

    @Test
    fun missing_or_invalid_speed_cannot_outrank_a_measured_source() {
        val unknown = SourceSpeed(SpeedTestState.DONE, widthPx = 3840)
        val slow = SourceSpeed(SpeedTestState.DONE, speedKbps = 1.0)
        assertEquals(listOf(3, 0, 1, 2), order(unknown, unknown.copy(speedKbps = Double.NaN),
            unknown.copy(speedKbps = Double.POSITIVE_INFINITY), slow))
    }

    @Test
    fun badgeLabel_states() {
        assertEquals("测速中", SpeedTestService.badgeLabel(SourceSpeed(SpeedTestState.TESTING)))
        assertEquals("超时", SpeedTestService.badgeLabel(SourceSpeed(SpeedTestState.FAILED)))
        assertEquals(
            "1080p · 2.1MB/s",
            SpeedTestService.badgeLabel(SourceSpeed(SpeedTestState.DONE, quality = "1080p", speedLabel = "2.1MB/s")),
        )
        assertEquals(
            "2.1MB/s",
            SpeedTestService.badgeLabel(SourceSpeed(SpeedTestState.DONE, quality = "", speedLabel = "2.1MB/s")),
        )
        assertEquals("未知", SpeedTestService.badgeLabel(SourceSpeed(SpeedTestState.DONE, quality = "", speedLabel = "")))
    }

    @Test
    fun faster_ad_source_outranks_slower_clean_source() {
        val slowClean = SourceSpeed(
            state = SpeedTestState.DONE,
            widthPx = 1920,
            speedKbps = 500.0,
            purity = SourcePurity.CLEAN,
        )
        val fastHasAd = SourceSpeed(
            state = SpeedTestState.DONE,
            widthPx = 1920,
            speedKbps = 2000.0,
            purity = SourcePurity.HAS_AD,
            adSegmentCount = 2,
        )
        val sameSpeedAd = SourceSpeed(
            state = SpeedTestState.DONE,
            widthPx = 1920,
            speedKbps = 500.0,
            purity = SourcePurity.HAS_AD,
            adSegmentCount = 2,
        )
        assertEquals(listOf(2, 0, 1), order(sameSpeedAd, slowClean, fastHasAd))
        assertEquals(listOf(2, 0, 1), order(slowClean, sameSpeedAd, fastHasAd))
    }

    @Test
    fun purityBadgeLabel_formats_done_states_only() {
        assertEquals("纯净", SpeedTestService.purityBadgeLabel(SourceSpeed(SpeedTestState.DONE, purity = SourcePurity.CLEAN)))
        assertEquals("疑似广告", SpeedTestService.purityBadgeLabel(SourceSpeed(SpeedTestState.DONE, purity = SourcePurity.SUSPECTED_AD)))
        assertEquals("含广告", SpeedTestService.purityBadgeLabel(SourceSpeed(SpeedTestState.DONE, purity = SourcePurity.HAS_AD)))
        assertNull(SpeedTestService.purityBadgeLabel(SourceSpeed(SpeedTestState.DONE, purity = SourcePurity.UNKNOWN)))
        assertNull(SpeedTestService.purityBadgeLabel(SourceSpeed(SpeedTestState.TESTING, purity = SourcePurity.CLEAN)))
    }
}
