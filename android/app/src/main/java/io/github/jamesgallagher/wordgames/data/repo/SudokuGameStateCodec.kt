package io.github.jamesgallagher.wordgames.data.repo

import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import io.github.jamesgallagher.wordgames.domain.game.SudokuGameState
import io.github.jamesgallagher.wordgames.domain.game.SudokuPuzzle
import io.github.jamesgallagher.wordgames.domain.game.SudokuUndoStep
import kotlinx.serialization.Serializable

/**
 * D30 persisted in-progress **Sudoku** game state (card A1): one row per
 * (Melbourne date, difficulty) in the `sudoku_game_state` Room table — a
 * Sudoku day carries three puzzles (plan §4.3), so each difficulty has its own
 * in-progress game. The Sudoku mirror of [SavedGameState] /
 * [SavedWordleGameState] / [SavedStrandsGameState], with the same repository
 * discipline (the puzzle is re-fetched from the puzzle cache, so only the play
 * state is stored here).
 *
 * **What is persisted**: the player-entered digits (by cell), the selected
 * cell, the revealed cells, the undo history, [hintsMenuOpened] (the hints/
 * reveals menu was opened during play; free since D64 — the hints used are
 * derived from the revealed cells),
 * [gaveUp] (reveal puzzle: 0★, never submitted), the **play clock** (D35:
 * [clockElapsedMs] — a running stretch is folded in at save time and the
 * engine's start stamp is never persisted, so a restored clock is always
 * paused and a restore can never count the time the app was away) and
 * [resultSubmitted] (the D35 leaderboard once-only rule, kept from the row
 * being replaced — A4 submits per difficulty).
 *
 * **Derived state is NOT persisted**: [SudokuGameState.outcome],
 * [SudokuGameState.stars] and [SudokuGameState.isSolved] are derived from the
 * persisted primitives — the A2 engine recomputes them on every read (D39
 * pattern: the rule is the single source of truth), so a stale or corrupt
 * field can never leak a wrong count.
 *
 * **Puzzle identity**: the payload also carries the identity of the puzzle it
 * was played against — [puzzleChecksum], the **structure fingerprint** of the
 * board (givens + solution + the reveal order; see
 * [sudokuStructureChecksum]). The restore path validates the saved identity
 * against the served puzzle with [SavedSudokuGameState.matchesPuzzle] before
 * restoring; a mismatch (source correction re-scraped for the same date, scraper
 * re-run) discards the saved state and starts a fresh game. The engine's play
 * shape ([SudokuPuzzle], A2) carries no source id/version, so the fingerprint is
 * the identity; the source id and version ride in the `sudoku_puzzles` cache rows
 * (plan §4.2), not here. The JSON payload evolves only — the
 * `sudoku_game_state` table schema is unchanged, so no Room migration is
 * needed for payload changes; this mirrors [SavedGameState.matchesPuzzle] /
 * [SavedWordleGameState.matchesPuzzle] / [SavedStrandsGameState.matchesPuzzle]
 * exactly.
 */
@Serializable
data class SavedSudokuGameState(
    /** Player-entered digits by cell (0 = empty), row-major — 81 entries. */
    val entered: List<Int> = List(SudokuGame.BOARD_SIZE) { 0 },
    /** The cell the number pad was aimed at, if any. */
    val selected: Int? = null,
    /** Cells revealed by hint/reveal-cell (the solution digit, locked). */
    val revealed: List<Int> = emptyList(),
    /** Undo history of player edits (reveals are assistance and are not undoable). */
    val undo: List<SavedSudokuUndoStep> = emptyList(),
    /** The hints/reveals menu was opened during play: costs one star (plan §0). */
    val hintsMenuOpened: Boolean = false,
    /** The player gave up (reveal puzzle): 0★, never sent to the leaderboard (plan §0). */
    val gaveUp: Boolean = false,
    /**
     * Play clock (D35): milliseconds accumulated while running, with the
     * running stretch folded in at save time — the engine's start stamp is
     * never persisted, so a restored clock is always paused (the ViewModel
     * resumes it when the screen comes to the front).
     */
    val clockElapsedMs: Long = 0,
    /** The finished game has reached the Family Leaderboard (D35; A4 submits). */
    val resultSubmitted: Boolean = false,
    /**
     * Structure fingerprint of the puzzle this row was played against
     * ([sudokuStructureChecksum]) — always written by [toSaved], so a row
     * saved by this version is always verifiable. Null on rows written
     * without identity → treated as unverifiable → fresh game.
     */
    val puzzleChecksum: String? = null,
)

/** One persisted undo step: the cell touched and the digit it held before. */
@Serializable
data class SavedSudokuUndoStep(
    val cell: Int,
    val previousDigit: Int,
)

/** Field separator of the fingerprint: ASCII US (unit separator), U+001F. */
private const val FINGERPRINT_FIELD = '\u001F'

/** Record separator of the fingerprint: ASCII RS (record separator), U+001E. */
private const val FINGERPRINT_RECORD = '\u001E'

/**
 * Puzzle **structure fingerprint** — everything about the Sudoku board that is
 * game-relevant, and nothing that is not: the givens, the solution and the source's
 * reveal order (the hint order — a re-served board with a different reveal
 * order is a different game experience, mirroring [strandsStructureChecksum]'s
 * themes).
 *
 * **Format** (deterministic, unambiguous by construction):
 *
 * ```
 * givens(81) U+001E solution(81) U+001E hints
 * ```
 *
 * each list joined by U+001F. All fields are integers, so the U+001F/U+001E
 * control separators cannot appear in content and the encoding cannot be
 * confused; the three fixed-arity sections (81 / 81 / variable) are separated
 * by the record separator.
 *
 * **Deliberately excluded**: `date` (the saved row is keyed by Melbourne date
 * already) and `difficulty` (the row is keyed by it too). The source id/version
 * are not part of the fingerprint — the engine's play shape carries neither,
 * and a version bump alone never over-invalidates a board whose content is
 * unchanged (see [SavedSudokuGameState.matchesPuzzle]).
 */
