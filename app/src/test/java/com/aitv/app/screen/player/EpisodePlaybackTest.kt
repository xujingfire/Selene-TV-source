package com.aitv.app.screen.player

import com.aitv.app.service.AdSkipFailure
import com.aitv.app.service.AdTimeline
import com.aitv.app.service.HlsTimelineSegment
import com.aitv.app.service.PreparedPlayUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class EpisodePlaybackTest {
    private val key = EpisodeKey("source+id", 3)
    private val original = PlayProgress.buildPlayUrl("https://example.test/episode.m3u8", "https://proxy.test/?u=")
    private val filtered = PreparedPlayUrl(
        playUrl = "http://127.0.0.1:1234/ep.m3u8",
        removedSegmentCount = 1,
        removedRangeCount = 1,
        removedDurationMs = 10_000L,
        originalDurationMs = 100_000L,
        timeline = AdTimeline.fromRemoved(
            listOf(HlsTimelineSegment(1, 1L, "removed.ts", 10_000L, 20_000L)), setOf(1),
        ),
    )

    @Test fun saves_original_position_and_duration_and_resumes_on_both_versions() = runBlocking {
        val loaded = EpisodePlayback.prepare(key, original, 0, false) { filtered }
        val progress = loaded.originalProgress(key, true, 16_000, 90_000, 120_000)!!
        assertEquals(OriginalProgress(26_000, 100_000), progress)
        assertEquals(progress, loaded.originalProgress(key, true, 16_000, 0, 100_000))
        val same = EpisodePlayback.prepare(key, original, progress.positionMs, false) { filtered }
        val raw = EpisodePlayback.prepare(key, original, progress.positionMs, false, filter = null)
        assertEquals(16_000L, same.startMs)
        assertEquals(26_000L, raw.startMs)
    }

    @Test fun recognizes_pre_upgrade_filtered_records_without_subtracting_ads_twice() = runBlocking {
        val legacy = EpisodePlayback.prepare(key, original, 16_000, false, 90_000) { filtered }
        val current = EpisodePlayback.prepare(key, original, 26_000, false, 100_000) { filtered }
        assertEquals(16_000L, legacy.startMs)
        assertEquals(16_000L, current.startMs)
        assertEquals(26_000L, legacy.restoreOriginal(0, hasStarted = false)!!.startMs)
    }

    @Test fun cross_source_preserves_content_time_without_subtracting_twice() = runBlocking {
        assertEquals(16_000L, EpisodePlayback.transferMs(26_000, filtered.timeline, null))
        assertEquals(26_000L, EpisodePlayback.transferMs(16_000, null, filtered.timeline))
        assertEquals(16_000L, EpisodePlayback.transferMs(16_000, null, null))
        val loaded = EpisodePlayback.prepare(key, original, 16_000, true) { filtered }
        assertEquals(16_000L, loaded.startMs)
        assertEquals(26_000L, loaded.restoreOriginal(0, hasStarted = false)!!.startMs)
    }

    @Test fun can_only_fall_back_once_and_preserves_proxy_and_position() = runBlocking {
        val loaded = EpisodePlayback.prepare(key, original, 13_000, false) { filtered }
        assertEquals("已过滤 1 段疑似广告（10 秒）· 按 ↓ 打开菜单可恢复原片", loaded.filterMessage)
        assertEquals(10_000L, loaded.startMs)
        assertEquals(13_000L, loaded.restoreOriginal(0, hasStarted = false)!!.startMs)
        val restored = loaded.restoreOriginal(30_000, hasStarted = true)!!
        assertEquals(original, restored.prepared.playUrl)
        assertEquals(40_000L, restored.startMs)
        assertFalse(restored.canRestore)
        assertNull(restored.filterMessage)
        assertNull(restored.restoreOriginal(0, hasStarted = false))
    }

    @Test fun explicit_correction_replays_the_removed_section_from_its_original_start() = runBlocking {
        val loaded = EpisodePlayback.prepare(key, original, 31_000L, false) { filtered }
        for (started in listOf(true, false)) {
            val restored = loaded.restoreOriginal(10_000L, started, replayStartMs = 10_000L)!!
            assertEquals(10_000L, restored.startMs)
            assertEquals(original, restored.prepared.playUrl)
            assertFalse(restored.canRestore)
        }
    }

    @Test fun ignores_progress_from_old_or_unstarted_episode() = runBlocking {
        val loaded = EpisodePlayback.prepare(key, original, 0, false) { filtered }
        assertNull(loaded.originalProgress(key.copy(index = 4), true, 9_000, 90_000, 0))
        assertNull(loaded.originalProgress(key.copy(sourceKey = "new"), true, 9_000, 90_000, 0))
        assertNull(loaded.originalProgress(key, false, 9_000, 90_000, 0))
        assertNull(loaded.originalProgress(key, true, 999, 90_000, 0))
    }

    @Test fun filter_failure_plays_original_url() = runBlocking {
        val loaded = EpisodePlayback.prepare(key, original, 10_000, false) { error("offline") }
        assertEquals(original, loaded.prepared.playUrl)
        assertEquals(AdSkipFailure.INTERNAL.message, loaded.filterMessage)
        assertFalse(loaded.canRestore)
    }

    @Test fun filter_timeout_explains_original_playback_only_for_this_load() = runBlocking {
        val loaded = EpisodePlayback.prepare(key, original, 10_000, false) {
            PreparedPlayUrl(it, failure = AdSkipFailure.LOAD_TIMEOUT)
        }
        assertEquals(AdSkipFailure.LOAD_TIMEOUT.message, loaded.filterMessage)
        assertEquals(original, loaded.prepared.playUrl)
        assertEquals(10_000L, loaded.startMs)
        assertNull(loaded.restoreOriginal(0, hasStarted = false))
        val clean = EpisodePlayback.prepare(key, original, 0, false) { PreparedPlayUrl(it) }
        val disabled = EpisodePlayback.prepare(key.copy(index = 4), original, 0, false, filter = null)
        assertNull(clean.filterMessage)
        assertNull(disabled.filterMessage)
    }

    @Test fun cancelled_filter_cannot_start_stale_episode_even_if_it_swallows_cancellation() = runBlocking {
        var started = false
        val old = launch(start = CoroutineStart.UNDISPATCHED) {
            EpisodePlayback.prepare(key, original, 0, false) {
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    filtered
                }
            }
            started = true
        }
        old.cancelAndJoin()
        assertFalse(started)
    }
}
