package io.github.jamesgallagher.wordgames.data.repo

import io.github.jamesgallagher.wordgames.domain.WordlePuzzle
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.WordleGame
import io.github.jamesgallagher.wordgames.domain.game.WordleGameState
import kotlinx.serialization.Serializable
import java.util.Locale

/**
 * D30 persisted in-progress **Wordle** game state (card criteria 9–11): one
 * row per Melbourne date in the `wordle_game_states` Room table. This is the
 * payload shape W2 left open — the Wordle mirror of [SavedGameState], with
 * the same repository discipline (the puzzle is re-fetched from the puzzle
 * cache, so only the play state is stored here).
 *
 * **What is persisted** (card criterion 9): the guessed words (UPPERCASE, in
 * submission order), the in-progress guess being typed, the rows consumed
 * (`guessesUsed` — Wordle has no separate mistakes count: every consumed row
 * except the winning one is a wrong guess, see [WordleGameState.wrongGuesses]),
 * the solved flag, the outcome, the **stars remaining** (D34), **hintUsed**
 * (D34) and the **elapsedMs play clock** (D35). [resultSubmitted] tracks the
 * D35 leaderboard once-only rule, exactly like [SavedGameState.resultSubmitted].
 *
 * **Stars are a derived snapshot, not the source of truth:** the payload
 * stores the star count the engine computed when the row was written (for
 * inspection and to satisfy the D34 payload shape), but restore and the
 * leaderboard submit **re-derive** the count from the persisted primitives
 * (`guessesUsed`/`solved`/`hintUsed`/`outcome`) via [WordleGame.starsFor] —
 * the rule is the single source of truth, so a stale or corrupt field can
 * never leak a wrong star count (mirrors the Connections submit path, which
 * derives stars from the saved mistakes/hintUsed rather than storing them).
 *
 * **Puzzle identity (W4):** the payload also carries the identity of the
 * puzzle it was played against — [solution] (normalised UPPERCASE), [sourceId]
 * and [puzzleNumber]. The restore path validates the saved identity against
 * the served puzzle with [SavedWordleGameState.matchesPuzzle] before
 * restoring; a mismatch (server-side puzzle replacement or *edit* for the
 * same date — source correction/rescue puzzle, scraper re-run) discards the
 * saved state and starts a fresh game. The JSON payload evolves only — the
 * `wordle_game_states` table schema is unchanged, so no Room migration is
 * needed; rows written before this change decode with all three identity
 * fields null and are treated as unverifiable → fresh game. This mirrors
 * [SavedGameState.matchesPuzzle] (the rule-6 robustness card) exactly.
 */
@Serializable
data class SavedWordleGameState(
    /** Committed guesses, UPPERCASE, in submission order. */
    val guesses: List<String> = emptyList(),
    /** The guess being typed when the row was saved (UPPERCASE). */
    val currentGuess: String = "",
    /** Rows consumed so far (0–[WordleGame.MAX_GUESSES]). */
    val guessesUsed: Int = 0,
    /** True once a guess equalled the solution. */
    val solved: Boolean = false,
    val outcome: SavedOutcome = SavedOutcome.Ongoing,
    /** Stars remaining at save time (D34) — a derived snapshot, see the class doc. */
    val stars: Int = WordleGame.MAX_STARS,
    /** The hint bulb was tapped during play (D34). */
    val hintUsed: Boolean = false,
    /** The player gave up to see the answer (D47); absent on older rows → false. */
    val gaveUp: Boolean = false,
    /** Time spent playing so far in milliseconds (D35); stops for good at the final guess. */
    val elapsedMs: Long = 0,
    /** The finished game has reached the Family Leaderboard (D35). */
    val resultSubmitted: Boolean = false,
    /**
     * The solution word this row was played against, normalised UPPERCASE —
     * the Wordle **structure fingerprint** (the whole game-relevant content
     * of a Wordle puzzle is its solution). Always written by [toSaved], so a
     * row saved by this version is always verifiable. Null on rows written
     * before the W4 identity change.
     */
    val solution: String? = null,
    /** source puzzle id from the served payload; null when the payload omits it. */
    val sourceId: Int? = null,
    /** The puzzle number from the served payload (0 when the payload omits it). */
    val puzzleNumber: Int? = null,
)

