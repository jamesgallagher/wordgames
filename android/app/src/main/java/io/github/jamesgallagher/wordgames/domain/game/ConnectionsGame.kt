package io.github.jamesgallagher.wordgames.domain.game

import io.github.jamesgallagher.wordgames.domain.Category
import io.github.jamesgallagher.wordgames.domain.Puzzle

/** How the game has ended (research §2: win = all four found, loss = 4th mistake). */
sealed interface GameOutcome {
    data object Ongoing : GameOutcome
    data object Won : GameOutcome
    data object Lost : GameOutcome
}

/**
 * Transient feedback after a wrong submission (research §2's "One away…"
 * flash). [Miss] is recorded for completeness/testability, but the screen
 * does not flash it — a plain miss just consumes a mistake, like the source.
 * [AlreadyGuessed]: the same four words were already submitted as a wrong
 * guess — "You've already tried that!", no mistake used.
 */
enum class GameFeedback { OneAway, Miss, AlreadyGuessed }

/** Result of [ConnectionsGame.submit]. */
sealed interface SubmitResult {

    /** The four selected words formed one complete, unsolved category. */
    data class Solved(val colourIndex: Int) : SubmitResult

    /** Wrong, but exactly three of the four words belong to one unsolved category. */
    data object OneAway : SubmitResult

    /** Wrong, and no unsolved category holds exactly three of the four words. */
    data object Miss : SubmitResult

    /**
     * The same four words (in any order) were already submitted as a wrong
     * guess: no mistake is used and the selection is kept.
     */
    data object AlreadyGuessed : SubmitResult

    /** Fewer than four words selected — the submission was a no-op. */
    data object Invalid : SubmitResult
}

/**
 * Immutable snapshot of the game state. Every UI read goes through this; the
 * ViewModel maps it onto its UI state after each operation.
 */
data class ConnectionsGameState(
    val puzzle: Puzzle,
    /** boardPositions of the selected tiles, in tap order (0–[MAX_SELECTED]). */
    val selected: List<Int>,
    /** Mistakes used so far (0–[ConnectionsGame.MAX_MISTAKES]). */
    val mistakes: Int,
    /** Solved categories in solve order, which is also the order the UI shows them (D65). */
    val solved: List<Category>,
    val outcome: GameOutcome,
    /**
     * Feedback from the most recent submission — and *only* from that
     * submission. Every player action clears it before it is processed, so the
     * flash can never outlive the action that raised it and later be
     * resurrected by an unrelated one — state-driven, no timer needed.
     */
    val feedback: GameFeedback?,
    /**
     * boardPositions of the unsolved tiles in display order: boardPosition
     * order initially, permuted by [ConnectionsGame.shuffle], and reduced when
     * a category is solved. Purely presentational — selection and submission
     * correctness are keyed by boardPosition, never by this list.
     */
    val displayOrder: List<Int> = puzzle.categories
        .flatMap { category -> category.words }
        .map { it.boardPosition }
        .sorted(),
    /**
     * Every wrong guess so far, as the set of its four boardPositions, in
     * submission order. A repeat of one of these is [SubmitResult.AlreadyGuessed].
     * (Correct guesses need no record: their tiles leave the board.)
     */
    val wrongGuesses: List<Set<Int>> = emptyList(),
    /** True once the player opened the hint during play (costs one star). */
    val hintUsed: Boolean = false,
) {

    /**
     * Stars earned so far (0–[ConnectionsGame.MAX_STARS]): five to start, one
     * cracks for using the hint and one for every wrong guess; a lost game
     * breaks them all. A win therefore keeps at least one star.
     */
    val stars: Int
        get() = ConnectionsGame.starsFor(outcome == GameOutcome.Lost, mistakes, hintUsed)

    /** Wrong guesses still allowed before the game is lost. */
    val guessesLeft: Int
        get() = (ConnectionsGame.MAX_MISTAKES - mistakes).coerceAtLeast(0)


    /** True when the tile's category is already solved (tiles are locked out). */
    fun isSolved(boardPosition: Int): Boolean =
        solved.any { category ->
            category.words.any { it.boardPosition == boardPosition }
        }

    /** True while the tile is part of the current selection. */
    fun isSelected(boardPosition: Int): Boolean = selected.contains(boardPosition)

    /** Categories not yet solved — what the end-of-game screen reveals (card req 6). */
    val unsolvedCategories: List<Category> = puzzle.categories.filterNot { category ->
        solved.any { it.colourIndex == category.colourIndex }
    }
}

