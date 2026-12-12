package io.github.jamesgallagher.wordgames.domain.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Trails engine tests (card T3) — pure JUnit, no mocks (D26). A small
 * hand-made 4×4 board keeps every path readable; the engine works on any
 * board size, the server always sends 8×6.
 *
 *     C A T S      crossing word: CATS (row 0)
 *     D O G S      theme words, shortest first: DOGS, BIRD, FISH
 *     B I R D
 *     F I S H
 */
class TrailsGameTest {

    private fun row(r: Int) = (0..3).map { Cell(r, it) }

    private val bonus = mapOf(
        "COAT" to listOf(Cell(0, 0), Cell(1, 1), Cell(0, 1), Cell(0, 2)),
        "GOAT" to listOf(Cell(1, 2), Cell(1, 1), Cell(0, 1), Cell(0, 2)),
        "TOGS" to listOf(Cell(0, 2), Cell(1, 1), Cell(1, 2), Cell(1, 3)),
        "GIRD" to listOf(Cell(1, 2), Cell(2, 1), Cell(2, 2), Cell(2, 3)),
        "TOGA" to listOf(Cell(0, 2), Cell(1, 1), Cell(1, 2), Cell(0, 1)),
        "STAG" to listOf(Cell(0, 3), Cell(0, 2), Cell(0, 1), Cell(1, 2)),
        "GOAD" to listOf(Cell(1, 2), Cell(1, 1), Cell(0, 1), Cell(1, 0)),
        "DOTS" to listOf(Cell(1, 0), Cell(1, 1), Cell(0, 2), Cell(0, 3)),
        "COGS" to listOf(Cell(0, 0), Cell(1, 1), Cell(1, 2), Cell(1, 3)),
    )

    private fun puzzle() = TrailsPuzzle(
        date = "2026-12-20",
        number = 1,
        clue = "Pets and more",
        rows = listOf("CATS", "DOGS", "BIRD", "FISH"),
        crossing = TrailsAnswer("CATS", row(0)),
        crossingDisplay = "CATS",
        themes = listOf(
            TrailsAnswer("DOGS", row(1)),
            TrailsAnswer("BIRD", row(2)),
            TrailsAnswer("FISH", row(3)),
        ),
        validWords = setOf("CATS", "DOGS", "BIRD", "FISH") + bonus.keys,
    )

    /** Tap every cell of [cells], then tap the last one again to submit. */
    private fun TrailsGame.trace(cells: List<Cell>): TrailsSubmission? {
        cells.forEach { tap(it) }
        tap(cells.last())
        return state.lastSubmission
    }

    private fun TrailsGame.find(word: String): TrailsSubmission? {
        val cells = state.puzzle.answers.firstOrNull { it.word == word }?.cells ?: bonus.getValue(word)
        return trace(cells)
    }

    private fun TrailsGame.findBonus(vararg words: String) = words.forEach { find(it) }

    // --- tracing -------------------------------------------------------------

    @Test
    fun `tapping builds a path and tapping the last letter submits`() {
        val game = TrailsGame(puzzle())
        row(1).forEach { game.tap(it) }
        assertEquals("DOGS", game.state.pathWord)
        game.tap(Cell(1, 3))
        assertEquals(TrailsSubmission("DOGS", TrailsFeedback.Theme), game.state.lastSubmission)
        assertEquals(listOf("DOGS"), game.state.found)
        assertTrue(game.state.path.isEmpty())
    }

    @Test
    fun `tap rules - cut back, restart elsewhere, lone letter clears, off-board ignored`() {
        val game = TrailsGame(puzzle())
        listOf(Cell(1, 0), Cell(1, 1), Cell(1, 2)).forEach { game.tap(it) }
        game.tap(Cell(1, 1)) // already in the path: cut back to it
        assertEquals(listOf(Cell(1, 0), Cell(1, 1)), game.state.path)
        game.tap(Cell(3, 3)) // not touching: a new path starts there
        assertEquals(listOf(Cell(3, 3)), game.state.path)
        game.tap(Cell(3, 3)) // a lone letter tapped again just clears
        assertTrue(game.state.path.isEmpty())
        assertNull(game.state.lastSubmission)
        game.tap(Cell(9, 9))
        assertTrue(game.state.path.isEmpty())
    }

