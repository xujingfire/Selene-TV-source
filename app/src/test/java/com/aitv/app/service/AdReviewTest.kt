package com.aitv.app.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class AdReviewTest {
    private val segments = List(200) {
        HlsTimelineSegment(it, it.toLong(), "$it.ts", it * 6000L, (it + 1) * 6000L)
    }

    private fun candidate(start: Int, end: Int, level: AdConfidence = AdConfidence.MEDIUM) =
        AdTimeRange(segments[start].startMs, segments[end].endMs, "candidate", start, end, level)

    @Test
    fun weak_signals_and_unknown_verdicts_are_preserved() = runBlocking {
        val ranges = listOf(candidate(10, 12, AdConfidence.LOW), candidate(20, 22), candidate(30, 31, AdConfidence.HIGH))
        assertEquals(setOf(30, 31), AdReview.decide(segments, ranges).removed)
        val checked = mutableSetOf<Int>()
        val actual = AdReview.decide(segments, ranges, listOf(11), 1000) {
            checked += it
            when (it) {
                20 -> true
                21 -> error("bad frame")
                30 -> false
                else -> null
            }
        }
        assertEquals(setOf(20, 31), actual.removed)
        assertTrue(checked.none { it in 10..12 })
        assertFalse(actual.timedOut)
    }

    @Test
    fun consecutive_pieces_are_checked_independently_in_both_directions() = runBlocking {
        val ranges = listOf(candidate(10, 11), candidate(30, 31), candidate(50, 54))
        val wanted = setOf(10, 31, 51, 52, 53)
        val result = AdReview.decide(segments, ranges, timeoutMs = 1000) { it in wanted }
        assertEquals(wanted, result.removed)
    }

    @Test
    fun timeout_keeps_veto_and_never_upgrades_unknown_pieces() = runBlocking {
        val result = AdReview.decide(segments, listOf(candidate(10, 11, AdConfidence.HIGH), candidate(20, 22)),
            timeoutMs = 200, concurrency = 5) {
            if (it == 10) false else { delay(5000); true }
        }
        assertTrue(result.timedOut)
        assertEquals(AdReview.Timeout.CANDIDATES, result.timeout)
        assertEquals(setOf(11), result.removed)
    }

    @Test
    fun probe_timeout_after_negative_verdict_is_not_a_candidate_timeout() = runBlocking {
        val checked = mutableListOf<Int>()
        val result = AdReview.decide(segments, listOf(candidate(10, 10)), probes = listOf(80),
            timeoutMs = 2_000, probeTimeoutMs = 150) { index ->
            checked += index
            if (index == 10) {
                delay(200) // 候选不受抽查的小预算限制。
                false
            } else awaitCancellation()
        }
        assertEquals(listOf(10, 80), checked)
        assertEquals(AdReview.Timeout.PROBES, result.timeout)
        assertTrue(result.removed.isEmpty())
    }

    @Test
    fun stalled_hidden_neighbors_do_not_turn_a_single_hit_into_an_ad() = runBlocking {
        val result = AdReview.decide(segments, emptyList(), probes = listOf(80),
            timeoutMs = 1_500, probeTimeoutMs = 150) {
            if (it == 80) true else awaitCancellation()
        }
        assertEquals(AdReview.Timeout.PROBES, result.timeout)
        assertTrue(result.removed.isEmpty())
    }

    @Test
    fun probes_cannot_compete_with_unfinished_candidates() = runBlocking {
        val checked = mutableListOf<Int>()
        val result = AdReview.decide(segments, listOf(candidate(10, 10)), probes = listOf(80),
            timeoutMs = 150, concurrency = 3) {
            checked += it
            awaitCancellation()
        }
        assertEquals(listOf(10), checked)
        assertEquals(AdReview.Timeout.CANDIDATES, result.timeout)
        assertTrue(result.removed.isEmpty())
    }

    @Test
    fun low_ram_decoder_is_exclusive_but_does_not_block_network_waits() = runBlocking {
        var decoding = 0
        var waitingForAi = 0
        val ready = CompletableDeferred<Unit>()
        val result = withTimeout(2_000) {
            AdReview.decide(segments, listOf(candidate(20, 22)), timeoutMs = 1_500) {
                FrameWatermarkDetector.withDecoder(lowRam = true) {
                    assertEquals(1, ++decoding)
                    yield()
                    decoding--
                }
                if (++waitingForAi == 3) ready.complete(Unit)
                ready.await()
                true
            }
        }
        assertEquals(3, waitingForAi)
        assertEquals(setOf(20, 21, 22), result.removed)
        assertFalse(result.timedOut)
    }

    @Test
    fun cancelling_a_decode_releases_the_shared_slot() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val first = async {
            FrameWatermarkDetector.withDecoder(lowRam = true) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(2_000) {
            started.await()
            val second = async { FrameWatermarkDetector.withDecoder(lowRam = true) { true } }
            yield()
            assertFalse(second.isCompleted)
            first.cancelAndJoin()
            assertTrue(second.await())
        }
    }

    @Test(expected = CancellationException::class)
    fun external_cancellation_is_not_a_fallback() = runBlocking {
        AdReview.decide(segments, listOf(candidate(2, 3)), timeoutMs = 1000) {
            throw CancellationException("switched episode")
        }
        Unit
    }

    @Test
    fun budget_is_global_across_ranges_and_probes() = runBlocking {
        val checked = mutableListOf<Int>()
        val result = AdReview.decide(segments, listOf(candidate(3, 30), candidate(40, 45)),
            listOf(120, 130), 1000) { checked.add(it); true }
        assertEquals(AdReview.MAX_CHECKS, checked.size)
        assertEquals(checked.toSet(), result.removed)
    }

    @Test
    fun hidden_probes_stop_on_gaps_and_ignore_isolated_positive() = runBlocking {
        val checked = mutableListOf<Int>()
        val result = AdReview.decide(segments, emptyList(), listOf(11, 25, 35), 1000) {
            checked += it
            it in setOf(10, 11, 12, 14, 25)
        }
        assertEquals(setOf(10, 11, 12), result.removed)
        assertFalse(14 in checked)
        assertFalse(36 in checked)
        assertEquals(checked.distinct(), checked)
    }

    @Test
    fun budget_keeps_complete_ranges_without_truncating_the_next_one() = runBlocking {
        val many = listOf(candidate(5, 18, AdConfidence.HIGH), candidate(40, 55, AdConfidence.HIGH),
            candidate(110, 120, AdConfidence.HIGH))
        val review = AdReview.decide(segments, many)
        assertEquals((5..18).toSet() + (40..55), review.removed)
        assertFalse(review.exceedsLimit)
        val limited = AdReview.decide(segments, listOf(candidate(5, 35, AdConfidence.HIGH)))
        assertTrue(limited.removed.isEmpty())
        assertTrue(limited.exceedsLimit)
    }
}
