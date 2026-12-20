package com.aitv.app.service

import com.aitv.app.service.AdBreakLibrary.Evidence
import com.aitv.app.service.AdBreakLibrary.Observation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdBreakLibraryTest {
    @get:Rule val temp = TemporaryFolder()

    private fun digest(n: Int) = n.toString(16).padStart(32, '0')
    private fun work(n: Int, confirmed: Boolean = false) =
        Observation(digest(1), digest(100 + n), digest(200 + n), confirmed)

    @Test fun replays_source_changes_and_alternate_titles_share_one_vote() {
        val file = temp.newFile()
        val library = AdBreakLibrary(file)
        val anotherSource = work(1).copy(media = digest(300))
        val anotherTitle = anotherSource.copy(title = digest(400), confirmed = true)
        library.rememberAll(listOf(work(1), work(1), anotherSource, anotherTitle, work(2)))
        val restored = AdBreakLibrary(file)
        assertEquals(1, restored.count())
        assertEquals(Evidence(1, 0), restored.evidence(work(1)))
        assertEquals(Evidence(1, 0), restored.evidence(anotherTitle))
        assertEquals(Evidence(1, 1), restored.evidence(work(2)))
        assertEquals(Evidence(2, 1), restored.evidence(work(3)))
        assertEquals(Evidence(0, 0), restored.evidence(work(3).copy(fingerprint = digest(2))))
        // 后续发现两个名称属于同一正片，合并保留一次确认。
        restored.rememberAll(listOf(work(2).copy(media = anotherTitle.media)))
        assertEquals(Evidence(1, 1), AdBreakLibrary(file).evidence(work(3)))
    }

    @Test fun exact_replay_cannot_extend_lifetime_or_trigger_a_write() {
        val file = temp.newFile()
        val day = 86_400_000L
        var now = day
        val library = AdBreakLibrary(file) { now }
        assertEquals(Long.MAX_VALUE, library.nextExpiryMs())
        library.rememberAll(listOf(work(1)))
        assertFalse(library.isConfirmed(work(1).fingerprint))
        assertEquals(61 * day, library.nextExpiryMs())
        assertTrue(file.setLastModified(day))
        now += 59 * day
        library.rememberAll(listOf(work(1)))
        assertEquals(day, file.lastModified())
        library.rememberAll(listOf(work(2, true)))
        assertTrue(library.isConfirmed(work(1).fingerprint))
        assertEquals(Evidence(2, 1), library.evidence(work(3)))
        now += day
        assertEquals(Evidence(1, 1), library.evidence(work(3)))
        assertEquals(120 * day, library.nextExpiryMs())
        assertEquals(Evidence(1, 1), AdBreakLibrary(file) { now }.evidence(work(3)))
        library.rememberAll(listOf(work(5).copy(fingerprint = digest(2))))
        assertFalse(file.readText().contains(work(1).title))
        now += 59 * day
        assertEquals(1, library.count())
        now += day
        assertFalse(library.isConfirmed(work(1).fingerprint))
        assertEquals(0, AdBreakLibrary(file) { now }.count())
    }

    @Test fun late_episodes_and_alternate_names_do_not_multiply_votes() {
        val file = temp.newFile()
        val library = AdBreakLibrary(file)
        val episodes = (1..35).map { work(it).copy(title = work(1).title, keyRestored = true) }
        library.rememberAll(episodes)
        val restored = AdBreakLibrary(file)
        val alias = episodes.last().copy(title = digest(405))
        assertEquals(Evidence(0, 0), restored.evidence(alias))
        restored.rememberAll(listOf(alias))
        assertEquals(Evidence(1, 0, 1), restored.evidence(work(77)))
        restored.rememberAll((36..100).map { work(it).copy(title = work(1).title) })
        assertTrue(restored.evidence(work(77)).otherWorks <= 1)
    }

    @Test fun stale_review_cannot_restore_revoked_evidence() {
        val library = AdBreakLibrary(null)
        val version = library.rememberAll(listOf(work(1, true)))!!
        library.rememberAll(emptyList(), setOf(digest(1)))
        assertEquals(null, library.rememberAll(listOf(work(2)), expectedVersion = version))
        assertEquals(0, library.count())
    }

    @Test fun rejected_breaks_are_forgotten_even_in_the_same_batch_and_stale_writes_are_ignored() {
        val file = temp.newFile()
        val library = AdBreakLibrary(file)
        val other = work(1).copy(fingerprint = digest(2))
        val batch = listOf(work(1, true), work(2), other)
        library.rememberAll(batch)
        library.rememberAll(batch, setOf(digest(1)))
        assertEquals(1, AdBreakLibrary(file).count())
        assertEquals(Evidence(0, 0), library.evidence(work(3)))
        library.rememberAll(emptyList(), setOf(digest(2))) { false }
        assertEquals(1, library.count())
        library.clear()
        library.rememberAll(batch) { false }
        assertEquals(0, library.count())
        assertEquals(0, AdBreakLibrary(file).count())
    }

    @Test fun bounded_history_retains_confirmations_and_evicts_whole_breaks() {
        val file = temp.newFile()
        val library = AdBreakLibrary(file, capacity = 2)
        library.rememberAll((1..20).map { work(it, confirmed = it == 19) })
        assertEquals(Evidence(8, 1), AdBreakLibrary(file).evidence(work(30)))
        library.rememberAll(listOf(work(1).copy(fingerprint = digest(2)), work(1).copy(fingerprint = digest(3))))
        val restored = AdBreakLibrary(file)
        assertEquals(2, restored.count())
        assertEquals(Evidence(0, 0), restored.evidence(work(30)))
    }

    @Test fun corrupt_storage_and_plaintext_identifiers_cannot_contribute_evidence() {
        val file = temp.newFile().apply { writeText("{broken") }
        val library = AdBreakLibrary(file)
        assertEquals(0, library.count())
        library.rememberAll(listOf(work(1).copy(title = "secret"), work(2).copy(media = "secret"),
            work(3).copy(fingerprint = "secret"), work(4, true)))
        assertFalse(file.readText().contains("secret"))
        assertEquals(Evidence(1, 1), AdBreakLibrary(file).evidence(work(1)))
        assertEquals(Evidence(0, 0), library.evidence(work(1).copy(media = "")))
        file.writeText(file.readText().replace(digest(104), "secret"))
        assertEquals(0, AdBreakLibrary(file).count())
    }

    @Test fun duplicate_votes_or_a_future_clock_in_a_saved_file_do_not_count() {
        val file = temp.newFile()
        AdBreakLibrary(file) { 100L }.rememberAll(listOf(work(1), work(2)))
        assertEquals(0, AdBreakLibrary(file) { 99L }.count())
        file.writeText(file.readText().replace(work(2).title, work(1).title))
        assertEquals(0, AdBreakLibrary(file) { 101L }.count())
    }
}