    @Test
    fun `dragging extends, stepping back undoes, release submits`() {
        val game = TrailsGame(puzzle())
        game.dragTo(Cell(2, 0))
        game.dragTo(Cell(2, 1))
        game.dragTo(Cell(3, 3)) // not touching: ignored
        game.dragTo(Cell(2, 2))
        game.dragTo(Cell(2, 1)) // back onto the previous letter: step back
        assertEquals("BI", game.state.pathWord)
        game.dragTo(Cell(2, 2))
        game.dragTo(Cell(2, 3))
        game.release()
        assertEquals(TrailsFeedback.Theme, game.state.lastSubmission?.feedback)
        game.dragTo(Cell(0, 0))
        game.release() // a one-letter drag is just cleared
        assertTrue(game.state.path.isEmpty())
    }

    @Test
    fun `every submission outcome`() {
        val game = TrailsGame(puzzle())
        assertEquals(TrailsFeedback.TooShort, game.trace(listOf(Cell(0, 0), Cell(0, 1), Cell(0, 2)))?.feedback)
        assertEquals(TrailsFeedback.NotAWord, game.trace(listOf(Cell(3, 0), Cell(3, 1), Cell(2, 2), Cell(2, 3)))?.feedback)
        assertEquals(TrailsFeedback.NonTheme, game.find("COAT")?.feedback)
        assertEquals(TrailsFeedback.AlreadyFound, game.find("COAT")?.feedback)
        assertEquals(TrailsFeedback.Crossing, game.find("CATS")?.feedback)
        assertEquals(TrailsFeedback.AlreadyFound, game.find("CATS")?.feedback)
        assertEquals(listOf("COAT"), game.state.bonusWords)
        assertEquals(listOf(TrailsEvent.Crossing), game.state.events)
        assertTrue(game.state.crossingFirst)
    }

    @Test
    fun `a path longer than 24 letters is too long`() {
        val rows = List(5) { "AAAAAA" }
        val snake = (0 until 5).flatMap { r -> (0 until 6).map { c -> Cell(r, if (r % 2 == 0) c else 5 - c) } }
        val big = puzzle().copy(rows = rows)
        val game = TrailsGame(big)
        assertEquals(TrailsFeedback.TooLong, game.trace(snake.take(25))?.feedback)
    }

    @Test
    fun `an answer spelled on other letters never counts, not even as a bonus word`() {
        val twin = puzzle().copy(rows = listOf("CATS", "DOGS", "BIRD", "BIRD"))
        val game = TrailsGame(twin)
        assertEquals(TrailsFeedback.NotAWord, game.trace(row(3))?.feedback)
        assertTrue(game.state.bonusWords.isEmpty())
        assertEquals(TrailsFeedback.Theme, game.trace(row(2))?.feedback)
    }

    @Test
    fun `letters of found answers can be reused in bonus words`() {
        val game = TrailsGame(puzzle())
        game.find("DOGS")
        assertEquals(TrailsFeedback.NonTheme, game.find("GOAT")?.feedback)
    }

    // --- earned hints ---------------------------------------------------------

    @Test
    fun `three bonus words earn a hint - circle, then order, then find it first`() {
        val game = TrailsGame(puzzle())
        game.findBonus("COAT", "GOAT")
        assertEquals(2, game.state.meter)
        assertEquals(0, game.state.hintsAvailable)
        assertEquals(EarnedHintResult.NotAvailable, game.useEarnedHint())
        game.findBonus("TOGS")
        assertEquals(0, game.state.meter)
        assertEquals(1, game.state.hintsAvailable)

        assertEquals(EarnedHintResult.Circled, game.useEarnedHint())
        assertEquals(ActiveHint("DOGS", ordered = false), game.state.hint) // shortest, puzzle order
        assertEquals(row(1), game.state.hintCells)
        assertEquals(0, game.state.hintsAvailable)

        game.findBonus("GIRD", "TOGA", "STAG")
        assertEquals(EarnedHintResult.Ordered, game.useEarnedHint())
        assertEquals(ActiveHint("DOGS", ordered = true), game.state.hint)

        game.findBonus("GOAD", "DOTS", "COGS")
        assertEquals(EarnedHintResult.FindHintedWordFirst, game.useEarnedHint())
        assertEquals(2, game.state.hintsUsed) // the blocked tap spent nothing

        game.find("DOGS")
        assertNull(game.state.hint)
        assertEquals(1, game.state.hintsAvailable)
        assertEquals(EarnedHintResult.Circled, game.useEarnedHint())
        assertEquals("BIRD", game.state.hint?.word)
        assertEquals(5, game.state.stars) // earned hints never cost a star
        assertEquals(
            listOf(TrailsEvent.Hint, TrailsEvent.Hint, TrailsEvent.Theme, TrailsEvent.Hint),
            game.state.events,
        )
    }

