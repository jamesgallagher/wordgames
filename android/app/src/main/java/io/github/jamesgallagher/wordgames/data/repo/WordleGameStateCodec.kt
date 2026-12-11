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
 * **No puzzle identity is persisted** (documented judgement call): the W3
 * card fixes the payload shape to the fields above and does not ask for a
 * Connections-style fingerprint; restore-time validation against the served
 * puzzle belongs to the W4 screen card, which may extend the payload then.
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
    /** Time spent playing so far in milliseconds (D35); stops for good at the final guess. */
    val elapsedMs: Long = 0,
    /** The finished game has reached the Family Leaderboard (D35). */
    val resultSubmitted: Boolean = false,
)

/** Engine snapshot → persisted payload. The star snapshot rides along (derived). */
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
)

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
    )
}