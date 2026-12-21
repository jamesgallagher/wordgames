package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure board helpers (A3) — no Compose host, no mocks (AGENTS.md D26):
 * peer highlighting, duplicate-digit red dots, cell-face priority and the
 * TalkBack labels.
 */
class SudokuBoardStateTest {

    @Test
    fun `row column and box indices follow the row-major 9x9 board`() {
        assertEquals(0, sudokuRow(0))
        assertEquals(8, sudokuColumn(8))
        assertEquals(1, sudokuRow(9))
        assertEquals(0, sudokuColumn(9))
        assertEquals(8, sudokuRow(80))
        assertEquals(8, sudokuColumn(80))
        assertEquals(0, sudokuBox(0))
        assertEquals(0, sudokuBox(20)) // row 2, column 2
        assertEquals(1, sudokuBox(12)) // row 1, column 3
        assertEquals(4, sudokuBox(40)) // row 4, column 4
        assertEquals(8, sudokuBox(80))
    }

    @Test
    fun `peers are the same row column or box, never the cell itself`() {
        val peers = sudokuPeers(40) // row 4, column 4, centre box
        assertTrue(36 in peers) // same row
        assertTrue(4 in peers) // same column
        assertTrue(30 in peers) // same box, diagonal
        assertFalse(40 in peers)
        assertFalse(0 in peers) // unrelated
        assertEquals(20, peers.size) // 8 row + 8 column + 4 box corners
    }

    @Test
    fun `a clean board has no duplicate dots`() {
        val digits = List(SudokuGame.BOARD_SIZE) { cell ->
            val row = cell / 9
            val col = cell % 9
            ((col + 3 * row + row / 3) % 9) + 1
        }
        assertTrue(sudokuConflicts(digits).isEmpty())
        assertTrue(sudokuConflicts(List(SudokuGame.BOARD_SIZE) { 0 }).isEmpty())
    }

    @Test
    fun `a duplicate in a row column or box marks both cells only`() {
        val digits = MutableList(SudokuGame.BOARD_SIZE) { 0 }
        digits[0] = 3
        digits[8] = 3 // same row
        digits[72] = 3 // same column
        digits[10] = 3 // same box as 0
        digits[40] = 7 // a lone digit
        assertEquals(setOf(0, 8, 72, 10), sudokuConflicts(digits))
    }

    @Test
    fun `no duplicate is reported when the same digit is in unrelated units`() {
        val digits = MutableList(SudokuGame.BOARD_SIZE) { 0 }
        digits[0] = 5
        digits[40] = 5 // different row, column and box
        assertTrue(sudokuConflicts(digits).isEmpty())
    }

    @Test
    fun `the same-number highlight picks every other cell with the selected digit`() {
        val digits = MutableList(SudokuGame.BOARD_SIZE) { 0 }
        digits[0] = 6
        digits[8] = 6
        digits[40] = 6
        assertEquals(setOf(8, 40), sudokuSameNumberCells(digits, 0))
        assertTrue(sudokuSameNumberCells(digits, null).isEmpty())
        assertTrue(sudokuSameNumberCells(digits, 1).isEmpty()) // selected cell empty
    }

    @Test
    fun `cell faces follow the selected, same-number and peer priority`() {
        val faces = SudokuColours
        assertEquals(faces.SELECTED, faces.cellBackground(true, true, true, true))
        assertEquals(faces.SAME_NUMBER, faces.cellBackground(false, true, true, false))
        assertEquals(faces.PEER_FILLED, faces.cellBackground(false, false, true, true))
        assertEquals(faces.PEER_EMPTY, faces.cellBackground(false, false, true, false))
        assertEquals(faces.FILLED, faces.cellBackground(false, false, false, true))
        assertEquals(faces.EMPTY, faces.cellBackground(false, false, false, false))
    }

    @Test
    fun `cell descriptions name the position, digit and state`() {
        assertTrue(sudokuCellDescription(0, 5, given = true, revealed = false, selected = false, marked = false)
            .startsWith("Row 1, column 1, given 5"))
        assertEquals(
            "Row 1, column 2, empty, selected",
            sudokuCellDescription(1, 0, false, false, true, false),
        )
        assertEquals(
            "Row 9, column 9, 7, revealed, wrong",
            sudokuCellDescription(80, 7, false, true, false, true),
        )
    }
}
