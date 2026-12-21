package io.github.jamesgallagher.wordgames.domain.game

import io.github.jamesgallagher.wordgames.domain.WordlePuzzle
import java.util.Locale

/**
 * One tile's feedback colour after a submitted guess — the source's three states:
 * [Correct] (green: the letter is in the word at this position), [Present]
 * (yellow: the letter is in the word elsewhere) and [Absent] (gray: the
 * letter is not in the word, or its only occurrences are already matched).
 */
enum class WordleTile { Correct, Present, Absent }

/**
 * Result of [WordleGame.submit]. A guess is only **accepted** when it passes
 * [GuessValidator]; accepted guesses consume a row, rejected ones do not
 * (card criterion 3).
 */
sealed interface WordleSubmitResult {

    /**
     * The guess was not accepted — wrong length or not a valid word (and not
     * the day's solution). **No row is consumed** and the typed guess is kept
     * so the player can fix it (source parity).
     */
    data object Rejected : WordleSubmitResult

    /**
     * The word was already submitted earlier in this game. Costs nothing
     * (D34: an "already tried" repeat does not crack a star) and consumes no
     * row; the typed guess is kept.
     */
    data object AlreadyGuessed : WordleSubmitResult

    /**
     * A wrong guess: the row is consumed, and from the second one on a star
     * cracks (D50 — the count is derived, see [WordleGameState.stars]). [feedback] holds
     * the per-tile colours for the row just submitted, in order.
     */
    data class Wrong(val feedback: List<WordleTile>) : WordleSubmitResult

    /**
     * The winning guess: the row is consumed and the game is won. [feedback]
     * is all [WordleTile.Correct].
     */
    data class Won(val feedback: List<WordleTile>) : WordleSubmitResult
}

/**
 * Immutable snapshot of the Wordle game state (mirrors [ConnectionsGameState]).
 *
 * The engine holds the rule state only — the day's puzzle plus what the player
 * has done: the guessed words (UPPERCASE, in submission order), the
 * in-progress guess being typed, the rows consumed, whether the solution has
 * been found and the outcome. The hint flag ([hintUsed]) and the derived star
 * count (D34) travel with it so they persist with the game (D30 / card
 * criterion 11).
 *
 * The play clock ([io.github.jamesgallagher.wordgames.data.repo.SavedWordleGameState.elapsedMs],
 * D35) is deliberately **not** engine state — like Connections, it is tracked
 * by the screen's ticker and handed to the repository at save time, because
 * the engine needs no clock of its own (card criterion 4).
 */
data class WordleGameState(
    val puzzle: WordlePuzzle,
    /** Committed guesses, UPPERCASE, in submission order (never contains the solution until it wins). */
    val guesses: List<String>,
    /** The guess being typed right now (UPPERCASE, 0–[WordleGame.WORD_LENGTH] letters). */
    val currentGuess: String,
    /** Rows consumed so far (0–[WordleGame.MAX_GUESSES]); equals [guesses].size for engine-produced states. */
    val guessesUsed: Int,
    /** True once a guess equalled the solution. */
    val solved: Boolean,
    val outcome: GameOutcome,
    /** The hint bulb was tapped during play (the first tap cracks one star, D34). */
    val hintUsed: Boolean,
    /** The player gave up to see the answer (D47): a loss that is never sent to the leaderboard. */
    val gaveUp: Boolean = false,
) {

    /**
     * Wrong guesses so far: every consumed row except the winning one (a win
     * makes its own guess correct, not wrong). A lost game has [WordleGame.MAX_GUESSES]
     * wrong guesses.
     */
    val wrongGuesses: Int
        get() = guessesUsed - if (solved) 1 else 0

    /**
     * Stars remaining (D50): what solving on the next row would earn, or what
     * the finished game earned. See [WordleGame.starsFor].
     */
    val stars: Int
        get() = WordleGame.starsFor(outcome == GameOutcome.Lost, wrongGuesses, hintUsed)

    /** Guess rows still allowed before the game is lost. */
    val guessesLeft: Int
        get() = (WordleGame.MAX_GUESSES - guessesUsed).coerceAtLeast(0)
}

