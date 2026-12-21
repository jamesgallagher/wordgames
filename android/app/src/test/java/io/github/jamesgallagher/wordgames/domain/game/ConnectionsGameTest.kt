package io.github.jamesgallagher.wordgames.domain.game

import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.Category
import io.github.jamesgallagher.wordgames.domain.Puzzle
import io.github.jamesgallagher.wordgames.domain.Word
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Engine tests — pure JUnit, zero mocks (AGENTS.md D26): the engine is pure
 * Kotlin, so these tests construct domain puzzles directly in the recorded
 * fixture's real shape (`fixtures/puzzle-2026-12-09.json`), plus one test that
 * drives the engine from the decoded fixture payload itself.
 */
class ConnectionsGameTest {

    /** Mirrors `fixtures/puzzle-2026-12-09.json` (editor placeholder "Alex"). */
    private fun puzzle(): Puzzle = Puzzle(
        date = "2026-12-09",
        sourceId = 1399,
        editor = "Alex",
        categories = listOf(
            Category(
                colourIndex = 0,
                title = "GLIMPSE",
                words = listOf(
                    Word("GANDER", 0), Word("LOOK", 10), Word("PEEP", 12), Word("GLANCE", 15),
                ),
            ),
            Category(
                colourIndex = 1,
                title = "SCUBA GEAR",
                words = listOf(
                    Word("FINS", 3), Word("MASK", 6), Word("TANK", 9), Word("REGULATOR", 14),
                ),
            ),
            Category(
                colourIndex = 2,
                title = "ZODIAC SYMBOLS",
                words = listOf(
                    Word("SCALES", 2), Word("BULL", 4), Word("RAM", 8), Word("LION", 13),
                ),
            ),
            Category(
                colourIndex = 3,
                title = "SILLY ___",
                words = listOf(
                    Word("STRING", 1), Word("GOOSE", 5), Word("BILLY", 7), Word("PUTTY", 11),
                ),
            ),
        ),
    )

    private fun newGame(): ConnectionsGame = ConnectionsGame(puzzle())

    private fun select(game: ConnectionsGame, vararg positions: Int) {
        positions.forEach { game.toggle(it) }
    }

    /**
     * Submits [count] *different* wrong guesses (three SCUBA GEAR + a
     * different fourth word each time, all one-away; no GLIMPSE tiles), since
     * repeating a guess no longer costs a mistake.
     */
    private fun submitWrongGuesses(game: ConnectionsGame, count: Int) {
        listOf(2, 4, 8, 13).take(count).forEach { fourth ->
            game.deselectAll()
            select(game, 3, 6, 9, fourth)
            assertEquals(SubmitResult.OneAway, game.submit())
        }
    }

    // ------------------------------------------------------------------
    // Correct submissions, colour mapping, win
    // ------------------------------------------------------------------

    @Test
    fun `correct submission solves the category and reports its colour index`() {
        val game = newGame()
        select(game, 0, 10, 12, 15) // GLIMPSE
        val result = game.submit()

        assertEquals(SubmitResult.Solved(0), result)
        assertEquals(listOf("GLIMPSE"), game.state.solved.map { it.title })
        assertTrue(game.state.selected.isEmpty())
        assertEquals(GameOutcome.Ongoing, game.state.outcome)
        assertNull(game.state.feedback)
        assertEquals(0, game.state.mistakes)
    }

    @Test
    fun `solving all four categories wins — colour indices map through in any order`() {
        val game = newGame()
        // Purple → blue → green → yellow: order must not matter.
        val groups = listOf(
            listOf(1, 5, 7, 11) to 3, // SILLY ___
            listOf(2, 4, 8, 13) to 2, // ZODIAC SYMBOLS
            listOf(3, 6, 9, 14) to 1, // SCUBA GEAR
            listOf(0, 10, 12, 15) to 0, // GLIMPSE
        )
        groups.forEachIndexed { index, (positions, colourIndex) ->
            select(game, *positions.toIntArray())
            assertEquals(SubmitResult.Solved(colourIndex), game.submit())
            if (index < groups.lastIndex) {
                assertEquals(GameOutcome.Ongoing, game.state.outcome)
            }
        }

        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(
            listOf("SILLY ___", "ZODIAC SYMBOLS", "SCUBA GEAR", "GLIMPSE"),
            game.state.solved.map { it.title },
        )
        assertTrue(game.state.unsolvedCategories.isEmpty())
    }

