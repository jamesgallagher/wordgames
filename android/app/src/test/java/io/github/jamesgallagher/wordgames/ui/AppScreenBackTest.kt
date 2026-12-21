package io.github.jamesgallagher.wordgames.ui

import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_TRAILS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * System Back follows the on-screen arrows, and leaves the app from the menu.
 * W2 made the hint and leaderboard carry the game key; W4 gave `wordle` and
 * T4 gave `trails` a real board, so [boardFor] routes them to their screens
 * (every other unmapped key still lands on the stub).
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
        // falls back to "Wordle", never the lowercase key.
        val wordle = AppScreen.Wordle("Wordle")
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
    fun `boardFor routes the trails key to the real T4 board`() {
        // T4: trails has a real board. The registry lists it
        // available=true (flipped by Trails S3), so the menu shows it as
        // playable. Coming back from a hint/leaderboard only the key is
        // known, so the title falls back to "Trails", never the lowercase key.
        assertEquals(AppScreen.Trails("Trails"), boardFor(GAME_KEY_TRAILS, "Trails"))
        assertEquals(AppScreen.Trails("Trails"), boardFor(GAME_KEY_TRAILS))
        assertEquals(AppScreen.Menu, AppScreen.Trails("Trails").backTarget())
        assertEquals(AppScreen.Trails("Trails"), AppScreen.Hint(GAME_KEY_TRAILS).backTarget())
        assertEquals(
            AppScreen.Trails("Trails"),
            AppScreen.Leaderboard(GAME_KEY_TRAILS).backTarget(),
        )
    }

    @Test
    fun `the trails board and its hint are trails gameplay surfaces`() {
        assertTrue(AppScreen.Trails("Trails").isGameplay(GAME_KEY_TRAILS))
        assertTrue(AppScreen.Hint(GAME_KEY_TRAILS).isGameplay(GAME_KEY_TRAILS))
        // A trails surface never trips another game's clock/gate, and vice versa.
        assertFalse(AppScreen.Trails("Trails").isGameplay(GAME_KEY_CONNECTIONS))
        assertFalse(AppScreen.Trails("Trails").isGameplay(GAME_KEY_WORDLE))
        assertFalse(AppScreen.Connections.isGameplay(GAME_KEY_TRAILS))
        assertFalse(AppScreen.Wordle("Wordle").isGameplay(GAME_KEY_TRAILS))
        assertFalse(AppScreen.Hint(GAME_KEY_WORDLE).isGameplay(GAME_KEY_TRAILS))
        // The leaderboard is never a gameplay surface for any game.
        assertFalse(AppScreen.Leaderboard(GAME_KEY_TRAILS).isGameplay(GAME_KEY_TRAILS))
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
    fun `T5 trails end-flow routing returns to the trails board from hint and leaderboard`() {
        // The bulb (hint) and the "View Family Leaderboard" button / 3-second
        // auto-open (leaderboard) are game-aware: back lands on Trails.
        val board = AppScreen.Trails("Trails")
        assertEquals(board, AppScreen.Hint(GAME_KEY_TRAILS).backTarget())
        assertEquals(board, AppScreen.Leaderboard(GAME_KEY_TRAILS).backTarget())
        assertEquals(AppScreen.Menu, board.backTarget())
        assertFalse(AppScreen.Leaderboard(GAME_KEY_TRAILS).isGameplay(GAME_KEY_TRAILS))
    }

    @Test
    fun `boardFor routes the sudoku key to the real A3 board`() {
        // A3: Sudoku has a real board. The server registry lists it
        // available=true (flipped by the sudoku server polish card), so the
        // menu shows it as playable; coming back from a leaderboard only the
        // key is known, so the title falls back to "Sudoku", never the
        // lowercase key.
        assertEquals(AppScreen.Sudoku("Sudoku"), boardFor(GAME_KEY_SUDOKU, "Sudoku"))
        assertEquals(AppScreen.Sudoku("Sudoku"), boardFor(GAME_KEY_SUDOKU))
        assertEquals(AppScreen.Menu, AppScreen.Sudoku("Sudoku").backTarget())
        assertEquals(AppScreen.Sudoku("Sudoku"), AppScreen.Leaderboard(GAME_KEY_SUDOKU).backTarget())
    }

    @Test
    fun `the sudoku board is a gameplay surface for its own key only`() {
        assertTrue(AppScreen.Sudoku("Sudoku").isGameplay(GAME_KEY_SUDOKU))
        assertTrue(AppScreen.Hint(GAME_KEY_SUDOKU).isGameplay(GAME_KEY_SUDOKU))
        assertFalse(AppScreen.Sudoku("Sudoku").isGameplay(GAME_KEY_WORDLE))
        assertFalse(AppScreen.Trails("Trails").isGameplay(GAME_KEY_SUDOKU))
        assertFalse(AppScreen.Leaderboard(GAME_KEY_SUDOKU).isGameplay(GAME_KEY_SUDOKU))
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