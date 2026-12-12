package io.github.jamesgallagher.wordgames.data.repo

import io.github.jamesgallagher.wordgames.domain.game.ActiveHint
import io.github.jamesgallagher.wordgames.domain.game.Cell
import io.github.jamesgallagher.wordgames.domain.game.TrailsEvent
import io.github.jamesgallagher.wordgames.domain.game.TrailsGameState
import io.github.jamesgallagher.wordgames.domain.game.TrailsPuzzle
import kotlinx.serialization.Serializable

/**
 * D30 persisted in-progress **Trails** game state (card T2): one row per
 * Melbourne date in the `trails_game_states` Room table. This is the payload
 * shape the migration left open — the Trails mirror of [SavedGameState] /
 * [SavedWordleGameState], with the same repository discipline (the puzzle is
 * re-fetched from the puzzle cache, so only the play state is stored here).
 *
 * **What is persisted** (handover/trails-data-store.md "Things to know"): the
 * found answers (in the order found), the bonus words (non-theme words found,
 * each once), the active earned hint as its **word + ordered flag** (the
 * engine's `ActiveHint`), the earned **hints used**, **bulbUsed** (the
 * lightbulb was opened during play — D34/D42), **gaveUp**, the **event log**
 * (so a restored game keeps its share-grid history — the engine's snapshot is
 * persisted losslessly) and the **elapsedMs play clock** (D35).
 * [resultSubmitted] tracks the D35 leaderboard once-only rule, exactly like
 * [SavedWordleGameState.resultSubmitted].
 *
 * **Transient state is NOT persisted, by design**: the path being traced and
 * the last submission's feedback (the engine's [TrailsGameState.restore]
 * clears both anyway — a restore must never resurrect a flash, AGENTS.md rule
 * 6). [TrailsGameState.outcome] and [TrailsGameState.stars] are **derived**
 * from the persisted primitives (`gaveUp`/`found` and
 * [io.github.jamesgallagher.wordgames.domain.game.TrailsGame.starsFor]) and
 * are deliberately not stored — the rule is the single source of truth, so a
 * stale or corrupt field can never leak a wrong count.
 *
 * **Puzzle identity (T4 restore validation):** the payload also carries the
 * identity of the puzzle it was played against — [number] and
 * [boardChecksum] (the **structure fingerprint** of the board: clue, rows,
 * the crossing word with its display form and cell path, and the theme words
 * with their cell paths in the board's order, which is the earned-hint order).
 * The restore path validates the saved identity against the served puzzle with
 * [SavedTrailsGameState.matchesPuzzle] before restoring; a mismatch (server-side
 * regeneration of an unserved day, admin theme swap, generator version bump)
 * discards the saved state and starts a fresh game. The JSON payload evolves
 * only — the `trails_game_states` table schema is unchanged, so no Room
 * migration is needed for payload changes; this mirrors
 * [SavedGameState.matchesPuzzle] / [SavedWordleGameState.matchesPuzzle]
 * exactly. `date`, `author` and `valid_words` are not part of the fingerprint:
 * the row is keyed by Melbourne date already, the author is display-only (like
 * Connections' editor), and the bonus-word meter only counts what the player
 * traced on THIS board.
 */
@Serializable
data class SavedTrailsGameState(
    /** Answers found, UPPERCASE, in the order found (theme + crossing words). */
    val found: List<String> = emptyList(),
    /** Non-theme words found, in the order found (each counted once). */
    val bonusWords: List<String> = emptyList(),
    /** The active earned hint's word, or null when no hint is active. */
    val hintWord: String? = null,
    /** The active hint's second level (letter order shown) is displayed. */
    val hintOrdered: Boolean = false,
    /** Earned hints spent (each level counts one). Free: never costs a star. */
    val hintsUsed: Int = 0,
    /** The lightbulb was opened during play: costs one star (D34/D42). */
    val bulbUsed: Boolean = false,
    /** The player gave up: all stars break, the game counts as not solved. */
    val gaveUp: Boolean = false,
    /**
     * The event log for the share grid / results strip, as [TrailsEvent] enum
     * names in order. Stored as names (not the enum itself) so a corrupt or
     * future-name row degrades gracefully instead of failing the whole decode.
     */
    val events: List<String> = emptyList(),
    /** Time spent playing so far in milliseconds (D35); stops for good at the end. */
    val elapsedMs: Long = 0,
    /** The finished game has reached the Family Leaderboard (D35). */
    val resultSubmitted: Boolean = false,
    /**
     * The puzzle number this row was played against (0 when the payload omits
     * it — the "omitted" sentinel, like [SavedWordleGameState.puzzleNumber]);
     * null on rows written without identity. Always written by [toSaved].
     */
    val number: Int? = null,
    /**
     * Structure fingerprint of the board this row was played against
     * ([trailsStructureChecksum]) — always written by [toSaved], so a row
     * saved by this version is always verifiable. Null on rows written
     * without identity → treated as unverifiable → fresh game.
     */
    val boardChecksum: String? = null,
)

