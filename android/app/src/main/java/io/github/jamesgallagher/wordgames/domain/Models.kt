package io.github.jamesgallagher.wordgames.domain

/**
 * Domain models the UI and repositories work with. Deliberately separate from
 * the wire DTOs so the server-driven registry (D13) can evolve without the
 * UI caring, and so cached payloads round-trip through the same mapping.
 */

/** One entry of the server's game registry (``GET /api/games``). */
data class Game(
    val key: String,
    val name: String,
    val description: String,
    val available: Boolean,
    val puzzleEndpoint: String?,
    val hintEndpoint: String?,
)

/** A Connections puzzle (``GET /api/puzzle/today`` or ``GET /api/puzzle/{date}``). */
data class Puzzle(
    val date: String,
    val nytId: Int?,
    val editor: String?,
    /** Categories ordered by colour index (0=Yellow … 3=Purple, D5). */
    val categories: List<Category>,
)

data class Category(
    val colourIndex: Int,
    val title: String,
    /** Words ordered by board position. */
    val words: List<Word>,
)

data class Word(
    val content: String,
    val boardPosition: Int,
)

/** A day's hint reveal words + artwork (``GET /api/hint/{date}``); UI is Stage B3. */
data class Hint(
    val date: String,
    val hints: List<HintEntry>,
    val imageUrl: String?,
)

/** One colour's reveal word; ``word == null`` means NYT has not published it. */
data class HintEntry(
    val colourIndex: Int,
    val word: String?,
)
