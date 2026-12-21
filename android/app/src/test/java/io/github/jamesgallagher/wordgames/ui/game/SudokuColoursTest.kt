package io.github.jamesgallagher.wordgames.ui.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * WCAG guards for both Sudoku palettes (D58): every digit is readable on
 * every face it can sit on, the board's frame stands out from the game
 * surface, and the player's digits never share the puzzle's colour.
 */
class SudokuColoursTest {

    /** The games' surface colours (ui/theme/Theme.kt), light then dark. */
    private val surfaces = listOf(0xFFFCFCFFL, 0xFF1A1C1EL)

    @Test
    fun `given and entered digits are readable on every face in both themes`() {
        SudokuColours.all.forEach { palette ->
            palette.faces.forEach { face ->
                assertAtLeast(palette.fixedDigit, face, 4.5, "given digit")
                assertAtLeast(palette.enteredDigit, face, 4.5, "entered digit")
            }
        }
    }

    @Test
    fun `the selected cell's digit is readable`() {
        SudokuColours.all.forEach { assertAtLeast(it.selectedDigit, it.selected, 4.5, "selected digit") }
    }

    @Test
    fun `keypad glyphs are readable on their keys`() {
        SudokuColours.all.forEach { assertAtLeast(it.keyGlyph, it.key, 4.5, "key glyph") }
    }

    @Test
    fun `the conflict dot stands out on every face`() {
        SudokuColours.all.forEach { palette ->
            palette.faces.forEach { assertAtLeast(palette.conflict, it, 3.0, "conflict dot") }
        }
    }

    @Test
    fun `the board frame stands out from the game surface`() {
        SudokuColours.all.zip(surfaces).forEach { (palette, surface) ->
            assertAtLeast(palette.outerBorder, surface, 3.0, "outer border")
            assertAtLeast(palette.boxLine, palette.open, 3.0, "box line")
        }
    }

    @Test
    fun `entered digits look different from the puzzle's`() {
        SudokuColours.all.forEach { assertNotEquals(it.fixedDigit, it.enteredDigit) }
    }

    @Test
    fun `cell faces follow the selected, same-number and peer priority`() {
        val p = SudokuColours.palette(isDark = false)
        assertEquals(p.selected, SudokuColours.cellBackground(p, true, true, true, true))
        assertEquals(p.sameNumber, SudokuColours.cellBackground(p, false, true, true, false))
        assertEquals(p.peerFixed, SudokuColours.cellBackground(p, false, false, true, true))
        assertEquals(p.peerOpen, SudokuColours.cellBackground(p, false, false, true, false))
        assertEquals(p.fixed, SudokuColours.cellBackground(p, false, false, false, true))
        assertEquals(p.open, SudokuColours.cellBackground(p, false, false, false, false))
    }

    @Test
    fun `digit colour follows selection, then who placed it`() {
        val p = SudokuColours.palette(isDark = true)
        assertEquals(p.selectedDigit, SudokuColours.digitColour(p, selected = true, fixed = false))
        assertEquals(p.fixedDigit, SudokuColours.digitColour(p, selected = false, fixed = true))
        assertEquals(p.enteredDigit, SudokuColours.digitColour(p, selected = false, fixed = false))
    }

    private fun assertAtLeast(fg: Long, bg: Long, min: Double, where: String) {
        val ratio = contrast(fg, bg)
        assertTrue("$where: %08X on %08X is only %.2f:1".format(fg, bg, ratio), ratio >= min)
    }

    private fun contrast(a: Long, b: Long): Double {
        val (dark, light) = listOf(luminance(a), luminance(b)).sorted()
        return (light + 0.05) / (dark + 0.05)
    }

    private fun luminance(argb: Long): Double {
        fun channel(shift: Int): Double {
            val value = ((argb shr shift) and 0xFF) / 255.0
            return if (value <= 0.03928) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }
}
