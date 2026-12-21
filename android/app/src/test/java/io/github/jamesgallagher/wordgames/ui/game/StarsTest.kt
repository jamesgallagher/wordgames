package io.github.jamesgallagher.wordgames.ui.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.pow

/**
 * W2: [StarRow]'s total is parameterised ([totalStars], default
 * [DEFAULT_TOTAL_STARS] = 5) so the row is no longer coupled to Connections.
 * The row's pure initial-slot logic lives in [starSlotProgress], so the
 * parameterisation is unit-testable without a Compose host (AGENTS.md D26 — the
 * logic runs for real; only rendering is out of unit-test scope).
 */
class StarsTest {

    @Test
    fun `the default total keeps the connections five-star row identical`() {
        // D34: Connections starts at five — the default preserves it exactly.
        assertEquals(5, DEFAULT_TOTAL_STARS)
        // Settled at 3 stars: slots 0-2 whole, slots 3-4 fallen.
        val progress = starSlotProgress(DEFAULT_TOTAL_STARS, stars = 3, startStars = 3)
        assertEquals(5, progress.size)
        assertEquals(listOf(0f, 0f, 0f, 1f, 1f), progress)
    }

    @Test
    fun `a row scales to whatever total a game passes`() {
        // The total is a parameter, not a Connections constant: a six-star game
        // gets six slots (two held → four fallen).
        val progress = starSlotProgress(6, stars = 2, startStars = 2)
        assertEquals(6, progress.size)
        assertEquals(listOf(0f, 0f, 1f, 1f, 1f, 1f), progress)
    }

    @Test
    fun `a restored game shows its stars settled — nothing to animate`() {
        // stars == startStars: every held slot is whole, every lost slot already
        // fallen (the animation has nothing to crack).
        val progress = starSlotProgress(5, stars = 4, startStars = 4)
        assertEquals(listOf(0f, 0f, 0f, 0f, 1f), progress)
    }

    @Test
    fun `coming back from the hint screen starts from what was last seen`() {
        // startStars (5) is what the player last saw; stars (3) is now. Every
        // slot below max(startStars, stars) starts whole — StarRow's
        // LaunchedEffect then cracks the slots >= stars (3, 4).
        val progress = starSlotProgress(5, stars = 3, startStars = 5)
        assertEquals(listOf(0f, 0f, 0f, 0f, 0f), progress)
    }

    @Test
    fun `an empty row has no slots`() {
        assertEquals(emptyList<Float>(), starSlotProgress(0, stars = 0, startStars = 0))
    }

    /**
     * A4 polish: a zero-star result is conveyed by five empty outlines on every
     * game's loss screen (no star-count text line). The old 20%-alpha grey was
     * almost invisible on a light surface. Guard the CLASS: the outline must
     * clear WCAG's 3:1 non-text contrast floor on both the light (#FCFCFF) and
     * dark (#1A1C1E) game surfaces from Theme.kt (D58).
     */
    @Test
    fun `an empty star outline is clearly visible in both themes`() {
        assertRatioAtLeast(3.0, STAR_EMPTY_ARGB, 0xFFFCFCFFL, "empty star on light surface")
        assertRatioAtLeast(3.0, STAR_EMPTY_ARGB, 0xFF1A1C1EL, "empty star on dark surface")
        // Must stay an outline, never read as a filled gold star.
        assertTrue(STAR_EMPTY_ARGB != 0xFFF5B800L)
        // The luminance helper below ignores alpha, so guard the constant's
        // opacity explicitly: a translucent grey with the same RGB (e.g.
        // 0x33909090) would slip past the contrast checks above while being
        // almost invisible on screen (UI polish review note).
        assertEquals(0xFFL, STAR_EMPTY_ARGB shr 24) // fully opaque — top byte 0xFF
    }

    /** Asserts the WCAG contrast ratio of two opaque colours meets [minimum]. */
    private fun assertRatioAtLeast(minimum: Double, a: Long, b: Long, label: String) {
        val ratio = contrastRatio(a, b)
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

    /** WCAG 2.x relative luminance of an ARGB-8888 value (alpha ignored). */
    private fun relativeLuminance(argb: Long): Double {
        fun channel(shift: Int): Double {
            val c = ((argb shr shift) and 0xFFL) / 255.0
            return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }
}