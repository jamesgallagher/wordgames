package io.github.jamesgallagher.wordgames.ui.menu

/**
 * The Christmas Eve home screen palette (D56). ARGB-8888 [Long]s, like
 * [HomeColours], so contrast is pure-JVM unit-testable. The game buttons keep
 * their everyday colours.
 */
object ChristmasColours {

    /** Midnight sky, top to bottom, with [backgroundStops]. */
    val background: List<Long> = listOf(0xFF060A22L, 0xFF121B4DL, 0xFF2B2A66L, 0xFF3D3270L)
    val backgroundStops: List<Float> = listOf(0f, 0.45f, 0.75f, 1f)

    /** Warm lamplit letter tiles: O R D, then A M E S. */
    val tiles: List<Long> = listOf(
        0xFFFFE8A3L, 0xFFFFF3D6L, 0xFFFFD56BL,
        0xFFFFF3D6L, 0xFFFFE8A3L, 0xFFFFD56BL, 0xFFFFF3D6L,
    )
    const val TILE_EDGE: Long = 0xFFB8862EL
    const val TILE_GLOW: Long = 0x61FFD66BL

    /** "Santa's on his way!" chip: gold text on translucent midnight. */
    const val PILL: Long = 0x99060A22L
    const val PILL_TEXT: Long = 0xFFFFE8A3L
    const val FOOTER: Long = 0xD9060A22L

    const val MOON: Long = 0xFFFFF4D6L
    const val MOON_CRATER: Long = 0xFFEFE0B8L
    const val MOON_GLOW: Long = 0x59FFF0C8L
    const val STAR: Long = 0xFFFFFFFFL
    const val SNOW: Long = 0xFFFFFFFFL

    const val SILHOUETTE: Long = 0xFF0C1033L
    const val RUDOLPH: Long = 0xFFFF4D6DL
    const val STARDUST: Long = 0xFFFFD56BL

    const val HILL: Long = 0xFF2A2A66L
    const val PINE: Long = 0xFF14143AL
    const val TRUNK: Long = 0xFF5B3A29L
    const val HOUSE: Long = 0xFF1A1845L
    const val ROOF: Long = 0xFF221F57L
    const val WINDOW: Long = 0xFFFFD66BL
    const val WINDOW_GLOW: Long = 0x66FFD66BL
    const val DOOR: Long = 0xFF7E0A1CL
    const val WREATH: Long = 0xFF2E8B57L
    const val BERRY: Long = 0xFFD7263DL
    const val SMOKE: Long = 0x47FFFFFFL

    // Santa hat on the title's W.
    const val HAT: Long = 0xFFD7263DL
    const val HAT_SHADE: Long = 0xFFA4161AL
    const val HAT_FUR: Long = 0xFFFFFFFFL
    const val HAT_FUR_SHADE: Long = 0xFFE3E7EEL
}
