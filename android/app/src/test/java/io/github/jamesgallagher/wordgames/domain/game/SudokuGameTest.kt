package io.github.jamesgallagher.wordgames.domain.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Sudoku engine tests (card A2) — pure JUnit, zero mocks (D26). The clock is
 * injected (D41): a plain [FakeClock] the tests advance by hand, so no test
 * sleeps, polls or retries. The board is a genuinely valid 9×9 grid built by
 * the standard cyclic construction, kept small enough to read.
 */
class SudokuGameTest {

    /**
     * A valid 9×9 solution by the standard cyclic construction
     * `digit = ((col + 3·row + row/3) mod 9) + 1`: every row, column and 3×3
     * box holds 1–9 exactly once. The engine never validates sudoku rules (the
     * server does, plan §4.1), but a valid grid keeps the fixtures honest.
     */
    private fun solvedGrid(): List<Int> = (0 until 81).map { i ->
        val row = i / 9
        val col = i % 9
        ((col + 3 * row + row / 3) % 9) + 1
    }

    /** Nine scattered givens; the other 72 cells are blanks. */
    private val givenCells = setOf(0, 1, 2, 10, 19, 28, 72, 79, 80)

    private fun puzzle() = SudokuPuzzle(
        date = "2026-12-21",
        difficulty = "easy",
        givens = List(81) { i -> if (i in givenCells) solvedGrid()[i] else 0 },
        solution = solvedGrid(),
        // source-style reveal order: a permutation of the blank cells (plan §1).
        hints = (0 until 81).filterNot { it in givenCells }.shuffled(Random(2026)),
    )

    /** Injectable clock (D41): the tests move it by hand. */
    private class FakeClock {
        var now: Long = 0
    }

    private fun game(clock: FakeClock = FakeClock()) = SudokuGame(puzzle()) { clock.now }

    /** Select [cell] and enter [digit]. */
    private fun SudokuGame.fill(cell: Int, digit: Int) {
        select(cell)
        enterDigit(digit)
    }

    /** Fill every blank with its solution digit. */
    private fun fillAllCorrect(game: SudokuGame) {
        val p = game.state.puzzle
        (0 until 81).filter { p.givens[it] == 0 }.forEach { cell ->
            game.fill(cell, p.solution[cell])
        }
    }

    /** A digit guaranteed wrong for [cell] (never equals its solution). */
    private fun wrongDigit(game: SudokuGame, cell: Int): Int =
        game.state.puzzle.solution[cell] % 9 + 1

    // ------------------------------------------------------------------
    // Board controls: entry, erase, undo, reset (plan §3)
    // ------------------------------------------------------------------

    @Test
    fun `digit entry fills the selected blank and tracks the selection`() {
        val game = game()
        assertNull(game.state.selected)
        val p = game.state.puzzle
        val given = (0 until 81).first { p.givens[it] != 0 }
        val blank = (0 until 81).first { p.givens[it] == 0 }

        assertTrue(game.select(given))
        assertEquals(given, game.state.selected)
        assertFalse(game.enterDigit(5)) // givens are fixed

        assertTrue(game.select(blank))
        assertTrue(game.enterDigit(4))
        assertEquals(4, game.state.entered[blank])
        assertFalse(game.enterDigit(4)) // same digit again: a no-op
        assertFalse(game.enterDigit(0)) // out of range
        assertFalse(game.enterDigit(10))

        assertFalse(game.select(81)) // off board
        assertFalse(game.select(-1))

        // No selection: nothing to fill.
        assertFalse(game().enterDigit(5))
    }

    @Test
    fun `erase clears the selected digit and refuses givens, reveals and empties`() {
        val game = game()
        val p = game.state.puzzle
        val given = (0 until 81).first { p.givens[it] != 0 }
        val blank = (0 until 81).first { p.givens[it] == 0 }

        game.select(given)
        assertFalse(game.erase()) // givens are fixed

        game.select(blank)
        assertFalse(game.erase()) // already empty

        game.enterDigit(7)
        assertTrue(game.erase())
        assertEquals(0, game.state.entered[blank])

        game.openHintsMenu()
        val revealed = p.hints[0]
        game.revealCell(revealed)
        game.select(revealed)
        assertFalse(game.erase()) // locked reveal

        // No selection: nothing to erase.
        assertFalse(game().erase())
    }

