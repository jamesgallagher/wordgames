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
class TrailsEndFlowTextTest {

    @Test
    fun `the loss quote is D34's daily quote, stable for the puzzle date`() {
        val line = trailsLossQuoteLine("2026-12-09")
        assertEquals("\u201C${lossQuoteFor("2026-12-09")}\u201D", line)
        assertEquals(line, trailsLossQuoteLine("2026-12-09"))
        assertTrue(lossQuoteFor("2026-12-09") in LOSS_QUOTES)
        assertTrue(line.startsWith("\u201C") && line.endsWith("\u201D"))
    }

    @Test
    fun `the result title uses the player's name for both outcomes`() {
        assertEquals("Well done, Alex!", trailsResultTitle(GameOutcome.Won, "Alex"))
        assertEquals("Well done!", trailsResultTitle(GameOutcome.Won, ""))
        assertEquals("Nice try, Sam", trailsResultTitle(GameOutcome.Lost, " Sam "))
        assertEquals("Nice try", trailsResultTitle(GameOutcome.Lost, "  "))
    }

    @Test
    fun `only a won game shows a solve time`() {
        assertEquals("Solved in 4:05", trailsResultTimeLine(GameOutcome.Won, 245_000))
        assertNull(trailsResultTimeLine(GameOutcome.Lost, 245_000))
        assertEquals("Solved in 0:00", trailsResultTimeLine(GameOutcome.Won, 0))
    }

    @Test
    fun `the give-up and leaderboard labels are the shared D34 and D35 strings`() {
        assertEquals("Give up", TRAILS_GIVE_UP_LABEL)
        assertEquals(VIEW_LEADERBOARD, trailsViewLeaderboardLabel())
        assertEquals("View Family Leaderboard", trailsViewLeaderboardLabel())
        assertEquals("Come back tomorrow to try again.", COME_BACK_TOMORROW)
    }

    @Test
    fun `revealed answers are labelled and the crossing word uses its spaced form`() {
        val theme = TrailsFoundWord("PUDDLE", emptyList(), crossing = false)
        val crossing = TrailsFoundWord("WETWEATHER", emptyList(), crossing = true)
        assertEquals("Theme word", trailsRevealLabel(false))
        assertEquals("Crossing word", trailsRevealLabel(true))
        assertEquals("PUDDLE", trailsRevealWord(theme, "WET WEATHER"))
        assertEquals("WET WEATHER", trailsRevealWord(crossing, "WET WEATHER"))
    }

    @Test
    fun `a fresh finish dwells exactly three seconds before the leaderboard opens`() {
        assertEquals(3_000L, TRAILS_AUTO_SHOW_DELAY_MS.toLong())
        assertEquals(LEADERBOARD_AUTO_SHOW_DELAY_MS, TRAILS_AUTO_SHOW_DELAY_MS)
    }
}
