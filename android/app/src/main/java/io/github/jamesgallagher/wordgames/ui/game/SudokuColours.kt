package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.jamesgallagher.wordgames.ui.theme.isAppInDarkTheme

/**
 * The Sudoku board's palette, one per theme (D58), following the
 * [WordleColours] / [TrailsColours] convention: ARGB-8888 [Long]s, no Android
 * or Compose types, so the colours, their priority and their contrast are
 * pure-JVM unit-testable (AGENTS.md D26).
 *
 * The look keeps the NYT reference's warm peers and orange selection, with
 * two changes that every popular Sudoku app makes:
 * - **Your digits are a different colour from the puzzle's.** Givens (and
 *   cells the game revealed, which are just as fixed) are dark ink on a
 *   tinted face; digits the player typed are blue on a plain face, so a
 *   glance tells "mine, can change" from "the puzzle's".
 * - **A real dark board.** The old board stayed paper-white in dark mode,
 *   a glaring sheet whose near-black border vanished into the surface.
 */
object SudokuColours {

    data class Palette(
        /** The board's outer frame. */
        val outerBorder: Long,
        /** Lines between the 3×3 boxes. */
        val boxLine: Long,
        /** Thin lines between cells. */
        val cellLine: Long,
        /** A cell the player can fill (empty or holding their own digit). */
        val open: Long,
        /** A fixed cell: a given, or a cell the game revealed. */
        val fixed: Long,
        /** Peer of the selected cell (same row, column or box), open. */
        val peerOpen: Long,
        /** Peer of the selected cell, fixed. */
        val peerFixed: Long,
        /** The selected cell. */
        val selected: Long,
        /** Cells holding the same digit as the selected cell. */
        val sameNumber: Long,
        /** Small dot on a conflicting or checked-wrong digit. */
        val conflict: Long,
        /** Digits of givens and revealed cells. */
        val fixedDigit: Long,
        /** Digits the player entered. */
        val enteredDigit: Long,
        /** Any digit on the selected (orange) cell. */
        val selectedDigit: Long,
        /** Keypad key face. */
        val key: Long,
        /** Keypad glyph. */
        val keyGlyph: Long,
    ) {
        /** Every face a digit can sit on, for the contrast guard. */
        val faces: List<Long> get() = listOf(open, fixed, peerOpen, peerFixed, sameNumber)
    }

    private val Light = Palette(
        outerBorder = 0xFF1A1C1EL,
        boxLine = 0xFF5F6368L,
        cellLine = 0xFFD3D7DCL,
        open = 0xFFFFFFFFL,
        fixed = 0xFFECEEF1L,
        peerOpen = 0xFFFBEED0L,
        peerFixed = 0xFFEEDFC0L,
        selected = 0xFFFB9F00L,
        sameNumber = 0xFFF7C976L,
        conflict = 0xFFC62828L,
        fixedDigit = 0xFF1A1C1EL,
        enteredDigit = 0xFF1552A0L,
        selectedDigit = 0xFF1A1C1EL,
        key = 0xFFE3E6EAL,
        keyGlyph = 0xFF1A1C1EL,
    )

    private val Dark = Palette(
        outerBorder = 0xFFC4C9D0L,
        boxLine = 0xFF8A9099L,
        cellLine = 0xFF3A3F45L,
        open = 0xFF202326L,
        fixed = 0xFF2E3237L,
        peerOpen = 0xFF332C1EL,
        peerFixed = 0xFF3D3626L,
        selected = 0xFFF0A020L,
        sameNumber = 0xFF5C4010L,
        conflict = 0xFFFF7A5CL,
        fixedDigit = 0xFFE6E8EBL,
        enteredDigit = 0xFF8AB8F5L,
        selectedDigit = 0xFF14161AL,
        key = 0xFF2E3237L,
        keyGlyph = 0xFFE6E8EBL,
    )

    fun palette(isDark: Boolean): Palette = if (isDark) Dark else Light

    /** Both palettes, for the contrast guard. */
    val all: List<Palette> get() = listOf(Light, Dark)

    /**
     * Cell background by visual state. Priority: the selected cell wins, then
     * the same-number highlight, then the peer tint, then the plain faces.
     * [fixed] is a given or a revealed cell.
     */
    fun cellBackground(palette: Palette, selected: Boolean, sameNumber: Boolean, peer: Boolean, fixed: Boolean): Long =
        when {
            selected -> palette.selected
            sameNumber -> palette.sameNumber
            peer && fixed -> palette.peerFixed
            peer -> palette.peerOpen
            fixed -> palette.fixed
            else -> palette.open
        }

    /** Digit colour: dark on the orange selection, else by who placed it. */
    fun digitColour(palette: Palette, selected: Boolean, fixed: Boolean): Long = when {
        selected -> palette.selectedDigit
        fixed -> palette.fixedDigit
        else -> palette.enteredDigit
    }
}

/** The current theme's [SudokuColours.Palette]. */
@Composable
fun rememberSudokuPalette(): SudokuColours.Palette {
    val isDark = isAppInDarkTheme()
    return remember(isDark) { SudokuColours.palette(isDark) }
}
