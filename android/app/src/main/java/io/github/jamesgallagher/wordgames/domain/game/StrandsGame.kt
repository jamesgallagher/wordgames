package io.github.jamesgallagher.wordgames.domain.game

import kotlin.math.abs

/*
 * Strands game engine (card T3; D42; research/strands-plan.md §1, §2, §7.1, §8).
 *
 * Pure Kotlin, no Android: every rule here is unit-tested for real (D26).
 * The screen feeds taps and drags in and renders [StrandsGameState]; stars,
 * the hint meter and the outcome are all *derived* from the state, never
 * stored, so a restored game can never carry a stale count.
 */

/** A board cell; row 0 is the top row (matches the server's `[row, col]`). */
data class Cell(val row: Int, val col: Int) {
    fun touches(other: Cell): Boolean =
        this != other && abs(row - other.row) <= 1 && abs(col - other.col) <= 1
}

/** One hidden answer and the cells it occupies, in spelling order. */
data class StrandsAnswer(val word: String, val cells: List<Cell>)

/** One day's board, as served by `/api/strands/{date}` (plan §4). */
data class StrandsPuzzle(
    val date: String,
    val number: Int,
    val clue: String,
    /** 8 strings of 6 upper-case letters. */
    val rows: List<String>,
    val crossing: StrandsAnswer,
    /** The crossing word as shown, with spaces ("RAINY DAY"). */
    val crossingDisplay: String,
    /** Theme words, shortest first: the earned-hint order (plan §2.3). */
    val themes: List<StrandsAnswer>,
    /** Every word that counts: dictionary words on the board plus answers. */
    val validWords: Set<String>,
    val author: String? = null,
) {
    val answers: List<StrandsAnswer> get() = themes + crossing

    fun letter(cell: Cell): Char = rows[cell.row][cell.col]

    fun inBounds(cell: Cell): Boolean =
        cell.row in rows.indices && cell.col in 0 until (rows.firstOrNull()?.length ?: 0)
}

/** What a submitted path turned out to be (plan §1.3). */
enum class StrandsFeedback { TooShort, TooLong, NotAWord, AlreadyFound, NonTheme, Theme, Crossing }

/** The most recent submission's result, for the toast above the board. */
data class StrandsSubmission(val word: String, val feedback: StrandsFeedback)

/** The active earned hint: one unfound answer, circled, maybe with its order shown. */
data class ActiveHint(val word: String, val ordered: Boolean)

/** What tapping the Free hint button did. */
enum class EarnedHintResult {
    /** No hint is available (meter not full, or nothing left to hint). */
    NotAvailable,
    /** A new word's letters are circled. */
    Circled,
    /** The active word's letter order is now shown. */
    Ordered,
    /** Both levels are showing: find that word first. Costs nothing. */
    FindHintedWordFirst,
}

/** Order of events for a share line / results strip: answers and hints used. */
enum class StrandsEvent { Theme, Crossing, Hint }

/**
 * Immutable snapshot of a Strands game. The screen renders this; the engine
 * replaces it wholesale on every action.
 */
