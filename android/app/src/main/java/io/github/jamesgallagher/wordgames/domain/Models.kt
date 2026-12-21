package io.github.jamesgallagher.wordgames.domain

import io.github.jamesgallagher.wordgames.domain.game.SudokuPuzzle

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
    val sourceId: Int?,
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

/** One colour's reveal word; ``word == null`` means the source has not published it. */
data class HintEntry(
    val colourIndex: Int,
    val word: String?,
)

/**
 * A Wordle puzzle (``GET /api/wordle/today`` or ``GET /api/wordle/{date}``;
 * W1b server / W2 app foundation). The [solution] is exposed UPPERCASE for
 * client-side guess validation — the same trust model as the Connections
 * categories (the app holds the puzzle either way). The W3 engine keys guess
 * correctness off [solution]; [puzzleNumber] and [sourceId] identify the puzzle.
 */
data class WordlePuzzle(
    val date: String,
    val puzzleNumber: Int,
    val editor: String?,
    /** UPPERCASE solution word (server contract). */
    val solution: String,
    val sourceId: Int?,
)

/**
 * A day's Wordle hints + spoiler + artwork (``GET /api/wordle/{date}/hint``;
 * W5 hint screen). [hints] are the review's clue/answer reveals in document
 * order; [spoiler] is the final word + its definition text; [imageUrl] is
 * ``null`` when the server has no artwork for the date — the UI hides the
 * artwork block then (never a crash).
 */
data class WordleHint(
    val date: String,
    val hints: List<WordleHintEntry>,
    val spoiler: WordleSpoiler,
    /** Artwork URL, or null when there is no artwork (hide the block). */
    val imageUrl: String?,
)

/** One clue/answer reveal pair, in the review's document order. */
data class WordleHintEntry(
    val clue: String,
    val answer: String,
)

/** The final reveal: the solution [word] plus its definition [text]. */
data class WordleSpoiler(
    val word: String,
    val text: String,
)

/**
 * A day's Strands lightbulb hints + artwork (``GET /api/strands/{date}/hint``;
 * T2 app foundation, hint screen lands in T5). [hints] are the four rows
 * gentle → strong in the server's document order (plan §8.3); [imageUrl] is
 * ``null`` when the server has no artwork for the date — the UI hides the
 * artwork block then (never a crash), exactly like [WordleHint.imageUrl].
 */
data class StrandsHint(
    val date: String,
    /** The four lightbulb rows, gentle → strong, in the server's order. */
    val hints: List<StrandsHintEntry>,
    /** Artwork URL, or null when there is no artwork (hide the block). */
    val imageUrl: String?,
)

/** One lightbulb hint row: a label ("Word lengths") and its reveal text. */
data class StrandsHintEntry(
    val label: String,
    val answer: String,
)

/**
 * The latest published release (``GET /api/app/version``; Stage B4 / D17).
 * ``versionCode`` is what the launch update check compares against
 * [io.github.jamesgallagher.wordgames.BuildConfig.VERSION_CODE]; ``sha256``
 * and ``sizeBytes`` verify the downloaded APK before installing it.
 */
data class ReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val file: String,
    val sha256: String,
    val sizeBytes: Long,
)

/**
 * One day's Sudoku puzzles (``GET /api/sudoku/today`` / ``GET /api/sudoku/{date}``;
 * plan §4.3, card A1). The server serves all three difficulties in one payload
 * so the app can run the day offline (D7) and check/reveal/hint locally — the
 * solution and the reveal order ship to the client (the spoiler gate is
 * UI-level, D47). [difficultyOptions] is the server's list (easy, medium,
 * hard — the difficulty picker's source); [puzzles] is keyed by difficulty and
 * maps onto the ENGINE's play shape ([SudokuPuzzle], A2) — the engine is the
 * consumer of the board, so there is no second domain shape (mirrors the
 * Strands puzzle mapping).
 */
data class SudokuDay(
    val date: String,
    /** The difficulties the server serves, in the server's order. */
    val difficultyOptions: List<String>,
    /** One puzzle per difficulty the server served, keyed by difficulty. */
    val puzzles: Map<String, SudokuPuzzle>,
)
