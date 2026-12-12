package io.github.jamesgallagher.wordgames.ui

import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_TRAILS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * System Back follows the on-screen arrows, and leaves the app from the menu.
 * W2 made the hint and leaderboard carry the game key; W4 gave `wordle` a real
 * board, so [boardFor] routes it to [AppScreen.Wordle] (every other unmapped
 * key still lands on the stub).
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
    fun `back from a wordle hint or leaderboard lands on the wordle board`() {
        // W4: wordle has a real board, so boardFor routes the key there. Coming
        // back from a hint/leaderboard only the key is known, so the board title
        // falls back to the key itself (see boardFor's gameName default).
        val wordle = AppScreen.Wordle(GAME_KEY_WORDLE)
        assertEquals(wordle, AppScreen.Hint(GAME_KEY_WORDLE).backTarget())
        assertEquals(wordle, AppScreen.Leaderboard(GAME_KEY_WORDLE).backTarget())
    }

    @Test
    fun `back from the board or a stub returns to the menu`() {
        assertEquals(AppScreen.Menu, AppScreen.Connections.backTarget())
        assertEquals(AppScreen.Menu, AppScreen.Wordle("Wordle").backTarget())
        assertEquals(AppScreen.Menu, AppScreen.GameStub("strands", "Strands").backTarget())
    }

    @Test
    fun `back on the menu is left to the system`() {
        assertNull(AppScreen.Menu.backTarget())
    }

    @Test
    fun `boardFor routes connections and wordle to their real boards and every other key to the stub`() {
        assertEquals(AppScreen.Connections, boardFor(GAME_KEY_CONNECTIONS, "Connections"))
        assertEquals(AppScreen.Wordle("Wordle"), boardFor(GAME_KEY_WORDLE, "Wordle"))
        // An unknown key still navigates without crashing (D13) — a stub titled
        // with the registry name.
        assertEquals(AppScreen.GameStub("strands", "Strands"), boardFor("strands", "Strands"))
    }

    @Test
    fun `boardFor routes the trails key to the stub until the T4 board ships`() {
        // T2: trails is a known key (the registry lists it available=false →
        // "Coming soon" in the menu), but its board ships in T4 — until then
        // it routes to the stub, the minimal screen. Coming back from a
        // hint/leaderboard only the key is known, so the title falls back to
        // the key itself (boardFor's gameName default).
        assertEquals(AppScreen.GameStub("trails", "Trails"), boardFor(GAME_KEY_TRAILS, "Trails"))
        assertEquals(AppScreen.GameStub(GAME_KEY_TRAILS, GAME_KEY_TRAILS), boardFor(GAME_KEY_TRAILS))
        // The stub is not a gameplay surface for any game (no play clock, no
        // update-deferral gate), and Back from it leaves to the menu.
        assertFalse(AppScreen.GameStub(GAME_KEY_TRAILS, "Trails").isGameplay(GAME_KEY_TRAILS))
        assertEquals(AppScreen.Menu, AppScreen.GameStub(GAME_KEY_TRAILS, "Trails").backTarget())
    }

    @Test
    fun `isGameplay is true only for that game's own board or hint`() {
        // Connections gameplay surfaces.
        assertTrue(AppScreen.Connections.isGameplay(GAME_KEY_CONNECTIONS))
        assertTrue(AppScreen.Hint(GAME_KEY_CONNECTIONS).isGameplay(GAME_KEY_CONNECTIONS))
        // Wordle gameplay surfaces (W4).
        assertTrue(AppScreen.Wordle("Wordle").isGameplay(GAME_KEY_WORDLE))
        assertTrue(AppScreen.Hint(GAME_KEY_WORDLE).isGameplay(GAME_KEY_WORDLE))
    }

    @Test
    fun `isGameplay never cross-trips between the two games`() {
        // A Wordle hint is NOT connections gameplay (must not run the Connections
        // play clock or trip the Connections update-deferral gate), and vice versa.
        assertFalse(AppScreen.Hint(GAME_KEY_WORDLE).isGameplay(GAME_KEY_CONNECTIONS))
        assertFalse(AppScreen.Connections.isGameplay(GAME_KEY_WORDLE))
        assertFalse(AppScreen.Wordle("Wordle").isGameplay(GAME_KEY_CONNECTIONS))
        assertFalse(AppScreen.Hint(GAME_KEY_CONNECTIONS).isGameplay(GAME_KEY_WORDLE))
    }

    @Test
    fun `isGameplay is false for every non-gameplay surface`() {
        assertFalse(AppScreen.Leaderboard(GAME_KEY_CONNECTIONS).isGameplay(GAME_KEY_CONNECTIONS))
        assertFalse(AppScreen.Leaderboard(GAME_KEY_WORDLE).isGameplay(GAME_KEY_WORDLE))
        assertFalse(AppScreen.Menu.isGameplay(GAME_KEY_CONNECTIONS))
        assertFalse(AppScreen.Menu.isGameplay(GAME_KEY_WORDLE))
        assertFalse(AppScreen.GameStub("strands", "Strands").isGameplay(GAME_KEY_CONNECTIONS))
        assertFalse(AppScreen.GameStub("strands", "Strands").isGameplay(GAME_KEY_WORDLE))
    }
}