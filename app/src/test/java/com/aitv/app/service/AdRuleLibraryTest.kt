package com.aitv.app.service

import com.aitv.app.service.AdRuleLibrary.Observation
import com.aitv.app.service.AdRuleLibrary.Row
import com.aitv.app.service.AdRuleLibrary.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdRuleLibraryTest {
    @get:Rule val temp = TemporaryFolder()
    private val day = 86_400_000L
    private val rule = digest(1)
    private val directory = digest(2)

    private fun digest(n: Int) = n.toString(16).padStart(32, '0')
    private fun work(n: Int) = Observation(rule, directory, digest(100 + n), digest(200 + n))
    private fun confirmed(n: Int) = (1..2).map { work(n).copy(confirmation = digest(300 + n * 2 + it)) }
    private fun trained() = (1..5).flatMap(::confirmed)

    @Test fun observations_only_prioritize_review_and_independent_confirmations_activate() {
        val file = temp.newFile()
        val library = AdRuleLibrary(file)
        assertNull(library.state(rule, directory))
        library.rememberAll(listOf(work(1), work(2)))
        assertEquals(State.OBSERVING, library.state(rule, directory))
        library.rememberAll(listOf(work(3)))
        assertEquals(State.VERIFYING, library.state(rule, directory))
        library.rememberAll((1..10).map(::work))
        assertEquals(Row(rule, State.VERIFYING, 10, 0), library.rows().single())
        library.rememberAll((1..4).flatMap(::confirmed))
        assertEquals(Row(rule, State.VERIFYING, 10, 8), library.rows().single())
        library.rememberAll(confirmed(5))
        val restored = AdRuleLibrary(file)
        assertEquals(Row(rule, State.ACTIVE, 10, 10), restored.rows().single())
        assertNull(restored.state(rule, digest(3)))
        assertNull(restored.state(digest(3), directory))
    }

    @Test fun first_confirmed_view_counts_at_most_two_and_aliases_cannot_supply_more() {
        val library = AdRuleLibrary(null)
        library.rememberAll(confirmed(1) + confirmed(1) + work(1).copy(confirmation = digest(700)))
        val anotherSource = confirmed(2).first().copy(title = work(1).title)
        val anotherTitle = confirmed(3).first().copy(media = anotherSource.media)
        library.rememberAll(listOf(anotherSource))
        library.rememberAll(listOf(anotherTitle))
        library.rememberAll(confirmed(3))
        assertEquals(Row(rule, State.OBSERVING, 1, 2), library.rows().single())
        library.rememberAll(listOf(confirmed(4).first()))
        library.rememberAll(confirmed(4))
        assertEquals(Row(rule, State.OBSERVING, 2, 3), library.rows().single())
        // 后发现两部作品为同片，旧票必须合并。
        library.rememberAll(listOf(work(4).copy(media = anotherSource.media)))
        assertEquals(Row(rule, State.OBSERVING, 1, 2), library.rows().single())
    }

    @Test fun identical_confirmations_across_films_count_once_and_do_not_starve_new_evidence() {
        val library = AdRuleLibrary(null)
        for (n in 1..40) {
            library.rememberAll(confirmed(1).map { work(n).copy(confirmation = it.confirmation) })
        }
        assertEquals(2, library.rows().single().confirmations)
        assertEquals(State.VERIFYING, library.state(rule, directory))
        library.rememberAll((41..44).flatMap(::confirmed))
        assertEquals(State.ACTIVE, library.state(rule, directory))
    }

    @Test fun nine_confirmations_from_five_works_still_require_independent_review() {
        val library = AdRuleLibrary(null)
        library.rememberAll(trained().dropLast(1))
        assertEquals(Row(rule, State.VERIFYING, 5, 9), library.rows().single())
        library.rememberAll(confirmed(5))
        assertEquals(State.VERIFYING, library.state(rule, directory))
        library.rememberAll(confirmed(6).take(1))
        assertEquals(Row(rule, State.ACTIVE, 6, 10), library.rows().single())
    }

    @Test fun directory_veto_disables_all_variants_and_cannot_resurrect_old_votes() {
        val file = temp.newFile()
        var time = day
        val library = AdRuleLibrary(file) { time }
        val variant = digest(3)
        val other = work(6).copy(rule = digest(4), directory = digest(5))
        library.rememberAll(trained() + work(1).copy(rule = variant) + other)
        library.rememberAll(trained(), setOf(directory))
        val restored = AdRuleLibrary(file) { time }
        assertTrue(restored.isRejected(directory))
        assertEquals(Row(rule, State.DISABLED, 0, 0), restored.rows().first { it.rule == rule })
        assertEquals(State.DISABLED, restored.state(variant, directory))
        assertEquals(State.OBSERVING, restored.state(other.rule, other.directory))
        time += 59 * day
        restored.rememberAll(trained())
        assertEquals(State.DISABLED, restored.state(rule, directory))
        assertEquals(61 * day, restored.nextExpiryMs())
        time += day
        assertFalse(restored.isRejected(directory))
        assertTrue(restored.rows().isEmpty())
        restored.rememberAll(confirmed(6))
        assertEquals(Row(rule, State.OBSERVING, 1, 2), AdRuleLibrary(file) { time }.rows().single())
    }

    @Test fun main_directory_veto_precedes_first_sighting_and_survives_restart() {
        val file = temp.newFile()
        AdRuleLibrary(file).rememberAll(emptyList(), setOf(directory))
        val restored = AdRuleLibrary(file)
        restored.rememberAll(trained())
        assertTrue(restored.rows().isEmpty())
        assertEquals(State.DISABLED, restored.state(rule, directory))
        restored.clear()
        assertFalse(AdRuleLibrary(file).isRejected(directory))
        assertEquals(Long.MAX_VALUE, restored.nextExpiryMs())
    }

    @Test fun frequent_main_directory_replays_refresh_veto_at_most_once_a_day() {
        var time = day
        val library = AdRuleLibrary(null) { time }
        val initial = library.rememberAll(emptyList(), setOf(directory))
        time += day - 1
        assertEquals(initial, library.rememberAll(emptyList(), setOf(directory)))
        assertEquals(61 * day, library.nextExpiryMs())
        time++
        library.rememberAll(emptyList(), setOf(directory))
        assertEquals(62 * day, library.nextExpiryMs())
    }

    @Test fun stale_analysis_can_retract_evidence_but_cannot_add_it_after_feedback_or_clear() {
        val library = AdRuleLibrary(null)
        val before = library.version
        library.rememberAll(trained())
        val other = work(1).copy(rule = digest(3), directory = digest(4))
        assertNull(library.rememberAll(listOf(other), setOf(directory), before))
        assertEquals(State.DISABLED, library.state(rule, directory))
        assertNull(library.state(other.rule, other.directory))
        library.clear()
        assertNull(library.rememberAll(trained(), setOf(directory)) { false })
        assertFalse(library.isRejected(directory))
        assertTrue(library.rows().isEmpty())
    }

    @Test fun replay_does_not_extend_positive_lifetime_or_rewrite_and_expiry_demotes_rule() {
        val file = temp.newFile()
        var time = day
        val library = AdRuleLibrary(file) { time }
        library.rememberAll(confirmed(1))
        time += day
        library.rememberAll((2..5).flatMap(::confirmed))
        val version = library.version
        assertTrue(file.setLastModified(day))
        assertEquals(State.ACTIVE, library.state(rule, directory))
        time += 58 * day
        library.rememberAll(trained())
        assertEquals(version, library.version)
        assertEquals(day, file.lastModified())
        assertEquals(61 * day, library.nextExpiryMs())
        time += day
        assertEquals(Row(rule, State.VERIFYING, 4, 8), library.rows().single())
        assertEquals(62 * day, library.nextExpiryMs())
        time += day
        assertNull(library.state(rule, directory))
        assertEquals(Long.MAX_VALUE, library.nextExpiryMs())
        assertTrue(AdRuleLibrary(file) { time }.rows().isEmpty())
    }

    @Test fun rule_capacity_and_veto_capacity_are_independent_and_bounded() {
        val file = temp.newFile()
        val library = AdRuleLibrary(file, capacity = 2)
        library.rememberAll((1..3).map { work(it).copy(rule = digest(it)) })
        library.rememberAll(emptyList(), (1..1050).map { digest(1000 + it) }.toSet())
        val restored = AdRuleLibrary(file, capacity = 2)
        assertEquals(setOf(digest(2), digest(3)), restored.rows().map { it.rule }.toSet())
        assertFalse(restored.isRejected(digest(1001)))
        assertTrue(restored.isRejected(digest(2050)))
    }

    @Test fun corrupt_duplicate_future_or_plaintext_evidence_is_rejected() {
        val file = temp.newFile().apply { writeText("{broken") }
        val library = AdRuleLibrary(file) { day }
        assertTrue(library.rows().isEmpty())
        val invalid = listOf(
            work(6).copy(title = "secret"), work(7).copy(media = "secret"), work(8).copy(rule = "secret"),
            work(9).copy(confirmation = "secret"), work(10).copy(directory = "secret"),
        )
        library.rememberAll(trained() + invalid, setOf("secret"))
        assertFalse(file.readText().contains("secret"))
        assertEquals(Row(rule, State.ACTIVE, 5, 10), library.rows().single())
        assertTrue(AdRuleLibrary(file) { day - 1 }.rows().isEmpty())
        file.writeText(file.readText().replace(work(1).title, work(2).title))
        assertTrue(AdRuleLibrary(file) { day }.rows().isEmpty())
    }
}
