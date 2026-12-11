package io.github.jamesgallagher.wordgames.ui.game

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * W2: [StarRow]'s total is parameterised ([totalStars], default
 * [DEFAULT_TOTAL_STARS] = 5) so the row is no longer coupled to Connections.
 * The row's pure initial-slot logic lives in [starSlotProgress], so the
 * parameterisation is unit-testable without a Compose host (AGENTS.md D26 — the
 * logic runs for real; only rendering is out of unit-test scope).
 */
class StarsTest {

    @Test
    fun `the default total keeps the connections five-star row identical`() {
        // D34: Connections starts at five — the default preserves it exactly.
        assertEquals(5, DEFAULT_TOTAL_STARS)
        // Settled at 3 stars: slots 0-2 whole, slots 3-4 fallen.
        val progress = starSlotProgress(DEFAULT_TOTAL_STARS, stars = 3, startStars = 3)
        assertEquals(5, progress.size)
        assertEquals(listOf(0f, 0f, 0f, 1f, 1f), progress)
    }

    @Test
    fun `a row scales to whatever total a game passes`() {
        // The total is a parameter, not a Connections constant: a six-star game
        // gets six slots (two held → four fallen).
        val progress = starSlotProgress(6, stars = 2, startStars = 2)
        assertEquals(6, progress.size)
        assertEquals(listOf(0f, 0f, 1f, 1f, 1f, 1f), progress)
    }

    @Test
    fun `a restored game shows its stars settled — nothing to animate`() {
        // stars == startStars: every held slot is whole, every lost slot already
        // fallen (the animation has nothing to crack).
        val progress = starSlotProgress(5, stars = 4, startStars = 4)
        assertEquals(listOf(0f, 0f, 0f, 0f, 1f), progress)
    }

    @Test
    fun `coming back from the hint screen starts from what was last seen`() {
        // startStars (5) is what the player last saw; stars (3) is now. Every
        // slot below max(startStars, stars) starts whole — StarRow's
        // LaunchedEffect then cracks the slots >= stars (3, 4).
        val progress = starSlotProgress(5, stars = 3, startStars = 5)
        assertEquals(listOf(0f, 0f, 0f, 0f, 0f), progress)
    }

    @Test
    fun `an empty row has no slots`() {
        assertEquals(emptyList<Float>(), starSlotProgress(0, stars = 0, startStars = 0))
    }
}