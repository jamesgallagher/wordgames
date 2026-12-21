package io.github.jamesgallagher.wordgames.domain

/**
 * The server registry's game keys (D13). These are the canonical keys the
 * leaderboard `game` field (W1b server contract / W2) and the artwork-cache
 * filename prefix (W2) key off, so the data layer and the navigation share one
 * source of truth instead of repeating string literals.
 *
 * The registry is server-driven: a key the app has never heard of still
 * navigates (see [io.github.jamesgallagher.wordgames.ui.boardFor]) — these two
 * constants are only the games the app has game-specific plumbing for.
 */

/** Connections — the shipped game (Stages B2/B3); the leaderboard default. */
const val GAME_KEY_CONNECTIONS: String = "connections"

/** Wordle — the second game (W1b server, W2 app foundation). */
const val GAME_KEY_WORDLE: String = "wordle"

/**
 * Strands — the third game (D42/D43 server; T2 app foundation;
 * research/strands-plan.md, research/strands-research.md). The app
 * screens shipped (T4/T5) and the server registry lists it `available: true`
 * (flipped by the S3 server card), so the menu shows it as playable; the key
 * routes to the real T4 board through
 * [io.github.jamesgallagher.wordgames.ui.boardFor].
 */
const val GAME_KEY_STRANDS: String = "strands"

/**
 * Sudoku — the fourth game (sudoku-plan.md §0). Its day carries three
 * puzzles (easy/medium/hard). The server registry lists it `available: true`
 * (flipped by the sudoku server polish card), so the menu shows it as
 * playable; the key routes to the real A3 board through
 * [io.github.jamesgallagher.wordgames.ui.boardFor].
 */
const val GAME_KEY_SUDOKU: String = "sudoku"