    @Test
    fun `undo reverses the last edit and empties the stack`() {
        val game = game()
        val p = game.state.puzzle
        val blanks = (0 until 81).filter { p.givens[it] == 0 }
        val c1 = blanks[0]
        val c2 = blanks[1]

        assertFalse(game.undo()) // nothing to undo

        game.fill(c1, 5)
        game.fill(c2, 7)
        game.erase() // selected is still c2
        assertEquals(0, game.state.entered[c2])

        assertTrue(game.undo()) // undo the erase: c2 back to 7
        assertEquals(7, game.state.entered[c2])
        assertTrue(game.undo()) // undo fill(c2, 7): c2 back to empty
        assertEquals(0, game.state.entered[c2])
        assertTrue(game.undo()) // undo fill(c1, 5): c1 back to empty
        assertEquals(0, game.state.entered[c1])
        assertFalse(game.undo()) // stack empty
    }

    @Test
    fun `reset clears entered digits and undo history but keeps reveals and is free`() {
        // §10.1: the "reset keeps the clock" clause needs a RUNNING clock to be
        // honest — start it and advance time before the reset, then assert the
        // elapsed stretch survives it.
        val clock = FakeClock()
        val game = game(clock)
        val p = game.state.puzzle
        val blank = (0 until 81).first { p.givens[it] == 0 }
        assertTrue(game.startClock())
        clock.now = 42_000
        game.fill(blank, 4)
        game.openHintsMenu()
        val revealed = p.hints[0]
        game.hint() // reveals a cell (and writes its solution digit into entered)

        assertTrue(game.resetPuzzle())
        assertEquals(List(81) { 0 }, game.state.entered) // entered digits only
        assertTrue(game.state.undo.isEmpty())
        assertTrue(revealed in game.state.revealed) // reveals are assistance — kept
        assertTrue(game.state.hintsMenuOpened) // reset never touches the menu flag
        assertEquals(42_000L, game.elapsedMs) // and never touches the clock (D35)
        assertNotNull(game.state.clockStartedAt) // the running stretch keeps running
    }

    @Test
    fun `revealing a cell purges its stale undo steps so undo never lies`() {
        // §10.2 class fix: a reveal overwrites the player's entry, so any undo
        // step targeting that cell is stale — undo() must return true only when
        // a step was actually undone and the board visibly changes.
        val game = game()
        val p = game.state.puzzle
        val hinted = p.hints[0]
        val chosen = p.hints.first { it != hinted }
        // A wrong digit in both cells — each leaves an undo step behind.
        game.fill(hinted, wrongDigit(game, hinted))
        game.fill(chosen, wrongDigit(game, chosen))
        game.openHintsMenu()

        assertEquals(hinted, game.hint()) // hint reveals → its step must go
        assertTrue(hinted in game.state.revealed)
        assertFalse(game.state.undo.any { it.cell == hinted })
        assertTrue(game.undo()) // only [chosen]'s step is left …
        assertEquals(0, game.state.entered[chosen])
        assertFalse(game.undo()) // … and the purge left nothing stale behind
        assertEquals(p.solution[hinted], game.state.entered[hinted]) // reveal untouched

        // revealCell takes the same path through reveal():
        val locked = p.hints.first { it != hinted && it != chosen }
        game.fill(locked, wrongDigit(game, locked))
        assertTrue(game.revealCell(locked))
        assertFalse(game.state.undo.any { it.cell == locked })
        assertFalse(game.undo()) // stack empty — no stale step to lie with
        assertEquals(p.solution[locked], game.state.entered[locked])
    }

    // ------------------------------------------------------------------
    // Hints/reveals menu (plan §0, §3)
    // ------------------------------------------------------------------

    @Test
    fun `opening the hints menu is free`() {
        val game = game()
        assertTrue(game.openHintsMenu())
        assertTrue(game.state.hintsMenuOpened)
        assertFalse(game.openHintsMenu()) // already open
        assertEquals(0, game.state.hintsUsed) // D64: no star for opening
    }

