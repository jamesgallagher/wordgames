package io.github.jamesgallagher.wordgames.domain.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Strands engine tests (card T3) — pure JUnit, no mocks (D26). A small
 * hand-made 4×4 board keeps every path readable; the engine works on any
 * board size, the server always sends 8×6.
 *
 *     C A T S      crossing word: CATS (row 0)
 *     D O G S      theme words, shortest first: DOGS, BIRD, FISH
 *     B I R D
 *     F I S H
 */
class StrandsGameTest {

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

    private fun puzzle() = StrandsPuzzle(
        date = "2026-12-20",
        number = 1,
        clue = "Pets and more",
        rows = listOf("CATS", "DOGS", "BIRD", "FISH"),
        crossing = StrandsAnswer("CATS", row(0)),
        crossingDisplay = "CATS",
        themes = listOf(
            StrandsAnswer("DOGS", row(1)),
            StrandsAnswer("BIRD", row(2)),
            StrandsAnswer("FISH", row(3)),
        ),
        validWords = setOf("CATS", "DOGS", "BIRD", "FISH") + bonus.keys,
    )

    /** Tap every cell of [cells], then tap the last one again to submit. */
    private fun StrandsGame.trace(cells: List<Cell>): StrandsSubmission? {
        cells.forEach { tap(it) }
        tap(cells.last())
        return state.lastSubmission
    }

    private fun StrandsGame.find(word: String): StrandsSubmission? {
        val cells = state.puzzle.answers.firstOrNull { it.word == word }?.cells ?: bonus.getValue(word)
        return trace(cells)
    }

    private fun StrandsGame.findBonus(vararg words: String) = words.forEach { find(it) }

    /**
     * A 4×6 board whose theme words have **differing lengths** (SNOW 4, FROST
     * 5, WINTRY 6), served shortest-first as the server does (plan §2.3); the
     * crossing word FLURRY (row 1) is only hinted once every theme is found.
     *
     *     W I N T R Y    WINTRY (6-letter theme)
     *     F L U R R Y    FLURRY  (crossing)
     *     S N O W E D    SNOW (4-letter theme, cols 0-3) + SNOWED bonus
     *     F R O S T S    FROST (5-letter theme, cols 0-4) + FROSTS bonus
     */
    private val lengthBonus = mapOf(
        "FLOW" to listOf(Cell(1, 0), Cell(1, 1), Cell(2, 2), Cell(2, 3)),
        "ROSE" to listOf(Cell(1, 3), Cell(2, 2), Cell(3, 3), Cell(2, 4)),
        "WORN" to listOf(Cell(2, 3), Cell(2, 2), Cell(3, 1), Cell(2, 1)),
        "WEST" to listOf(Cell(2, 3), Cell(2, 4), Cell(3, 3), Cell(3, 4)),
        "FROSTS" to listOf(Cell(3, 0), Cell(3, 1), Cell(3, 2), Cell(3, 3), Cell(3, 4), Cell(3, 5)),
        "SNOWED" to listOf(Cell(2, 0), Cell(2, 1), Cell(2, 2), Cell(2, 3), Cell(2, 4), Cell(2, 5)),
        "SNORE" to listOf(Cell(2, 0), Cell(2, 1), Cell(2, 2), Cell(1, 3), Cell(2, 4)),
        "WORE" to listOf(Cell(2, 3), Cell(2, 2), Cell(1, 3), Cell(2, 4)),
        "NOSE" to listOf(Cell(2, 1), Cell(2, 2), Cell(3, 3), Cell(2, 4)),
        "LURE" to listOf(Cell(1, 1), Cell(1, 2), Cell(1, 3), Cell(2, 4)),
        "SWORE" to listOf(Cell(3, 3), Cell(2, 3), Cell(2, 2), Cell(1, 3), Cell(2, 4)),
        "SWORN" to listOf(Cell(3, 3), Cell(2, 3), Cell(2, 2), Cell(1, 3), Cell(0, 2)),
    )

    private fun lengthPuzzle() = StrandsPuzzle(
        date = "2026-12-21",
        number = 2,
        clue = "Winter weather",
        rows = listOf("WINTRY", "FLURRY", "SNOWED", "FROSTS"),
        crossing = StrandsAnswer("FLURRY", (0..5).map { Cell(1, it) }),
        crossingDisplay = "FLURRY",
        themes = listOf(
            StrandsAnswer("SNOW", listOf(Cell(2, 0), Cell(2, 1), Cell(2, 2), Cell(2, 3))),
            StrandsAnswer("FROST", listOf(Cell(3, 0), Cell(3, 1), Cell(3, 2), Cell(3, 3), Cell(3, 4))),
            StrandsAnswer("WINTRY", (0..5).map { Cell(0, it) }),
        ),
        validWords = setOf("SNOW", "FROST", "WINTRY", "FLURRY") + lengthBonus.keys,
    )

