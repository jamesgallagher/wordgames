package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.EarnedHintResult
import io.github.jamesgallagher.wordgames.domain.game.TrailsFeedback
import io.github.jamesgallagher.wordgames.domain.game.TrailsGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Trails board's plain text and meter helpers (T4): a toast for every
 * submission outcome, the counter (crossing word included), the three-segment
 * Free hint meter, banking badge and TalkBack labels. No UI, no mocks (D26).
 */
class TrailsScreenTextTest {

    // --- feedback toasts -----------------------------------------------------

    @Test
    fun `every submission outcome has its own feedback line`() {
        val lines = TrailsFeedback.entries.associateWith {
            trailsFeedbackText(it, "STORM", "WET WEATHER")
        }
        assertEquals(7, lines.size)
        assertEquals("Too short — at least 4 letters", lines[TrailsFeedback.TooShort])
        assertEquals("Too long — 24 letters at most", lines[TrailsFeedback.TooLong])
        assertEquals("Not in the word list", lines[TrailsFeedback.NotAWord])
        assertEquals("Already found", lines[TrailsFeedback.AlreadyFound])
        assertEquals("STORM — bonus word, one step closer to a free hint", lines[TrailsFeedback.NonTheme])
        assertEquals("STORM found!", lines[TrailsFeedback.Theme])
        assertEquals("WET WEATHER — the crossing word!", lines[TrailsFeedback.Crossing])
        lines.values.forEach { assertTrue(it.isNotBlank()) }
        assertEquals(lines.values.toSet().size, lines.size) // no shared/copy-pasted lines
    }

    @Test
    fun `the crossing toast uses the spaced display form`() {
        assertEquals(
            "WET WEATHER — the crossing word!",
            trailsFeedbackText(TrailsFeedback.Crossing, "WETWEATHER", "WET WEATHER"),
        )
        assertEquals(
            "CATS — the crossing word!",
            trailsFeedbackText(TrailsFeedback.Crossing, "CATS"), // no display → the word
        )
    }

    // --- counter -------------------------------------------------------------

    @Test
    fun `the counter counts the crossing word in the total`() {
        assertEquals("0 of 7 found", trailsCounterText(0, 7))
        assertEquals("7 of 7 found", trailsCounterText(7, 7))
    }

    @Test
    fun `the status row counter is the compact N slash M form`() {
        assertEquals("0/7", trailsCounterShort(0, 7))
        assertEquals("7/7", trailsCounterShort(7, 7))
    }

    @Test
    fun `the empty trace line says what to do instead of showing dots`() {
        assertEquals("Drag across letters to spell a word", TRAILS_TRACE_PLACEHOLDER)
    }

    // --- hint meter ----------------------------------------------------------

    @Test
    fun `the meter fills in thirds of the three bonus words`() {
        assertEquals(3, TrailsGame.WORDS_PER_HINT)
        assertEquals(0, trailsMeterFill(0, 0))
        assertEquals(1, trailsMeterFill(1, 0))
        assertEquals(2, trailsMeterFill(2, 0))
        assertEquals(3, trailsMeterFill(0, 1)) // ready → all three light up
        assertEquals(3, trailsMeterFill(2, 1))
    }

    @Test
    fun `the fill never exceeds the segment count, even for a corrupt meter`() {
        assertEquals(3, trailsMeterFill(9, 0))
        assertEquals(0, trailsMeterFill(-2, 0))
        assertEquals(3, trailsMeterFill(0, 4))
    }

    @Test
    fun `the badge appears only when more than one hint is banked`() {
        assertNull(trailsHintBadge(0))
        assertNull(trailsHintBadge(1))
        assertEquals("×2", trailsHintBadge(2))
        assertEquals("×3", trailsHintBadge(3))
    }

    @Test
    fun `the hint button is enabled when a hint is ready or at level two`() {
        assertFalse(trailsHintButtonEnabled(0, false))
        assertTrue(trailsHintButtonEnabled(1, false))
        assertTrue(trailsHintButtonEnabled(2, false))
        // Third tap at level 2 spends nothing but says "Find the hinted word
        // first" (plan §2.2), so it must stay tappable with an empty bank.
        assertTrue(trailsHintButtonEnabled(0, true))
    }

    @Test
    fun `the hint button reads its meter to TalkBack`() {
        assertEquals(
            "Free hint, 1 out of 3 non-theme words found, earned with bonus words, never costs a star",
            trailsHintButtonDescription(1, 0, false),
        )
        assertEquals(
            "Free hint, 0 out of 3 non-theme words found, 2 free hints ready, earned with bonus words, never costs a star",
            trailsHintButtonDescription(0, 2, false),
        )
        assertEquals(
            "Free hint, 0 out of 3 non-theme words found, Find the hinted word first, earned with bonus words, never costs a star",
            trailsHintButtonDescription(0, 0, true),
        )
    }

    // --- hint notices --------------------------------------------------------

    @Test
    fun `the two hint levels and the third tap have distinct notices`() {
        assertNull(trailsHintNotice(EarnedHintResult.NotAvailable))
        assertEquals("A word's letters are circled", trailsHintNotice(EarnedHintResult.Circled))
        assertEquals("Now follow the letter order", trailsHintNotice(EarnedHintResult.Ordered))
        assertEquals(FIND_HINTED_WORD_FIRST, trailsHintNotice(EarnedHintResult.FindHintedWordFirst))
    }

    @Test
    fun `the free hint label stays distinct from the lightbulb hint`() {
        assertEquals("Free hint", FREE_HINT_LABEL)
        assertEquals("Find the hinted word first", FIND_HINTED_WORD_FIRST)
    }
}