fun sudokuStructureChecksum(puzzle: SudokuPuzzle): String = buildString {
    append(puzzle.givens.joinToString(FINGERPRINT_FIELD.toString()))
    append(FINGERPRINT_RECORD)
    append(puzzle.solution.joinToString(FINGERPRINT_FIELD.toString()))
    append(FINGERPRINT_RECORD)
    append(puzzle.hints.joinToString(FINGERPRINT_FIELD.toString()))
}

/**
 * Engine snapshot → persisted payload. Derived state (outcome/stars) and the
 * clock's start stamp are dropped here, by design: the clock's running stretch
 * is folded into [clockElapsedMs] with [nowMs] (epoch millis from the
 * repository's injected clock — the same wall-clock base the engine's clock
 * uses in production), so a restore never counts the time the app was away
 * (D35). The stretch is clamped to ≥ 0 (defensive, mirrors [toEngineState]'s
 * clamp): if the wall clock moves backwards between the stamp and the save,
 * the fold can never bake a negative elapsed time (sudoku-plan §13).
 */
fun SudokuGameState.toSaved(nowMs: Long): SavedSudokuGameState = SavedSudokuGameState(
    entered = entered,
    selected = selected,
    revealed = revealed.toList(),
    undo = undo.map { SavedSudokuUndoStep(it.cell, it.previousDigit) },
    hintsMenuOpened = hintsMenuOpened,
    gaveUp = gaveUp,
    clockElapsedMs = clockElapsedMs +
        (clockStartedAt?.let { (nowMs - it).coerceAtLeast(0L) } ?: 0L),
    puzzleChecksum = sudokuStructureChecksum(puzzle),
)

/**
 * Puzzle-identity validation (mirrors [SavedGameState.matchesPuzzle] /
 * [SavedWordleGameState.matchesPuzzle] / [SavedStrandsGameState.matchesPuzzle]):
 * true when [saved] was written for the same puzzle as [puzzle] and may
 * therefore be restored.
 *
 * **Rule order**:
 * 1. **No verifiable identity → mismatch** — a row written without a
 *    fingerprint (null) could reference a different board, so the game starts
 *    fresh.
 * 2. **Structure must match** — the saved [SavedSudokuGameState.puzzleChecksum]
 *    must equal [sudokuStructureChecksum] of the served puzzle. The engine's
 *    play shape carries no source id/version to compare (A2), so the fingerprint
 *    is the whole identity: a corrected or re-scraped board fails it, and a
 *    re-served identical board passes.
 */
fun SavedSudokuGameState.matchesPuzzle(puzzle: SudokuPuzzle): Boolean {
    // 1. No fingerprint → unverifiable → fresh game.
    val savedChecksum = puzzleChecksum ?: return false
    // 2. Game-relevant structure, always.
    return savedChecksum == sudokuStructureChecksum(puzzle)
}

/**
 * Persisted payload → engine snapshot, validated against the freshly loaded
 * puzzle (call [matchesPuzzle] first). Engine-produced rows always pass; a
 * corrupted row degrades gracefully instead of crashing (mirrors
 * [SavedWordleGameState.toEngineState]): an entered digit survives only on a
 * blank cell of this board and only in 1..9, a revealed cell must be a blank
 * on this board, an undo step must name a blank cell with a digit 0–9 **and
 * must not target a revealed cell** (the engine purges stale steps at reveal
 * time — a restored row that still carries one has it dropped here), and the
 * selection must name a cell on this board. The clock is restored **paused**
 * (the start stamp is never persisted) with its accumulated time clamped to
 * non-negative; outcome/stars are re-derived by the engine from the restored
 * primitives — the persisted payload deliberately carries neither.
 */
fun SavedSudokuGameState.toEngineState(puzzle: SudokuPuzzle): SudokuGameState {
    val entered = List(SudokuGame.BOARD_SIZE) { cell ->
        val digit = entered.getOrNull(cell) ?: 0
        when {
            puzzle.givens[cell] != 0 -> 0 // a given cell never holds an entry
            digit !in 1..9 -> 0
            else -> digit
        }
    }
    val revealedCells = revealed
        .filter { it in 0 until SudokuGame.BOARD_SIZE && puzzle.givens[it] == 0 }
        .toSet()
    val undoSteps = undo
        .filter {
            it.cell in 0 until SudokuGame.BOARD_SIZE &&
                puzzle.givens[it.cell] == 0 &&
                it.previousDigit in 0..9 &&
                // A reveal locks the cell, so a step targeting a revealed cell
                // is stale — restoring it could never change the board. The
                // engine purges such steps at reveal time (SudokuGame.reveal);
                // this filter covers rows written before that fix and corrupt
                // rows (sudoku-plan §10.2 class fix, same contract as undo()).
                it.cell !in revealedCells
        }
        .map { SudokuUndoStep(it.cell, it.previousDigit) }
    val selectedCell = selected?.takeIf { it in 0 until SudokuGame.BOARD_SIZE }

    return SudokuGameState(
        puzzle = puzzle,
        entered = entered,
        selected = selectedCell,
        revealed = revealedCells,
        undo = undoSteps,
        hintsMenuOpened = hintsMenuOpened,
        gaveUp = gaveUp,
        clockElapsedMs = clockElapsedMs.coerceAtLeast(0),
    )
}