/**
 * source-standard feedback for one guess (card criterion 2), with correct
 * duplicate-letter handling:
 *
 * 1. **Exact matches** ([WordleTile.Correct]): guess[i] == solution[i]. Those
 *    solution letters are **consumed** — matched at most once, ever.
 * 2. **Remaining positions**: a guess letter is [WordleTile.Present] only if
 *    the solution still holds an **unconsumed** occurrence of that letter
 *    (one occurrence per match, counting down); otherwise [WordleTile.Absent].
 *
 * Example (the card's pinned case): solution `ERROR`, guess `ERASE` →
 * Correct, Correct, Absent, Absent, Absent — the second E is gray because the
 * only E in the solution was consumed by the first-position green.
 *
 * Pure function of two strings; the engine only ever calls it with two
 * [WordleGame.WORD_LENGTH]-letter UPPERCASE words, but it degrades gracefully
 * on mismatched lengths rather than crashing.
 */
fun wordleFeedback(guess: String, solution: String): List<WordleTile> {
    val tiles = MutableList(guess.length) { WordleTile.Absent }
    val consumed = BooleanArray(solution.length)

    // Pass 1: exact matches — green, and those solution letters are consumed.
    for (index in guess.indices) {
        if (index < solution.length && guess[index] == solution[index]) {
            tiles[index] = WordleTile.Correct
            consumed[index] = true
        }
    }

    // Pass 2: the solution's remaining (unconsumed) letter inventory.
    val remaining = HashMap<Char, Int>()
    for (index in solution.indices) {
        if (!consumed[index]) {
            remaining[solution[index]] = (remaining[solution[index]] ?: 0) + 1
        }
    }

    // Yellow only while an unconsumed occurrence is available; each
    // occurrence is matched at most once (the count decrements on a match).
    for (index in guess.indices) {
        if (tiles[index] == WordleTile.Correct) continue
        val letter = guess[index]
        val count = remaining[letter] ?: 0
        if (count > 0) {
            tiles[index] = WordleTile.Present
            remaining[letter] = count - 1
        }
    }
    return tiles
}

/**
 * Wordle game engine — pure Kotlin, zero Android dependencies, fully
 * unit-testable with zero mocks (AGENTS.md D26; mirrors [ConnectionsGame]).
 * the source's rules verbatim: **five-letter words, six guesses** (card criterion 1).
 *
 * Guess acceptance goes through the injected [GuessValidator] (the bundled
 * word list + the day's solution — the solution is always accepted even when
 * absent from the dictionary, card criterion 6). The engine needs **no clock**
 * (criterion 4): the D35 play clock is tracked by the screen and persisted
 * alongside the state, not inside the rules.
 *
 * The engine has no transient feedback field of its own — feedback lives in
 * [WordleSubmitResult] for the submission that raised it, so the stale-flash
 * class (AGENTS.md rule 6) cannot apply: a result can never outlive the
 * submit that produced it.
 */