    /** Trace a word on the length puzzle: an answer uses its served cells, a
     *  bonus word its [lengthBonus] path. */
    private fun StrandsGame.findLength(word: String): StrandsSubmission? {
        val cells = state.puzzle.answers.firstOrNull { it.word == word }?.cells
            ?: lengthBonus.getValue(word)
        return trace(cells)
    }

    private fun StrandsGame.findLengthBonus(vararg words: String) = words.forEach { findLength(it) }

    /**
     * A 4×4 board whose theme word OBOE has a **repeated letter** (the two
     * O's at spelling positions 0 and 2). Its cells form a 2×2 block, so the
     * two identical O's can be exchanged while the path stays 8-way connected.
     *
     *     O B A T
     *     O E D S      OBOE = (0,0)O (0,1)B (1,0)O (1,1)E
     *     N E A T      NEAT (crossing)
     *     T O P S
     */
    private fun swapPuzzle() = StrandsPuzzle(
        date = "2026-12-22",
        number = 3,
        clue = "A letter exchanged",
        rows = listOf("OBAT", "OEDS", "NEAT", "TOPS"),
        crossing = StrandsAnswer("NEAT", row(2)),
        crossingDisplay = "NEAT",
        themes = listOf(StrandsAnswer("OBOE", listOf(Cell(0, 0), Cell(0, 1), Cell(1, 0), Cell(1, 1)))),
        validWords = setOf("OBOE", "NEAT"),
    )

    // --- tracing -------------------------------------------------------------

    @Test
    fun `tapping builds a path and tapping the last letter submits`() {
        val game = StrandsGame(puzzle())
        row(1).forEach { game.tap(it) }
        assertEquals("DOGS", game.state.pathWord)
        game.tap(Cell(1, 3))
        assertEquals(StrandsSubmission("DOGS", StrandsFeedback.Theme), game.state.lastSubmission)
        assertEquals(listOf("DOGS"), game.state.found)
        assertTrue(game.state.path.isEmpty())
    }

    @Test
    fun `tap rules - cut back, restart elsewhere, lone letter clears, off-board ignored`() {
        val game = StrandsGame(puzzle())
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
        val game = StrandsGame(puzzle())
        game.dragTo(Cell(2, 0))
        game.dragTo(Cell(2, 1))
        game.dragTo(Cell(3, 3)) // not touching: ignored
        game.dragTo(Cell(2, 2))
        game.dragTo(Cell(2, 1)) // back onto the previous letter: step back
        assertEquals("BI", game.state.pathWord)
        game.dragTo(Cell(2, 2))
        game.dragTo(Cell(2, 3))
        game.release()
        assertEquals(StrandsFeedback.Theme, game.state.lastSubmission?.feedback)
        game.dragTo(Cell(0, 0))
        game.release() // a one-letter drag is just cleared
        assertTrue(game.state.path.isEmpty())
    }

    @Test
    fun `every submission outcome`() {
        val game = StrandsGame(puzzle())
        assertEquals(StrandsFeedback.TooShort, game.trace(listOf(Cell(0, 0), Cell(0, 1), Cell(0, 2)))?.feedback)
        assertEquals(StrandsFeedback.NotAWord, game.trace(listOf(Cell(3, 0), Cell(3, 1), Cell(2, 2), Cell(2, 3)))?.feedback)
        assertEquals(StrandsFeedback.NonTheme, game.find("COAT")?.feedback)
        assertEquals(StrandsFeedback.AlreadyFound, game.find("COAT")?.feedback)
        assertEquals(StrandsFeedback.Crossing, game.find("CATS")?.feedback)
        assertEquals(StrandsFeedback.AlreadyFound, game.find("CATS")?.feedback)
        assertEquals(listOf("COAT"), game.state.bonusWords)
        assertEquals(listOf(StrandsEvent.Crossing), game.state.events)
        assertTrue(game.state.crossingFirst)
    }

