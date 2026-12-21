package io.github.jamesgallagher.wordgames.data.remote.dto

import io.github.jamesgallagher.wordgames.domain.Category
import io.github.jamesgallagher.wordgames.domain.Game
import io.github.jamesgallagher.wordgames.domain.Hint
import io.github.jamesgallagher.wordgames.domain.HintEntry
import io.github.jamesgallagher.wordgames.domain.Puzzle
import io.github.jamesgallagher.wordgames.domain.ReleaseInfo
import io.github.jamesgallagher.wordgames.domain.SudokuDay
import io.github.jamesgallagher.wordgames.domain.StrandsHint
import io.github.jamesgallagher.wordgames.domain.StrandsHintEntry
import io.github.jamesgallagher.wordgames.domain.Word
import io.github.jamesgallagher.wordgames.domain.WordleHint
import io.github.jamesgallagher.wordgames.domain.WordleHintEntry
import io.github.jamesgallagher.wordgames.domain.WordlePuzzle
import io.github.jamesgallagher.wordgames.domain.WordleSpoiler
import io.github.jamesgallagher.wordgames.domain.game.Cell
import io.github.jamesgallagher.wordgames.domain.game.SudokuPuzzle
import io.github.jamesgallagher.wordgames.domain.game.StrandsAnswer
import io.github.jamesgallagher.wordgames.domain.game.StrandsPuzzle
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire DTOs for the public API (server/app/api.py). ``ignoreUnknownKeys`` in
 * [io.github.jamesgallagher.wordgames.data.WordGamesJson] means fields the app
 * does not know about — new registry entries, new endpoint keys — never crash
 * parsing (decision D13: server-driven registry).
 */

@Serializable
data class GamesResponse(
    @SerialName("registry_version") val registryVersion: Int = 0,
    val games: List<GameResponse> = emptyList(),
    /** Hour the puzzle day starts (the server's SCRAPE_HOUR, D35); null on older servers. */
    @SerialName("day_roll_hour") val dayRollHour: Int? = null,
)

/** ``GET /api/leaderboard/today`` and the ``POST`` reply (D35). */
@Serializable
data class LeaderboardResponse(
    val date: String,
    val title: String = "Family Leaderboard",
    val entries: List<LeaderboardEntryResponse> = emptyList(),
)

@Serializable
data class LeaderboardEntryResponse(
    val rank: Int,
    val name: String,
    val stars: Int,
    val solved: Boolean,
    val seconds: Int,
    /**
     * The Sudoku difficulty this entry was played on (S2 server: easy/medium/
     * hard); null for every non-Sudoku board row. The board renders a tag only
     * when it is present (A4).
     */
    val difficulty: String? = null,
    @SerialName("is_you") val isYou: Boolean = false,
)

/** A finished game sent to ``POST /api/leaderboard/{date}``. */
@Serializable
data class LeaderboardSubmitRequest(
    @SerialName("player_id") val playerId: String,
    val name: String,
    val stars: Int,
    val solved: Boolean,
    val seconds: Int,
    /**
     * Which board the result lands on (W1b server / W2). Absent → the server
     * defaults to ``connections`` (the deployed 0.2.0 app sends no ``game`` and
     * must keep working); Wordle sends ``"wordle"``, Strands ``"strands"`` (T5)
     * and Sudoku ``"sudoku"`` (A4). An unknown key is a 422.
     */
    val game: String? = null,
    /**
     * The Sudoku difficulty the result was played on (S2 server contract, A4):
     * a ``sudoku`` result MUST carry ``easy``/``medium``/``hard`` (each
     * completed difficulty is its own board entry) and every other game must
     * NOT send one — a null stays absent on the wire (encodeDefaults=false),
     * so the shipped Connections/Wordle/Strands requests are byte-identical.
     */
    val difficulty: String? = null,
)

@Serializable
data class GameResponse(
    val key: String,
    val name: String,
    val description: String = "",
    val available: Boolean = true,
    val endpoints: EndpointsResponse? = null,
)

@Serializable
data class EndpointsResponse(
    val puzzle: String? = null,
    val hint: String? = null,
)

@Serializable
data class PuzzleResponse(
    val date: String,
    @SerialName("source_id") val sourceId: Int? = null,
    val editor: String? = null,
    val categories: List<CategoryResponse> = emptyList(),
)

