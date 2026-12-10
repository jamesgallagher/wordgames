package io.github.jamesgallagher.wordgames.domain.game

/**
 * Single source of truth for the four Connections difficulty swatches
 * (research §5b; decision D5: the category order in the puzzle JSON encodes
 * difficulty — index 0 = Yellow … 3 = Purple).
 *
 * Values are ARGB-8888 [Long]s so this object stays free of Android/Compose
 * types — the engine and its tests remain pure JVM. The UI converts with
 * [androidx.compose.ui.graphics.Color] (the same Long constructor `Theme.kt`
 * uses). Stage B3's hint screen must reuse this mapping, never define its own
 * copy (card requirement 7).
 */
object GameColours {

    /** One difficulty swatch: display name + ARGB value (research §5b). */
    data class Swatch(val name: String, val argb: Long)

    private val swatches: List<Swatch> = listOf(
        Swatch("Yellow", 0xFFF0A81EL),
        Swatch("Green", 0xFF4CAA5AL),
        Swatch("Blue", 0xFF3D6FD4L),
        Swatch("Purple", 0xFF9B7BD4L),
    )

    /** Swatch for a colourIndex. Indices outside 0–3 clamp to the nearest end. */
    fun swatch(colourIndex: Int): Swatch =
        swatches[colourIndex.coerceIn(0, swatches.lastIndex)]

    /** Difficulty names, easiest → hardest. */
    val names: List<String> get() = swatches.map { it.name }
}