    @Test
    fun `each hint and each reveal cell counts as one hint used, checks are free`() {
        val game = game()
        game.openHintsMenu()
        val p = game.state.puzzle
        val first = p.hints[0]
        game.fill(first, wrongDigit(game, first))
        game.checkCell()
        game.checkPuzzle()
        assertEquals(0, game.state.hintsUsed) // checks cost nothing (D64)

        assertNotNull(game.hint())
        assertEquals(1, game.state.hintsUsed)
        assertNotNull(game.hint())
        assertEquals(2, game.state.hintsUsed)
        val blank = (0 until SudokuGame.BOARD_SIZE).first { cell ->
            p.givens[cell] == 0 && cell !in game.state.revealed
        }
        assertTrue(game.revealCell(blank))
        assertEquals(3, game.state.hintsUsed)
        // A rejected reveal (already revealed) costs nothing.
        assertFalse(game.revealCell(blank))
        assertEquals(3, game.state.hintsUsed)
        // Reset keeps the reveals, so it cannot refund a hint.
        game.resetPuzzle()
        assertEquals(3, game.state.hintsUsed)
    }

    @Test
    fun `menu actions are refused until the hints menu is opened`() {
        val game = game()
        val p = game.state.puzzle
        val cell = p.hints[0] // the first cell the source would hint
        game.fill(cell, wrongDigit(game, cell)) // a wrong digit, no menu

        assertNull(game.hint())
        assertNull(game.checkCell())
        assertTrue(game.checkPuzzle().isEmpty())
        assertFalse(game.revealCell(cell))

        assertTrue(game.openHintsMenu()) // free (D64)
        assertEquals(cell, game.hint()) // …and now the actions work
    }

    @Test
    fun `hint reveals the next blank in source order and locks it`() {
        val game = game()
        assertTrue(game.openHintsMenu())
        val p = game.state.puzzle
        val hints = p.hints

        assertEquals(hints[0], game.hint())
        assertEquals(hints[1], game.hint())
        assertEquals(hints[2], game.hint())

        // Each revealed cell holds its solution digit and is locked.
        assertEquals(p.solution[hints[0]], game.state.entered[hints[0]])
        assertTrue(hints[0] in game.state.revealed)
        game.select(hints[0])
        assertFalse(game.erase())
        assertFalse(game.enterDigit(1))
    }

    @Test
    fun `hint skips blanks the player already filled correctly`() {
        val game = game()
        game.openHintsMenu()
        val p = game.state.puzzle
        // Fill the second hint cell correctly out of order:
        game.fill(p.hints[1], p.solution[p.hints[1]])

        assertEquals(p.hints[0], game.hint()) // first hint cell still empty
        assertEquals(p.hints[2], game.hint()) // hints[1] skipped — already correct
        assertEquals(p.hints[3], game.hint())
    }

    @Test
    fun `hint replaces a wrong digit with the solution`() {
        val game = game()
        game.openHintsMenu()
        val p = game.state.puzzle
        val cell = p.hints[0]
        game.fill(cell, wrongDigit(game, cell))

        assertEquals(cell, game.hint())
        assertEquals(p.solution[cell], game.state.entered[cell])
        assertTrue(cell in game.state.revealed)
    }

    @Test
    fun `check cell answers whether the selected digit is correct`() {
        val game = game()
        assertNull(game.checkCell()) // menu not open
        game.openHintsMenu()
        assertNull(game.checkCell()) // nothing selected

        val p = game.state.puzzle
        val blank = (0 until 81).first { p.givens[it] == 0 }
        val given = (0 until 81).first { p.givens[it] != 0 }

        game.select(blank)
        assertNull(game.checkCell()) // empty blank — nothing to check

        game.enterDigit(p.solution[blank])
        assertEquals(true, game.checkCell())

        game.enterDigit(wrongDigit(game, blank))
        assertEquals(false, game.checkCell())

        game.select(given)
        assertEquals(true, game.checkCell()) // givens are correct

        val revealed = p.hints.first { it != blank }
        game.revealCell(revealed)
        game.select(revealed)
        assertEquals(true, game.checkCell())
    }

    @Test
    fun `check puzzle flags every wrong entered digit in board order`() {
        val game = game()
        game.openHintsMenu()
        val p = game.state.puzzle
        assertTrue(game.checkPuzzle().isEmpty()) // nothing entered yet

        val blanks = (0 until 81).filter { p.givens[it] == 0 }
        val first = blanks[0]
        val second = blanks[1]
        game.fill(first, wrongDigit(game, first))
        game.fill(second, wrongDigit(game, second))
        assertEquals(listOf(first, second), game.checkPuzzle())

        game.fill(first, p.solution[first]) // fix the first
        assertEquals(listOf(second), game.checkPuzzle())

        game.fill(second, p.solution[second])
        assertTrue(game.checkPuzzle().isEmpty())
    }

