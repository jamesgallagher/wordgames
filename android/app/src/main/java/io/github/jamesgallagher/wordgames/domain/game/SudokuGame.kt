package io.github.jamesgallagher.wordgames.domain.game

/**
 * Sudoku game engine (card A2; research/sudoku-plan.md §0, §3, §5.1).
 *
 * Pure Kotlin, no Android: every rule here is unit-tested for real (D26), and
 * the play clock takes an injectable time source (D41) so tests drive time by
 * hand — no sleeping, no polling, no retries.
 *
 * The screen feeds taps and number-pad presses in and renders
 * [SudokuGameState]; the outcome, the star count and the elapsed time are all
 * *derived* from the state, never stored, so a restored game can never carry a
 * stale count (D39 pattern).
 *
 * Rules (plan §0, §3):
 * - 9×9 board (81 cells). Givens are fixed; the player fills blanks 1–9.
 * - Board controls: enter digit, erase, undo, **reset puzzle** (clears entered
 *   digits only — free, never costs a star, NOT part of the hints menu).
 * - Hints/reveals menu (opening it is free, D64): hint (reveal the next blank
 *   in the source's `hints` order), check cell, check puzzle, reveal cell,
 *   reveal puzzle (give up). Each hint and each reveal cell costs 1★, and a
 *   game allows at most [SudokuGame.MAX_HINTS] (4) of them in total; check
 *   cell and check puzzle are free; reveal puzzle is a give-up (0★).
 * - Stars (D64): a solved game earns
 *   `max(1, time_band(elapsed) − hints_used)`; unsolved / gave-up ⇒ 0★.
 *   Time bands: ≤10 min→5, ≤13 min→4, ≤15 min→3, ≤17 min→2, else→1.
 * - Wrong entered digits are NOT a separate per-digit star cost (plan §9 item
 *   1, flagged assumption): they slow the solve time, which the time bands
 *   already capture.
 * - Clock (D35): counts up only while the game is on screen and the app is in
 *   front; stops at the final digit (a win or a give-up pauses it).
 */

/**
 * One day's Sudoku puzzle, as served by `/api/sudoku/{date}` (plan §4.3).
 * The solution + hints order are served to the client so the game runs
 * **offline** (D7) and check/reveal/hint work locally — the same trust model
 * as the Wordle solution (the app holds the puzzle either way). The server
 * validates the shape (81 ints, valid solution, hints = permutation of the
 * blank indices) and rejects malformed data with a [PermanentScrapeError]
 * (D55), so the engine trusts it.
 */
data class SudokuPuzzle(
    val date: String,
    /** easy | medium | hard — each completed difficulty is its own leaderboard entry (plan §0). */
    val difficulty: String,
    /** 81 digits, row-major; 0 = blank, otherwise a fixed given. */
    val givens: List<Int>,
    /** 81 digits — the unique solution; givens equal the solution at their cells. */
    val solution: List<Int>,
    /** the source's reveal order: an ordered permutation of every blank cell index (plan §1). */
    val hints: List<Int>,
)

/** One step of the undo history: the cell [undo] touched and the digit it held before. */
data class SudokuUndoStep(val cell: Int, val previousDigit: Int)

/**
 * Immutable snapshot of a Sudoku game. The screen renders this; the engine
 * replaces it wholesale on every action. Everything that must survive process
 * death (D30) lives here, including the play clock (D35: `elapsedMs` persists
 * with the game).
 */
