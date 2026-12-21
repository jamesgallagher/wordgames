package io.github.jamesgallagher.wordgames.ui.game

/**
 * The Sudoku board's palette (research/sudoku-plan.md §5.3), matched to the
 * NYT Sudoku reference: a paper-bright board with warm peers and two oranges
 * for the selection. ARGB-8888 [Long]s keep this object free of Android and
 * Compose types — the same convention as
 * [io.github.jamesgallagher.wordgames.ui.menu.HomeColours] and
 * [io.github.jamesgallagher.wordgames.domain.game.GameColours] — so the
 * colours, their priority and their contrast are pure-JVM unit-testable
 * (AGENTS.md D26).
 *
 * The board keeps this one look in light and dark mode (D58): like the NYT
 * web game it is a sheet of paper, and the games' theme colours the chrome
 * around it. Givens and entered digits are identical heavy black bold — only
 * the cell background and the red error dot distinguish them.
 */
object SudokuColours {

    /** Thick near-black outer border. */
    const val OUTER_BORDER: Long = 0xFF1A1A1AL

    /** Mid-grey lines between the 3×3 boxes. */
    const val BOX_LINE: Long = 0xFF989898L

    /** Thin light-grey lines between cells (also the keypad key face). */
    const val CELL_LINE: Long = 0xFFD8DDE2L

    /** Empty cell. */
    const val EMPTY: Long = 0xFFF8F8F8L

    /** Filled cell. */
    const val FILLED: Long = 0xFFD8D8D8L

    /** Empty peer of the selected cell. */
    const val PEER_EMPTY: Long = 0xFFF8E8C0L

    /** Filled peer of the selected cell. */
    const val PEER_FILLED: Long = 0xFFD0C0A8L

    /** The selected cell. */
    const val SELECTED: Long = 0xFFFB9F00L

    /** Cells holding the same digit as the selected cell. */
    const val SAME_NUMBER: Long = 0xFFE69000L

    /** Small bottom-right dot on a conflicting / duplicate digit. */
    const val CONFLICT_DOT: Long = 0xFFC33C00L

    /** Givens, entered digits and revealed digits: heavy black bold. */
    const val DIGIT: Long = 0xFF141414L

    /** Light-grey rounded keypad key. */
    const val KEY: Long = 0xFFD8DDE2L

    /** Digit / erase glyph on a keypad key. */
    const val KEY_GLYPH: Long = 0xFF1A1A1AL

    /** Every cell face, for the contrast guard. */
    val cellFaces: List<Long> = listOf(EMPTY, FILLED, PEER_EMPTY, PEER_FILLED, SELECTED, SAME_NUMBER)

    /**
     * Cell background by visual state. Priority (§5.3): the selected cell
     * wins, then the same-number highlight, then the peer tint (warm cream
     * when empty, khaki when filled), then the plain white/grey faces.
     */
    fun cellBackground(selected: Boolean, sameNumber: Boolean, peer: Boolean, filled: Boolean): Long = when {
        selected -> SELECTED
        sameNumber -> SAME_NUMBER
        peer && filled -> PEER_FILLED
        peer -> PEER_EMPTY
        filled -> FILLED
        else -> EMPTY
    }
}
