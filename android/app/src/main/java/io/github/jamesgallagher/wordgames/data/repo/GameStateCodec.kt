package io.github.jamesgallagher.wordgames.data.repo

import io.github.jamesgallagher.wordgames.domain.Puzzle
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGameState
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import kotlinx.serialization.Serializable

/**
 * D30 persisted in-progress game state (decision D30: "In-progress game
 * state, including the mistakes count, must survive process death, saved per
 * puzzle date"). One row per Melbourne date in the `game_states` Room table.
 *
 * **What is persisted**: selection (boardPositions in tap order), mistakes
 * count, solved categories (as colour indices in solve order — the puzzle
 * itself is re-fetched from the puzzle cache, so only the indices are stored)
 * and the outcome. **Feedback is deliberately excluded** — it is transient
 * (engine clears it on the next player action) and must never be resurrected
 * by a restore (AGENTS.md rule 6, stale-feedback class).
 *
 * **displayOrder is NOT persisted** (documented choice): shuffle is purely
 * presentational, and a restored board reverts to board-position order. This
 * keeps the persisted payload exactly the logic state the engine keys
 * correctness on, and avoids validating a stored permutation against a board
 * that may have changed since.
 *
 * **Puzzle identity:** the payload also carries the identity of the puzzle it
 * was played against — [sourceId] (the server payload's `source_id`) and
 * [contentChecksum] (the **structure fingerprint** of the whole board, see
 * [puzzleStructureChecksum]). The restore path validates the saved identity
 * against the served puzzle with [SavedGameState.matchesPuzzle] before
 * restoring; a mismatch (server-side puzzle replacement or *edit* for the same
 * date — source correction/rescue puzzle, scraper re-run) discards the saved
 * state and starts a fresh game. The JSON payload evolves only — the
 * `game_states` table schema is unchanged, so no Room migration is needed;
 * rows written before this change decode with both identity fields null and
 * are treated as unverifiable → fresh game.
 *
 * The persisted field name `contentChecksum` is kept from the first version of
 * this identity (the payload shape is opaque JSON inside a room table, so
 * renaming buys nothing and would break rows already written); its *meaning*
 * is now the full structure fingerprint documented on
 * [puzzleStructureChecksum].
 */
@Serializable
data class SavedGameState(
    val selected: List<Int> = emptyList(),
    val mistakes: Int = 0,
    /** Colour indices of solved categories, in solve order (banner stacking). */
    val solvedColourIndices: List<Int> = emptyList(),
    val outcome: SavedOutcome = SavedOutcome.Ongoing,
    /**
     * source puzzle id from the served payload ([io.github.jamesgallagher.wordgames.domain.Puzzle.sourceId]);
     * null when the payload omits `source_id`.
     */
    val sourceId: Int? = null,
    /**
     * Structure fingerprint of the puzzle this row was played against
     * ([puzzleStructureChecksum]) — always written by [toSaved], so a row saved
     * by this version is always verifiable even when the payload has no
     * `source_id`.
     */
    val contentChecksum: String? = null,
    /**
     * Wrong guesses so far (each the four boardPositions, sorted), so a
     * repeat is still caught after a restart. Rows written before this field
     * decode to an empty list.
     */
    val wrongGuesses: List<List<Int>> = emptyList(),
    /** The hint was opened during play (one star spent); false on older rows. */
    val hintUsed: Boolean = false,
    /**
     * Time spent playing so far, in milliseconds (D35): it only runs while the
     * game is on screen, and stops for good when the game ends.
     */
    val elapsedMs: Long = 0,
    /** The finished game has reached the Family Leaderboard (D35). */
    val resultSubmitted: Boolean = false,
)

@Serializable
enum class SavedOutcome { Ongoing, Won, Lost }

/** Field separator of the fingerprint: ASCII US (unit separator), U+001F. */
private const val FINGERPRINT_FIELD = '\u001F'

/** Category separator of the fingerprint: ASCII RS (record separator), U+001E. */
private const val FINGERPRINT_CATEGORY = '\u001E'

/**
 * Puzzle **structure fingerprint** — everything about the puzzle that is
 * game-relevant, and nothing that is not.
 *
 * **Format** (deterministic, unambiguous by construction of the separators):
 * one record per category, records joined by U+001E, written as
 *
 * ```
 * colourIndex U+001F title U+001F wordCount ( U+001F boardPosition U+001F content )*
 * ```
 *
 * * Categories are ordered by [io.github.jamesgallagher.wordgames.domain.Category.colourIndex]
 *   and words by [io.github.jamesgallagher.wordgames.domain.Word.boardPosition],
 *   so the *payload's* array order never changes the fingerprint (a
 *   server that re-serves the same board with a different array order is the
 *   same puzzle).
 * * U+001F and U+001E are ASCII control characters; puzzle text (source word
 *   content and category titles) is printable text, so they cannot appear in
 *   a field and the encoding cannot be confused by content. The explicit word
 *   count makes even a hypothetical embedded separator non-ambiguous: every
 *   record states how many field pairs follow.
 * * **Covered** (all fail the fingerprint, as the user directed — "start fresh
 *   when it doesn't match"): colour assignment, category titles, which words
 *   belong to which category, each word's content and each word's board
 *   position.
 * * **Deliberately excluded**: `date` (the saved row is keyed by Melbourne
 *   date already, so the fingerprint is only ever compared within one date),
 *   `editor` and `sourceId` (not game-relevant — `sourceId` is compared separately,
 *   see [SavedGameState.matchesPuzzle]).
 *
 * Including the title means ANY content edit invalidates a saved row, even one
 * that leaves the words and their grouping intact. That is the documented
 * choice: a title is part of the board the player is looking at, and this is a
 * personal app where correctness (never restore a state that describes a
 * different board) beats preserving an in-progress game across an edit.
 */