data class SudokuGameState(
    val puzzle: SudokuPuzzle,
    /** Player-entered digits by cell (0 = empty). Givens and reveals live outside this list. */
    val entered: List<Int> = List(SudokuGame.BOARD_SIZE) { 0 },
    /** The cell the number pad is aimed at, if any. */
    val selected: Int? = null,
    /** Cells revealed by hint/reveal-cell — always the solution digit, locked. */
    val revealed: Set<Int> = emptySet(),
    /** Undo history of player edits (reveals are assistance and are not undoable). */
    val undo: List<SudokuUndoStep> = emptyList(),
    /** The hints/reveals menu was opened during play (free since D64; gates the menu actions). */
    val hintsMenuOpened: Boolean = false,
    /** The player gave up (reveal puzzle): 0★, never sent to the leaderboard (plan §0). */
    val gaveUp: Boolean = false,
    /** Play clock (D35): milliseconds accumulated while running … */
    val clockElapsedMs: Long = 0,
    /** … and the start stamp of the current run (null = paused). */
    val clockStartedAt: Long? = null,
) {

    /** True when every blank holds its solution digit (givens are fixed and correct by contract). */
    val isSolved: Boolean
        get() = (0 until SudokuGame.BOARD_SIZE).all { cell ->
            val given = puzzle.givens[cell]
            given != 0 || cell in revealed || entered[cell] == puzzle.solution[cell]
        }

    val outcome: GameOutcome
        get() = when {
            gaveUp -> GameOutcome.Lost
            isSolved -> GameOutcome.Won
            else -> GameOutcome.Ongoing
        }

    /**
     * The star rule (plan §0) — 0 while the game is unsolved and after giving
     * up; a finished game carries its earned count. The clock is paused at the
     * final digit, so [clockElapsedMs] is the final elapsed time for a
     * finished game. See [SudokuGame.starsFor] — the single source of truth.
     */
    val stars: Int
        get() = SudokuGame.starsFor(outcome == GameOutcome.Won, clockElapsedMs, hintsUsed)

    /**
     * Hints taken so far (D64): every [SudokuGame.hint] and
     * [SudokuGame.revealCell] reveals exactly one new cell, so the count is
     * derived from [revealed] — never stored, so it can never drift (D39).
     */
    val hintsUsed: Int
        get() = revealed.size

    /** Hints still allowed (D64 cap): Hint and Reveal Cell are refused at 0. */
    val hintsLeft: Int
        get() = (SudokuGame.MAX_HINTS - hintsUsed).coerceAtLeast(0)
}

/**
 * The engine. Holds the current [state]; every action replaces it. Actions
 * after the game ends are ignored (the board freezes), mirroring
 * [WordleGame] / [StrandsGame].
 *
 * The hints/reveals menu actions ([hint], [checkCell], [checkPuzzle],
 * [revealCell]) are refused until [openHintsMenu] has been called (the menu
 * must be on screen); opening it is free (D64) — each hint and reveal-cell
 * costs the star instead. [revealPuzzle] (give up) is the exception — a
 * terminal action, free and always available, exactly like the sibling games.
 */