/** Field separator of the fingerprint: ASCII US (unit separator), U+001F. */
private const val FINGERPRINT_FIELD = '\u001F'

/** Record separator of the fingerprint: ASCII RS (record separator), U+001E. */
private const val FINGERPRINT_RECORD = '\u001E'

/**
 * Puzzle **structure fingerprint** — everything about the Trails board that is
 * game-relevant, and nothing that is not.
 *
 * **Format** (deterministic, unambiguous by construction of the separators):
 *
 * ```
 * clue U+001F row0 U+001F … U+001F row7 U+001E
 * crossingWord U+001F crossingDisplay U+001F cellCount ( U+001F row U+001F col )* U+001E
 * ( themeWord U+001F cellCount ( U+001F row U+001F col )* U+001E )*   // board order
 * ```
 *
 * * U+001F and U+001E are ASCII control characters; board text (letters, the
 *   clue, the display form) never contains them, so the encoding cannot be
 *   confused by content. The explicit cell count makes even a hypothetical
 *   embedded separator non-ambiguous.
 * * **Covered** (any change fails the fingerprint): the clue, the board
 *   letters, the crossing word + display form + exact cell path, and every
 *   theme word + exact cell path **in the board's order** — the themes order
 *   is the earned-hint order (plan §2.3), so a re-served board with a
 *   different order is a different game experience and must not restore.
 * * **Deliberately excluded**: `date` (the saved row is keyed by Melbourne
 *   date already), `number` (compared separately, see
 *   [SavedTrailsGameState.matchesPuzzle]), `author` (display-only credit, like
 *   Connections' editor) and `valid_words` (the meter only counts words the
 *   player traced on THIS board; a dictionary swap never invalidates a game
 *   already in progress).
 */
fun trailsStructureChecksum(puzzle: TrailsPuzzle): String = buildString {
    append(puzzle.clue)
    append(FINGERPRINT_FIELD)
    append(puzzle.rows.joinToString(FINGERPRINT_FIELD.toString()))
    append(FINGERPRINT_RECORD)
    append(puzzle.crossing.word)
    append(FINGERPRINT_FIELD)
    append(puzzle.crossingDisplay)
    appendCells(puzzle.crossing.cells)
    append(FINGERPRINT_RECORD)
    // Themes keep the board's order — it is the earned-hint order.
    puzzle.themes.forEach { theme ->
        append(theme.word)
        appendCells(theme.cells)
        append(FINGERPRINT_RECORD)
    }
}

/** Appends one answer's cell path: count, then row/col pairs in spelling order. */
private fun StringBuilder.appendCells(cells: List<Cell>) {
    append(FINGERPRINT_FIELD)
    append(cells.size)
    cells.forEach { cell ->
        append(FINGERPRINT_FIELD).append(cell.row)
        append(FINGERPRINT_FIELD).append(cell.col)
    }
}

/** Engine snapshot → persisted payload. Transient state is dropped here. */
fun TrailsGameState.toSaved(): SavedTrailsGameState = SavedTrailsGameState(
    found = found,
    bonusWords = bonusWords,
    hintWord = hint?.word,
    hintOrdered = hint?.ordered ?: false,
    hintsUsed = hintsUsed,
    bulbUsed = bulbUsed,
    gaveUp = gaveUp,
    events = events.map { it.name },
    number = puzzle.number,
    boardChecksum = trailsStructureChecksum(puzzle),
)