    @Test
    fun `a path longer than 24 letters is too long`() {
        val rows = List(5) { "AAAAAA" }
        val snake = (0 until 5).flatMap { r -> (0 until 6).map { c -> Cell(r, if (r % 2 == 0) c else 5 - c) } }
        val big = puzzle().copy(rows = rows)
        val game = StrandsGame(big)
        assertEquals(StrandsFeedback.TooLong, game.trace(snake.take(25))?.feedback)
    }

    @Test
    fun `an answer spelled on other letters never counts, not even as a bonus word`() {
        val twin = puzzle().copy(rows = listOf("CATS", "DOGS", "BIRD", "BIRD"))
        val game = StrandsGame(twin)
        assertEquals(StrandsFeedback.NotAWord, game.trace(row(3))?.feedback)
        assertTrue(game.state.bonusWords.isEmpty())
        assertEquals(StrandsFeedback.Theme, game.trace(row(2))?.feedback)
    }

    @Test
    fun `letters of found answers can be reused in bonus words`() {
        val game = StrandsGame(puzzle())
        game.find("DOGS")
        assertEquals(StrandsFeedback.NonTheme, game.find("GOAT")?.feedback)
    }

    @Test
    fun `an answer traced over its own cells with identical letters exchanged still counts as found`() {
        // strands-plan §1.3: "Duplicate letters can swap. An answer traced over
        // its own cells in a different order (two identical letters exchanged)
        // counts as found." OBOE's two O's sit at spelling positions 0 and 2;
        // exchanging them keeps the path 8-way connected and spells OBOE again,
        // so classify() must match it on the cell *set* and return Theme.
        val game = StrandsGame(swapPuzzle())
        val exchanged = listOf(Cell(1, 0), Cell(0, 1), Cell(0, 0), Cell(1, 1))
        val result = game.trace(exchanged)
        assertEquals("OBOE", result?.word)
        assertEquals(StrandsFeedback.Theme, result?.feedback)
        assertTrue(game.state.found.contains("OBOE"))
        assertEquals(1, game.state.foundCount)
    }

    // --- earned hints ---------------------------------------------------------