    // ------------------------------------------------------------------
    // Wrong submissions: one away vs plain miss
    // ------------------------------------------------------------------

    @Test
    fun `one away when exactly three of four belong to one unsolved category`() {
        val game = newGame()
        select(game, 3, 6, 9, 2) // three SCUBA GEAR + one ZODIAC SYMBOLS
        val result = game.submit()

        assertEquals(SubmitResult.OneAway, result)
        assertEquals(GameFeedback.OneAway, game.state.feedback)
        assertEquals(1, game.state.mistakes)
        assertEquals(GameOutcome.Ongoing, game.state.outcome)
        // source parity: the selection survives a wrong guess so the player can
        // tweak it (that is the whole point of "One away…").
        assertEquals(listOf(3, 6, 9, 2), game.state.selected)
    }

    @Test
    fun `plain miss when every selected word comes from a different category`() {
        val game = newGame()
        select(game, 0, 3, 2, 1) // one word from each of the four categories
        val result = game.submit()

        assertEquals(SubmitResult.Miss, result)
        assertEquals(GameFeedback.Miss, game.state.feedback)
        assertEquals(1, game.state.mistakes)
        assertEquals(GameOutcome.Ongoing, game.state.outcome)
    }

    @Test
    fun `two-and-two split is a miss, not one away`() {
        val game = newGame()
        select(game, 3, 6, 2, 4) // two SCUBA GEAR + two ZODIAC SYMBOLS
        val result = game.submit()

        assertEquals(SubmitResult.Miss, result)
        assertEquals(GameFeedback.Miss, game.state.feedback)
        assertEquals(1, game.state.mistakes)
    }

    // ------------------------------------------------------------------
    // Mistake cap and loss
    // ------------------------------------------------------------------

    @Test
    fun `fourth mistake loses the game and further input is rejected`() {
        val game = newGame()
        submitWrongGuesses(game, 3) // mistakes 1–3, each a different guess
        assertEquals(3, game.state.mistakes)
        assertEquals(GameOutcome.Ongoing, game.state.outcome)

        game.deselectAll()
        select(game, 3, 6, 9, 13) // a fourth, different wrong guess
        val fourth = game.submit()
        assertTrue(fourth is SubmitResult.OneAway || fourth is SubmitResult.Miss)
        assertEquals(4, game.state.mistakes)
        assertEquals(GameOutcome.Lost, game.state.outcome)

        // Game over: no more selection or submission.
        assertFalse(game.toggle(0))
        assertEquals(SubmitResult.Invalid, game.submit())
    }

    // ------------------------------------------------------------------
    // Selection rules
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Repeated guesses: "You've already tried that!"
    // ------------------------------------------------------------------

    @Test
    fun `repeating a wrong guess is already guessed — no mistake used, selection kept`() {
        val game = newGame()
        select(game, 0, 3, 2, 1) // one word from each category: a miss
        assertEquals(SubmitResult.Miss, game.submit())
        assertEquals(1, game.state.mistakes)

        assertEquals(SubmitResult.AlreadyGuessed, game.submit())
        assertEquals(GameFeedback.AlreadyGuessed, game.state.feedback)
        assertEquals(1, game.state.mistakes)
        assertEquals(listOf(0, 3, 2, 1), game.state.selected)
        assertEquals(GameOutcome.Ongoing, game.state.outcome)
    }

