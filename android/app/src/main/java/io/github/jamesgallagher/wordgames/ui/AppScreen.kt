package io.github.jamesgallagher.wordgames.ui

import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS

/**
 * State-based navigation (B1: no navigation library — the card asks for a
 * menu ↔ game switch driven by simple state).
 *
 * W2 generalises the hint and leaderboard screens so they **carry the game key**
 * they belong to and return to that game's board (they were hard-wired to
 * [AppScreen.Connections]). [boardFor] maps a game key to its board screen, so
 * W4 can plug a real Wordle screen in without re-architecting the routing. The
 * registry key constant lives in [io.github.jamesgallagher.wordgames.domain]
 * (one source of truth shared with the data layer).
 */
sealed interface AppScreen {
    data object Menu : AppScreen

    /** The real Connections board (Stage B2). */
    data object Connections : AppScreen

    /**
     * The hint screen for [gameKey]'s board (Stage B3 / D9; W2: game-aware).
     * [gameKey] is the registry key of the game the hint belongs to, so back
     * returns to the right board and W4's Wordle hint can reuse the structure.
     */
    data class Hint(val gameKey: String) : AppScreen

    /**
     * Today's Family Leaderboard for [gameKey] (D35; W2: game-aware). Back
     * returns to [gameKey]'s board.
     */
    data class Leaderboard(val gameKey: String) : AppScreen

    /**
     * Placeholder for games whose board lands in a later stage (Wordle until
     * W4, Strands, …). [gameKey]/[gameName] come straight from the server
     * registry, so unknown keys still navigate without crashing (D13).
     */
    data class GameStub(val gameKey: String, val gameName: String) : AppScreen
}

/**
 * The board screen a game opens to — and the screen its hint/leaderboard
 * returns to (W2 routing rule). Connections has a real board; every other key,
 * including `wordle` until W4 lands its real screen, lands on [AppScreen.GameStub].
 *
 * [gameName] is the registry name for the stub title; when the caller only knows
 * the key (coming back from a hint/leaderboard), the key itself is the fallback
 * title. **W4 changes only the `wordle` branch here** to route to the real Wordle
 * screen — the single place routing changes, so game-aware hint/leaderboard need
 * no re-architecting.
 */
fun boardFor(gameKey: String, gameName: String = gameKey): AppScreen = when (gameKey) {
    GAME_KEY_CONNECTIONS -> AppScreen.Connections
    else -> AppScreen.GameStub(gameKey, gameName)
}

/**
 * Where the system Back button goes from this screen — the same place as its
 * on-screen back arrow: Hint or the leaderboard → that game's board, the board
 * or a stub → the menu. Null on the menu, so Back there leaves the app as usual.
 */
fun AppScreen.backTarget(): AppScreen? = when (this) {
    AppScreen.Menu -> null
    AppScreen.Connections -> AppScreen.Menu
    is AppScreen.Hint -> boardFor(gameKey)
    is AppScreen.Leaderboard -> boardFor(gameKey)
    is AppScreen.GameStub -> AppScreen.Menu
}

/**
 * True when this screen is a **Connections gameplay surface** — the Connections
 * board or the Connections hint (W2: keyed on the game, so a future Wordle hint
 * never toggles the Connections play clock or the update-deferral gate). Used by
 * MainActivity for the play clock (D35) and the rule-6 update-deferral gate.
 */
fun AppScreen.isConnectionsGameplay(): Boolean =
    this == AppScreen.Connections || (this is AppScreen.Hint && gameKey == GAME_KEY_CONNECTIONS)