class WordleGame(
    val puzzle: WordlePuzzle,
    private val validator: GuessValidator,
) {

    /** The solution, normalised once (UPPERCASE — the server contract). */
    private val solution: String = puzzle.solution.trim().uppercase(Locale.ROOT)

    /** Current immutable state; the ViewModel republishes after each operation. */
    var state: WordleGameState = WordleGameState(
        puzzle = puzzle,
        guesses = emptyList(),
        currentGuess = "",
        guessesUsed = 0,
        solved = false,
        outcome = GameOutcome.Ongoing,
        hintUsed = false,
    )
        private set

    /**
     * Append one letter to the in-progress guess (the keyboard's letters).
     * The letter is stored UPPERCASE — Wordle displays uppercase (criterion 7).
     *
     * @return false when rejected — the game is over or the guess is already
     *         full ([WORD_LENGTH] letters). A non-letter character is stored
     *         as given; [submit] rejects anything that is not a valid word.
     */
    fun typeLetter(letter: Char): Boolean {
        if (state.outcome != GameOutcome.Ongoing) return false
        if (state.currentGuess.length >= WORD_LENGTH) return false
        state = state.copy(currentGuess = state.currentGuess + letter.uppercaseChar())
        return true
    }

    /**
     * Backspace: remove the last letter of the in-progress guess.
     *
     * @return false when rejected — the game is over or nothing is typed.
     */
    fun deleteLetter(): Boolean {
        if (state.outcome != GameOutcome.Ongoing) return false
        if (state.currentGuess.isEmpty()) return false
        state = state.copy(currentGuess = state.currentGuess.dropLast(1))
        return true
    }

    /**
     * Submit the in-progress guess (the source's rules, card criterion 3):
     *
     * - **Not accepted** (wrong length or not a valid word — [GuessValidator])
     *   → [WordleSubmitResult.Rejected]: **no row consumed**, the typed guess
     *   is kept so the player can fix it.
     * - **Already guessed** → [WordleSubmitResult.AlreadyGuessed]: costs
     *   nothing (D34), no row consumed.
     * - **Wrong** → the row is consumed, a star may crack (D50), and the
     *   [MAX_GUESSES]-th wrong guess loses the game (solution revealed — the
     *   engine marks [GameOutcome.Lost]; the screen reads [WordleGameState.puzzle]).
     * - **Correct** (equals the solution) → [WordleSubmitResult.Won].
     *
     * The game must be ongoing; a finished game rejects with
     * [WordleSubmitResult.Rejected].
     */
    fun submit(): WordleSubmitResult {
        if (state.outcome != GameOutcome.Ongoing) return WordleSubmitResult.Rejected
        val raw = state.currentGuess
        if (!validator.isValid(raw)) return WordleSubmitResult.Rejected
        val guess = raw.trim().uppercase(Locale.ROOT)
        if (guess in state.guesses) return WordleSubmitResult.AlreadyGuessed

        val feedback = wordleFeedback(guess, solution)
        val won = guess == solution
        val guessesUsed = state.guessesUsed + 1
        state = state.copy(
            guesses = state.guesses + guess,
            currentGuess = "",
            guessesUsed = guessesUsed,
            solved = won,
            outcome = when {
                won -> GameOutcome.Won
                guessesUsed >= MAX_GUESSES -> GameOutcome.Lost
                else -> GameOutcome.Ongoing
            },
        )
        return if (won) WordleSubmitResult.Won(feedback) else WordleSubmitResult.Wrong(feedback)
    }

    /**
     * The player opened the hint (D34, mirrors [ConnectionsGame.useHint]).
     * The first tap during play cracks one star ([WordleGameState.stars]);
     * later taps, and tapping after the game is over, are free.
     *
     * @return true when this call spent the star.
     */
    fun useHint(): Boolean {
        if (state.outcome != GameOutcome.Ongoing || state.hintUsed) return false
        state = state.copy(hintUsed = true)
        return true
    }

    /**
     * The player gave up to see the answer (D47): the game is lost, all stars
     * break and no more guesses are accepted. Guesses already made are kept.
     *
     * @return false when the game was already over (nothing changes).
     */
    fun giveUp(): Boolean {
        if (state.outcome != GameOutcome.Ongoing) return false
        state = state.copy(outcome = GameOutcome.Lost, gaveUp = true, currentGuess = "")
        return true
    }

    /**
     * Restores a persisted snapshot (D30, mirrors [ConnectionsGame.restore]).
     * Additive for persistence only: the rules are unchanged — the restored
     * snapshot replaces the current one wholesale. The star count is
     * re-derived from the restored primitives (the rule is the source of
     * truth), so a persisted snapshot can never carry a stale star count.
     */
    fun restore(snapshot: WordleGameState) {
        state = snapshot
    }

    companion object {
        /** source parity: five-letter words (card criterion 1). */
        const val WORD_LENGTH = 5

        /** source parity: six guesses ends the game (card criterion 1). */
        const val MAX_GUESSES = 6

        /** Stars at the start of a game; the hint and wrong guesses crack them (D50). */
        const val MAX_STARS = 5

        /**
         * The star rule (D50), shared with the saved-game leaderboard result:
         * solving on row 1 or 2 earns 5 stars, then 4, 3, 2 and 1 for rows 3
         * to 6 — the first wrong guess is free. The first hint tap costs one
         * more. A **solved** game never earns less than 1 (the leaderboard
         * server rejects a zero-star win); a loss breaks all stars.
         */
        fun starsFor(lost: Boolean, wrongGuesses: Int, hintUsed: Boolean): Int {
            if (lost) return 0
            val cracked = (wrongGuesses - FREE_WRONG_GUESSES).coerceAtLeast(0) + if (hintUsed) 1 else 0
            return (MAX_STARS - cracked).coerceAtLeast(1)
        }

        /** Wrong guesses that cost no star (D50). */
        private const val FREE_WRONG_GUESSES = 1
    }
}