    @Test
    fun `the same four words in a different order are still already guessed`() {
        val game = newGame()
        select(game, 0, 10, 12, 3) // three GLIMPSE + one SCUBA: one away
        assertEquals(SubmitResult.OneAway, game.submit())
        game.deselectAll()
        select(game, 3, 12, 0, 10)
        game.shuffle()
        assertEquals(SubmitResult.AlreadyGuessed, game.submit())
        assertEquals(1, game.state.mistakes)
    }

    @Test
    fun `a different wrong guess still costs a mistake`() {
        val game = newGame()
        select(game, 0, 3, 2, 1)
        game.submit()
        game.toggle(1)
        game.toggle(5) // swap STRING for GOOSE: a new guess
        assertEquals(SubmitResult.Miss, game.submit())
        assertEquals(2, game.state.mistakes)
        assertEquals(2, game.state.wrongGuesses.size)
    }

    @Test
    fun `already guessed can never be the losing mistake`() {
        val game = newGame()
        val guesses = listOf(
            intArrayOf(0, 3, 2, 1),
            intArrayOf(0, 3, 2, 5),
            intArrayOf(0, 3, 2, 7),
        )
        guesses.forEach { positions ->
            game.deselectAll()
            select(game, *positions)
            game.submit()
        }
        assertEquals(3, game.state.mistakes)
        game.deselectAll()
        select(game, 0, 3, 2, 1)
        assertEquals(SubmitResult.AlreadyGuessed, game.submit())
        assertEquals(3, game.state.mistakes)
        assertEquals(GameOutcome.Ongoing, game.state.outcome)
    }

    @Test
    fun `already guessed feedback is cleared by the next action`() {
        val game = newGame()
        select(game, 0, 3, 2, 1)
        game.submit()
        game.submit()
        assertEquals(GameFeedback.AlreadyGuessed, game.state.feedback)
        game.toggle(1)
        assertNull(game.state.feedback)
    }

    @Test
    fun `a correct guess is not recorded as a wrong guess`() {
        val game = newGame()
        select(game, 0, 10, 12, 15)
        assertEquals(SubmitResult.Solved(0), game.submit())
        assertTrue(game.state.wrongGuesses.isEmpty())
    }

    // ------------------------------------------------------------------
    // Stars: start with 5; the hint and each wrong guess crack one
    // ------------------------------------------------------------------

    @Test
    fun `a clean win keeps all five stars`() {
        val game = newGame()
        listOf(intArrayOf(0, 10, 12, 15), intArrayOf(3, 6, 9, 14), intArrayOf(2, 4, 8, 13), intArrayOf(1, 5, 7, 11))
            .forEach { select(game, *it); game.submit() }
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(5, game.state.stars)
    }

    @Test
    fun `the first hint costs one star and later hints are free`() {
        val game = newGame()
        assertTrue(game.useHint())
        assertEquals(4, game.state.stars)
        assertFalse(game.useHint())
        assertEquals(4, game.state.stars)
        assertTrue(game.state.hintUsed)
    }

    @Test
    fun `each wrong guess cracks a star and the guesses left go down`() {
        val game = newGame()
        assertEquals(4, game.state.guessesLeft)
        submitWrongGuesses(game, 2)
        assertEquals(3, game.state.stars)
        assertEquals(2, game.state.guessesLeft)
        game.useHint()
        assertEquals(2, game.state.stars)
    }

    @Test
    fun `an already tried guess does not crack a star`() {
        val game = newGame()
        select(game, 0, 3, 2, 1)
        game.submit()
        game.submit()
        assertEquals(4, game.state.stars)
    }

    @Test
    fun `losing breaks every star`() {
        val game = newGame()
        submitWrongGuesses(game, 4)
        assertEquals(GameOutcome.Lost, game.state.outcome)
        assertEquals(0, game.state.stars)
        assertEquals(0, game.state.guessesLeft)
    }

    @Test
    fun `a win with the hint and three mistakes still keeps one star`() {
        val game = newGame()
        game.useHint()
        submitWrongGuesses(game, 3)
        game.deselectAll()
        listOf(intArrayOf(0, 10, 12, 15), intArrayOf(3, 6, 9, 14), intArrayOf(2, 4, 8, 13), intArrayOf(1, 5, 7, 11))
            .forEach { select(game, *it); game.submit() }
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(1, game.state.stars)
    }

