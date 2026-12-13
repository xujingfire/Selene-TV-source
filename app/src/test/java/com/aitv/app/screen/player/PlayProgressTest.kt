package com.aitv.app.screen.player

import com.aitv.app.model.PlayRecord
import com.aitv.app.model.SearchResult
import com.aitv.app.service.AdTimeline
import com.aitv.app.service.HlsTimelineSegment
import com.aitv.app.service.PreparedPlayUrl
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayProgressTest {

    private fun source() = SearchResult(
        id = "42",
        title = "示例剧",
        poster = "http://h/p.jpg",
        episodes = listOf("http://h/1.m3u8", "http://h/2.m3u8"),
        episodesTitles = listOf("第一集", "第二集"),
        source = "qq",
        sourceName = "企鹅源",
        year = "2024",
    )

    @Test
    fun buildPlayUrl_noProxy_returnsRaw() {
        assertEquals("http://h/1.m3u8", PlayProgress.buildPlayUrl("http://h/1.m3u8", ""))
    }

    @Test
    fun buildPlayUrl_withProxy_encodesAndPrefixes() {
        val out = PlayProgress.buildPlayUrl("http://h/a b.m3u8", "http://proxy/?u=")
        assertEquals("http://proxy/?u=http%3A%2F%2Fh%2Fa+b.m3u8", out)
    }

    @Test
    fun buildRecord_mapsFieldsAndConvertsSeconds() {
        val r = PlayProgress.buildRecord(
            source = source(), title = "示例剧", episodeIndex = 1,
            positionMs = 65_000, durationMs = 2_700_000, nowMs = 1_700_000_000_000,
        )
        assertEquals("qq", r.source)
        assertEquals("42", r.id)
        assertEquals("企鹅源", r.sourceName)
        assertEquals("http://h/p.jpg", r.cover)
        assertEquals(2, r.index)              // 0 基 +1
        assertEquals(2, r.totalEpisodes)
        assertEquals(65L, r.playTime)         // ms→s
        assertEquals(2700L, r.totalTime)
        assertEquals(1_700_000_000_000, r.saveTime)
        assertEquals("示例剧", r.searchTitle)
    }

    @Test
    fun buildRecord_keeps_source_season_and_valid_metadata() {
        val src = source().copy(title = "示例剧 第二季", doubanId = 123)
        val record = PlayProgress.buildRecord(src, "示例剧", 0, 65_321, 120_000, contentPositionMs = 55_321)
        assertEquals(src.title, record.title)
        assertEquals(src.title, record.searchTitle)
        assertEquals(123L, record.doubanId)
        assertEquals(65L, record.playTime)
        assertEquals(55L, record.contentTime)

        val fallback = PlayProgress.buildRecord(src.copy(title = " ", doubanId = 0), "示例剧", 0, 2000, 60_000)
        assertEquals("示例剧", fallback.title)
        assertNull(fallback.doubanId)
        assertEquals(fallback.playTime, fallback.contentTime)
    }

    @Test
    fun resume_preserves_content_time_on_switch_without_subtracting_ads_twice() = runBlocking {
        val timeline = AdTimeline.fromRemoved(
            listOf(HlsTimelineSegment(0, 0L, "segment.ts", 10_000, 20_000)), setOf(0),
        )
        val record = PlayProgress.buildRecord(source(), "示例剧", 1, 65_000, 120_000, contentPositionMs = 55_000)
        val same = PlayProgress.resume(record, record.sourceKey)
        assertEquals(PlayProgress.Resume(65_000, false, 120_000), same)
        val other = PlayProgress.resume(record, "another+1")
        assertEquals(PlayProgress.Resume(55_000, true, 0), other)
        val prepared = PreparedPlayUrl("filtered", 1, 1, 10_000, timeline, 120_000)
        for (resume in listOf(same, other)) {
            val loaded = EpisodePlayback.prepare(
                EpisodeKey(if (resume.fromAnotherSource) "another+1" else record.sourceKey, 1),
                "original", resume.startMs, resume.fromAnotherSource, resume.recordedDurationMs,
            ) { prepared }
            assertEquals(55_000L, loaded.startMs)
        }
        assertEquals(65_000L, PlayProgress.resume(record, "another+1", timeline).startMs)
        assertEquals(65_000L, PlayProgress.resume(record.copy(contentTime = null), "another+1").startMs)
        val session = PlayProgress.Position(record.sourceKey, 65_321L, 55_321L)
        assertEquals(65_321L, session.resume(record.sourceKey).startMs)
        assertEquals(55_321L, session.resume("another+1").startMs)
        assertEquals(65_321L, session.resume("another+1", timeline).startMs)
    }

    @Test
    fun exit_waits_for_ordered_writes_and_failed_source_leaves_last_progress_intact() = runBlocking {
        val saved = mutableListOf<PlayRecord>()
        val reporter = PlayProgressReporter {
            if (it.source == "failed") error("write failed")
            saved.add(it)
        }
        reporter.save(source(), "示例剧", 1, 10_000, 60_000, force = true)
        reporter.resetThrottle()
        reporter.save(source().copy(source = "unstarted"), "示例剧", 1, 0, 60_000, force = true)
        reporter.save(source().copy(source = "failed"), "示例剧", 1, 20_000, 60_000, force = true)
        reporter.awaitPendingWrites()
        assertEquals("qq", saved.single().source)
        reporter.resetThrottle()
        reporter.save(source().copy(source = "B"), "示例剧", 1, 30_000, 60_000, force = false)
        reporter.save(source().copy(source = "C"), "示例剧", 1, 40_000, 60_000, force = true, contentPositionMs = 35_000)
        reporter.awaitPendingWrites()
        assertEquals(listOf("qq", "B", "C"), saved.map { it.source })
        assertEquals(35L, saved.last().contentTime)
    }

    @Test
    fun shouldSave_falseWhenUnderOneSecond() {
        assertFalse(PlayProgress.shouldSave(force = true, positionMs = 500, lastSavedPositionMs = -1, elapsedSinceLastSaveMs = 999_999))
    }

    @Test
    fun shouldSave_trueWhenForcedAndPastOneSecond() {
        assertTrue(PlayProgress.shouldSave(force = true, positionMs = 5_000, lastSavedPositionMs = 5_000, elapsedSinceLastSaveMs = 0))
    }

    @Test
    fun shouldSave_falseWhenWithinThrottleWindow() {
        assertFalse(PlayProgress.shouldSave(force = false, positionMs = 20_000, lastSavedPositionMs = 10_000, elapsedSinceLastSaveMs = 9_000))
    }

    @Test
    fun shouldSave_falseWhenPositionUnchanged() {
        assertFalse(PlayProgress.shouldSave(force = false, positionMs = 20_000, lastSavedPositionMs = 20_000, elapsedSinceLastSaveMs = 11_000))
    }

    @Test
    fun shouldSave_trueAfterWindowWithMovement() {
        assertTrue(PlayProgress.shouldSave(force = false, positionMs = 30_000, lastSavedPositionMs = 20_000, elapsedSinceLastSaveMs = 11_000))
    }

    @Test
    fun shouldSave_trueAtExactlyOneSecondWhenForced() {
        assertTrue(PlayProgress.shouldSave(force = true, positionMs = 1000, lastSavedPositionMs = -1, elapsedSinceLastSaveMs = 0))
    }
}
