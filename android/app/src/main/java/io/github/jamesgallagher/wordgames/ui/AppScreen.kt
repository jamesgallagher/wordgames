package io.github.jamesgallagher.wordgames.ui

import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_TRAILS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE

/**
 * State-based navigation (B1: no navigation library — the card asks for a
 * menu ↔ game switch driven by simple state).
 *
 * W2 generalised the hint and leaderboard screens so they **carry the game key**
 * they belong to and return to that game's board (they were hard-wired to
 * [AppScreen.Connections]). [boardFor] maps a game key to its board screen, so
 * W4 plugged the real Wordle screen in without re-architecting the routing. The
 * registry key constants live in [io.github.jamesgallagher.wordgames.domain]
 * (one source of truth shared with the data layer).
 */
sealed interface AppScreen {
    data object Menu : AppScreen

    /** The real Connections board (Stage B2). */
    data object Connections : AppScreen

    /**
     * The real Wordle board (W4). [gameName] is the registry name for the
     * TopAppBar title; coming back from a hint/leaderboard only the key is
     * known, so it falls back to the key itself (the same convention
     * [GameStub] follows).
     */
    data class Wordle(val gameName: String = "Wordle") : AppScreen

    /**
     * The real Trails board (T4). [gameName] is the registry name for the
     * TopAppBar title; coming back from a hint/leaderboard only the key is
     * known, so it falls back to the key itself (the same convention
     * [Wordle] follows). The menu still shows "Coming soon" until S3 flips
     * `available: True` — this screen is reachable through [boardFor] only.
     */
    data class Trails(val gameName: String = "Trails") : AppScreen

    /**
     * The hint screen for [gameKey]'s board (Stage B3 / D9; W2: game-aware).
     * [gameKey] is the registry key of the game the hint belongs to, so back
     * returns to the right board and the hint screen itself is dispatched by
     * key (W4: Connections → [io.github.jamesgallagher.wordgames.ui.hint.HintScreen],
     * Wordle → WordleHintScreen).
     */
    data class Hint(val gameKey: String) : AppScreen

    /**
     * Today's Family Leaderboard for [gameKey] (D35; W2: game-aware). Back
     * returns to [gameKey]'s board.
     */
    data class Leaderboard(val gameKey: String) : AppScreen

    /**
     * Placeholder for games whose board lands in a later stage (unknown keys).
     * [gameKey]/[gameName] come straight from the server registry, so unknown
     * keys still navigate without crashing (D13). Connections (B2), Wordle
     * (W4) and Trails (T4) have real boards and no longer route here.
     */
    data class GameStub(val gameKey: String, val gameName: String) : AppScreen
}

/**
 * The board screen a game opens to — and the screen its hint/leaderboard
 * returns to (W2 routing rule). Connections (B2), Wordle (W4) and Trails (T4)
 * have real boards; every other key, including future games, lands on
 * [AppScreen.GameStub].
 *
 * [gameName] is the registry name for the board title; when the caller only
 * knows the key (coming back from a hint/leaderboard), the key itself is the
 * fallback title. **W4 changed only the `wordle` branch here** — the single
 * place routing changed — so game-aware hint/leaderboard needed no
 * re-architecting; T4 likewise changed only the `trails` branch.
 */
fun boardFor(gameKey: String, gameName: String = gameKey): AppScreen = when (gameKey) {
    GAME_KEY_CONNECTIONS -> AppScreen.Connections
    GAME_KEY_WORDLE -> AppScreen.Wordle(gameName)
    // T4: Trails has its real board. The registry still lists it
    // available=false (menu: "Coming soon") until S3 flips the flag; the
    // board itself is gated like every other gameplay surface below.
    GAME_KEY_TRAILS -> AppScreen.Trails(gameName)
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
    is AppScreen.Wordle -> AppScreen.Menu
    is AppScreen.Trails -> AppScreen.Menu
    is AppScreen.Hint -> boardFor(gameKey)
    is AppScreen.Leaderboard -> boardFor(gameKey)
    is AppScreen.GameStub -> AppScreen.Menu
}

/**
 * True when this screen is a **gameplay surface for [gameKey]** — that game's
 * board or its hint (W4: generalised from the Connections-only
 * `isConnectionsGameplay`, keyed on the game, so a Wordle surface never runs
 * the Connections play clock or the update-deferral gate, and vice versa).
 * Used by MainActivity for the play clock (D35) and the rule-6
 * update-deferral gate (any gameplay surface defers a late update offer).
 */
fun AppScreen.isGameplay(gameKey: String): Boolean = when (this) {
    is AppScreen.Hint -> this.gameKey == gameKey
    AppScreen.Connections -> gameKey == GAME_KEY_CONNECTIONS
    is AppScreen.Wordle -> gameKey == GAME_KEY_WORDLE
    is AppScreen.Trails -> gameKey == GAME_KEY_TRAILS
    else -> false
}