    @Test
    fun `every solved Connections state keeps at least one star`() {
        // Rule-6 class guard for the zero-star-win defect class: the same bug
        // was fixed in WordleGame.starsFor (a solved game is floored at 1 star).
        // A Connections win can carry 0–3 mistakes (the 4th mistake loses,
        // MAX_MISTAKES=4) with or without the hint; the star rule must floor a
        // solved game at 1 so no future rule change can reintroduce a zero-star
        // win — the leaderboard server rejects a solved game with 0 stars.
        for (mistakes in 0 until ConnectionsGame.MAX_MISTAKES) {
            for (hintUsed in listOf(false, true)) {
                val stars =
                    ConnectionsGame.starsFor(lost = false, mistakes = mistakes, hintUsed = hintUsed)
                assertTrue(
                    "a solved game with $mistakes mistakes and hintUsed=$hintUsed must keep >= 1 star, got $stars",
                    stars >= 1,
                )
            }
        }
    }

    @Test
    fun `opening the hint after the game is over costs nothing`() {
        val game = newGame()
        submitWrongGuesses(game, 4)
        assertFalse(game.useHint())
        assertFalse(game.state.hintUsed)
    }

    @Test
    fun `selection rejects a fifth word and tap-to-remove deselects`() {
        val game = newGame()
        select(game, 0, 3, 2, 1)
        assertFalse(game.toggle(5)) // fifth word rejected
        assertEquals(4, game.state.selected.size)

        assertTrue(game.toggle(0)) // tap-to-remove
        assertEquals(3, game.state.selected.size)
        assertFalse(game.state.selected.contains(0))
    }

    @Test
    fun `deselect all clears the selection`() {
        val game = newGame()
        select(game, 0, 3, 2)
        game.deselectAll()
        assertTrue(game.state.selected.isEmpty())
    }

    @Test
    fun `submission with fewer than four selected is invalid and changes nothing`() {
        val game = newGame()
        select(game, 0, 3, 2)
        val result = game.submit()

        assertEquals(SubmitResult.Invalid, result)
        assertEquals(0, game.state.mistakes)
        assertNull(game.state.feedback)
        assertEquals(listOf(0, 3, 2), game.state.selected)
        assertEquals(GameOutcome.Ongoing, game.state.outcome)
    }

    @Test
    fun `solved tiles are locked out of further selection`() {
        val game = newGame()
        select(game, 0, 10, 12, 15)
        game.submit() // GLIMPSE solved — tiles leave the board

        assertTrue(game.state.isSolved(0))
        assertFalse(game.toggle(0))
        assertFalse(game.toggle(10))
        assertFalse(game.toggle(12))
        assertFalse(game.toggle(15))

        // Unsolved tiles still select.
        assertTrue(game.toggle(3))
        assertEquals(listOf(3), game.state.selected)
    }

    // ------------------------------------------------------------------
    // End-of-game reveal
    // ------------------------------------------------------------------

    @Test
    fun `end of game reveals the unsolved categories with colour and words`() {
        val game = newGame()
        select(game, 0, 10, 12, 15)
        game.submit() // GLIMPSE solved
        submitWrongGuesses(game, 4) // four different wrong guesses → Lost

        assertEquals(GameOutcome.Lost, game.state.outcome)
        val unsolved = game.state.unsolvedCategories
        assertEquals(listOf("SCUBA GEAR", "ZODIAC SYMBOLS", "SILLY ___"), unsolved.map { it.title })
        assertEquals(listOf(1, 2, 3), unsolved.map { it.colourIndex })
        // Every revealable category keeps its full member words.
        assertEquals(12, unsolved.sumOf { it.words.size })
    }

    // ------------------------------------------------------------------
    // Stale-feedback class (AGENTS.md rule 6): after "One away…" every
    // player action retires the flash unless it produced feedback itself
    // ------------------------------------------------------------------

