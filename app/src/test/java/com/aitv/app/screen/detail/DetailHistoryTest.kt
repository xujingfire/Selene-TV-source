package com.aitv.app.screen.detail

import com.aitv.app.model.PlayRecord
import com.aitv.app.model.SearchResult
import com.aitv.app.model.SourceSpeed
import com.aitv.app.model.SpeedTestState
import com.aitv.app.screen.DetailEntry
import com.aitv.app.screen.player.PlayProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DetailHistoryTest {
    private fun source(name: String, count: Int = 12) = SearchResult(
        source = name, id = name, title = "示例剧 第三季", year = "2026", episodes = List(count) { "ep$it" },
    )
    private val a = source("A")
    private val b = source("B")
    private val latest = PlayRecord("B", "B", "示例剧第三季", "B", "2026", "", 8, 15,
        playTime = 3600, totalTime = 4200, saveTime = 300, searchTitle = b.title, contentTime = 3575)
    private val detail = DetailUiState(
        entry = DetailEntry.History("A", "A", a.title, a.title, "", a.year),
        sources = listOf(a, b), selectedSourceKey = "A+A", playRecords = mapOf("B+B" to latest),
    )

    @Test fun late_search_results_cannot_reset_speed_order_or_replace_the_fastest_selection() {
        val speeds = mapOf(
            "A+A" to SourceSpeed(SpeedTestState.DONE, widthPx = 3840, speedKbps = 1900.0),
            "B+B" to SourceSpeed(SpeedTestState.DONE, widthPx = 1280, speedKbps = 2048.0),
        )
        val testing = detail.copy(speedTesting = true, speedResults = speeds)
        assertEquals(listOf(b, a), testing.rankedSources)
        assertEquals("A+A", testing.selectedSourceKey)
        val finished = testing.finishSpeedTest(speeds)
        assertEquals("B+B", finished.selectedSourceKey)
        val c = source("C")
        val refreshed = finished.copy(sources = listOf(a, c, b), sourcesComplete = true, playRecords = emptyMap())
        assertEquals(listOf(b, a, c), refreshed.rankedSources)
        assertEquals("B+B", refreshed.preferredSourceKey())
    }

    @Test fun no_measured_speed_keeps_the_existing_selection() {
        val finished = detail.finishSpeedTest(mapOf(
            "A+A" to SourceSpeed(SpeedTestState.FAILED),
            "B+B" to SourceSpeed(SpeedTestState.DONE, widthPx = 3840),
        ))
        assertEquals("A+A", finished.selectedSourceKey)
        assertEquals(listOf(b, a), finished.rankedSources)
    }

    @Test fun latest_available_source_wins_even_if_a_different_result_loaded_first() {
        assertEquals("A+A", detail.copy(sources = listOf(a)).preferredSourceKey())
        assertEquals("B+B", detail.preferredSourceKey())
        val current = detail.copy(selectedSourceKey = "B+B")
        assertEquals(latest, current.selectedPlayRecord)
        assertEquals(3_600_000L, PlayProgress.resume(current.selectedPlayRecord!!, "B+B").startMs)
    }

    @Test fun explicit_source_selection_keeps_shared_progress_and_deletes_via_the_actual_record_key() {
        val picked = detail.copy(sourcePicked = true)
        assertEquals("A+A", picked.preferredSourceKey())
        val shared = picked.selectedPlayRecord!!
        assertEquals("B+B", shared.sourceKey)
        assertEquals(3_575_000L, PlayProgress.resume(shared, "A+A").startMs)
        assertNull(picked.copy(playRecords = picked.playRecords - shared.sourceKey).selectedPlayRecord)
    }

    @Test fun unavailable_source_falls_back_to_a_source_with_the_right_episode() {
        val missing = detail.copy(sources = listOf(source("A", 7), source("C", 10)))
        assertNull(missing.selectedPlayRecord)
        assertEquals("C+C", missing.preferredSourceKey())
        assertEquals(latest, missing.copy(selectedSourceKey = "C+C").selectedPlayRecord)
        assertNull(missing.copy(sources = listOf(a.copy(title = "示例剧第四季"))).selectedPlayRecord)
    }

    @Test fun opening_a_history_card_does_not_jump_to_a_newer_namesake() {
        val selected = latest.copy(source = "A", id = "A", saveTime = 200, doubanId = 1L)
        val separate = detail.copy(
            sources = listOf(a.copy(doubanId = 1L), b.copy(doubanId = 2L)),
            playRecords = mapOf("A+A" to selected, "B+B" to latest.copy(doubanId = 2L)),
        )
        assertEquals("A+A", separate.preferredSourceKey())
        assertEquals(selected, separate.selectedPlayRecord)
    }
}
