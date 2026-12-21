package io.github.jamesgallagher.wordgames.ui.menu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

/** The home screen palette: readable, distinct per game, safe for new games. */
class HomeColoursTest {

    private val shipped = listOf("connections", "wordle", "strands", "sudoku")
    private val future = (1..20).map { "future-$it" }

    @Test
    fun `text is readable on every button`() {
        val palettes = (shipped + future).map { HomeColours.button(it, available = true) } +
            HomeColours.comingSoon
        palettes.distinct().forEach { palette ->
            assertReadable(palette.text, palette.top)
            assertReadable(palette.text, palette.bottom)
        }
    }

    @Test
    fun `text is readable on the background and the letter tiles`() {
        HomeColours.background.forEach { assertReadable(HomeColours.ON_BACKGROUND, it) }
        HomeColours.tiles.forEach { assertReadable(HomeColours.INK, it) }
    }

    @Test
    fun `the title's W and G use the app icon's own colours`() {
        val icon = File("src/main/res/drawable/ic_launcher_foreground.xml").readText()
        val iconColours = Regex("fillColor=\"#([0-9A-F]{6})\"").findAll(icon)
            .map { 0xFF000000L or it.groupValues[1].toLong(16) }.toSet()
        assertEquals(
            iconColours,
            setOf(HomeColours.ICON_TILE, HomeColours.ICON_EDGE, HomeColours.ICON_LETTER),
        )
    }

    @Test
    fun `each shipped game has its own colour`() {
        val faces = shipped.map { HomeColours.button(it, available = true).bottom }
        assertEquals(shipped.size, faces.toSet().size)
    }

    @Test
    fun `an unknown game gets a bright colour no shipped game uses`() {
        val shippedPalettes = shipped.map { HomeColours.button(it, available = true) }
        future.map { HomeColours.button(it, available = true) }.forEach {
            assertTrue(it !in shippedPalettes)
            assertNotEquals(HomeColours.comingSoon, it)
        }
    }

    @Test
    fun `unavailable games are muted whatever their key`() {
        (shipped + future).forEach {
            assertEquals(HomeColours.comingSoon, HomeColours.button(it, available = false))
        }
    }

    /** WCAG AA contrast for body text. */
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
