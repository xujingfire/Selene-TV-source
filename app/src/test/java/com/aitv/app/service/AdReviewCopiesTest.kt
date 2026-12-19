package com.aitv.app.service

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdReviewCopiesTest {
    private val starts = listOf(20, 60, 100, 140, 180)
    private val segments = List(220) { i ->
        val offset = i % 40 - 20
        val path = if (offset in 0..3) "extra/$offset.ts?v=1" else "movie/$i.ts"
        HlsTimelineSegment(i, i.toLong(), "https://example.org/$path", i * 2000L, (i + 1) * 2000L)
    }

    private fun range(start: Int, end: Int = start + 3) =
        AdTimeRange(segments[start].startMs, segments[end].endMs, "候选", start, end)

    private val ranges = starts.map { range(it) }

    @Test fun five_copies_use_four_checks_and_keep_the_global_budget() = runBlocking {
        val checked = mutableListOf<Int>()
        val result = AdReview.decide(segments, ranges, timeoutMs = 1000, concurrency = 1) {
            checked += it
            true
        }
        assertEquals((20..23).toList(), checked)
        assertEquals(starts.flatMap { it..it + 3 }.toSet(), result.removed)

        checked.clear()
        AdReview.decide(segments, ranges + range(0, 18), probes = listOf(90), timeoutMs = 1000) {
            checked += it
            false
        }
        assertEquals(AdReview.MAX_CHECKS, checked.size)
        assertTrue(checked.all { it in 20..23 || it in 0..18 })
    }

    @Test fun only_a_verified_position_is_removed_across_copies() = runBlocking {
        val result = AdReview.decide(segments, ranges, timeoutMs = 1000) {
            when (it) {
                20 -> false
                21 -> true
                22 -> null
                else -> error("decode failed")
            }
        }
        assertEquals(starts.map { it + 1 }.toSet(), result.removed)
    }

    @Test fun incomplete_checks_do_not_promote_the_rest_of_a_copy() = runBlocking {
        val result = AdReview.decide(segments, ranges, timeoutMs = 200, concurrency = 1) {
            if (it == 20) true else awaitCancellation()
        }
        assertEquals(AdReview.Timeout.CANDIDATES, result.timeout)
        assertEquals(starts.toSet(), result.removed)
    }

    @Test fun any_difference_requires_the_entire_group_to_be_checked_independently() = runBlocking {
        val a = segments[60]
        val b = segments[61]
        val cases = listOf(
            a.copy(url = a.url + "&token=2") to b,
            a.copy(url = a.url.uppercase()) to b,
            a.copy(url = b.url) to b.copy(url = a.url),
            a.copy(endMs = a.endMs + 1) to b.copy(startMs = b.startMs + 1),
            a.copy(keyMethod = HlsDecryptor.Method.AES_128, keyUri = "https://example.org/key") to b,
        )
        for ((first, second) in cases) {
            val changed = segments.toMutableList().apply { set(60, first); set(61, second) }
            val checked = mutableSetOf<Int>()
            val result = AdReview.decide(changed, ranges.take(2), timeoutMs = 1000) {
                checked += it
                it == 23
            }
            assertEquals((20..23).toSet() + (60..63), checked)
            assertEquals(setOf(23), result.removed)
        }
    }

    @Test fun overlaps_and_invalid_ranges_disable_reuse() = runBlocking {
        for (extra in listOf(range(62, 62), ranges.first().copy(startSegmentIndex = -1))) {
            val checked = mutableSetOf<Int>()
            AdReview.decide(segments, ranges.take(2) + extra, timeoutMs = 1000) {
                checked += it
                false
            }
            assertEquals((20..23).toSet() + (60..63), checked)
        }
    }
}
