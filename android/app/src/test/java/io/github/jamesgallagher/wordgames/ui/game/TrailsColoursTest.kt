package io.github.jamesgallagher.wordgames.ui.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * The Trails palette (T4): our own navy/cream/tan with teal theme words and a
 * clay crossing word — never the original's blue/yellow (D18/D42). Pure JVM,
 * no Compose host (AGENTS.md D26).
 */
class TrailsColoursTest {

    private val light = TrailsColours.palette(isDark = false)
    private val dark = TrailsColours.palette(isDark = true)

    @Test
    fun `the brand colours come from the letter-tile icon`() {
        assertEquals(0xFF1E2A4AL, light.navy)
        assertEquals(0xFFF4E4C1L, light.cream)
        assertEquals(0xFFC9B07EL, light.tan)
        // Both themes keep the brand colours.
        assertEquals(light.navy, dark.navy)
        assertEquals(light.cream, dark.cream)
        assertEquals(light.tan, dark.tan)
    }

    @Test
    fun `theme and crossing are our own distinct accents, not blue and yellow`() {
        assertEquals(0xFF3F887AL, light.theme)
        assertEquals(0xFFC46A4BL, light.crossing)
        assertNotEquals(light.theme, light.crossing)
        assertNotEquals(0xFF3D6FD4L, light.theme) // NYT Strands blue
        assertNotEquals(0xFFF0A81EL, light.crossing) // Connections yellow
    }

    @Test
    fun `the dark theme lifts the answer accents off its deeper board`() {
        assertEquals(0xFF4FA091L, dark.theme)
        assertEquals(0xFFD97C5BL, dark.crossing)
        assertNotEquals(light.theme, dark.theme)
        assertNotEquals(dark.boardBottom, dark.navy)
    }

    @Test
    fun `plain cells are navy, selected cells cream, found cells their answer colour`() {
        assertEquals(light.navy, TrailsColours.cellFill(TrailsCellVisual.Plain, light))
        assertEquals(light.cream, TrailsColours.cellFill(TrailsCellVisual.Selected, light))
        assertEquals(light.theme, TrailsColours.cellFill(TrailsCellVisual.FoundTheme, light))
        assertEquals(light.crossing, TrailsColours.cellFill(TrailsCellVisual.FoundCrossing, light))
    }

    @Test
    fun `letter colours stay readable on every fill`() {
        assertEquals(light.letterPlain, TrailsColours.letterColor(TrailsCellVisual.Plain, light))
        assertEquals(light.letterSelected, TrailsColours.letterColor(TrailsCellVisual.Selected, light))
        assertEquals(light.letterOnFill, TrailsColours.letterColor(TrailsCellVisual.FoundTheme, light))
        assertEquals(light.letterOnFill, TrailsColours.letterColor(TrailsCellVisual.FoundCrossing, light))
    }

    @Test
    fun `found answers keep the theme and crossing connector colours`() {
        assertEquals(light.theme, TrailsColours.connectorColor(crossing = false, light))
        assertEquals(light.crossing, TrailsColours.connectorColor(crossing = true, light))
    }
}
