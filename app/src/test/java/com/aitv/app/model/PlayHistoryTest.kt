package com.aitv.app.model

import com.aitv.app.data.local.LocalUserDataRepository
import com.aitv.app.screen.DetailEntry
import com.aitv.app.screen.detailEntryFor
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayHistoryTest {
    private val a = PlayRecord("1", "a", "示例 第一季", "A", "2025", "a.jpg", 3, 12,
        1800, 4200, 100, "示例 第一季")
    private val b = a.copy(source = "b", id = "2", title = "示例　第一季", cover = "b.jpg",
        sourceName = "B", playTime = 3000, totalEpisodes = 15, saveTime = 200)
    private val c = b.copy(source = "c", id = "3", sourceName = "C", playTime = 3600,
        contentTime = 3575, saveTime = 300, doubanId = 456L)

    @Test fun switches_update_one_record_even_when_rewinding_or_saving_in_the_same_millisecond() {
        var history = emptyMap<String, PlayRecord>()
        for (record in listOf(a, b, c)) {
            history = LocalUserDataRepository.upsertPlayRecord(history, record)
            assertEquals(mapOf(record.sourceKey to record), history)
        }
        val back = a.copy(saveTime = c.saveTime, playTime = 40)
        val last = PlayHistory.update(history, back).values.single()
        assertEquals("a+1", last.sourceKey)
        assertEquals(40L, last.playTime)
        assertEquals(456L, last.doubanId)
        assertEquals(mapOf(last.sourceKey to last), PlayHistory.update(mapOf(last.sourceKey to last), b))
        val card = detailEntryFor(last.toVideoInfo()) as DetailEntry.History
        assertEquals("a", card.source)
        assertEquals("1", card.id)
    }

    @Test fun legacy_map_merges_on_read_and_delete_cannot_expose_an_old_copy() {
        val json = Json.encodeToString(mapOf("b+2" to b, "a+1" to a))
        assertTrue("doubanId" !in json && "contentTime" !in json)
        val old = Json.decodeFromString<Map<String, PlayRecord>>(json)
        val merged = PlayHistory.compact(old.values)
        assertEquals(mapOf("b+2" to b), merged)
        assertTrue((merged - "b+2").isEmpty())
        assertEquals(merged, PlayHistory.compact(old.values + c.copy(playTime = 0, doubanId = null)))
        val current = PlayHistory.update(old, c)
        assertEquals(current, Json.decodeFromString<Map<String, PlayRecord>>(Json.encodeToString(current)))
    }

    @Test fun keeps_seasons_remakes_movie_and_series_separate() {
        val separate = listOf(
            a, b.copy(year = "2018"), c.copy(title = "示例第二季"),
            a.copy(source = "film", totalEpisodes = 1, index = 1),
            a.copy(source = "empty1", title = ""), a.copy(source = "empty2", title = ""),
        )
        assertEquals(separate.associateBy { it.sourceKey }, PlayHistory.compact(separate))
    }

    @Test fun missing_id_cannot_join_two_known_works_even_after_repeated_autosaves() {
        val first = a.copy(doubanId = 123L)
        var saved = PlayHistory.compact(listOf(first, b))
        saved = PlayHistory.update(saved, b.copy(saveTime = 210))
        assertEquals(123L, saved.values.single().doubanId)
        saved = PlayHistory.update(saved, c)
        assertEquals(2, saved.size)
        val source = SearchResult(title = a.title, year = a.year, episodes = List(12) { "x" })
        val index = PlayHistory.Index(saved)
        assertNull(index.find(source))
        assertEquals(c, index.find(source.copy(doubanId = 456L)))
        assertEquals(3, PlayHistory.compact(listOf(first, b, c)).size)
    }

    @Test fun only_matching_positive_id_can_bridge_a_missing_year() {
        val unknown = c.copy(year = "unknown")
        val known = b.copy(doubanId = c.doubanId)
        assertEquals(c, PlayHistory.compact(listOf(known, unknown)).values.single())
        assertEquals(2, PlayHistory.compact(listOf(b, unknown.copy(doubanId = 0))).size)
        assertEquals(2, PlayHistory.compact(listOf(known, c.copy(year = "2001"))).size)
    }

    @Test fun favorites_use_the_latest_episode_even_when_saved_on_another_source() {
        val favorite = FavoriteItem("1", "a", a.title, "A", a.year, "", 12, 0L, "")
        val records = PlayHistory.compact(listOf(a, b))
        val index = PlayHistory.Index(records)
        assertEquals(b, index.find(favorite))
        assertNull(index.find(favorite.copy(year = "2020")))
    }
}
