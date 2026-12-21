package io.github.jamesgallagher.wordgames.ui.game

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * WCAG guards for the locked §5.3 palette: heavy black digits on every cell
 * face and keypad glyphs on their light-grey keys must stay readable in both
 * themes (the board keeps one paper-bright look, D58).
 */
class SudokuColoursTest {

    @Test
    fun `digits are readable on every cell face`() {
        SudokuColours.cellFaces.forEach { face ->
            assertReadable(SudokuColours.DIGIT, face, "digit on cell face")
        }
    }

    @Test
    fun `keypad glyphs are readable on their keys`() {
        assertReadable(SudokuColours.KEY_GLYPH, SudokuColours.KEY, "key glyph")
    }

    @Test
    fun `the red duplicate dot stands out on every cell face`() {
        SudokuColours.cellFaces.forEach { face ->
            val ratio = contrast(SudokuColours.CONFLICT_DOT, face)
            assertTrue("%08X dot on %08X is only %.2f:1".format(SudokuColours.CONFLICT_DOT, face, ratio), ratio >= 1.5)
        }
    }

    private fun assertReadable(text: Long, fill: Long, where: String) {
        val ratio = contrast(text, fill)
        assertTrue(
            "$where: %08X on %08X is only %.2f:1".format(text, fill, ratio),
            ratio >= 4.5,
        )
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
