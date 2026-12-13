package io.github.jamesgallagher.wordgames.ui.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The words around the stars and the end screen — plain functions, no UI. */
class EndScreenTextTest {

    @Test
    fun `well done and nice try use the player's name`() {
        assertEquals("Well done, Alex!", wellDoneLine("Alex"))
        assertEquals("Well done!", wellDoneLine(""))
        assertEquals("Nice try, Sam", niceTryLine(" Sam "))
        assertEquals("Nice try", niceTryLine("  "))
    }

    @Test
    fun `stars line`() {
        assertEquals("You earned all 5 stars \u2014 no hint, no mistakes!", starsLine(5))
        assertEquals("You earned 3 stars.", starsLine(3))
        assertEquals("You earned 1 star.", starsLine(1))
        // Wordle's five stars allow one wrong guess, so no "no mistakes".
        assertEquals("You earned all 5 stars!", wordleStarsLine(5))
        assertEquals("You earned 3 stars.", wordleStarsLine(3))
        assertEquals("You earned 1 star.", wordleStarsLine(1))
    }

    @Test
    fun `guesses left label`() {
        assertEquals("4 guesses left", guessesLeftLabel(4))
        assertEquals("1 guess left", guessesLeftLabel(1))
        assertEquals("0 guesses left", guessesLeftLabel(0))
    }

    @Test
    fun `the loss quote is stable for a date and always one of the quotes`() {
        assertEquals(lossQuoteFor("2026-12-09"), lossQuoteFor("2026-12-09"))
        listOf("2026-12-09", "2026-12-10", "2027-01-01", "").forEach {
            assertTrue(lossQuoteFor(it) in LOSS_QUOTES)
        }
    }

    @Test
    fun `the wordle loss quote is stable for a date and always one of the wordle quotes`() {
        // W2: Wordle has its own loss-quote list (original lines — no
        // copyrighted text, no real people's names).
        assertEquals(wordleLossQuoteFor("2026-12-09"), wordleLossQuoteFor("2026-12-09"))
        listOf("2026-12-09", "2026-12-10", "2027-01-01", "").forEach {
            assertTrue(wordleLossQuoteFor(it) in WORDLE_LOSS_QUOTES)
        }
    }

    @Test
    fun `the wordle and connections loss-quote lists are distinct`() {
        // Each game's end screen tells its own story; the lists do not overlap.
        assertTrue(WORDLE_LOSS_QUOTES.none { it in LOSS_QUOTES })
    }
}
