package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.WordleTile
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * The Wordle feedback palette (W4, contrast fix D51) — pure JVM, exact hex
 * values plus WCAG contrast guards. Kept out of [GameColours] (the Wordle hint
 * does not use the Connections swatches).
 *
 * D51: untried keys are light and ruled-out keys are dark in BOTH themes —
 * that is what makes a guessed-and-absent letter tellable from an untried
 * one. The guards below enforce the bug CLASS (a future palette tweak cannot
 * collapse the two roles back together), not just the reported instance.
 */
class WordleColoursTest {

    @Test
    fun `the light palette is verbatim from the source green yellow gray plus the light neutral key`() {
        val light = WordleColours.palette(isDark = false)
        assertEquals(0xFF6AAA64L, light.correct)
        assertEquals(0xFFC9B458L, light.present)
        assertEquals(0xFF787C7EL, light.absent)
        assertEquals(0xFFD3D6DAL, light.keyNeutral)
        assertEquals(0xFF1A1C1EL, light.keyNeutralGlyph)
    }

    @Test
    fun `the dark palette uses source-style grey — dark absent, light untried key`() {
        val dark = WordleColours.palette(isDark = true)
        assertEquals(0xFF538D4EL, dark.correct)
        assertEquals(0xFFB59F3BL, dark.present)
        // D51: ruled-out keys DARK, untried keys LIGHT — the source's own greys. The
        // old navy-cast pair (#4A4F57 absent vs #4E5561 untried) measured
        // 1.10:1 — a guessed-and-absent letter was invisible (user-reported).
        assertEquals(0xFF3A3A3CL, dark.absent)
        assertEquals(0xFF818384L, dark.keyNeutral)
        assertEquals(0xFF14161AL, dark.keyNeutralGlyph)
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

    /**
     * The reported bug's regression guard: a ruled-out key (absent) and an
     * untried key (keyNeutral) must stay tellable apart in BOTH themes. The
     * old dark palette failed this at 1.10:1; source-style grey measures
     * 2.98:1 (dark) and 2.89:1 (light).
     */
    @Test
    fun `a ruled-out key and an untried key stay tellable apart in both themes`() {
        val light = WordleColours.palette(isDark = false)
        val dark = WordleColours.palette(isDark = true)
        assertRatioAtLeast(2.5, light.absent, light.keyNeutral, "light absent vs light untried key")
        assertRatioAtLeast(2.5, dark.absent, dark.keyNeutral, "dark absent vs dark untried key")
    }

    /**
     * The palette owns the untried-key glyph colour (D51): it must stay
     * readable on the light untried key in both themes (WCAG AA normal text).
     */
    @Test
    fun `the glyph on an untried key is readable in both themes`() {
        val light = WordleColours.palette(isDark = false)
        val dark = WordleColours.palette(isDark = true)
        assertRatioAtLeast(4.5, light.keyNeutralGlyph, light.keyNeutral, "light glyph on untried key")
        assertRatioAtLeast(4.5, dark.keyNeutralGlyph, dark.keyNeutral, "dark glyph on untried key")
    }

    /**
     * The white letter on a ruled-out (absent) key must stay legible.
     *
     * Dark: source grey #3A3A3C with white clears WCAG AA normal text (measured
     * 11.35:1, floor 4.5:1).
     *
     * Light: the palette keeps verbatim from the source #787C7E (D51: light values
     * unchanged), and white on it measures 4.21:1 — just under WCAG AA's
     * 4.5:1 for normal text. That is accepted deliberately as source parity:
     * The source ships the same white glyph on the same grey #787C7E. The 4.2:1
     * floor is NOT a compliance claim — its job is to catch regressions
     * below the source's own legibility.
     */
    @Test
    fun `the white letter on a ruled-out key is readable in both themes`() {
        val white = 0xFFFFFFFFL
        val light = WordleColours.palette(isDark = false)
        val dark = WordleColours.palette(isDark = true)
        assertRatioAtLeast(4.5, white, dark.absent, "white on dark ruled-out key")
        assertRatioAtLeast(4.2, white, light.absent, "white on light ruled-out key (source parity)")
    }

    /**
     * Replaces the old "absent != #3A3A3C" equality test (which encoded the
     * navy-cast decision D51 reverses). D51 adopts the source's #3A3A3C, so the guard
     * against collapsing tiles into the app's #1A1C1E dark surface becomes a
     * ratio floor: measured 1.51:1, floor 1.4:1.
     */
    @Test
    fun `the dark absent tile still separates from the app dark surface`() {
        val dark = WordleColours.palette(isDark = true)
        val appDarkSurface = 0xFF1A1C1EL // Theme.kt
        assertRatioAtLeast(1.4, dark.absent, appDarkSurface, "dark absent vs app dark surface #1A1C1E")
    }

    // --- WCAG 2.x relative-luminance contrast helpers (pure) ---

    /** Asserts the WCAG contrast ratio of two opaque colours meets [minimum],
     *  naming the measured ratio in the failure message. */
    private fun assertRatioAtLeast(minimum: Double, a: Long, b: Long, label: String) {
        val ratio = contrastRatio(a, b)
        // Locale.ROOT: the failure text is a measured number, not prose — a
        // comma-decimal locale must not render "2,98" next to a "4.50" floor.
        assertTrue(
            "$label: measured contrast is ${String.format(Locale.ROOT, "%.2f", ratio)}:1, must be >= " +
                String.format(Locale.ROOT, "%.2f", minimum) + ":1",
            ratio >= minimum,
        )
    }

    /** WCAG contrast ratio between two opaque ARGB-8888 colours (1.0 … 21.0). */
    private fun contrastRatio(a: Long, b: Long): Double {
        val lighter = maxOf(relativeLuminance(a), relativeLuminance(b))
        val darker = minOf(relativeLuminance(a), relativeLuminance(b))
        return (lighter + 0.05) / (darker + 0.05)
    }

    /** WCAG 2.x relative luminance of an ARGB-8888 value (alpha ignored —
     *  every palette colour is opaque). */
    private fun relativeLuminance(argb: Long): Double {
        fun channel(shift: Int): Double {
            val c = ((argb shr shift) and 0xFFL) / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }
}