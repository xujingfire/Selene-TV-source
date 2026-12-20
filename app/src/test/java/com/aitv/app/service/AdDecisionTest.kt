package com.aitv.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdDecisionTest {
    private fun segments(count: Int = 100) = List(count) { i ->
        HlsTimelineSegment(i, i.toLong(), "$i.ts", i * 6000L, (i + 1) * 6000L)
    }

    private fun range(indices: IntRange, level: AdConfidence = AdConfidence.MEDIUM) =
        AdTimeRange(indices.first * 6000L, (indices.last + 1) * 6000L, "候选", indices.first, indices.last, level)

    private fun digests(indices: IntRange) = indices.associateWith { "digest-$it" }

    @Test fun only_preflight_can_use_high_confidence_without_a_positive_match() {
        val ranges = listOf(range(4..5, AdConfidence.HIGH), range(8..9), range(11..12, AdConfidence.LOW))
        val decision = AdDecision(segments(), ranges)
        assertEquals(setOf(5, 8), decision.preflight(mapOf(4 to false, 8 to true, 11 to true)))
        assertEquals(listOf(8), decision.confirmed(setOf(8, 11), emptySet(), digests(4..12)))
    }

    @Test fun a_candidate_cannot_confirm_its_unmarked_neighbor_and_duplicate_bytes_count_once() {
        val decision = AdDecision(segments(), listOf(range(8..9)))
        val hits = setOf(7, 8, 11, 12, 18, 19)
        assertEquals(setOf(8, 11, 12, 18, 19), decision.preflight(hits.associateWith { true }))
        val bytes = digests(7..19) + (12 to "digest-11")
        assertEquals(listOf(8, 18, 19), decision.confirmed(hits, emptySet(), bytes))
        assertEquals(listOf(8), decision.confirmed(hits, emptySet(), bytes - 19))
    }

    @Test fun weak_evidence_accepts_only_independent_adjacent_fingerprints_and_respects_vetoes() {
        val ranges = listOf(range(1..2, AdConfidence.LOW), range(3..4, AdConfidence.LOW),
            range(6..7, AdConfidence.LOW).copy(protectedContent = true), range(9..10, AdConfidence.LOW))
        val review = AdReview.Result(emptySet(), null, mapOf(10 to false))
        val decision = AdDecision(segments(), ranges, review)
        val bytes = digests(1..10)
        assertTrue(decision.confirmed(setOf(2, 3), emptySet(), bytes).isEmpty())
        assertTrue(decision.confirmed(setOf(1, 2), emptySet(), bytes + (2 to "digest-1")).isEmpty())
        assertTrue(decision.confirmed(emptySet(), setOf(1, 2), bytes).isEmpty())
        assertEquals(listOf(1, 2), decision.confirmed(setOf(1, 2, 6, 7, 9, 10), emptySet(), bytes))
        assertEquals(listOf(1), decision.confirmed(emptySet(), emptySet(), bytes, manual = setOf(1, 7, 9, 11)))
    }

    @Test fun later_small_break_still_fits_when_a_larger_break_would_overflow() {
        val ranges = listOf(range(1..8), range(20..24), range(30..31))
        val clips = segments(50) // 最多 10 个切片
        val hits = (1..8).toSet() + (20..24) + (30..31)
        val accepted = (1..8).toSet() + (30..31)
        assertEquals(accepted, AdDecision(clips, ranges).preflight(hits.associateWith { true }))
        val replay = AdDecision(clips, ranges, AdReview.Result(setOf(1, 2), null))
        assertEquals((accepted - setOf(1, 2)).toList(), replay.confirmed(hits, emptySet(), digests(1..31)))
    }

    @Test fun vetoed_predeleted_and_corrected_positions_cannot_return_as_matches_or_repeats() {
        val review = AdReview.Result(setOf(2, 3), null, mapOf(5 to false, 11 to false))
        val decision = AdDecision(segments(), listOf(range(5..6), range(13..14)), review)
        val hits = setOf(2, 3, 5, 6, 10, 11, 13, 14, 16, 17)
        val bytes = digests(2..17)
        assertEquals(listOf(13, 14, 16, 17), decision.confirmed(hits, setOf(2, 3, 5, 6), bytes))
        decision.protected += setOf(13, 14, 16)
        assertTrue(decision.confirmed(hits, setOf(13, 14), bytes).isEmpty())
    }

    @Test fun predeleted_and_runtime_matches_share_both_duration_caps_without_double_counting() {
        for ((count, maxClips) in listOf(50 to 10, 200 to 30)) {
            val clips = segments(count)
            val ranges = listOf(range(1..maxClips + 1))
            val decision = AdDecision(clips, ranges)
            val exactly = (1..maxClips).toSet()
            val excess = exactly + (maxClips + 1)
            assertEquals(exactly, decision.preflight(exactly.associateWith { true }))
            assertNull(decision.preflight(excess.associateWith { true }))

            val replay = AdDecision(clips, ranges, AdReview.Result(setOf(1, 2), null))
            assertEquals((maxClips - 2) * 6000L, replay.remainingMs)
            val bytes = digests(1..maxClips + 1)
            assertEquals((3..maxClips).toList(), replay.confirmed(exactly, setOf(2, 3), bytes))
            assertTrue(replay.confirmed(excess, emptySet(), bytes).isEmpty())
            val blocked = AdDecision(clips, ranges, AdReview.Result(emptySet(), null, exceedsLimit = true))
            assertTrue(blocked.confirmed(setOf(4), emptySet(), bytes).isEmpty())
        }
    }
}