class SudokuGame(
    puzzle: SudokuPuzzle,
    /** Injectable time source in milliseconds (D41); production uses [System.currentTimeMillis]. */
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    var state: SudokuGameState = SudokuGameState(puzzle)
        private set

    private val puzzle get() = state.puzzle
    private val ongoing get() = state.outcome == GameOutcome.Ongoing

    /** The digit shown at [cell]: the given, the reveal, or the player's entry (0 = empty). */
    fun digitAt(cell: Int): Int = when {
        puzzle.givens[cell] != 0 -> puzzle.givens[cell]
        cell in state.revealed -> puzzle.solution[cell]
        else -> state.entered[cell]
    }

    // --- board controls (free: never cost a star, plan §0) ------------------

    /** Aim the number pad at [cell] (givens included — the UI may disable the pad). */
    fun select(cell: Int): Boolean {
        if (!ongoing || cell !in 0 until SudokuGame.BOARD_SIZE) return false
        state = state.copy(selected = cell)
        return true
    }

    /**
     * Enter [digit] (1–9) into the selected cell.
     *
     * @return false when rejected — the game is over, no cell is selected, the
     *         digit is out of range, the cell is a given or a locked reveal, or
     *         the cell already holds that digit (a no-op).
     */
    fun enterDigit(digit: Int): Boolean {
        if (!ongoing || digit !in 1..9) return false
        val cell = state.selected ?: return false
        if (!canEdit(cell) || state.entered[cell] == digit) return false
        applyEdit(cell, digit)
        return true
    }

    /**
     * Erase the selected cell's entered digit.
     *
     * @return false when rejected — the game is over, no cell is selected, the
     *         cell is a given or a locked reveal, or it is already empty.
     */
    fun erase(): Boolean {
        if (!ongoing) return false
        val cell = state.selected ?: return false
        if (!canEdit(cell) || state.entered[cell] == 0) return false
        applyEdit(cell, 0)
        return true
    }

    /**
     * Undo the last player edit (entry or erase). Reveals are assistance and
     * are never undone.
     *
     * @return false when the game is over or the undo history is empty.
     */
    fun undo(): Boolean {
        if (!ongoing || state.undo.isEmpty()) return false
        val step = state.undo.last()
        state = state.copy(
            entered = state.entered.toMutableList().apply { set(step.cell, step.previousDigit) },
            undo = state.undo.dropLast(1),
        )
        return true
    }

    /**
     * Reset puzzle: clear the entered digits and the undo history. Reveals,
     * the menu flag and the clock stay — erasing your own progress is not
     * assistance, so this board control is **free** (plan §0) and is NOT part
     * of the hints menu.
     *
     * @return false when the game is over.
     */
    fun resetPuzzle(): Boolean {
        if (!ongoing) return false
        state = state.copy(entered = List(SudokuGame.BOARD_SIZE) { 0 }, undo = emptyList())
        return true
    }

    // --- hints/reveals menu (plan §0, §3) -----------------------------------

    /**
     * The player opened the hints/reveals menu. Free (D64): it only unlocks
     * the menu actions; each [hint] and [revealCell] is what costs a star.
     *
     * @return true the first time it is opened during play.
     */
    fun openHintsMenu(): Boolean {
        if (!ongoing || state.hintsMenuOpened) return false
        state = state.copy(hintsMenuOpened = true)
        return true
    }

    /**
     * Hint: reveal the next blank in the source's `hints` order — the first hint cell
     * that is not revealed and does not already hold its solution digit (a
     * wrong or empty entry is overwritten with the solution; an already-correct
     * entry is skipped). Costs one star (D64).
     *
     * @return the revealed cell, or null when the menu is not open, the game is
     *         over, no hints are left ([SudokuGameState.hintsLeft]), or every
     *         blank is already correct.
     */
    fun hint(): Int? {
        if (!ongoing || !state.hintsMenuOpened || state.hintsLeft == 0) return null
        val target = puzzle.hints.firstOrNull { cell ->
            puzzle.givens[cell] == 0 && cell !in state.revealed &&
                state.entered[cell] != puzzle.solution[cell]
        } ?: return null
        reveal(target)
        return target
    }

    /**
     * Check cell: is the selected cell's digit correct?
     *
     * @return null when there is nothing to check (the menu is not open, the
     *         game is over, no cell is selected, or the blank is empty); true
     *         for a given, a reveal or a correct digit; false for a wrong one.
     */
    fun checkCell(): Boolean? {
        if (!ongoing || !state.hintsMenuOpened) return null
        val cell = state.selected ?: return null
        if (puzzle.givens[cell] != 0 || cell in state.revealed) return true
        val digit = state.entered[cell]
        if (digit == 0) return null
        return digit == puzzle.solution[cell]
    }

    /**
     * Check puzzle: flag every wrong entered digit (board order). Reveals,
     * givens and empty cells are never wrong.
     *
     * @return the wrong cells — empty when the menu is not open, the game is
     *         over, or nothing is wrong.
     */
    fun checkPuzzle(): List<Int> {
        if (!ongoing || !state.hintsMenuOpened) return emptyList()
        return (0 until SudokuGame.BOARD_SIZE).filter { cell ->
            puzzle.givens[cell] == 0 && cell !in state.revealed &&
                state.entered[cell] != 0 && state.entered[cell] != puzzle.solution[cell]
        }
    }

    /**
     * Reveal cell: reveal a chosen blank — its solution digit is written and
     * the cell locks. Costs one star, like a hint (D64).
     *
     * @return false when rejected — the game is over, the menu is not open, no
     *         hints are left ([SudokuGameState.hintsLeft]), the cell is out of range, a given, already revealed, or already holds
     *         its solution digit (nothing to reveal).
     */
    fun revealCell(cell: Int): Boolean {
        if (!ongoing || !state.hintsMenuOpened || state.hintsLeft == 0) return false
        if (cell !in 0 until SudokuGame.BOARD_SIZE || puzzle.givens[cell] != 0) return false
        if (cell in state.revealed || state.entered[cell] == puzzle.solution[cell]) return false
        reveal(cell)
        return true
    }

    /**
     * Reveal puzzle = **give up** (plan §0): the game is lost, all stars break
     * and nothing is sent to the leaderboard. Free and always available (the
     * sibling games' give-up pattern, D47/D48).
     *
     * @return false when the game was already over (nothing changes).
     */
    fun revealPuzzle(): Boolean {
        if (!ongoing) return false
        pauseClock() // stops at the final moment (D35)
        state = state.copy(gaveUp = true, selected = null)
        return true
    }

    /** Replace the state wholesale (restoring a saved game, D30 seam). */
    fun restore(snapshot: SudokuGameState) {
        state = snapshot
    }

    // --- play clock (D35) ----------------------------------------------------

    /** Elapsed play time in milliseconds: accumulated time plus the running stretch. */
    val elapsedMs: Long
        get() = state.clockElapsedMs + (state.clockStartedAt?.let { clock() - it } ?: 0L)

    /**
     * Start counting (the game is on screen and the app is in front).
     *
     * @return false when the game is over or the clock is already running.
     */
    fun startClock(): Boolean {
        if (!ongoing || state.clockStartedAt != null) return false
        state = state.copy(clockStartedAt = clock())
        return true
    }

    /**
     * Pause counting (the game leaves the screen, or the game just ended).
     *
     * @return false when the clock was not running.
     */
    fun pauseClock(): Boolean {
        val startedAt = state.clockStartedAt ?: return false
        state = state.copy(
            clockElapsedMs = state.clockElapsedMs + (clock() - startedAt),
            clockStartedAt = null,
        )
        return true
    }

    // --- internals -----------------------------------------------------------

    /** A cell the player may edit: on the board, not a given, not a locked reveal. */
    private fun canEdit(cell: Int): Boolean =
        cell in 0 until SudokuGame.BOARD_SIZE && puzzle.givens[cell] == 0 && cell !in state.revealed

    /** Write [digit] into [cell] (undoable) and stop the clock if that solved the board. */
    private fun applyEdit(cell: Int, digit: Int) {
        val previous = state.entered[cell]
        state = state.copy(
            entered = state.entered.toMutableList().apply { set(cell, digit) },
            undo = state.undo + SudokuUndoStep(cell, previous),
        )
        if (state.isSolved) pauseClock() // stops at the final digit (D35)
    }

    /**
     * Write the solution digit into [cell] and lock it (assistance — not
     * undoable). A reveal overwrites whatever the player had entered, so any
     * undo step targeting this cell is now **stale**: restoring it could not
     * change the board (the locked reveal masks the entry). Purging those
     * steps keeps [undo]'s contract honest — it returns true only when a step
     * was actually undone and the board visibly changes (sudoku-plan §10.2
     * class fix).
     */
    private fun reveal(cell: Int) {
        state = state.copy(
            entered = state.entered.toMutableList().apply { set(cell, puzzle.solution[cell]) },
            revealed = state.revealed + cell,
            undo = state.undo.filterNot { it.cell == cell },
        )
        if (state.isSolved) pauseClock()
    }

    companion object {
        /** 9×9 board (plan §3). */
        const val GRID_SIZE = 9
        const val BOARD_SIZE = GRID_SIZE * GRID_SIZE

        /** Stars at the start of a game (D34 convention). */
        const val MAX_STARS = 5

        /**
         * Hints (Hint + Reveal Cell together) allowed per game (D64). Without
         * the cap a solve floored at 1★ could reveal most of the board for free
         * and still reach the leaderboard; after the fourth, the player solves
         * it or gives up.
         */
        const val MAX_HINTS = 4

        /**
         * The star rule (D64), the single source of truth (D39 pattern):
         * a **solved** game earns the time band for its elapsed time —
         * ≤10 min→5, ≤13 min→4, ≤15 min→3, ≤17 min→2, else→1 — minus one star
         * per hint used ([hintsUsed]: each hint and each reveal cell), floored
         * at 1 (a solve never scores zero; the leaderboard server requires
         * 1–5★ for a solved game, D35). Opening the menu and checking are free.
         * Unsolved and gave-up games score 0 and are never submitted. Wrong
         * entered digits are not charged separately (plan §9 item 1): they
         * slow the solve time, which the bands already capture.
         */
        fun starsFor(solved: Boolean, elapsedMs: Long, hintsUsed: Int): Int {
            if (!solved) return 0
            val band = when {
                elapsedMs <= 10 * MINUTE_MS -> 5
                elapsedMs <= 13 * MINUTE_MS -> 4
                elapsedMs <= 15 * MINUTE_MS -> 3
                elapsedMs <= 17 * MINUTE_MS -> 2
                else -> 1
            }
            return (band - hintsUsed.coerceAtLeast(0)).coerceAtLeast(1)
        }

        private const val MINUTE_MS = 60_000L
    }
}