    /** A game sitting on a fresh OneAway flash, with the selection kept. */
    private fun oneAwayGame(): ConnectionsGame {
        val game = newGame()
        select(game, 3, 6, 9, 2) // three SCUBA GEAR + one ZODIAC SYMBOLS
        assertEquals(SubmitResult.OneAway, game.submit())
        assertEquals(GameFeedback.OneAway, game.state.feedback)
        return game
    }

    @Test
    fun `every action after one away leaves feedback null unless it produced new feedback`() {
        // Accepted tap: tap-to-remove a selected tile.
        oneAwayGame().let { game ->
            assertTrue(game.toggle(3))
            assertNull("accepted tap (remove)", game.state.feedback)
        }

        // Accepted tap: tap-to-add an unselected tile, once there is room.
        oneAwayGame().let { game ->
            assertTrue(game.toggle(3))
            assertTrue(game.toggle(4))
            assertNull("accepted tap (add)", game.state.feedback)
        }

        // Rejected tap: a fifth word.
        oneAwayGame().let { game ->
            assertFalse(game.toggle(4))
            assertNull("rejected fifth-word tap", game.state.feedback)
        }

        // Rejected tap: a tile whose category is already solved.
        run {
            val game = newGame()
            select(game, 0, 10, 12, 15)
            assertEquals(SubmitResult.Solved(0), game.submit()) // GLIMPSE solved
            select(game, 3, 6, 9, 2)
            assertEquals(SubmitResult.OneAway, game.submit())
            assertEquals(GameFeedback.OneAway, game.state.feedback)
            assertFalse(game.toggle(0)) // solved tile is locked out
            assertNull("rejected solved-tile tap", game.state.feedback)
        }

        // Rejected tap: the game is already over.
        run {
            val game = newGame()
            submitWrongGuesses(game, 4) // fourth mistake → Lost, flash from it
            assertEquals(GameOutcome.Lost, game.state.outcome)
            assertEquals(GameFeedback.OneAway, game.state.feedback)
            assertFalse(game.toggle(0))
            assertNull("rejected post-game-over tap", game.state.feedback)
        }

        // Deselect All.
        oneAwayGame().let { game ->
            game.deselectAll()
            assertNull("deselectAll", game.state.feedback)
        }

        // Shuffle.
        oneAwayGame().let { game ->
            game.shuffle()
            assertNull("shuffle", game.state.feedback)
        }

        // Submit a correct group → Solved sets no feedback.
        oneAwayGame().let { game ->
            assertTrue(game.toggle(2)) // make room
            assertTrue(game.toggle(14))
            assertEquals(SubmitResult.Solved(1), game.submit()) // SCUBA GEAR
            assertNull("solved submit", game.state.feedback)
        }

        // Submit that is One away → new OneAway feedback belongs to it.
        oneAwayGame().let { game ->
            assertTrue(game.toggle(2))
            assertTrue(game.toggle(4)) // three SCUBA + BULL
            assertEquals(SubmitResult.OneAway, game.submit())
            assertEquals("one-away submit", GameFeedback.OneAway, game.state.feedback)
            assertEquals(2, game.state.mistakes)
        }

        // Submit that is a plain miss → new Miss feedback belongs to it.
        oneAwayGame().let { game ->
            assertTrue(game.toggle(9))
            assertTrue(game.toggle(4)) // two SCUBA + two ZODIAC
            assertEquals(SubmitResult.Miss, game.submit())
            assertEquals("miss submit", GameFeedback.Miss, game.state.feedback)
            assertEquals(2, game.state.mistakes)
        }

        // Submit while under four words → Invalid, no feedback.
        oneAwayGame().let { game ->
            assertTrue(game.toggle(3)) // three left
            assertEquals(SubmitResult.Invalid, game.submit())
            assertNull("invalid (<4) submit", game.state.feedback)
        }

        // Submit while the game is over → Invalid, and the leftover flash goes.
        run {
            val game = newGame()
            submitWrongGuesses(game, 4) // Lost, flash set by the last submission
            assertEquals(GameFeedback.OneAway, game.state.feedback)
            assertEquals(SubmitResult.Invalid, game.submit())
            assertNull("invalid (game over) submit", game.state.feedback)
        }
    }

