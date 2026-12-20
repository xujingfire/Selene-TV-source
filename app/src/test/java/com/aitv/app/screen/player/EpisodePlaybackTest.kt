package com.aitv.app.screen.player

import com.aitv.app.service.AdCorrection
import com.aitv.app.service.AdSkipFailure
import com.aitv.app.service.AdTimeRange
import com.aitv.app.service.AdTimeline
import com.aitv.app.service.HlsTimelineSegment
import com.aitv.app.service.PreparedPlayUrl
import com.aitv.app.service.SmartAdSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodePlaybackTest {
    private class Smart(private val warm: suspend () -> Unit = {}) : SmartAdSession {
        override var corrections = emptyList<AdCorrection>()
        override var failed = false
        var warmedAt = -1L
        var closes = 0
        var updates = 0
        var position = -1L
        var active = false
        var result: AdTimeRange? = null

        override suspend fun warmUp(startMs: Long) {
            warmedAt = startMs
            warm()
        }

        override fun update(positionMs: Long, playing: Boolean, buffering: Boolean, speed: Float): AdTimeRange? {
            updates++
            position = positionMs
            active = playing || buffering
            return result
        }

        override fun close() { closes++ }
    }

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

    @Test fun smart_proxy_without_static_cuts_can_restore_once_without_zero_ad_notice() = runBlocking {
        val smart = Smart()
        val loaded = EpisodePlayback.prepare(key, original, 34_000, false) {
            PreparedPlayUrl(filtered.playUrl, smart = smart)
        }
        assertEquals(34_000L, smart.warmedAt)
        assertTrue(loaded.canRestore)
        assertNull(loaded.filterMessage)
        val restored = loaded.restoreOriginal(46_000, true)!!
        assertEquals(original, restored.prepared.playUrl)
        assertEquals(46_000L, restored.startMs)
        assertFalse(restored.canRestore)
        loaded.close()
        assertEquals(1, smart.closes)
        assertNull(loaded.updateSmart(46_000, true, false, 1f))
        assertEquals(0, smart.updates)
    }

    @Test fun warmup_failure_restores_original_time_after_same_or_cross_source_resume() = runBlocking {
        for (fromOther in listOf(false, true)) {
            val smart = if (fromOther) Smart { error("cache unavailable") } else Smart().apply { failed = true }
            val loaded = EpisodePlayback.prepare(key, original, if (fromOther) 16_000 else 26_000, fromOther) {
                filtered.copy(smart = smart)
            }
            assertEquals(16_000L, smart.warmedAt)
            assertEquals(26_000L, loaded.startMs)
            assertEquals(original, loaded.prepared.playUrl)
            assertEquals(1, smart.closes)
            assertFalse(loaded.canRestore)
        }
    }

    @Test fun cancelled_warmup_is_closed_even_if_a_dependency_swallows_cancellation() = runBlocking {
        val smart = Smart {
            try { awaitCancellation() } catch (_: CancellationException) { }
        }
        var started = false
        val old = launch(start = CoroutineStart.UNDISPATCHED) {
            EpisodePlayback.prepare(key, original, 26_000, false) { filtered.copy(smart = smart) }
            started = true
        }
        old.cancelAndJoin()
        assertFalse(started)
        assertEquals(16_000L, smart.warmedAt)
        assertEquals(1, smart.closes)
    }

    @Test fun deferred_mpv_load_uses_latest_intent_without_resuming_old_file() {
        val playing = mutableListOf<Boolean>()
        val loads = mutableListOf<Boolean>()
        val request = MpvPlaybackRequest { playing += it }
        request.defer(false) { loads += it }
        request.request(true)
        request.attach()
        request.attach()
        assertEquals(listOf(true), loads)
        assertTrue(playing.isEmpty())
        request.request(false)
        assertEquals(listOf(false), playing)

        request.defer(true) { error("旧源不能起播") }
        request.defer(true) { loads += it }
        request.request(false)
        request.attach()
        assertEquals(listOf(true, false), loads)
        request.defer(false) { loads += it }
        request.toggle(isPlaying = true)
        request.attach()
        assertEquals(listOf(true, false, true), loads)
    }

    @Test fun slow_seek_never_uses_stale_position_until_latest_seek_lands() = runBlocking {
        val smart = Smart()
        val loaded = EpisodePlayback.prepare(key, original, 0, false) { filtered.copy(smart = smart) }
        smart.result = AdTimeRange(30_000, 37_000, "广告")
        loaded.onManualSeek(9_000, 1f, fromMs = 31_000, nowMs = 1_000)
        loaded.onManualSeek(19_000, 1f, fromMs = 31_000, nowMs = 1_300)
        assertEquals(19_000L, smart.position)
        assertFalse(smart.active)
        assertNull(loaded.updateSmart(31_000, true, false, 1f, nowMs = 1_600))
        assertNull(loaded.updateSmart(31_000, true, false, 1f, nowMs = 1_900))
        assertNull(loaded.updateSmart(31_000, true, false, 1f, nowMs = 3_600))
        assertNull(loaded.updateSmart(31_000, true, false, 1f, nowMs = 6_000))
        assertEquals(2, smart.updates)
        smart.result = AdTimeRange(19_000, 25_000, "广告")
        assertNull(loaded.updateSmart(19_000, false, false, 1f, nowMs = 6_250))
        assertFalse(smart.active)
        assertNull(loaded.updateSmart(19_000, true, true, 1f, nowMs = 6_500))
        assertTrue(smart.active)
        assertEquals(40_000L, loaded.contentPositionMs(40_000))
        assertEquals(smart.result, loaded.updateSmart(19_000, true, false, 1f, nowMs = 6_750))
    }

    @Test fun seek_to_imprecise_keyframe_can_resume_when_position_advances() = runBlocking {
        val smart = Smart()
        val loaded = EpisodePlayback.prepare(key, original, 0, false) { filtered.copy(smart = smart) }
        loaded.onManualSeek(32_000, 1f, fromMs = 31_000, nowMs = 1_000)
        assertNull(loaded.updateSmart(31_000, true, false, 1f, nowMs = 1_750))
        assertNull(loaded.updateSmart(28_000, true, false, 1f, nowMs = 3_500))
        assertEquals(1, smart.updates)
        loaded.updateSmart(28_250, true, false, 1f, nowMs = 3_750)
        assertEquals(28_250L, smart.position)
        assertTrue(smart.active)
    }

    @Test fun smart_failure_during_seek_falls_back_to_users_target_in_original_time() = runBlocking {
        val loaded = EpisodePlayback.prepare(key, original, 0, false) { filtered.copy(smart = Smart()) }
        loaded.onManualSeek(19_000, 1f, fromMs = 31_000, nowMs = 1_000)
        assertEquals(29_000L, loaded.restoreOriginal(31_000, true)!!.startMs)
    }

    @Test fun smart_seeks_change_net_progress_only_and_are_reversible_independently_of_static_cuts() = runBlocking {
        fun correction(start: Long, end: Long) = AdCorrection(start, end, emptySet(), emptySet(), emptyList(), 0)
        val first = correction(10_000, 20_000)
        val second = correction(40_000, 47_000)
        val smart = Smart()
        val loaded = EpisodePlayback.prepare(key, original, 26_000, false) {
            filtered.copy(smart = smart, corrections = listOf(first))
        }
        smart.result = AdTimeRange(30_000, 37_000, "广告")
        smart.corrections = listOf(second, second)
        repeat(2) { assertEquals(37_000L, loaded.updateSmart(31_000, true, false, 1.5f)!!.endMs) }
        assertEquals(listOf(first, second), loaded.corrections)
        assertEquals(OriginalProgress(50_000, 100_000), loaded.originalProgress(key, true, 40_000, 90_000, 0))
        assertEquals(33_000L, loaded.contentPositionMs(40_000))
        val corrected = loaded.contentTimeline.restore(second.startMs, second.endMs)
        assertEquals(40_000L, corrected.toFilteredMs(50_000L))
        assertEquals(40_000L, loaded.restoreOriginal(40_000, true, second.startMs)!!.startMs)
        assertEquals(1, smart.closes)
    }
}