/**
 * Puzzle-identity validation (mirrors [SavedGameState.matchesPuzzle] /
 * [SavedWordleGameState.matchesPuzzle]): true when [saved] was written for the
 * same puzzle as [puzzle] and may therefore be restored.
 *
 * **Rule order** (the structure fingerprint is validated ALWAYS — there is no
 * number-only shortcut):
 * 1. **No verifiable identity → mismatch** — a row written without identity
 *    (both fields null) could reference a different board, so the game starts
 *    fresh.
 * 2. **Structure must match** — the saved [SavedTrailsGameState.boardChecksum]
 *    must equal [trailsStructureChecksum] of the served puzzle. This alone is
 *    the identity whenever either side has no real `number`.
 * 3. **The number must ALSO agree when both are real** — a number can be
 *    reused for a regenerated board (admin regenerate of an unserved day);
 *    the number check is an additional constraint, never a substitute for the
 *    structure check. `0` is the "omitted" sentinel on either side: a payload
 *    that stops sending it never over-invalidates an otherwise-identical
 *    puzzle (mirrors [SavedWordleGameState.puzzleNumber]).
 */
fun SavedTrailsGameState.matchesPuzzle(puzzle: TrailsPuzzle): Boolean {
    // 1. No fingerprint → unverifiable → fresh game.
    val savedChecksum = boardChecksum ?: return false
    // 2. Game-relevant structure, always — the number short-circuit was the bug.
    if (savedChecksum != trailsStructureChecksum(puzzle)) return false
    // 3. Additionally, when both sides carry a real number, they must agree.
    val savedNumber = number
    val puzzleNumber = puzzle.number
    if (savedNumber != null && savedNumber != 0 && puzzleNumber != 0 && savedNumber != puzzleNumber) {
        return false
    }
    // 4. Number absent or omitted on one side: the fingerprint decides.
    return true
}

/**
 * Persisted payload → engine snapshot, validated against the freshly loaded
 * puzzle (call [matchesPuzzle] first). Engine-produced rows always pass; a
 * corrupted row degrades gracefully instead of crashing (mirrors
 * [SavedGameState.toEngineState]): found words that are not answers on this
 * board are dropped, bonus words that are not in [TrailsPuzzle.validWords] or
 * duplicate a found answer are dropped, an active hint whose word is not an
 * answer is cleared, unknown event names are dropped, and `hintsUsed` is
 * clamped to non-negative. The transient path/feedback are never resurrected
 * (the engine's [io.github.jamesgallagher.wordgames.domain.game.TrailsGame.restore]
 * clears them anyway); outcome and stars are re-derived by the engine from the
 * restored primitives — the persisted payload deliberately carries neither.
 */
fun SavedTrailsGameState.toEngineState(puzzle: TrailsPuzzle): TrailsGameState {
    val answerWords = puzzle.answers.map { it.word }.toSet()

    // Keep only well-formed progress: answers on this board, in order, without
    // duplicates, capped at the board's answer count.
    val found = this.found
        .filter { it in answerWords }
        .distinct()
        .take(puzzle.answers.size)

    // Bonus words: on this board's valid list, each once, never an answer.
    val bonusWords = this.bonusWords
        .filter { it in puzzle.validWords && it !in found }
        .distinct()

    // An active hint must name an answer on this board; otherwise cleared.
    val hint = hintWord
        ?.takeIf { it in answerWords }
        ?.let { ActiveHint(it, hintOrdered) }

    // Event names → enum values; unknown names (corrupt or future) are dropped.
    val events = this.events.mapNotNull { name ->
        TrailsEvent.entries.firstOrNull { it.name == name }
    }

    return TrailsGameState(
        puzzle = puzzle,
        found = found,
        bonusWords = bonusWords,
        hint = hint,
        hintsUsed = hintsUsed.coerceAtLeast(0),
        bulbUsed = bulbUsed,
        gaveUp = gaveUp,
        events = events,
    )
}