    @Test
    fun `one away is not sticky — a fresh wrong submission raises its own feedback again`() {
        val game = oneAwayGame()
        game.shuffle()
        assertNull(game.state.feedback)

        // A new one-away guess (swap the odd word out): the flash is the new
        // submission's own result, not a survivor.
        select(game, 2, 4)
        assertEquals(listOf(3, 6, 9, 4), game.state.selected)
        assertEquals(SubmitResult.OneAway, game.submit())
        assertEquals(GameFeedback.OneAway, game.state.feedback)
        assertEquals(2, game.state.mistakes)
    }

    // ------------------------------------------------------------------
    // Shuffle is an engine action: display order only, logic never changes
    // ------------------------------------------------------------------

    @Test
    fun `initial display order is board position order`() {
        assertEquals((0..15).toList(), newGame().state.displayOrder)
    }

    @Test
    fun `shuffle permutes the display order only — logic state is untouched`() {
        val game = oneAwayGame()
        val before = game.state.displayOrder
        val selectedBefore = game.state.selected
        val mistakesBefore = game.state.mistakes

        val orders = (1..10).map { game.shuffle(); game.state.displayOrder }

        // Every draw is a permutation of the same 16 tiles, and at least one
        // differs from the starting order (20 identical draws would be luckier
        // than any real-world RNG). This guards that shuffle actually shuffles.
        orders.forEach { order ->
            assertEquals(16, order.size)
            assertEquals(before.toSet(), order.toSet())
            assertEquals(16, order.toSet().size)
        }
        assertEquals(selectedBefore, game.state.selected)
        assertEquals(mistakesBefore, game.state.mistakes)
        assertNull(game.state.feedback)
        assertTrue("shuffle did not change the display order", orders.any { it != before })

        // Logic invariance: after shuffling, a correct submission still solves
        // the right category regardless of the display order.
        game.deselectAll()
        select(game, 0, 10, 12, 15)
        assertEquals(SubmitResult.Solved(0), game.submit())
        assertEquals("GLIMPSE", game.state.solved.last().title)
        // Solved tiles leave the display order; the other twelve stay.
        assertEquals(12, game.state.displayOrder.size)
        assertTrue(game.state.displayOrder.none { it in setOf(0, 10, 12, 15) })
        assertEquals(
            (1..15).toSet() - setOf(10, 12, 15),
            game.state.displayOrder.toSet(),
        )
    }

    // ------------------------------------------------------------------
    // Fixture-shape reuse
    // ------------------------------------------------------------------

    @Test
    fun `recorded fixture payload drives the engine end to end`() {
        // The real recorded payload (fixtures/puzzle-2026-12-09.json) decoded
        // through the production DTO mapping — never a mock (AGENTS.md D26).
        val game = ConnectionsGame(TestFixtures.puzzle().toDomain())
        select(game, 0, 10, 12, 15)
        assertEquals(SubmitResult.Solved(0), game.submit())
        assertEquals(listOf("GLIMPSE"), game.state.solved.map { it.title })
    }

    @Test
    fun `isOneAway is true only for exactly three words of one group`() {
        val puzzle = TestFixtures.puzzle().toDomain()
        val groups = puzzle.categories.map { c -> c.words.map { it.boardPosition } }
        val (a, b) = groups[0] to groups[1]
        assertTrue(ConnectionsGame.isOneAway(puzzle, (a.take(3) + b.first()).toSet()))
        assertFalse(ConnectionsGame.isOneAway(puzzle, (a.take(2) + b.take(2)).toSet()))
        assertFalse(ConnectionsGame.isOneAway(puzzle, groups.map { it.first() }.toSet()))
    }
}