data class StrandsGameState(
    val puzzle: StrandsPuzzle,
    /** The letters being traced right now, in order. */
    val path: List<Cell> = emptyList(),
    /** Answers found, in the order found. */
    val found: List<String> = emptyList(),
    /** Non-theme words found, in the order found (each once). */
    val bonusWords: List<String> = emptyList(),
    val hint: ActiveHint? = null,
    /** Earned hints spent (each level counts one). Free: never costs a star. */
    val hintsUsed: Int = 0,
    /** The lightbulb was opened during play: costs one star (D34/D42). */
    val bulbUsed: Boolean = false,
    /** The player gave up: all stars break, the game counts as not solved. */
    val gaveUp: Boolean = false,
    val events: List<StrandsEvent> = emptyList(),
    /** Result of the most recent submission; cleared by the next action. */
    val lastSubmission: StrandsSubmission? = null,
) {
    val outcome: GameOutcome
        get() = when {
            gaveUp -> GameOutcome.Lost
            found.size == puzzle.answers.size -> GameOutcome.Won
            else -> GameOutcome.Ongoing
        }

    val stars: Int get() = StrandsGame.starsFor(gaveUp = gaveUp, bulbUsed = bulbUsed)

    /** Current word being traced. */
    val pathWord: String get() = path.joinToString("") { puzzle.letter(it).toString() }

    val foundCount: Int get() = found.size
    val totalCount: Int get() = puzzle.answers.size

    /** Hint meter fill, 0–2 of [StrandsGame.WORDS_PER_HINT] (plan §2.1). */
    val meter: Int get() = bonusWords.size % StrandsGame.WORDS_PER_HINT

    /** Hints available to spend now (plan §2.4). */
    val hintsAvailable: Int
        get() {
            if (outcome != GameOutcome.Ongoing) return 0
            val earned = bonusWords.size / StrandsGame.WORDS_PER_HINT - hintsUsed
            val remaining = puzzle.answers.size - found.size
            var cap = 2 * remaining
            if (hint != null) cap -= 1
            if (hint?.ordered == true) cap -= 1
            return minOf(earned, cap).coerceAtLeast(0)
        }

    /** Cells of the hinted answer (empty with no active hint). A restored
     *  snapshot whose hint word no answer owns highlights nothing instead of
     *  throwing: a stale/corrupt persisted hint must never crash the board
     *  (matches the [foundAnswer] / [StrandsGame.useEarnedHint] lookups). */
    val hintCells: List<Cell>
        get() = hint?.let { h -> puzzle.answers.firstOrNull { it.word == h.word }?.cells } ?: emptyList()

    /** Which answer (if any) owns each found cell. */
    fun foundAnswer(cell: Cell): StrandsAnswer? =
        puzzle.answers.firstOrNull { it.word in found && cell in it.cells }

    /** True when the crossing word was the first answer found (a leaderboard badge). */
    val crossingFirst: Boolean get() = found.firstOrNull() == puzzle.crossing.word
}

/**
 * The engine. Holds the current [state]; every action replaces it.
 * Actions after the game ends are ignored (the board freezes).
 */
class StrandsGame(puzzle: StrandsPuzzle) {

    var state: StrandsGameState = StrandsGameState(puzzle)
        private set

    private val puzzle get() = state.puzzle
    private val ongoing get() = state.outcome == GameOutcome.Ongoing

    /**
     * Tap mode (plan §1.2): extend with a touching letter, tap the last letter
     * again to submit (a lone letter is just cleared), tap a letter already in
     * the path to cut back to it, and tap anywhere else to start a new path
     * there. Off-board cells are ignored.
     */
    fun tap(cell: Cell) {
        if (!ongoing || !puzzle.inBounds(cell)) return
        val path = state.path
        state = state.copy(lastSubmission = null)
        when {
            path.isEmpty() -> setPath(listOf(cell))
            cell == path.last() -> if (path.size == 1) setPath(emptyList()) else submit()
            cell in path -> setPath(path.subList(0, path.indexOf(cell) + 1))
            cell.touches(path.last()) -> setPath(path + cell)
            else -> setPath(listOf(cell))
        }
    }

    /**
     * Drag mode: the finger entered [cell]. Moving back onto the previous
     * letter steps back one; a touching, unused letter extends the path;
     * anything else is ignored until the finger reaches a usable cell.
     */
    fun dragTo(cell: Cell) {
        if (!ongoing || !puzzle.inBounds(cell)) return
        val path = state.path
        when {
            path.isEmpty() -> setPath(listOf(cell), clearFeedback = true)
            cell == path.last() -> Unit
            path.size >= 2 && cell == path[path.size - 2] -> setPath(path.dropLast(1))
            cell !in path && cell.touches(path.last()) -> setPath(path + cell)
        }
    }

    /** The finger lifted after a drag: submit a multi-letter path. */
    fun release() {
        if (!ongoing) return
        if (state.path.size > 1) submit() else setPath(emptyList())
    }

    /** Clear the current path (e.g. a tap outside the board). */
    fun clearPath() = setPath(emptyList())

    /**
     * Retire the last submission's toast without touching the path (T4 input
     * seam). A fresh drag gesture starts a new trace, so any feedback from the
     * previous submission must not survive it — AGENTS.md rule 6's stale-flash
     * class, applied to the drag path that [dragTo] cannot clear on its own
     * when the finger lands in a gap between cells.
     */
    fun dismissFeedback() {
        if (state.lastSubmission != null) state = state.copy(lastSubmission = null)
    }

