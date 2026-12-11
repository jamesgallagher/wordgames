package io.github.jamesgallagher.wordgames.ui

import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * System Back follows the on-screen arrows, and leaves the app from the menu.
 * W2: the hint and leaderboard carry the game key, so back returns to that
 * game's board — Connections unchanged, and `wordle` lands on the stub until W4
 * gives it a real screen (see [boardFor]).
 */
class AppScreenBackTest {

    @Test
    fun `back from the connections hint returns to the connections board`() {
        assertEquals(AppScreen.Connections, AppScreen.Hint(GAME_KEY_CONNECTIONS).backTarget())
    }

    @Test
    fun `back from the connections leaderboard returns to the connections board`() {
        assertEquals(AppScreen.Connections, AppScreen.Leaderboard(GAME_KEY_CONNECTIONS).backTarget())
    }

    @Test
    fun `back from a wordle hint or leaderboard lands on the wordle stub until W4`() {
        // W2 interim: wordle has no real board yet, so boardFor routes it to the
        // stub. W4 changes only boardFor's wordle branch — the hint/leaderboard
        // screens keep carrying the key, so these routes stay correct. Coming
        // back from a hint/leaderboard only the key is known, so the stub title
        // falls back to the key itself (see boardFor's gameName default).
        val stub = AppScreen.GameStub(GAME_KEY_WORDLE, GAME_KEY_WORDLE)
        assertEquals(stub, AppScreen.Hint(GAME_KEY_WORDLE).backTarget())
        assertEquals(stub, AppScreen.Leaderboard(GAME_KEY_WORDLE).backTarget())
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

    @Test
    fun `boardFor routes connections to the real board and every other key to the stub`() {
        assertEquals(AppScreen.Connections, boardFor(GAME_KEY_CONNECTIONS, "Connections"))
        assertEquals(
            AppScreen.GameStub(GAME_KEY_WORDLE, "Wordle"),
            boardFor(GAME_KEY_WORDLE, "Wordle"),
        )
        // An unknown key still navigates without crashing (D13) — a stub titled
        // with the registry name.
        assertEquals(AppScreen.GameStub("strands", "Strands"), boardFor("strands", "Strands"))
    }

    @Test
    fun `isConnectionsGameplay is true only for the connections board or its hint`() {
        assertTrue(AppScreen.Connections.isConnectionsGameplay())
        assertTrue(AppScreen.Hint(GAME_KEY_CONNECTIONS).isConnectionsGameplay())
        // A wordle hint is NOT connections gameplay (W4-safe: it must not run the
        // connections play clock or trip the update-deferral gate).
        assertFalse(AppScreen.Hint(GAME_KEY_WORDLE).isConnectionsGameplay())
        assertFalse(AppScreen.Leaderboard(GAME_KEY_CONNECTIONS).isConnectionsGameplay())
        assertFalse(AppScreen.Menu.isConnectionsGameplay())
    }
}