/**
 * Connections game engine — pure Kotlin, zero Android dependencies, and fully
 * unit-testable with zero mocks (AGENTS.md D26). Holds the day's puzzle plus
 * the complete rule state (research §2): a 4×4 board keyed by boardPosition,
 * exactly-4-word submissions, four mistakes, win/loss, and end-of-game reveal.
 *
 * Submission correctness is keyed entirely by boardPosition. Display order
 * (including Shuffle) is carried in [ConnectionsGameState.displayOrder] and is
 * presentational only, so it can never affect game logic (card requirement 2).
 *
 * **Feedback lifecycle (stale-feedback class, AGENTS.md rule 6).** Every
 * player action — [toggle] (accepted *and* rejected), [deselectAll],
 * [shuffle], [submit] — retires the previous flash *before* it is processed.
 * Only [submit]'s own result may raise new feedback, and only for
 * [GameFeedback.OneAway] / [GameFeedback.Miss]. No action can therefore expose
 * feedback it did not produce.
 */
class ConnectionsGame(val puzzle: Puzzle) {

    /** Current immutable state; the ViewModel republishes after each operation. */
    var state: ConnectionsGameState = ConnectionsGameState(
        puzzle = puzzle,
        selected = emptyList(),
        mistakes = 0,
        solved = emptyList(),
        outcome = GameOutcome.Ongoing,
        feedback = null,
    )
        private set

    /**
     * Tap-to-select / tap-to-deselect one tile (research §2).
     *
     * The tap is a player action, so it clears previous feedback **before**
     * any validity check — this includes every rejected tap (game over, solved
     * tile, fifth word), which is exactly the path that used to resurrect a
     * stale "One away…".
     *
     * @return true when the tap changed the selection; false when rejected —
     *         the game is over, the tile belongs to a solved category (locked
     *         out), or the selection is already full ([MAX_SELECTED]).
     */
    fun toggle(boardPosition: Int): Boolean {
        clearFeedback()
        if (state.outcome != GameOutcome.Ongoing) return false
        if (state.isSolved(boardPosition)) return false
        return if (state.isSelected(boardPosition)) {
            state = state.copy(selected = state.selected - boardPosition)
            true
        } else if (state.selected.size >= MAX_SELECTED) {
            // A fifth word is rejected (card requirement 1) — but the flash is
            // already cleared above: a rejected tap is still a player action.
            false
        } else {
            state = state.copy(selected = state.selected + boardPosition)
            true
        }
    }

    /**
     * The player opened the hint. The first time during play it costs one
     * star ([ConnectionsGameState.stars]); later opens, and opening it after
     * the game is over, are free. A player action, so the flash is cleared.
     *
     * @return true when this call spent the star.
     */
    fun useHint(): Boolean {
        clearFeedback()
        if (state.outcome != GameOutcome.Ongoing || state.hintUsed) return false
        state = state.copy(hintUsed = true)
        return true
    }

    /** Deselect All: clear the selection and any feedback flash. */
    fun deselectAll() {
        clearFeedback()
        if (state.outcome != GameOutcome.Ongoing) return
        state = state.copy(selected = emptyList())
    }

    /**
     * Shuffle the display order of the unsolved tiles (clear feedback too).
     *
     * Presentational only: selection, submissions, the one-away rule, the
     * mistake cap, win/loss and the reveal are all keyed by boardPosition, so
     * a shuffle can never change game logic (card requirement 2).
     */
    fun shuffle() {
        clearFeedback()
        if (state.outcome != GameOutcome.Ongoing) return
        state = state.copy(displayOrder = state.displayOrder.shuffled())
    }

    /**
     * Retire the previous flash. Every player action calls this first, so
     * feedback can only ever describe the action that just ran (stale-feedback
     * class, AGENTS.md rule 6). Clearing before the validity checks is what
     * makes rejected actions clear it too.
     */
    private fun clearFeedback() {
        if (state.feedback != null) {
            state = state.copy(feedback = null)
        }
    }