    @Test
    fun `three bonus words earn a hint - circle, then order, then find it first`() {
        val game = StrandsGame(puzzle())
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
            listOf(StrandsEvent.Hint, StrandsEvent.Hint, StrandsEvent.Theme, StrandsEvent.Hint),
            game.state.events,
        )
    }

    @Test
    fun `the crossing word is hinted only after every theme word, and hints are capped`() {
        val game = StrandsGame(puzzle())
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

    @Test
    fun `earned hints circle the shortest unfound theme across differing lengths, crossing last`() {
        // Plan §2.3: the game takes the shortest unfound theme word (themes are
        // served shortest-first); ties use puzzle order; the crossing word is
        // hinted only after every theme word is found. This puzzle's themes
        // differ in length (SNOW 4, FROST 5, WINTRY 6), so a selection that
        // ignored length (e.g. puzzle order alone, or longest-first) would
        // circle the wrong word. Each earned hint is paid for with 3 bonus words.
        val game = StrandsGame(lengthPuzzle())

        game.findLengthBonus("FLOW", "ROSE", "WORN") // 3 bonus words -> 1 hint
        assertEquals(EarnedHintResult.Circled, game.useEarnedHint())
        assertEquals("SNOW", game.state.hint?.word) // shortest unfound theme (4)
        assertEquals(listOf(Cell(2, 0), Cell(2, 1), Cell(2, 2), Cell(2, 3)), game.state.hintCells)

        game.findLength("SNOW")
        assertNull(game.state.hint) // finding the hinted word clears it

        game.findLengthBonus("WEST", "FROSTS", "SNOWED") // 6 bonus words
        assertEquals(EarnedHintResult.Circled, game.useEarnedHint())
        assertEquals("FROST", game.state.hint?.word) // now the shortest unfound (5)
        assertEquals(listOf(Cell(3, 0), Cell(3, 1), Cell(3, 2), Cell(3, 3), Cell(3, 4)), game.state.hintCells)

        game.findLength("FROST")
        assertNull(game.state.hint)

        game.findLengthBonus("SNORE", "WORE", "NOSE") // 9 bonus words
        assertEquals(EarnedHintResult.Circled, game.useEarnedHint())
        assertEquals("WINTRY", game.state.hint?.word) // the 6-letter theme
        assertEquals((0..5).map { Cell(0, it) }, game.state.hintCells)

        game.findLength("WINTRY")
        assertNull(game.state.hint)

        game.findLengthBonus("LURE", "SWORE", "SWORN") // 12 bonus words
        assertEquals(EarnedHintResult.Circled, game.useEarnedHint())
        assertEquals("FLURRY", game.state.hint?.word) // crossing only after every theme
        assertEquals((0..5).map { Cell(1, it) }, game.state.hintCells)
    }

    // --- stars, lightbulb, give up -------------------------------------------

    @Test
    fun `star rule`() {
        assertEquals(5, StrandsGame.starsFor(gaveUp = false, bulbUsed = false))
        assertEquals(4, StrandsGame.starsFor(gaveUp = false, bulbUsed = true))
        assertEquals(0, StrandsGame.starsFor(gaveUp = true, bulbUsed = true))
        assertEquals(0, StrandsGame.starsFor(gaveUp = true, bulbUsed = false))
    }

    @Test
    fun `first lightbulb open costs one star, later opens are free`() {
        val game = StrandsGame(puzzle())
        assertTrue(game.openBulb())
        assertFalse(game.openBulb())
        assertEquals(4, game.state.stars)
        listOf("CATS", "DOGS", "BIRD", "FISH").forEach { game.find(it) }
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(4, game.state.stars) // a solve always scores 1–5
    }

    @Test
    fun `opening the lightbulb after the game is free`() {
        val game = StrandsGame(puzzle())
        listOf("DOGS", "BIRD", "FISH", "CATS").forEach { game.find(it) }
        assertFalse(game.crossingFirst())
        assertFalse(game.openBulb())
        assertEquals(5, game.state.stars)
    }

    private fun StrandsGame.crossingFirst() = state.crossingFirst

    @Test
    fun `giving up breaks every star and freezes the board`() {
        val game = StrandsGame(puzzle())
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
        val game = StrandsGame(puzzle())
        game.find("DOGS")
        game.findBonus("COAT")
        game.openBulb()
        game.tap(Cell(2, 0))
        val saved = game.state

        val again = StrandsGame(puzzle())
        again.restore(saved)
        assertEquals(listOf("DOGS"), again.state.found)
        assertEquals(listOf("COAT"), again.state.bonusWords)
        assertTrue(again.state.bulbUsed)
        assertTrue(again.state.path.isEmpty())
        assertNull(again.state.lastSubmission)
    }

    @Test
    fun `a restored hint word no answer owns highlights nothing instead of crashing`() {
        // T3 baseline finding 3: restore() replaces the state wholesale, so a
        // corrupt/stale persisted snapshot can carry a hint for a word the
        // puzzle no longer has. hintCells must degrade to "highlight nothing"
        // (emptyList) rather than throw NoSuchElementException and crash the
        // board — matching the firstOrNull style of foundAnswer/useEarnedHint.
        val game = StrandsGame(puzzle())
        val corrupt = StrandsGameState(
            puzzle = puzzle(),
            found = listOf("DOGS"),
            hint = ActiveHint("GHOST", ordered = false), // no answer owns GHOST
        )
        game.restore(corrupt)
        assertEquals("GHOST", game.state.hint?.word) // the hint is still active …
        assertEquals(emptyList<Cell>(), game.state.hintCells) // … but highlights nothing
        assertEquals(5, game.state.stars) // and nothing else is disturbed
    }

    @Test
    fun `dismissFeedback retires a stale toast`() {
        // T4 input seam: a fresh drag can start in a gap (outside any cell),
        // so the previous submission's toast must not survive the gesture.
        // No intervening tap here: tap() clears lastSubmission itself, which
        // would leave dismissFeedback() on its "nothing to do" branch.
        val game = StrandsGame(puzzle())
        game.trace(listOf(Cell(0, 0), Cell(0, 1), Cell(0, 2)))
        assertEquals(StrandsFeedback.TooShort, game.state.lastSubmission?.feedback)
        assertNotNull(game.state.lastSubmission)
        game.dismissFeedback() // actually exercised
        assertNull(game.state.lastSubmission)
        assertEquals(emptyList<Cell>(), game.state.path)
        game.dismissFeedback() // idempotent
        assertNull(game.state.lastSubmission)
    }

    @Test
    fun `found cells know their answer`() {
        val game = StrandsGame(puzzle())
        game.find("FISH")
        assertEquals("FISH", game.state.foundAnswer(Cell(3, 2))?.word)
        assertNull(game.state.foundAnswer(Cell(0, 0)))
        assertEquals(1, game.state.foundCount)
        assertEquals(4, game.state.totalCount)
    }
}
