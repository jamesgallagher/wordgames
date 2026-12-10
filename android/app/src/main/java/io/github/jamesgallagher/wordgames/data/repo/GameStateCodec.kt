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
 */
@Serializable
data class SavedGameState(
    val selected: List<Int> = emptyList(),
    val mistakes: Int = 0,
    /** Colour indices of solved categories, in solve order (banner stacking). */
    val solvedColourIndices: List<Int> = emptyList(),
    val outcome: SavedOutcome = SavedOutcome.Ongoing,
)

@Serializable
enum class SavedOutcome { Ongoing, Won, Lost }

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
)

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
    )
}