@Serializable
data class CategoryResponse(
    @SerialName("colour_index") val colourIndex: Int,
    val title: String,
    val words: List<WordResponse> = emptyList(),
)

@Serializable
data class WordResponse(
    val content: String,
    @SerialName("board_position") val boardPosition: Int,
)

@Serializable
data class HintResponse(
    val date: String,
    val hints: List<HintEntryResponse> = emptyList(),
    @SerialName("image_url") val imageUrl: String? = null,
)

@Serializable
data class HintEntryResponse(
    @SerialName("colour_index") val colourIndex: Int,
    val word: String? = null,
)

/**
 * A Wordle puzzle payload (``GET /api/wordle/today`` / ``GET /api/wordle/{date}``;
 * W1b server). Defensive defaults mirror [PuzzleResponse]: only ``date`` is
 * required, so a payload missing an optional field never crashes parsing
 * (``ignoreUnknownKeys`` + ``coerceInputValues`` in [WordGamesJson]).
 */
@Serializable
data class WordlePuzzleResponse(
    val date: String,
    @SerialName("puzzle_number") val puzzleNumber: Int = 0,
    val editor: String? = null,
    /** UPPERCASE solution (server contract); "" only if the server omits it. */
    val solution: String = "",
    @SerialName("source_id") val sourceId: Int? = null,
)

/**
 * A Wordle hint payload (``GET /api/wordle/{date}/hint``; W1b server).
 * [imageUrl] is ``/api/wordle/{date}/image`` or null (no artwork → hide it).
 */
@Serializable
data class WordleHintResponse(
    val date: String,
    val hints: List<WordleHintEntryResponse> = emptyList(),
    val spoiler: WordleSpoilerResponse? = null,
    @SerialName("image_url") val imageUrl: String? = null,
)

/** One clue/answer reveal pair (W1b server: the Wordle Review reveal blocks). */
@Serializable
data class WordleHintEntryResponse(
    val clue: String = "",
    val answer: String = "",
)

/** The final reveal: solution word + its definition text (W1b server). */
@Serializable
data class WordleSpoilerResponse(
    val word: String = "",
    val text: String = "",
)

/**
 * A Strands puzzle payload (``GET /api/strands/today`` / ``GET /api/strands/{date}``;
 * T1d server, plan §4). Defensive defaults mirror [WordlePuzzleResponse]: only
 * ``date`` is required, so a payload missing an optional field never crashes
 * parsing (``ignoreUnknownKeys`` + ``coerceInputValues`` in [WordGamesJson]).
 * The board ships every answer with its exact cell path, so the app never
 * searches for answers itself; [validWords] is every word that counts (the app
 * needs no dictionary of its own).
 */
@Serializable
data class StrandsPuzzleResponse(
    val date: String,
    /** Puzzle #1, #2, …; 0 only if the server omits it. */
    val number: Int = 0,
    val clue: String = "",
    /** 8 strings of 6 upper-case letters, top row first. */
    val rows: List<String> = emptyList(),
    /** The crossing word; null only if the server omits it. */
    val crossing: StrandsAnswerResponse? = null,
    /** Theme words, shortest first — the earned-hint order (plan §2.3). */
    val themes: List<StrandsAnswerResponse> = emptyList(),
    @SerialName("valid_words") val validWords: List<String> = emptyList(),
    /** "Puzzle by …" credit, or null (privacy: real names stay in the DB). */
    val author: String? = null,
)

/**
 * One hidden answer and its cell path. [cells] are ``[row, col]`` pairs, row 0
 * at the top, in spelling order. [display] (with spaces, e.g. "RAINY DAY") is
 * carried by the crossing word only — themes omit it.
 */
@Serializable
data class StrandsAnswerResponse(
    val word: String = "",
    val display: String? = null,
    val cells: List<List<Int>> = emptyList(),
)

/**
 * A Strands hint payload (``GET /api/strands/{date}/hint``; T1d server, plan
 * §8.3) — the same shape as the Wordle hint payload minus the spoiler, so the
 * lightbulb screen (T5) can reuse its rendering. [imageUrl] is the Sidekick
 * artwork URL or null (no artwork → hide it; the server answers null until
 * S2/S3 wire the artwork download, D43).
 */
@Serializable
data class StrandsHintResponse(
    val date: String,
    /** The four rows gentle → strong, in the server's document order. */
    val hints: List<StrandsHintEntryResponse> = emptyList(),
    @SerialName("image_url") val imageUrl: String? = null,
)

