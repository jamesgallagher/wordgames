package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.WordleTile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The Wordle screen's plain functions (W4): transient message text, the
 * invalid-word shake waveform, and the colour-independent accessibility
 * descriptions. No UI, no mocks.
 */
class WordleScreenTextTest {

    // ------------------------------------------------------------------
    // Transient messages (source-parity functional strings)
    // ------------------------------------------------------------------

    @Test
    fun `the rejection message is the source's not-in-word-list`() {
        assertEquals("Not in word list", wordleMessageText(WordleMessage.NotInWordList))
        assertEquals(NOT_IN_WORD_LIST, wordleMessageText(WordleMessage.NotInWordList))
    }

    @Test
    fun `the already-guessed message`() {
        assertEquals("Already guessed", wordleMessageText(WordleMessage.AlreadyGuessed))
        assertEquals(ALREADY_GUESSED, wordleMessageText(WordleMessage.AlreadyGuessed))
    }

    // ------------------------------------------------------------------
    // The invalid-word shake waveform (damped oscillation)
    // ------------------------------------------------------------------

    @Test
    fun `the shake wave starts and ends at zero`() {
        assertEquals(0f, shakeWave(0f), 1e-4f)
        assertEquals(0f, shakeWave(1f), 1e-4f)
    }

    @Test
    fun `the shake wave oscillates with a decaying amplitude`() {
        // First peak is positive, the next trough negative (it oscillates)…
        assertTrue(shakeWave(0.125f) > 0f)
        assertTrue(shakeWave(0.375f) < 0f)
        // …and the amplitude decays (the first peak is larger than a later one).
        assertTrue(abs(shakeWave(0.125f)) > abs(shakeWave(0.375f)))
        assertTrue(abs(shakeWave(0.375f)) > abs(shakeWave(0.625f)))
    }

    @Test
    fun `the shake wave stays within one amplitude across the whole run`() {
        var t = 0f
        while (t <= 1f) {
            assertTrue(abs(shakeWave(t)) <= 1f)
            t += 0.01f
        }
    }

    // ------------------------------------------------------------------
    // Tile accessibility descriptions (colour-only feedback + words)
    // ------------------------------------------------------------------

    @Test
    fun `an empty tile is described as empty`() {
        assertEquals("Empty tile", tileA11yDescription("", null, typed = false))
    }

    @Test
    fun `a submitted tile describes its feedback state in words`() {
        assertEquals("A, in the word at this position", tileA11yDescription("A", WordleTile.Correct, false))
        assertEquals("A, in the word elsewhere", tileA11yDescription("A", WordleTile.Present, false))
        assertEquals("A, not in the word", tileA11yDescription("A", WordleTile.Absent, false))
    }

    @Test
    fun `a typed tile in the active row is described as typed`() {
        assertEquals("A, typed", tileA11yDescription("A", null, typed = true))
    }

    @Test
    fun `keyboard key descriptions cover the feedback hierarchy`() {
        assertEquals("Letter Q, not yet tried", keyboardKeyDescription('Q', null))
        assertEquals("Letter Q, correct in a previous guess", keyboardKeyDescription('Q', WordleTile.Correct))
        assertEquals(
            "Letter Q, in the word elsewhere in a previous guess",
            keyboardKeyDescription('Q', WordleTile.Present),
        )
        assertEquals("Letter Q, not in the word", keyboardKeyDescription('Q', WordleTile.Absent))
    }

    @Test
    fun `the enter and backspace keys have dedicated descriptions`() {
        assertEquals("Enter, submit guess", ENTER_KEY_DESCRIPTION)
        assertEquals("Backspace, delete last letter", BACKSPACE_KEY_DESCRIPTION)
    }
}