package com.aitv.app.service

import com.aitv.app.service.HiddenAdProbes.Sample
import org.junit.Assert.*
import org.junit.Test

class HiddenAdProbesTest {
    private val film = List(2400) { i ->
        HlsTimelineSegment(i, i.toLong(), "https://example.org/main/$i.ts", i * 3000L, (i + 1) * 3000L)
    }

    @Test fun sparse_vision_spans_the_film_while_local_sampling_respects_device_capacity() {
        val normal = HiddenAdProbes(film, emptyList(), false)
        val small = HiddenAdProbes(film, emptyList(), true)
        val samples = film.filter { normal.sample(it, AdReview.MAX_CHECKS) == Sample.VISION }
        assertTrue(samples.size in 4..(AdReview.MAX_CHECKS - 4))
        assertTrue(samples.last().startMs > film.last().endMs * 3 / 4)
        assertEquals(Sample.VISION, small.sample(film[2], AdReview.MAX_CHECKS))
        assertTrue(film.none { normal.sample(it, 4) == Sample.VISION })
        assertTrue(film.count { normal.sample(it, 0) != null } > film.count { small.sample(it, 0) != null })
    }

    @Test fun interrupted_numbering_has_priority_but_keeps_budget_for_known_candidates() {
        val altered = film.toMutableList()
        for (i in 41..42) altered[i] = film[i].copy(url = "https://example.org/main/other$i.ts")
        val candidate = AdTimeRange(90_000, 96_000, "短分段", 30, 31)
        val probes = HiddenAdProbes(altered, listOf(candidate), true)
        assertEquals(Sample.VISION, probes.sample(altered[42], 9))
        assertEquals(Sample.LOCAL, probes.sample(altered[42], 8))
    }
}