/** One lightbulb hint row: a label ("Word lengths") and its reveal text. */
@Serializable
data class StrandsHintEntryResponse(
    val label: String = "",
    val answer: String = "",
)

/**
 * A day's Sudoku payload (``GET /api/sudoku/today`` / ``GET /api/sudoku/{date}``;
 * S1 server, plan §4.3). All three difficulties ship together in one payload,
 * so the app can run the day offline (D7) and check/reveal/hint locally — the
 * solution and the reveal order are served to the client (plan §4.3's design
 * note; the spoiler gate is UI-level, D47). Defensive defaults mirror
 * [StrandsPuzzleResponse]: only ``date`` is required, so a payload missing an
 * optional field never crashes parsing. [dayRollHour] is the server's
 * ``SCRAPE_HOUR`` (D35), reported like the registry's.
 */
@Serializable
data class SudokuResponse(
    val date: String,
    /** The difficulties the server serves, in the server's order (easy, medium, hard). */
    @SerialName("difficulty_options") val difficultyOptions: List<String> = emptyList(),
    /** One puzzle per difficulty the server served, keyed by difficulty. */
    val puzzles: Map<String, SudokuPuzzleResponse> = emptyMap(),
    /** Hour the puzzle day starts (D35); null when the payload omits it. */
    @SerialName("day_roll_hour") val dayRollHour: Int? = null,
)

/**
 * One difficulty's Sudoku puzzle (plan §4.3). [givens]/[solution] are the 81
 * board digits (row-major, 0 = blank given); [hints] is the source's reveal order —
 * an ordered permutation of every blank-cell index (plan §1), stored so the
 * in-app hint reveals cells in the source's exact order (D11 parallel); [sourceId]/
 * [version] are the source puzzle identity.
 */
@Serializable
data class SudokuPuzzleResponse(
    /** 81 digits, row-major; 0 = blank, otherwise a fixed given. */
    val givens: List<Int> = emptyList(),
    /** 81 digits — the unique solution; givens equal the solution at their cells. */
    val solution: List<Int> = emptyList(),
    /** the source's reveal order: ordered permutation of the blank-cell indices. */
    val hints: List<Int> = emptyList(),
    @SerialName("source_id") val sourceId: Int? = null,
    /** source correction version (0 when the payload omits it). */
    val version: Int = 0,
)

/**
 * Latest release manifest (``GET /api/app/version``). The server answers 404
 * until a release is published — the launch update check treats that as
 * "no release yet" and skips silently (Stage B4 / D17).
 */
@Serializable
data class VersionResponse(
    @SerialName("version_code") val versionCode: Int,
    @SerialName("version_name") val versionName: String,
    val file: String,
    val sha256: String,
    @SerialName("size_bytes") val sizeBytes: Long,
)

// ---------------------------------------------------------------------------
// DTO → domain mapping (defensive ordering: colour index, then board position)
// ---------------------------------------------------------------------------

fun GameResponse.toDomain(): Game = Game(
    key = key,
    name = name,
    description = description,
    available = available,
    puzzleEndpoint = endpoints?.puzzle,
    hintEndpoint = endpoints?.hint,
)

fun GamesResponse.toDomain(): List<Game> = games.map { it.toDomain() }

fun PuzzleResponse.toDomain(): Puzzle = Puzzle(
    date = date,
    sourceId = sourceId,
    editor = editor,
    categories = categories
        .sortedBy { it.colourIndex }
        .map { it.toDomain() },
)

fun CategoryResponse.toDomain(): Category = Category(
    colourIndex = colourIndex,
    title = title,
    words = words.sortedBy { it.boardPosition }.map { it.toDomain() },
)

fun WordResponse.toDomain(): Word = Word(
    content = content,
    boardPosition = boardPosition,
)

fun HintResponse.toDomain(): Hint = Hint(
    date = date,
    hints = hints
        .sortedBy { it.colourIndex }
        .map { it.toDomain() },
    imageUrl = imageUrl,
)

fun HintEntryResponse.toDomain(): HintEntry = HintEntry(
    colourIndex = colourIndex,
    word = word,
)

fun VersionResponse.toDomain(): ReleaseInfo = ReleaseInfo(
    versionCode = versionCode,
    versionName = versionName,
    file = file,
    sha256 = sha256,
    sizeBytes = sizeBytes,
)

