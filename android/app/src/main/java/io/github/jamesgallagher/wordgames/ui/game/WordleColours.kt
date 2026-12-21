package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.jamesgallagher.wordgames.domain.game.WordleTile
import io.github.jamesgallagher.wordgames.ui.theme.isAppInDarkTheme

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
 * **Palette rationale** (D51): **untried keys are light and ruled-out keys
 * are dark in both themes**, because that is what makes a guessed-and-absent
 * letter tellable from an untried one. The old dark palette gave both roles
 * near-identical dark colours (`#4A4F57` vs `#4E5561` — 1.10:1, invisible);
 * the dark theme now uses the source's own greys: Absent `#3A3A3C` on a light
 * untried key `#818384`. The light theme keeps verbatim from the source values.
 *
 * The palette also owns the glyph colour drawn on an untried key
 * ([Palette.keyNeutralGlyph]): the UI must not borrow
 * `MaterialTheme.colorScheme.onSurface` there, which breaks once the untried
 * key is light in dark theme.
 */
object WordleColours {

    /** The feedback colours and the keyboard-key colours for one theme (D51). */
    data class Palette(
        /** Correct — the letter is in the word at this position. */
        val correct: Long,
        /** Present — the letter is in the word elsewhere. */
        val present: Long,
        /** Absent — the letter is not in the word (ruled out: DARK in both themes). */
        val absent: Long,
        /** An unpressed keyboard key (no feedback seen for that letter yet; LIGHT in both themes). */
        val keyNeutral: Long,
        /** The glyph drawn on an untried key ([keyNeutral]) — owned here so the
         *  UI never borrows `onSurface`, which is unreadable on a light key in
         *  dark theme. */
        val keyNeutralGlyph: Long,
    )

    /** Light theme: verbatim from the source green/yellow/gray + the light neutral key. */
    private val Light = Palette(
        correct = 0xFF6AAA64L,
        present = 0xFFC9B458L,
        absent = 0xFF787C7EL,
        keyNeutral = 0xFFD3D6DAL,
        keyNeutralGlyph = 0xFF1A1C1EL,
    )

    /** Dark theme: source green/yellow; source-style grey — dark Absent, light untried key (D51). */
    private val Dark = Palette(
        correct = 0xFF538D4EL,
        present = 0xFFB59F3BL,
        absent = 0xFF3A3A3CL,
        keyNeutral = 0xFF818384L,
        keyNeutralGlyph = 0xFF14161AL,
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
    val isDark = isAppInDarkTheme()
    return remember(isDark) { WordleColours.palette(isDark) }
}