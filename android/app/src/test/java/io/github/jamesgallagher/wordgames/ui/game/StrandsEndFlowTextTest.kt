package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The T5 end-strip wording (D34/D35) as plain functions: the loss quote
 * (T4-N2), the result titles/time, the give-up label, the 3-second auto-open
 * delay and the leaderboard button. No Compose host, no mocks (D26).
 */
class StrandsEndFlowTextTest {

    @Test
    fun `the loss quote is D34's daily quote, stable for the puzzle date`() {
        val line = strandsLossQuoteLine("2026-12-09")
        assertEquals("\u201C${lossQuoteFor("2026-12-09")}\u201D", line)
        assertEquals(line, strandsLossQuoteLine("2026-12-09"))
        assertTrue(lossQuoteFor("2026-12-09") in LOSS_QUOTES)
        assertTrue(line.startsWith("\u201C") && line.endsWith("\u201D"))
    }

    @Test
    fun `the result title names the winner and says a loss was a give-up`() {
        assertEquals("Well done, Alex!", strandsResultTitle(GameOutcome.Won, "Alex"))
        assertEquals("Well done!", strandsResultTitle(GameOutcome.Won, ""))
        assertEquals("You gave up", strandsResultTitle(GameOutcome.Lost, "Sam"))
    }

    @Test
    fun `only a won game shows a solve time`() {
        assertEquals("Solved in 4:05", strandsResultTimeLine(GameOutcome.Won, 245_000))
        assertNull(strandsResultTimeLine(GameOutcome.Lost, 245_000))
        assertEquals("Solved in 0:00", strandsResultTimeLine(GameOutcome.Won, 0))
    }

    @Test
    fun `the leaderboard labels are the shared D34 and D35 strings`() {
        assertEquals(VIEW_LEADERBOARD, strandsViewLeaderboardLabel())
        assertEquals("View Family Leaderboard", strandsViewLeaderboardLabel())
        assertEquals("Come back tomorrow to try again.", COME_BACK_TOMORROW)
    }

    @Test
    fun `revealed answers are labelled and the crossing word uses its spaced form`() {
        val theme = StrandsFoundWord("PUDDLE", emptyList(), crossing = false)
        val crossing = StrandsFoundWord("WETWEATHER", emptyList(), crossing = true)
        assertEquals("Theme word", strandsRevealLabel(false))
        assertEquals("Crossing word", strandsRevealLabel(true))
        assertEquals("PUDDLE", strandsRevealWord(theme, "WET WEATHER"))
        assertEquals("WET WEATHER", strandsRevealWord(crossing, "WET WEATHER"))
    }

    @Test
    fun `a fresh finish dwells exactly three seconds before the leaderboard opens`() {
        assertEquals(3_000L, STRANDS_AUTO_SHOW_DELAY_MS.toLong())
        assertEquals(LEADERBOARD_AUTO_SHOW_DELAY_MS, STRANDS_AUTO_SHOW_DELAY_MS)
    }
}