    @Test
    fun `the crossing word is hinted only after every theme word, and hints are capped`() {
        val game = TrailsGame(puzzle())
        game.find("DOGS"); game.find("BIRD"); game.find("FISH")
        game.findBonus(*bonus.keys.toTypedArray()) // 9 bonus words: 3 earned
        // One answer left: at most two hint levels can ever help.
        assertEquals(2, game.state.hintsAvailable)
        assertEquals(EarnedHintResult.Circled, game.useEarnedHint())
        assertEquals("CATS", game.state.hint?.word)
        assertEquals(1, game.state.hintsAvailable)
        assertEquals(EarnedHintResult.Ordered, game.useEarnedHint())
        assertEquals(0, game.state.hintsAvailable)
        game.find("CATS")
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(0, game.state.hintsAvailable)
        assertEquals(EarnedHintResult.NotAvailable, game.useEarnedHint())
    }

    // --- stars, lightbulb, give up -------------------------------------------

    @Test
    fun `star rule`() {
        assertEquals(5, TrailsGame.starsFor(gaveUp = false, bulbUsed = false))
        assertEquals(4, TrailsGame.starsFor(gaveUp = false, bulbUsed = true))
        assertEquals(0, TrailsGame.starsFor(gaveUp = true, bulbUsed = true))
        assertEquals(0, TrailsGame.starsFor(gaveUp = true, bulbUsed = false))
    }

    @Test
    fun `first lightbulb open costs one star, later opens are free`() {
        val game = TrailsGame(puzzle())
        assertTrue(game.openBulb())
        assertFalse(game.openBulb())
        assertEquals(4, game.state.stars)
        listOf("CATS", "DOGS", "BIRD", "FISH").forEach { game.find(it) }
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(4, game.state.stars) // a solve always scores 1–5
    }

    @Test
    fun `opening the lightbulb after the game is free`() {
        val game = TrailsGame(puzzle())
        listOf("DOGS", "BIRD", "FISH", "CATS").forEach { game.find(it) }
        assertFalse(game.crossingFirst())
        assertFalse(game.openBulb())
        assertEquals(5, game.state.stars)
    }

    private fun TrailsGame.crossingFirst() = state.crossingFirst

    @Test
    fun `giving up breaks every star and freezes the board`() {
        val game = TrailsGame(puzzle())
        game.find("DOGS")
        game.tap(Cell(2, 0))
        assertTrue(game.giveUp())
        assertEquals(GameOutcome.Lost, game.state.outcome)
        assertEquals(0, game.state.stars)
        assertTrue(game.state.path.isEmpty())
        assertFalse(game.giveUp())
        game.find("BIRD")
        assertEquals(listOf("DOGS"), game.state.found)
        assertFalse(game.openBulb())
    }

    @Test
    fun `restore keeps progress but drops the half-traced path`() {
        val game = TrailsGame(puzzle())
        game.find("DOGS")
        game.findBonus("COAT")
        game.openBulb()
        game.tap(Cell(2, 0))
        val saved = game.state

        val again = TrailsGame(puzzle())
        again.restore(saved)
        assertEquals(listOf("DOGS"), again.state.found)
        assertEquals(listOf("COAT"), again.state.bonusWords)
        assertTrue(again.state.bulbUsed)
        assertTrue(again.state.path.isEmpty())
        assertNull(again.state.lastSubmission)
    }

    @Test
    fun `dismissFeedback retires a stale toast`() {
        // T4 input seam: a fresh drag can start in a gap (outside any cell),
        // so the previous submission's toast must not survive the gesture.
        // No intervening tap here: tap() clears lastSubmission itself, which
        // would leave dismissFeedback() on its "nothing to do" branch.
        val game = TrailsGame(puzzle())
        game.trace(listOf(Cell(0, 0), Cell(0, 1), Cell(0, 2)))
        assertEquals(TrailsFeedback.TooShort, game.state.lastSubmission?.feedback)
        assertNotNull(game.state.lastSubmission)
        game.dismissFeedback() // actually exercised
        assertNull(game.state.lastSubmission)
        assertEquals(emptyList<Cell>(), game.state.path)
        game.dismissFeedback() // idempotent
        assertNull(game.state.lastSubmission)
    }

    @Test
    fun `found cells know their answer`() {
        val game = TrailsGame(puzzle())
        game.find("FISH")
        assertEquals("FISH", game.state.foundAnswer(Cell(3, 2))?.word)
        assertNull(game.state.foundAnswer(Cell(0, 0)))
        assertEquals(1, game.state.foundCount)
        assertEquals(4, game.state.totalCount)
    }
}
