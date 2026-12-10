package io.github.jamesgallagher.wordgames.ui

/**
 * State-based navigation (B1: no navigation library — the card asks for a
 * menu ↔ stub switch driven by simple state).
 */
sealed interface AppScreen {
    data object Menu : AppScreen

    /**
     * Placeholder for games whose board lands in a later stage (Connections is
     * Stage B2). [gameKey]/[gameName] come straight from the server registry,
     * so unknown keys still navigate without crashing (D13).
     */
    data class GameStub(val gameKey: String, val gameName: String) : AppScreen
}