    @Test
    fun `reveal cell reveals a chosen blank and locks it`() {
        val game = game()
        assertFalse(game.revealCell(0)) // menu not open
        game.openHintsMenu()
        val p = game.state.puzzle
        val given = (0 until 81).first { p.givens[it] != 0 }
        assertFalse(game.revealCell(given)) // givens are fixed
        assertFalse(game.revealCell(81)) // off board
        assertFalse(game.revealCell(-1))

        val blank = (0 until 81).first { p.givens[it] == 0 }
        assertTrue(game.revealCell(blank))
        assertEquals(p.solution[blank], game.state.entered[blank])
        assertTrue(blank in game.state.revealed)

        assertFalse(game.revealCell(blank)) // already revealed
        game.select(blank)
        assertFalse(game.erase()) // locked
        assertFalse(game.enterDigit(1)) // locked

        // A blank that already holds its solution digit has nothing to reveal.
        val blank2 = (0 until 81).first { p.givens[it] == 0 && it != blank }
        game.fill(blank2, p.solution[blank2])
        assertFalse(game.revealCell(blank2))
    }

    @Test
    fun `a hint that fills the last blank wins`() {
        val game = game()
        game.openHintsMenu()
        val p = game.state.puzzle
        val last = p.hints.last()
        (0 until 81).filter { p.givens[it] == 0 && it != last }
            .forEach { game.fill(it, p.solution[it]) }
        assertEquals(last, game.hint())
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertNull(game.hint()) // the game is over
    }

    @Test
    fun `hints are capped at four, shared by Hint and Reveal Cell`() {
        val game = game()
        game.openHintsMenu()
        val p = game.state.puzzle
        assertEquals(SudokuGame.MAX_HINTS, game.state.hintsLeft)
        repeat(3) { assertNotNull(game.hint()) }
        assertEquals(1, game.state.hintsLeft)
        val blank = (0 until 81).first { p.givens[it] == 0 && it !in game.state.revealed }
        assertTrue(game.revealCell(blank)) // the fourth
        assertEquals(0, game.state.hintsLeft)

        // The fifth of either kind is refused and changes nothing.
        val before = game.state
        assertNull(game.hint())
        val other = (0 until 81).first { p.givens[it] == 0 && it !in game.state.revealed }
        assertFalse(game.revealCell(other))
        assertEquals(before, game.state)
        assertEquals(GameOutcome.Ongoing, game.state.outcome) // not a give-up

        // Checks stay free and available; the board can still be solved for 1★.
        game.checkPuzzle()
        fillAllCorrect(game)
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(1, game.state.stars) // band 5 − 4 hints
    }

    // ------------------------------------------------------------------
    // Stars — the §0 formula (D39 single source of truth)
    // ------------------------------------------------------------------

    @Test
    fun `the star formula covers every time band`() {
        fun stars(elapsedMs: Long) =
            SudokuGame.starsFor(solved = true, elapsedMs = elapsedMs, hintsUsed = 0)
        // ≤10 min → 5★
        assertEquals(5, stars(0))
        assertEquals(5, stars(600_000)) // boundary: exactly 10 minutes
        // ≤13 min → 4★
        assertEquals(4, stars(600_001))
        assertEquals(4, stars(780_000)) // boundary: exactly 13 minutes
        // ≤15 min → 3★
        assertEquals(3, stars(780_001))
        assertEquals(3, stars(900_000))
        // ≤17 min → 2★
        assertEquals(2, stars(900_001))
        assertEquals(2, stars(1_020_000))
        // over 17 min → 1★
        assertEquals(1, stars(1_020_001))
        assertEquals(1, stars(3_600_000))
    }

    @Test
    fun `each hint costs one star and a solve never scores below one`() {
        fun stars(elapsedMs: Long, hints: Int) =
            SudokuGame.starsFor(solved = true, elapsedMs = elapsedMs, hintsUsed = hints)
        assertEquals(4, stars(0, hints = 1))
        assertEquals(3, stars(0, hints = 2))
        assertEquals(2, stars(780_000, hints = 2))
        // The floor at 1: a solve keeps one star however many hints it took.
        assertEquals(1, stars(0, hints = 4))
        assertEquals(1, stars(0, hints = 40))
        assertEquals(1, stars(3_600_000, hints = 1))
        // Unsolved / gave-up ⇒ 0★.
        assertEquals(0, SudokuGame.starsFor(solved = false, elapsedMs = 0, hintsUsed = 0))
        assertEquals(0, SudokuGame.starsFor(solved = false, elapsedMs = 3_600_000, hintsUsed = 3))
    }

