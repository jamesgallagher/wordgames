package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.WordleTile
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Wordle feedback palette (W4) — pure JVM, exact hex values from the
 * confirmed design checkpoint. Kept out of [GameColours] (the Wordle hint does
 * not use the Connections swatches).
 */
class WordleColoursTest {

    @Test
    fun `the light palette is NYT-verbatim green yellow gray plus the light neutral key`() {
        val light = WordleColours.palette(isDark = false)
        assertEquals(0xFF6AAA64L, light.correct)
        assertEquals(0xFFC9B458L, light.present)
        assertEquals(0xFF787C7EL, light.absent)
        assertEquals(0xFFD3D6DAL, light.keyNeutral)
    }

    @Test
    fun `the dark palette keeps NYT green and yellow but uses a navy-cast absent and key`() {
        val dark = WordleColours.palette(isDark = true)
        assertEquals(0xFF538D4EL, dark.correct)
        assertEquals(0xFFB59F3BL, dark.present)
        // NYT's #3A3A3C sits too close to the app's #1A1C1E dark surface; the
        // navy-cast gray separates submitted tiles from the background.
        assertEquals(0xFF4A4F57L, dark.absent)
        assertEquals(0xFF4E5561L, dark.keyNeutral)
    }

    @Test
    fun `tileColor maps each feedback state to its palette value`() {
        val light = WordleColours.palette(isDark = false)
        assertEquals(light.correct, WordleColours.tileColor(WordleTile.Correct, light))
        assertEquals(light.present, WordleColours.tileColor(WordleTile.Present, light))
        assertEquals(light.absent, WordleColours.tileColor(WordleTile.Absent, light))

        val dark = WordleColours.palette(isDark = true)
        assertEquals(dark.correct, WordleColours.tileColor(WordleTile.Correct, dark))
        assertEquals(dark.present, WordleColours.tileColor(WordleTile.Present, dark))
        assertEquals(dark.absent, WordleColours.tileColor(WordleTile.Absent, dark))
    }

    @Test
    fun `the dark absent is distinct from the dark surface so tiles separate`() {
        // The app's dark background/surface is #1A1C1E (Theme.kt); the tuned
        // absent must not collapse into it, nor be NYT's too-dark #3A3A3C — the
        // whole point of the navy-cast gray.
        val dark = WordleColours.palette(isDark = true)
        val appDarkSurface = 0xFF1A1C1EL
        assert(dark.absent != appDarkSurface) { "absent must separate from the dark surface" }
        assert(dark.absent != 0xFF3A3A3CL) { "absent must not be NYT's too-dark gray" }
        assert(dark.absent == 0xFF4A4F57L) { "absent is the navy-cast gray" }
    }
}