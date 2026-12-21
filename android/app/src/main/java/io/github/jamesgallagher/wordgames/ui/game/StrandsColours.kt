package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.jamesgallagher.wordgames.ui.theme.isAppInDarkTheme

/**
 * The Strands palette (T4 designer card). Our own colours, **not** the
 * original's blue/yellow (D18/D42): navy `#1E2A4A`, cream `#F4E4C1` and
 * tan `#C9B07E` from the launcher icon (D23), with two sharp answer accents —
 * **teal** for theme words and **clay** for the crossing word. Found answers
 * keep those fills plus their connector line; the current trace is cream;
 * the two hint levels use a warm amber ring and a faint amber connector.
 *
 * ARGB-8888 [Long]s keep this object free of Android/Compose types (the same
 * convention [io.github.jamesgallagher.wordgames.domain.game.GameColours] and
 * [WordleColours] follow), so the palette and its precedence are pure-JVM
 * unit-testable. The board converts with `Color(Long)`.
 */
object StrandsColours {

    data class Palette(
        val boardTop: Long,
        val boardBottom: Long,
        val navy: Long,
        val cream: Long,
        val tan: Long,
        /** Theme answers — teal, ours. */
        val theme: Long,
        /** The crossing word — clay, ours. */
        val crossing: Long,
        val pathLine: Long,
        val hintRing: Long,
        val hintLine: Long,
        val submitRing: Long,
        val gridLine: Long,
        val letterPlain: Long,
        val letterOnFill: Long,
        val letterSelected: Long,
        /** Muted flash colour for a non-theme word (plan §1.3). */
        val muted: Long,
    )

    private val Light = Palette(
        boardTop = 0xFF25355FL,
        boardBottom = 0xFF16203AL,
        navy = 0xFF1E2A4AL,
        cream = 0xFFF4E4C1L,
        tan = 0xFFC9B07EL,
        theme = 0xFF3F887AL,
        crossing = 0xFFC46A4BL,
        pathLine = 0xFFF4E4C1L,
        hintRing = 0xFFE9B44CL,
        hintLine = 0xFFE9B44CL,
        submitRing = 0xFFE9B44CL,
        gridLine = 0x33C9B07EL,
        letterPlain = 0xFFF4E4C1L,
        letterOnFill = 0xFFFFFFFFL,
        letterSelected = 0xFF1E2A4AL,
        muted = 0xFF8C8674L,
    )

    private val Dark = Palette(
        boardTop = 0xFF1E2A4AL,
        boardBottom = 0xFF101830L,
        navy = 0xFF1E2A4AL,
        cream = 0xFFF4E4C1L,
        tan = 0xFFC9B07EL,
        theme = 0xFF4FA091L,
        crossing = 0xFFD97C5BL,
        pathLine = 0xFFF4E4C1L,
        hintRing = 0xFFE9B44CL,
        hintLine = 0xFFE9B44CL,
        submitRing = 0xFFE9B44CL,
        gridLine = 0x2AC9B07EL,
        letterPlain = 0xFFF4E4C1L,
        letterOnFill = 0xFFFFFFFFL,
        letterSelected = 0xFF1E2A4AL,
        muted = 0xFFA8A08BL,
    )

    fun palette(isDark: Boolean): Palette = if (isDark) Dark else Light

    /** The circle fill for a cell in [visual] state (found wins over selected). */
    fun cellFill(visual: StrandsCellVisual, palette: Palette): Long = when (visual) {
        StrandsCellVisual.Plain -> palette.navy
        StrandsCellVisual.Selected -> palette.cream
        StrandsCellVisual.FoundTheme -> palette.theme
        StrandsCellVisual.FoundCrossing -> palette.crossing
    }

    /** The letter colour on that fill. */
    fun letterColor(visual: StrandsCellVisual, palette: Palette): Long = when (visual) {
        StrandsCellVisual.Plain -> palette.letterPlain
        StrandsCellVisual.Selected -> palette.letterSelected
        StrandsCellVisual.FoundTheme, StrandsCellVisual.FoundCrossing -> palette.letterOnFill
    }

    /** Connector line colour for a found answer (drawn under the circles). */
    fun connectorColor(crossing: Boolean, palette: Palette): Long =
        if (crossing) palette.crossing else palette.theme
}

/** The current theme's [StrandsColours.Palette]. */
@Composable
fun rememberStrandsPalette(): StrandsColours.Palette {
    val isDark = isAppInDarkTheme()
    return remember(isDark) { StrandsColours.palette(isDark) }
}