// ---------------------------------------------------------------------------
// Wordle DTO → domain mapping (W2). Hints keep the server's document order
// (no re-sorting — the review's clues are already in reveal order); a missing
// spoiler degrades to an empty one rather than crashing (defensive style).
// ---------------------------------------------------------------------------

fun WordlePuzzleResponse.toDomain(): WordlePuzzle = WordlePuzzle(
    date = date,
    puzzleNumber = puzzleNumber,
    editor = editor,
    solution = solution,
    sourceId = sourceId,
)

fun WordleHintResponse.toDomain(): WordleHint = WordleHint(
    date = date,
    hints = hints.map { it.toDomain() },
    spoiler = spoiler?.toDomain() ?: WordleSpoiler(word = "", text = ""),
    imageUrl = imageUrl,
)

fun WordleHintEntryResponse.toDomain(): WordleHintEntry = WordleHintEntry(
    clue = clue,
    answer = answer,
)

fun WordleSpoilerResponse.toDomain(): WordleSpoiler = WordleSpoiler(
    word = word,
    text = text,
)

// ---------------------------------------------------------------------------
// Strands DTO → domain mapping (T2). The puzzle maps onto the ENGINE's domain
// types (StrandsPuzzle / StrandsAnswer / Cell in domain/game) — the engine is
// the consumer of the board, so there is no second domain shape to translate
// into. Malformed cell pairs ([row, col] with the wrong arity, or outside the
// served board) are dropped rather than crashing the parse (graceful
// degradation, mirrors the state codecs); themes keep the server's order —
// it is the earned-hint order.
// ---------------------------------------------------------------------------

/**
 * Wire ``[row, col]`` pairs → engine cells. A pair with the wrong arity, or
 * one outside the served board (beyond ``rows.size`` × ``rows[0].length``),
 * is dropped: an out-of-range cell would throw at [StrandsPuzzle.letter] when
 * the board renders it (T4). Validated against the same bounds the engine's
 * [StrandsPuzzle.inBounds] uses, so a mapped puzzle can never carry a cell
 * the engine would reject.
 */
private fun List<List<Int>>.toCells(rows: List<String>): List<Cell> {
    val maxRow = rows.size
    val maxCol = rows.firstOrNull()?.length ?: 0
    return mapNotNull { pair ->
        if (pair.size == 2) {
            Cell(pair[0], pair[1]).takeIf { it.row in 0 until maxRow && it.col in 0 until maxCol }
        } else {
            null
        }
    }
}

fun StrandsPuzzleResponse.toDomain(): StrandsPuzzle = StrandsPuzzle(
    date = date,
    number = number,
    clue = clue,
    rows = rows,
    crossing = StrandsAnswer(
        word = crossing?.word ?: "",
        cells = crossing?.let { it.cells.toCells(rows) } ?: emptyList(),
    ),
    // The crossing word as shown (with spaces); absent → the letters-only word.
    crossingDisplay = crossing?.display ?: crossing?.word ?: "",
    themes = themes.map { StrandsAnswer(it.word, it.cells.toCells(rows)) },
    validWords = validWords.toSet(),
    author = author,
)

fun StrandsHintResponse.toDomain(): StrandsHint = StrandsHint(
    date = date,
    // Rows keep the server's document order (gentle → strong).
    hints = hints.map { StrandsHintEntry(label = it.label, answer = it.answer) },
    imageUrl = imageUrl,
)

fun StrandsHintEntryResponse.toDomain(): StrandsHintEntry = StrandsHintEntry(
    label = label,
    answer = answer,
)

// ---------------------------------------------------------------------------
// Sudoku DTO → domain mapping (A1). The day maps onto [SudokuDay], and each
// puzzle onto the ENGINE's domain type (SudokuPuzzle in domain/game) — the
// engine is the consumer of the board, so there is no second domain shape to
// translate into (mirrors the Strands mapping above). The source identity
// (source_id/version) rides along in the cache rows, not the engine shape.
// ---------------------------------------------------------------------------

fun SudokuResponse.toDomain(): SudokuDay = SudokuDay(
    date = date,
    difficultyOptions = difficultyOptions,
    puzzles = puzzles.mapValues { (difficulty, puzzle) ->
        SudokuPuzzle(
            date = date,
            difficulty = difficulty,
            givens = puzzle.givens,
            solution = puzzle.solution,
            hints = puzzle.hints,
        )
    },
)