    @Test
    fun `solving wins with the stars the clock earned and stops the clock at the final digit`() {
        val clock = FakeClock()
        val game = game(clock)
        assertTrue(game.startClock())
        clock.now = 299_000
        fillAllCorrect(game)

        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(5, game.state.stars) // ≤10 min band
        assertEquals(299_000L, game.state.clockElapsedMs) // stopped at the final digit
        assertEquals(299_000L, game.elapsedMs)
        assertFalse(game.startClock()) // the game is over
    }

    @Test
    fun `hint stars are charged on a solved board, the menu itself is free`() {
        val clock = FakeClock()
        val game = game(clock)
        game.startClock()
        game.openHintsMenu() // free
        game.hint() // −1★
        game.hint() // −1★
        clock.now = 780_000
        fillAllCorrect(game)
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(2, game.state.stars) // band 4 − 2 hints
    }

    @Test
    fun `a slow solve with a hint still scores one star`() {
        val clock = FakeClock()
        val game = game(clock)
        game.startClock()
        game.openHintsMenu()
        game.hint()
        clock.now = 1_200_000 // over 17 min → band 1
        fillAllCorrect(game)
        assertEquals(1, game.state.stars) // floor at 1
    }

    // ------------------------------------------------------------------
    // Win detection, give up, clock
    // ------------------------------------------------------------------

    @Test
    fun `the board wins when every blank holds its solution digit`() {
        val game = game()
        val p = game.state.puzzle
        val blank = (0 until 81).first { p.givens[it] == 0 }
        game.fill(blank, wrongDigit(game, blank)) // one wrong digit
        assertEquals(GameOutcome.Ongoing, game.state.outcome)

        fillAllCorrect(game)
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertTrue(game.state.isSolved)
    }

    @Test
    fun `giving up loses with zero stars and freezes the board`() {
        val clock = FakeClock()
        val game = game(clock)
        assertTrue(game.startClock())
        val p = game.state.puzzle
        val blank = (0 until 81).first { p.givens[it] == 0 }
        game.fill(blank, 4)
        clock.now = 60_000

        assertTrue(game.revealPuzzle())
        assertEquals(GameOutcome.Lost, game.state.outcome)
        assertTrue(game.state.gaveUp)
        assertEquals(0, game.state.stars) // unsolved / gave-up ⇒ 0★
        assertEquals(60_000L, game.elapsedMs) // clock stopped
        assertFalse(game.revealPuzzle()) // already over
        assertFalse(game.enterDigit(5))
        assertFalse(game.erase())
        assertFalse(game.undo())
        assertFalse(game.resetPuzzle())
        assertFalse(game.select(blank))
        assertNull(game.hint())
        assertNull(game.checkCell())
        assertTrue(game.checkPuzzle().isEmpty())
        assertFalse(game.revealCell(blank))
        assertFalse(game.openHintsMenu())
        assertFalse(game.startClock())
    }

    @Test
    fun `the play clock counts while running and freezes when paused`() {
        val clock = FakeClock()
        val game = game(clock)
        assertFalse(game.pauseClock()) // not running

        assertTrue(game.startClock())
        assertFalse(game.startClock()) // already running
        clock.now = 1_000
        game.pauseClock()
        assertEquals(1_000L, game.elapsedMs)

        assertTrue(game.startClock())
        clock.now = 2_500
        assertEquals(2_500L, game.elapsedMs) // 1000 accumulated + 1500 running
        game.pauseClock()
        assertEquals(2_500L, game.elapsedMs)
    }

    // ------------------------------------------------------------------
    // Restore (D30 persistence seam, mirrors WordleGame.restore)
    // ------------------------------------------------------------------

    @Test
    fun `restore replaces the state wholesale and re-derives stars`() {
        val clock = FakeClock()
        val game = game(clock)
        game.startClock()
        game.openHintsMenu()
        game.hint()
        clock.now = 600_000
        fillAllCorrect(game) // wins and stops the clock
        val saved = game.state

        val again = game(clock)
        again.restore(saved)
        assertEquals(saved, again.state)
        assertEquals(GameOutcome.Won, again.state.outcome)
        assertEquals(4, again.state.stars) // band 5 − 1 hint, re-derived (D39)
    }
}