package io.github.jamesgallagher.wordgames.ui

/**
 * Registry key the server uses for Connections (D13). Routing rule (B2 card):
 * this key opens the real game screen; every other available key opens
 * [AppScreen.GameStub], and unavailable entries stay disabled in the menu.
 */
const val GAME_KEY_CONNECTIONS = "connections"

/**
 * State-based navigation (B1: no navigation library — the card asks for a
 * menu ↔ game switch driven by simple state).
 */
sealed interface AppScreen {
    data object Menu : AppScreen

    /** The real Connections board (Stage B2). */
    data object Connections : AppScreen

    /** The hint screen (Stage B3 / D9): artwork + 4 colour-reveal rows. */
    data object Hint : AppScreen

    /** Today's Family Leaderboard (D35); back returns to the puzzle. */
    data object Leaderboard : AppScreen

    /**
     * Placeholder for games whose board lands in a later stage (Wordle,
     * Strands, …). [gameKey]/[gameName] come straight from the server registry,
     * so unknown keys still navigate without crashing (D13).
     */
    data class GameStub(val gameKey: String, val gameName: String) : AppScreen
}

/**
 * Where the system Back button goes from this screen — the same place as its
 * on-screen back arrow: Hint or the leaderboard → the board, the board or a
 * stub → the menu.
 * Null on the menu, so Back there leaves the app as usual.
 */
fun AppScreen.backTarget(): AppScreen? = when (this) {
    AppScreen.Menu -> null
    AppScreen.Connections -> AppScreen.Menu
    AppScreen.Hint -> AppScreen.Connections
    AppScreen.Leaderboard -> AppScreen.Connections
    is AppScreen.GameStub -> AppScreen.Menu
}
