package com.aitv.app.service

import org.junit.Assert.assertEquals
import org.junit.Test

class AdTimelineTest {
    private val segments = listOf(0L, 1_000L, 3_250L, 5_600L, 9_000L, 10_000L, 11_800L)
        .zipWithNext().mapIndexed { i, (start, end) ->
            HlsTimelineSegment(i, 100L + i, "s$i.ts", start, end)
        }

    @Test
    fun maps_multiple_gaps_and_resumes_at_the_first_kept_frame() {
        val timeline = AdTimeline.fromRemoved(segments, setOf(1, 2, 4))
        assertEquals(999L, timeline.toOriginalMs(999L))
        assertEquals(5_600L, timeline.toOriginalMs(1_000L))
        assertEquals(8_999L, timeline.toOriginalMs(4_399L))
        assertEquals(10_000L, timeline.toOriginalMs(4_400L))
        assertEquals(11_800L, timeline.toOriginalMs(6_200L))
        assertEquals(1_000L, timeline.toFilteredMs(3_250L))
        assertEquals(4_400L, timeline.toFilteredMs(9_600L))
        for (ms in 0L..6_200L) {
            assertEquals(ms, timeline.toFilteredMs(timeline.toOriginalMs(ms)))
        }
    }

    @Test
    fun correcting_part_of_a_merged_cut_keeps_adjacent_cuts_and_does_not_mutate_cached_timeline() {
        val timeline = AdTimeline.fromRemoved(segments, setOf(0, 1, 2, 4))
        val corrected = timeline.restore(1_000L, 3_250L)
        val expected = AdTimeline.fromRemoved(segments, setOf(0, 2, 4))
        for (ms in 0L..11_800L) {
            assertEquals(expected.toFilteredMs(ms), corrected.toFilteredMs(ms))
            assertEquals(expected.toOriginalMs(ms), corrected.toOriginalMs(ms))
        }
        assertEquals(5_600L, timeline.toOriginalMs(0L))
        assertEquals(11_800L, corrected.restore(0L, 10_000L).toFilteredMs(11_800L))
    }

    @Test
    fun leading_and_trailing_cuts_allow_switching_back_to_original() {
        val timeline = AdTimeline.fromRemoved(segments, setOf(0, 5))
        assertEquals(1_000L, timeline.toOriginalMs(0L))
        assertEquals(0L, timeline.toFilteredMs(400L))
        assertEquals(9_000L, timeline.toFilteredMs(11_800L))
        assertEquals(11_800L, timeline.toOriginalMs(9_000L))
    }

    @Test
    fun original_or_empty_playlist_preserves_progress() {
        for (timeline in listOf(AdTimeline(), AdTimeline.fromRemoved(segments, setOf(77)))) {
            assertEquals(0L, timeline.toFilteredMs(-50L))
            assertEquals(123_000L, timeline.toFilteredMs(123_000L))
            assertEquals(123_000L, timeline.toOriginalMs(123_000L))
        }
    }
}
