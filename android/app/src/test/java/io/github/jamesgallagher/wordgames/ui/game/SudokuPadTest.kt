package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import org.junit.Assert.assertEquals
import org.junit.Test

/** The number pad's "how many left" counts and their screen-reader labels. */
class SudokuPadTest {

    @Test
    fun `an empty board has nine of every digit left`() {
        assertEquals(List(9) { 9 }, sudokuDigitsLeft(List(SudokuGame.BOARD_SIZE) { 0 }))
    }

    @Test
    fun `every placed digit counts, right or wrong, and never below zero`() {
        val digits = MutableList(SudokuGame.BOARD_SIZE) { 0 }
        repeat(9) { digits[it] = 4 } // all nine 4s down
        digits[9] = 4 // a tenth, wrong copy
        digits[10] = 7
        val left = sudokuDigitsLeft(digits)
        assertEquals(0, left[3])
        assertEquals(8, left[6])
        assertEquals(9, left[0])
    }

    @Test
    fun `key labels say how many are left`() {
        assertEquals("Digit 4, all placed", sudokuKeyDescription(4, 0))
        assertEquals("Digit 2, 1 left", sudokuKeyDescription(2, 1))
        assertEquals("Digit 9, 5 left", sudokuKeyDescription(9, 5))
    }
}
