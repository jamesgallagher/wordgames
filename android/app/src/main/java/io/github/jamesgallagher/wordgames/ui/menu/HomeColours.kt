package io.github.jamesgallagher.wordgames.ui.menu

import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_STRANDS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE

/**
 * The home screen's palette: one vivid look in both light and dark mode.
 *
 * ARGB-8888 [Long]s keep this object free of Android/Compose types (the same
 * convention as [io.github.jamesgallagher.wordgames.domain.game.GameColours]),
 * so the colours and their contrast are pure-JVM unit-testable.
 */
object HomeColours {

    /** Dark ink for text on the bright buttons and tiles. */
    const val INK: Long = 0xFF1B1038L

    /** Text placed straight on the background. */
    const val ON_BACKGROUND: Long = 0xFFFFFFFFL

    // The app icon's letter tiles (D23, ic_launcher_foreground.xml): the W and
    // G of the title match them.
    const val ICON_TILE: Long = 0xFFF4E4C1L
    const val ICON_EDGE: Long = 0xFFC9B07EL
    const val ICON_LETTER: Long = 0xFF1E2A4AL

    /** One game button: a glossy face ([top] → [bottom]) on a darker [edge]. */
    data class ButtonPalette(
        val top: Long,
        val bottom: Long,
        val edge: Long,
        val text: Long = INK,
    )

    /** Background gradient, top to bottom. */
    val background: List<Long> = listOf(0xFF3A0CA3L, 0xFF7209B7L, 0xFFB5179EL)

    /** Letter tiles and confetti. */
    val tiles: List<Long> = listOf(
        0xFFFFD23FL, 0xFF4BE38FL, 0xFF45D9FBL, 0xFFFF9BCEL, 0xFFFFA563L,
    )

    private val sunshine = ButtonPalette(0xFFFFE066L, 0xFFFFBE0BL, 0xFFC77F00L)
    private val lime = ButtonPalette(0xFF7DF5A9L, 0xFF2ED573L, 0xFF12884AL)
    private val sky = ButtonPalette(0xFF86EBFFL, 0xFF22C7F2L, 0xFF0B7FA6L)
    private val candy = ButtonPalette(0xFFFFB8DCL, 0xFFFF7DBBL, 0xFFB93478L)
    private val tangerine = ButtonPalette(0xFFFFC38FL, 0xFFFF9142L, 0xFFB9560FL)
    // A3: Sudoku gets its own violet face (a grid game, distinct from the word games).
    private val violet = ButtonPalette(0xFFE9C7FFL, 0xFFB87AF0L, 0xFF6E35A8L)

    /** Muted face for "coming soon" games. */
    val comingSoon = ButtonPalette(0xFF6B5A99L, 0xFF574784L, 0xFF392C5EL, text = 0xFFFFFFFFL)

    private val futureGames = listOf(candy, tangerine)

    /**
     * The colours for a game. The registry is server-driven (D13), so a key
     * the app has never heard of still gets a bright, stable colour.
     */
    fun button(gameKey: String, available: Boolean): ButtonPalette = when {
        !available -> comingSoon
        gameKey == GAME_KEY_CONNECTIONS -> sunshine
        gameKey == GAME_KEY_WORDLE -> lime
        gameKey == GAME_KEY_STRANDS -> sky
        gameKey == GAME_KEY_SUDOKU -> violet
        else -> futureGames[gameKey.hashCode().mod(futureGames.size)]
    }
}