    /** Submit the current path and classify it (plan §1.3, §7.1). */
    fun submit(): StrandsSubmission? {
        if (!ongoing || state.path.isEmpty()) return null
        val path = state.path
        val word = state.pathWord
        val feedback = classify(word, path)
        var next = state.copy(path = emptyList(), lastSubmission = StrandsSubmission(word, feedback))
        when (feedback) {
            StrandsFeedback.Theme, StrandsFeedback.Crossing -> {
                next = next.copy(
                    found = next.found + word,
                    hint = next.hint?.takeIf { it.word != word },
                    events = next.events + if (feedback == StrandsFeedback.Crossing) {
                        StrandsEvent.Crossing
                    } else {
                        StrandsEvent.Theme
                    },
                )
            }
            StrandsFeedback.NonTheme -> next = next.copy(bonusWords = next.bonusWords + word)
            else -> Unit
        }
        state = next
        return next.lastSubmission
    }

    private fun classify(word: String, path: List<Cell>): StrandsFeedback {
        if (word.length < MIN_WORD) return StrandsFeedback.TooShort
        if (word.length > MAX_WORD) return StrandsFeedback.TooLong
        val cells = path.toSet()
        val answer = puzzle.answers.firstOrNull { it.word == word && it.cells.toSet() == cells }
        if (answer != null) {
            if (word in state.found) return StrandsFeedback.AlreadyFound
            return if (answer == puzzle.crossing) StrandsFeedback.Crossing else StrandsFeedback.Theme
        }
        if (word in state.found || word in state.bonusWords) return StrandsFeedback.AlreadyFound
        // An answer traced over other letters never counts: the generator
        // makes that impossible, but it must never become a bonus word, or
        // the real answer would later read as "already found".
        if (puzzle.answers.any { it.word == word }) return StrandsFeedback.NotAWord
        return if (word in puzzle.validWords) StrandsFeedback.NonTheme else StrandsFeedback.NotAWord
    }

    /**
     * The Free hint button (plan §2.2): circle the shortest unfound theme word
     * (the crossing word only once every theme word is found), then show its
     * order; a third tap spends nothing. Earned hints never cost a star.
     */
    fun useEarnedHint(): EarnedHintResult {
        if (!ongoing) return EarnedHintResult.NotAvailable
        val hint = state.hint
        if (hint?.ordered == true) return EarnedHintResult.FindHintedWordFirst
        if (state.hintsAvailable <= 0) return EarnedHintResult.NotAvailable
        state = if (hint == null) {
            val target = puzzle.themes.firstOrNull { it.word !in state.found }
                ?: puzzle.crossing.takeIf { it.word !in state.found }
                ?: return EarnedHintResult.NotAvailable
            state.copy(
                hint = ActiveHint(target.word, ordered = false),
                hintsUsed = state.hintsUsed + 1,
                events = state.events + StrandsEvent.Hint,
                lastSubmission = null,
            )
        } else {
            state.copy(
                hint = hint.copy(ordered = true),
                hintsUsed = state.hintsUsed + 1,
                events = state.events + StrandsEvent.Hint,
                lastSubmission = null,
            )
        }
        return if (hint == null) EarnedHintResult.Circled else EarnedHintResult.Ordered
    }

    /**
     * The lightbulb was opened. The first open during play cracks one star;
     * later opens, and any open after the game ends, are free (D34/D42).
     * @return true when this call spent the star.
     */
    fun openBulb(): Boolean {
        if (!ongoing || state.bulbUsed) return false
        state = state.copy(bulbUsed = true)
        return true
    }

    /** Give up: reveal everything, all stars break, the game is not solved. */
    fun giveUp(): Boolean {
        if (!ongoing) return false
        state = state.copy(gaveUp = true, path = emptyList(), hint = null, lastSubmission = null)
        return true
    }

    /** Replace the state wholesale (restoring a saved game). */
    fun restore(snapshot: StrandsGameState) {
        state = snapshot.copy(path = emptyList(), lastSubmission = null)
    }

    private fun setPath(path: List<Cell>, clearFeedback: Boolean = false) {
        state = if (clearFeedback) {
            state.copy(path = path, lastSubmission = null)
        } else {
            state.copy(path = path)
        }
    }

    companion object {
        const val MIN_WORD = 4
        const val MAX_WORD = 24
        /** Non-theme words per earned hint (plan §2.1). */
        const val WORDS_PER_HINT = 3
        /** Stars at the start of every game (D34). */
        const val MAX_STARS = 5

        /**
         * The Strands star rule (D42, the app's own 5-star system): earned
         * hints are free; the first lightbulb open during play cracks one;
         * giving up breaks all. A finished board therefore scores 5 or 4,
         * always valid for the server (a solved game needs 1–5).
         */
        fun starsFor(gaveUp: Boolean, bulbUsed: Boolean): Int =
            if (gaveUp) 0 else MAX_STARS - if (bulbUsed) 1 else 0
    }
}