/** Engine snapshot → persisted payload. Feedback is dropped here, by design. */
fun WordleGameState.toSaved(): SavedWordleGameState = SavedWordleGameState(
    guesses = guesses,
    currentGuess = currentGuess,
    guessesUsed = guessesUsed,
    solved = solved,
    outcome = when (outcome) {
        GameOutcome.Ongoing -> SavedOutcome.Ongoing
        GameOutcome.Won -> SavedOutcome.Won
        GameOutcome.Lost -> SavedOutcome.Lost
    },
    stars = stars,
    hintUsed = hintUsed,
    gaveUp = gaveUp,
    solution = puzzle.solution.trim().uppercase(Locale.ROOT),
    sourceId = puzzle.sourceId,
    puzzleNumber = puzzle.puzzleNumber,
)

/**
 * Puzzle-identity validation (W4, mirrors [SavedGameState.matchesPuzzle]):
 * true when [saved] was written for the same puzzle as [puzzle] and may
 * therefore be restored.
 *
 * **Rule order** (the structure fingerprint is validated ALWAYS — there is no
 * id-only shortcut):
 * 1. **No verifiable identity → mismatch** — a row written before the W4
 *    identity change carries no solution (decodes to null); restoring it
 *    could resurrect state referencing a different word, so the game starts
 *    fresh.
 * 2. **The solution must match** — the saved [SavedWordleGameState.solution]
 *    (normalised UPPERCASE) must equal the served puzzle's solution. This is
 *    the Wordle structure fingerprint: the solution is the whole
 *    game-relevant content of the puzzle.
 * 3. **Ids must ALSO agree when both are present** — an id can be reused for
 *    an edited word (correction in place, scraper re-run); the id/number
 *    checks are additional constraints, never a substitute for the solution
 *    check.
 */
fun SavedWordleGameState.matchesPuzzle(puzzle: WordlePuzzle): Boolean {
    // 1. No fingerprint → unverifiable (pre-change row) → fresh game.
    val savedSolution = solution ?: return false
    // 2. Game-relevant content, always — the id short-circuit would be the bug.
    val servedSolution = puzzle.solution.trim().uppercase(Locale.ROOT)
    if (savedSolution != servedSolution) return false
    // 3. Additionally, when both sides carry an id, they must agree.
    val savedSourceId = sourceId
    val puzzleSourceId = puzzle.sourceId
    if (savedSourceId != null && puzzleSourceId != null && savedSourceId != puzzleSourceId) return false
    // puzzleNumber defaults to 0 as an "omitted" sentinel (like a null sourceId):
    // only compare it when both sides carry a real number, so a payload that
    // stops sending it never over-invalidates an otherwise-identical puzzle.
    val savedNumber = puzzleNumber
    val servedNumber = puzzle.puzzleNumber
    if (savedNumber != null && savedNumber != 0 && servedNumber != 0 && savedNumber != servedNumber) {
        return false
    }
    // 4. Ids absent on one side: the solution decides.
    return true
}

/**
 * Persisted payload → engine snapshot. Engine-produced rows always pass; a
 * corrupted row degrades gracefully instead of crashing (mirrors
 * [SavedGameState.toEngineState]): malformed guess entries are dropped, the
 * guess list is capped at [WordleGame.MAX_GUESSES] rows, `guessesUsed` is
 * clamped, and the star count is **re-derived** from the restored primitives
 * by [WordleGameState.stars] (the persisted [SavedWordleGameState.stars]
 * snapshot is deliberately not read back — the rule is the source of truth).
 */
fun SavedWordleGameState.toEngineState(puzzle: WordlePuzzle): WordleGameState {
    // Keep only well-formed guesses: five uppercase letters, distinct, at most
    // six rows (mirrors [SavedGameState.toEngineState]'s graceful degradation).
    val guesses = this.guesses
        .map { it.trim().uppercase(Locale.ROOT) }
        .filter { it.length == WordleGame.WORD_LENGTH && it.all { letter -> letter in 'A'..'Z' } }
        .distinct()
        .take(WordleGame.MAX_GUESSES)

    val outcome = when (outcome) {
        SavedOutcome.Ongoing -> GameOutcome.Ongoing
        SavedOutcome.Won -> GameOutcome.Won
        SavedOutcome.Lost -> GameOutcome.Lost
    }

    return WordleGameState(
        puzzle = puzzle,
        guesses = guesses,
        currentGuess = currentGuess.trim().uppercase(Locale.ROOT),
        guessesUsed = guessesUsed.coerceIn(0, WordleGame.MAX_GUESSES),
        solved = solved,
        outcome = outcome,
        hintUsed = hintUsed,
        gaveUp = gaveUp,
    )
}