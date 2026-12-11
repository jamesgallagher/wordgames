package io.github.jamesgallagher.wordgames.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** System Back follows the on-screen arrows, and leaves the app from the menu. */
class AppScreenBackTest {

    @Test
    fun `back from the hint returns to the board`() {
        assertEquals(AppScreen.Connections, AppScreen.Hint.backTarget())
    }

    @Test
    fun `back from the leaderboard returns to the puzzle`() {
        assertEquals(AppScreen.Connections, AppScreen.Leaderboard.backTarget())
    }

    @Test
    fun `back from the board or a stub returns to the menu`() {
        assertEquals(AppScreen.Menu, AppScreen.Connections.backTarget())
        assertEquals(AppScreen.Menu, AppScreen.GameStub("wordle", "Wordle").backTarget())
    }

    @Test
    fun `back on the menu is left to the system`() {
        assertNull(AppScreen.Menu.backTarget())
    }
}
