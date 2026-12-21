package io.github.jamesgallagher.wordgames.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** The current screen survives activity re-creation (rotation, a light/dark switch). */
class AppScreenSavedTest {

    @Test
    fun `every screen round-trips through its saved form`() {
        listOf(
            AppScreen.Menu,
            AppScreen.Connections,
            AppScreen.Wordle("Wordle"),
            AppScreen.Strands("Strands"),
            AppScreen.Sudoku("Daily Sudoku"),
            AppScreen.Hint("wordle"),
            AppScreen.Leaderboard("sudoku"),
            AppScreen.GameStub("future", "Future Game"),
        ).forEach { screen ->
            assertEquals(screen, appScreenFromSaved(screen.toSaved()))
        }
    }

    @Test
    fun `an unreadable saved screen falls back to the menu`() {
        assertEquals(AppScreen.Menu, appScreenFromSaved(emptyList()))
        assertEquals(AppScreen.Menu, appScreenFromSaved(listOf("no-such-screen")))
        assertEquals(AppScreen.Menu, appScreenFromSaved(listOf("hint")))
    }
}
