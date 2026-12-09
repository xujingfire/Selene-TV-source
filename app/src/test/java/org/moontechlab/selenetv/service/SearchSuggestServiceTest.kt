package org.moontechlab.selenetv.service

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchSuggestServiceTest {

    @After
    fun tearDown() {
        SearchSuggestService.clearCache()
    }

    @Test
    fun media_entities_rank_first_and_known_queries_drop_placeholder_year() {
        val raw = """
            {
              "code": "A00000",
              "data": [
                {"aid": 0, "name": "流浪地球3", "cname": "", "year": 2026, "is_known_query": true},
                {"aid": 923452300, "name": "流浪地球", "cname": "电影", "year": 2019, "is_known_query": true},
                {"aid": 729299107, "name": "流浪地球2", "cname": "电影", "year": 2023, "is_known_query": true},
                {"aid": 0, "name": "流浪地球1免费", "cname": "", "year": 2026, "is_known_query": false},
                {"aid": 0, "name": "流浪地球3预告", "cname": "", "year": 2026, "is_known_query": false},
                {"aid": 0, "name": "流浪地球3电影", "cname": "", "year": 2026, "is_known_query": false},
                {"aid": 0, "name": "猎狼刀", "cname": "", "year": 2026, "is_known_query": false}
              ]
            }
        """.trimIndent()

        val result = SearchSuggestService.parseIqiyiSuggestJson(raw)
        assertEquals(listOf("流浪地球", "流浪地球2", "流浪地球3", "猎狼刀"), result.map { it.title })
        assertEquals("2019 · 电影", result[0].meta)
        assertTrue(result[0].isMediaEntity)
        assertEquals("2023 · 电影", result[1].meta)
        // aid == 0 的 known query 不把占位年份 2026 当真实影视年份展示
        assertEquals("", result[2].meta)
    }

    @Test
    fun deduplicates_case_insensitively_keeping_richer_entry() {
        val raw = """
            {
              "code": "A00000",
              "data": [
                {"aid": 0, "name": "Three Body", "cname": "", "year": 2026, "is_known_query": true},
                {"aid": 12345, "name": "three body", "cname": "电视剧", "year": 2023, "is_known_query": true}
              ]
            }
        """.trimIndent()

        val result = SearchSuggestService.parseIqiyiSuggestJson(raw)
        assertEquals(1, result.size)
        assertTrue(result.first().isMediaEntity)
        assertEquals("2023 · 电视剧", result.first().meta)
    }

    @Test
    fun malformed_or_empty_json_returns_empty_and_respects_limit() {
        assertEquals(emptyList<SearchSuggestion>(), SearchSuggestService.parseIqiyiSuggestJson("not-json"))
        assertEquals(emptyList<SearchSuggestion>(), SearchSuggestService.parseIqiyiSuggestJson("""{"code":"A00000"}"""))

        val raw = """
            {
              "data": [
                {"aid": 1, "name": "A", "cname": "电影", "year": 2020},
                {"aid": 2, "name": "B", "cname": "电影", "year": 2021},
                {"aid": 3, "name": "C", "cname": "电影", "year": 2022}
              ]
            }
        """.trimIndent()
        val limited = SearchSuggestService.parseIqiyiSuggestJson(raw, limit = 2)
        assertEquals(listOf("A", "B"), limited.map { it.title })
    }

    @Test
    fun cache_stores_normalizes_and_clears() {
        val items = listOf(SearchSuggestion(title = "流浪地球", meta = "2019 · 电影", isMediaEntity = true))
        SearchSuggestService.putCache("  LLDQ ", items)

        assertEquals(items, SearchSuggestService.getCached("lldq"))
        SearchSuggestService.clearCache()
        assertNull(SearchSuggestService.getCached("lldq"))
    }
}
