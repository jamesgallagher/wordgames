package io.github.jamesgallagher.wordgames.ui

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_STRANDS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE

/**
 * State-based navigation: no navigation library, just the current screen.
 *
 * Hint and leaderboard screens carry the game key they belong to, so Back
 * returns to that game's board ([boardFor]). The registry key constants live
 * in [io.github.jamesgallagher.wordgames.domain].
 */
sealed interface AppScreen {
    data object Menu : AppScreen

    data object Connections : AppScreen

    /**
     * The boards below carry the registry name for their title. Coming back
     * from a hint or leaderboard only the key is known, so they fall back to
     * their own name.
     */
    data class Wordle(val gameName: String = "Wordle") : AppScreen

    data class Strands(val gameName: String = "Strands") : AppScreen

    data class Sudoku(val gameName: String = "Sudoku") : AppScreen

    /** The hint screen for [gameKey]'s board. */
    data class Hint(val gameKey: String) : AppScreen

    /** Today's Family Leaderboard for [gameKey] (D35). */
    data class Leaderboard(val gameKey: String) : AppScreen

    /**
     * Placeholder for registry games the app has no board for yet, so an
     * unknown key still navigates without crashing (D13).
     */
    data class GameStub(val gameKey: String, val gameName: String) : AppScreen
}

/**
 * The board a game opens to, and the screen its hint/leaderboard returns to.
 * Every key without a real board lands on [AppScreen.GameStub]. [gameName] is
 * the registry name for the title; when only the key is known the real boards
 * use their own name and a stub shows the key.
 */
fun boardFor(gameKey: String, gameName: String? = null): AppScreen = when (gameKey) {
    GAME_KEY_CONNECTIONS -> AppScreen.Connections
    GAME_KEY_WORDLE -> gameName?.let { AppScreen.Wordle(it) } ?: AppScreen.Wordle()
    GAME_KEY_STRANDS -> gameName?.let { AppScreen.Strands(it) } ?: AppScreen.Strands()
    GAME_KEY_SUDOKU -> gameName?.let { AppScreen.Sudoku(it) } ?: AppScreen.Sudoku()
    else -> AppScreen.GameStub(gameKey, gameName ?: gameKey)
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
    is AppScreen.Strands -> AppScreen.Menu
    is AppScreen.Sudoku -> AppScreen.Menu
    is AppScreen.Hint -> boardFor(gameKey)
    is AppScreen.Leaderboard -> boardFor(gameKey)
    is AppScreen.GameStub -> AppScreen.Menu
}

/**
 * True when this screen is a gameplay surface for [gameKey] — that game's
 * board or its hint. MainActivity uses it for the play clock (D35) and to
 * hold back an update offer while a game is on screen.
 */
fun AppScreen.isGameplay(gameKey: String): Boolean = when (this) {
    is AppScreen.Hint -> this.gameKey == gameKey
    AppScreen.Connections -> gameKey == GAME_KEY_CONNECTIONS
    is AppScreen.Wordle -> gameKey == GAME_KEY_WORDLE
    is AppScreen.Strands -> gameKey == GAME_KEY_STRANDS
    is AppScreen.Sudoku -> gameKey == GAME_KEY_SUDOKU
    else -> false
}

/** The screen as plain strings, so it survives rotation and a light/dark switch. */
fun AppScreen.toSaved(): List<String> = when (this) {
    AppScreen.Menu -> listOf("menu")
    AppScreen.Connections -> listOf("connections")
    is AppScreen.Wordle -> listOf("wordle", gameName)
    is AppScreen.Strands -> listOf("strands", gameName)
    is AppScreen.Sudoku -> listOf("sudoku", gameName)
    is AppScreen.Hint -> listOf("hint", gameKey)
    is AppScreen.Leaderboard -> listOf("leaderboard", gameKey)
    is AppScreen.GameStub -> listOf("stub", gameKey, gameName)
}

/** The inverse of [toSaved]; anything unreadable falls back to the menu. */
fun appScreenFromSaved(saved: List<String>): AppScreen {
    fun arg(index: Int) = saved.getOrNull(index)
    return when (saved.firstOrNull()) {
        "connections" -> AppScreen.Connections
        "wordle" -> arg(1)?.let { AppScreen.Wordle(it) }
        "strands" -> arg(1)?.let { AppScreen.Strands(it) }
        "sudoku" -> arg(1)?.let { AppScreen.Sudoku(it) }
        "hint" -> arg(1)?.let { AppScreen.Hint(it) }
        "leaderboard" -> arg(1)?.let { AppScreen.Leaderboard(it) }
        "stub" -> arg(1)?.let { key -> AppScreen.GameStub(key, arg(2) ?: key) }
        else -> null
    } ?: AppScreen.Menu
}

/** Keeps the current screen across activity re-creation (rotation, dark mode). */
val AppScreenSaver: Saver<AppScreen, Any> = listSaver(
    save = { it.toSaved() },
    restore = { appScreenFromSaved(it) },
)
