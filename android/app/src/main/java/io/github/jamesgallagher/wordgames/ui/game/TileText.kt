package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize

/** Tile text ready to draw: [text] has its line break already placed. */
internal data class FittedTileText(val text: String, val style: TextStyle)

/**
 * Every way to lay [content] out on a tile: on one line, or on two lines broken
 * at a space. A single word (hyphenated words included) has only the one-line
 * layout, so it can never be split across lines.
 */
internal fun tileTextLayouts(content: String): List<String> {
    val words = content.trim().split(Regex("\\s+"))
    return listOf(words.joinToString(" ")) + (1 until words.size).map { split ->
        words.take(split).joinToString(" ") + "\n" + words.drop(split).joinToString(" ")
    }
}

/**
 * Fits [content] into [maxWidth] x [maxHeight] pixels. Text that fits keeps the
 * [base] size; otherwise the layout that needs the least shrinking wins, and the
 * font shrinks just enough to fit. The text is measured rather than its letters
 * counted, because letter widths differ and the player may use larger system text.
 *
 * Draw the result with `softWrap = false`: the line break is already in the text.
 */
internal fun fitTileText(
    content: String,
    base: TextStyle,
    maxWidth: Int,
    maxHeight: Int,
    measurer: TextMeasurer,
    density: Density,
): FittedTileText {
    fun measure(text: String, style: TextStyle): IntSize =
        measurer.measure(text, style, softWrap = false, density = density).size

    fun scaleToFit(size: IntSize): Float =
        minOf(1f, maxWidth / size.width.toFloat(), maxHeight / size.height.toFloat())

    // Least shrinking first; on a tie the one-line layout, then the narrowest split.
    val (text, size) = tileTextLayouts(content)
        .map { it to measure(it, base) }
        .sortedWith(
            compareByDescending<Pair<String, IntSize>> { scaleToFit(it.second) }
                .thenBy { '\n' in it.first }
                .thenBy { it.second.width },
        )
        .first()

    var scale = scaleToFit(size)
    if (scale >= 1f || scale <= 0f) return FittedTileText(text, base)

    // Text does not scale perfectly linearly (glyph rounding), so check and nudge.
    var style = base.scaledBy(scale, density)
    while (scale > MIN_SCALE && scaleToFit(measure(text, style)) < 1f) {
        scale *= 0.98f
        style = base.scaledBy(scale, density)
    }
    return FittedTileText(text, style)
}

/** Stops the nudging on a tile with practically no room; no real word gets here. */
private const val MIN_SCALE = 0.1f

/** Scales in pixels: Android 14's large-text setting makes sp sizes non-linear. */
private fun TextStyle.scaledBy(scale: Float, density: Density): TextStyle = with(density) {
    copy(
        fontSize = (fontSize.toPx() * scale).toSp(),
        lineHeight = if (lineHeight.isSp) (lineHeight.toPx() * scale).toSp() else lineHeight,
        letterSpacing = if (letterSpacing.isSp) (letterSpacing.toPx() * scale).toSp() else letterSpacing,
    )
}
