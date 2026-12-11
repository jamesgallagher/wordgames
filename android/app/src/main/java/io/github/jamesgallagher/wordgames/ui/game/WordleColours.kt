package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.foundation.isSystemInDarkTheme
import io.github.jamesgallagher.wordgames.domain.game.WordleTile

/**
 * The Wordle tile/keyboard feedback colours (W4) — a single source of truth,
 * kept OUT of [io.github.jamesgallagher.wordgames.domain.game.GameColours]:
 * the Wordle hint screen deliberately does not use the Connections swatches,
 * and coupling the two palettes would make each game's end depend on the
 * other's design.
 *
 * Values are ARGB-8888 [Long]s so this object stays free of Android types —
 * the colours and their tests remain pure JVM (the same convention
 * [GameColours] follows). The UI converts with the `Color(Long)` constructor
 * (the same one `ConnectionsScreen` uses for category swatches).
 *
 * **Palette rationale** (confirmed design checkpoint): NYT-verbatim green,
 * yellow and gray for the light theme; the dark theme keeps NYT's green and
 * yellow but uses a **navy-cast gray** for Absent (`#4A4F57`) instead of
 * NYT's `#3A3A3C`, so submitted tiles separate from the app's `#1A1C1E`
 * dark surface and echo the navy Material3 palette. The unpressed keyboard
 * key is a neutral per theme.
 */
object WordleColours {

    /** The four feedback/neutral colours for one theme. */
    data class Palette(
        /** Correct — the letter is in the word at this position. */
        val correct: Long,
        /** Present — the letter is in the word elsewhere. */
        val present: Long,
        /** Absent — the letter is not in the word. */
        val absent: Long,
        /** An unpressed keyboard key (no feedback seen for that letter yet). */
        val keyNeutral: Long,
    )

    /** Light theme: NYT-verbatim green/yellow/gray + the light neutral key. */
    private val Light = Palette(
        correct = 0xFF6AAA64L,
        present = 0xFFC9B458L,
        absent = 0xFF787C7EL,
        keyNeutral = 0xFFD3D6DAL,
    )

    /** Dark theme: NYT green/yellow, navy-cast Absent + neutral key. */
    private val Dark = Palette(
        correct = 0xFF538D4EL,
        present = 0xFFB59F3BL,
        absent = 0xFF4A4F57L,
        keyNeutral = 0xFF4E5561L,
    )

    /** The palette for [isDark] — the same dark-theme signal [WordGamesTheme] uses. */
    fun palette(isDark: Boolean): Palette = if (isDark) Dark else Light

    /** The ARGB fill for one submitted tile in [palette]. */
    fun tileColor(tile: WordleTile, palette: Palette): Long = when (tile) {
        WordleTile.Correct -> palette.correct
        WordleTile.Present -> palette.present
        WordleTile.Absent -> palette.absent
    }
}

/**
 * The current theme's [WordleColours.Palette], resolved from the same
 * dark-theme signal the app theme uses. Screens resolve it once and pass the
 * Compose colours down; the per-tile conversion is
 * [WordleColours.tileColor] + `Color(Long)`.
 */
@Composable
fun rememberWordlePalette(): WordleColours.Palette {
    val isDark = isSystemInDarkTheme()
    return remember(isDark) { WordleColours.palette(isDark) }
}