    /**
     * Submit the current selection (exactly [MAX_SELECTED] words).
     *
     * - **Correct** → the category is solved, its tiles leave the board and
     *   the selection clears; solving every category wins.
     * - **Wrong** → one mistake is consumed; if exactly three of the four
     *   words belong to a single unsolved category the feedback is
     *   [GameFeedback.OneAway], otherwise [GameFeedback.Miss]. The selection
     *   is kept (source parity: the player tweaks the guess — the whole point of
     *   "One away…"), and the [MAX_MISTAKES]-th mistake loses.
     * - **Already guessed** → the same four words (any order) were already
     *   submitted as a wrong guess: [GameFeedback.AlreadyGuessed], no
     *   mistake used, selection kept.
     * - **Invalid** → fewer than four selected, or the game is over; no new
     *   feedback (and any previous flash is cleared).
     *
     * Only this submission's own result can raise feedback: [SubmitResult.Solved]
     * and [SubmitResult.Invalid] clear it, [SubmitResult.OneAway] /
     * [SubmitResult.Miss] / [SubmitResult.AlreadyGuessed] set it.
     */
    fun submit(): SubmitResult {
        clearFeedback()
        if (state.outcome != GameOutcome.Ongoing) return SubmitResult.Invalid
        if (state.selected.size != MAX_SELECTED) return SubmitResult.Invalid

        val selectedSet = state.selected.toSet()
        if (selectedSet in state.wrongGuesses) {
            state = state.copy(feedback = GameFeedback.AlreadyGuessed)
            return SubmitResult.AlreadyGuessed
        }
        val solvedIndices = state.solved.map { it.colourIndex }.toSet()

        val matched = puzzle.categories.firstOrNull { category ->
            category.colourIndex !in solvedIndices &&
                category.words.map { it.boardPosition }.toSet() == selectedSet
        }

        if (matched != null) {
            val solvedNow = state.solved + matched
            val solvedPositions = matched.words.map { it.boardPosition }.toSet()
            state = state.copy(
                selected = emptyList(),
                solved = solvedNow,
                feedback = null,
                // Solved tiles left the board: drop them from the display order.
                displayOrder = state.displayOrder.filterNot { it in solvedPositions },
                outcome = if (solvedNow.size == puzzle.categories.size) {
                    GameOutcome.Won
                } else {
                    GameOutcome.Ongoing
                },
            )
            return SubmitResult.Solved(matched.colourIndex)
        }

        // Wrong guess: consume a mistake. One-away iff some *unsolved* category
        // holds exactly three of the four selected words (research §2); a 2+2
        // split or four different categories is a plain miss.
        val mistakes = state.mistakes + 1
        val oneAway = isOneAway(puzzle, selectedSet)
        state = state.copy(
            mistakes = mistakes,
            wrongGuesses = state.wrongGuesses + listOf(selectedSet),
            feedback = if (oneAway) GameFeedback.OneAway else GameFeedback.Miss,
            outcome = if (mistakes >= MAX_MISTAKES) GameOutcome.Lost else GameOutcome.Ongoing,
        )
        return if (oneAway) SubmitResult.OneAway else SubmitResult.Miss
    }

    /**
     * Restores a persisted snapshot (D30, Stage B3). Additive for
     * persistence only: the engine's rules are unchanged — the restored
     * snapshot replaces the current one wholesale (feedback is always null
     * in a persisted snapshot, so no flash can be resurrected by a restore;
     * AGENTS.md rule 6). The ViewModel validates the payload against the
     * freshly loaded puzzle before calling this.
     */
    fun restore(snapshot: ConnectionsGameState) {
        state = snapshot
    }

    companion object {
        /** source parity: four mistakes ends the game (research §2). */
        const val MAX_MISTAKES = 4

        /** source parity: submissions are exactly four words (research §2). */
        const val MAX_SELECTED = 4

        /** Stars at the start of a game; hint and wrong guesses crack them. */
        const val MAX_STARS = 5

        /**
         * True when exactly three of the four [guess] positions belong to one
         * category ("One away…"). Checking every category, solved or not, gives
         * the same answer the player saw at submit time: a guess can only hold
         * tiles still on the board, so a category with three of them was
         * unsolved then. That lets the previous-guesses list recompute it from
         * the stored guess alone.
         */
        fun isOneAway(puzzle: Puzzle, guess: Set<Int>): Boolean =
            puzzle.categories.any { category ->
                category.words.count { it.boardPosition in guess } == 3
            }

        /** The star rule, shared with the saved-game leaderboard result. */
        fun starsFor(lost: Boolean, mistakes: Int, hintUsed: Boolean): Int =
            if (lost) 0 else (MAX_STARS - mistakes - (if (hintUsed) 1 else 0)).coerceAtLeast(0)
    }
}
