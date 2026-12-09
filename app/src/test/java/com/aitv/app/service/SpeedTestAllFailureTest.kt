package com.aitv.app.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import com.aitv.app.model.SearchResult
import com.aitv.app.model.SourceSpeed
import com.aitv.app.model.SpeedTestState

class SpeedTestAllFailureTest {

    @Test
    fun invalid_url_reports_failed_instead_of_throwing() = runBlocking {
        val source = SearchResult(
            id = "1",
            source = "demo",
            episodes = listOf("not-a-url"),
        )
        val results = mutableMapOf<String, SourceSpeed>()

        SpeedTestService.testAll(listOf(source)) { key, result -> results[key] = result }

        assertEquals(SpeedTestState.FAILED, results["demo+1"]?.state)
    }
}