fun puzzleStructureChecksum(puzzle: Puzzle): String =
    puzzle.categories
        .sortedBy { category -> category.colourIndex }
        .joinToString(FINGERPRINT_CATEGORY.toString()) { category ->
            buildString {
                append(category.colourIndex).append(FINGERPRINT_FIELD)
                append(category.title).append(FINGERPRINT_FIELD)
                append(category.words.size)
                category.words.sortedBy { word -> word.boardPosition }.forEach { word ->
                    append(FINGERPRINT_FIELD).append(word.boardPosition)
                    append(FINGERPRINT_FIELD).append(word.content)
                }
            }
        }

/** Domain snapshot → persisted payload. Feedback is dropped here, by design. */
fun ConnectionsGameState.toSaved(): SavedGameState = SavedGameState(
    selected = selected,
    mistakes = mistakes,
    solvedColourIndices = solved.map { it.colourIndex },
    outcome = when (outcome) {
        GameOutcome.Ongoing -> SavedOutcome.Ongoing
        GameOutcome.Won -> SavedOutcome.Won
        GameOutcome.Lost -> SavedOutcome.Lost
    },
    sourceId = puzzle.sourceId,
    contentChecksum = puzzleStructureChecksum(puzzle),
    wrongGuesses = wrongGuesses.map { it.sorted() },
    hintUsed = hintUsed,
)

/**
 * Puzzle-identity validation: true when [saved] was written for the same
 * puzzle as [puzzle] and may therefore be restored.
 *
 * **Rule order** (the structure fingerprint is validated ALWAYS — there is no
 * id-only shortcut):
 * 1. **No verifiable identity → mismatch** — a row written before the identity
 *    change carries neither field (both decode to null); restoring it could
 *    resurrect state referencing a different board, so the game starts fresh.
 * 2. **Structure must match** — the saved [SavedGameState.contentChecksum]
 *    must equal [puzzleStructureChecksum] of the served puzzle. This alone is
 *    the identity whenever either side has no `source_id` (fallback semantics).
 * 3. **Ids must ALSO agree when both are present** — an id can be reused for
 *    an edited board (correction in place, scraper re-run); the id check is an
 *    additional constraint, never a substitute for the structure check.
 */
fun SavedGameState.matchesPuzzle(puzzle: Puzzle): Boolean {
    // 1. No fingerprint → unverifiable (pre-change row) → fresh game.
    val savedFingerprint = contentChecksum ?: return false
    // 2. Game-relevant structure, always — the ID short-circuit was the bug.
    if (savedFingerprint != puzzleStructureChecksum(puzzle)) return false
    // 3. Additionally, when both sides carry an id, they must agree.
    val savedSourceId = sourceId
    val puzzleSourceId = puzzle.sourceId
    if (savedSourceId != null && puzzleSourceId != null) {
        return savedSourceId == puzzleSourceId
    }
    // 4. Id absent on one side: the fingerprint decides.
    return true
}

/**
 * Persisted payload → engine snapshot, validated against the freshly loaded
 * puzzle. Engine-produced states always pass; a corrupted row degrades
 * gracefully instead of crashing (unknown colour indices are dropped, the
 * selection is filtered to unsolved board positions, mistakes are clamped).
 * Returns null only when the payload cannot describe any state of [puzzle]
 * (e.g. a solved index that does not exist) — the caller then starts fresh.
 */
fun SavedGameState.toEngineState(puzzle: Puzzle): ConnectionsGameState? {
    val categoriesByIndex = puzzle.categories.associateBy { it.colourIndex }
    val validPositions = puzzle.categories
        .flatMap { category -> category.words }
        .map { it.boardPosition }
        .toSet()

    val solved = solvedColourIndices.distinct().mapNotNull { categoriesByIndex[it] }
    if (solved.size != solvedColourIndices.distinct().size) {
        // A stored colour index that the puzzle does not have: the row is
        // corrupt beyond repair — treat as no saved state.
        return null
    }
    val solvedPositions = solved.flatMap { category ->
        category.words.map { it.boardPosition }
    }.toSet()

    // Stored selection referencing positions that no longer exist or are
    // already solved: keep the valid subset (graceful degradation).
    val selected = selected.distinct()
        .filter { it in validPositions && it !in solvedPositions }

    val mistakes = mistakes.coerceIn(0, ConnectionsGame.MAX_MISTAKES)
    val outcome = when (outcome) {
        SavedOutcome.Ongoing -> GameOutcome.Ongoing
        SavedOutcome.Won -> GameOutcome.Won
        SavedOutcome.Lost -> GameOutcome.Lost
    }

    return ConnectionsGameState(
        puzzle = puzzle,
        selected = selected,
        mistakes = mistakes,
        solved = solved,
        outcome = outcome,
        feedback = null, // never resurrect a flash across a restore
        // Documented choice: displayOrder resets to board-position order on
        // restore — shuffle is presentational and not part of D30 state.
        displayOrder = puzzle.categories
            .filterNot { category -> solved.any { it.colourIndex == category.colourIndex } }
            .flatMap { category -> category.words }
            .map { it.boardPosition }
            .sorted(),
        // Keep only well-formed guesses: four distinct positions on this board.
        wrongGuesses = wrongGuesses
            .map { it.toSet() }
            .filter { it.size == ConnectionsGame.MAX_SELECTED && validPositions.containsAll(it) }
            .distinct(),
        hintUsed = hintUsed,
    )
}
