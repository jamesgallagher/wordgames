package io.github.jamesgallagher.wordgames.ui.menu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** The Christmas Eve palette keeps every word readable (WCAG AA, 4.5:1). */
class ChristmasColoursTest {

    @Test
    fun `title letters are readable on the lamplit tiles`() {
        assertEquals(7, ChristmasColours.tiles.size)
        ChristmasColours.tiles.forEach { assertReadable(HomeColours.INK, it) }
    }

    @Test
    fun `the gold line of text is readable wherever the sky shows through its chip`() {
        ChristmasColours.background.forEach { sky ->
            assertReadable(ChristmasColours.PILL_TEXT, over(ChristmasColours.PILL, sky))
        }
    }

    @Test
    fun `the footer and the refresh button stay readable on the night sky`() {
        ChristmasColours.background.forEach { sky ->
            assertReadable(HomeColours.ON_BACKGROUND, over(ChristmasColours.FOOTER, sky))
            assertReadable(HomeColours.ON_BACKGROUND, over(ChristmasColours.PILL, sky))
        }
        // The footer also sits over the snowy ground at the bottom of the village.
        assertReadable(HomeColours.ON_BACKGROUND, over(ChristmasColours.FOOTER, ChristmasColours.SNOW))
    }

    @Test
    fun `background gradient has a stop for every colour`() {
        assertEquals(ChristmasColours.background.size, ChristmasColours.backgroundStops.size)
        assertEquals(0f, ChristmasColours.backgroundStops.first())
        assertEquals(1f, ChristmasColours.backgroundStops.last())
    }

    /** [top] (with its alpha) laid over the opaque [under]. */
    private fun over(top: Long, under: Long): Long {
        val alpha = ((top shr 24) and 0xFF) / 255.0
        fun mix(shift: Int): Long {
            val a = (top shr shift) and 0xFF
            val b = (under shr shift) and 0xFF
            return Math.round(a * alpha + b * (1 - alpha)).toLong()
        }
        return 0xFF000000L or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }

    private fun assertReadable(text: Long, fill: Long) {
        val (dark, light) = listOf(luminance(text), luminance(fill)).sorted()
        val ratio = (light + 0.05) / (dark + 0.05)
        assertTrue("%08X on %08X is only %.2f:1".format(text, fill, ratio), ratio >= 4.5)
    }

    private fun luminance(argb: Long): Double {
        fun channel(shift: Int): Double {
            val value = ((argb shr shift) and 0xFF) / 255.0
            return if (value <= 0.03928) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }
}
