package io.github.jamesgallagher.wordgames.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density

/**
 * Text that always stays on one line: it keeps its normal size when it fits the
 * available width and shrinks just enough when it does not (narrow phones, large
 * system text). For names and key labels, which must never split mid-word.
 */
@Composable
fun OneLineText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current,
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val fitted = remember(text, style, constraints.maxWidth, measurer, density) {
            if (constraints.hasBoundedWidth) {
                fitOneLine(text, style, constraints.maxWidth, measurer, density)
            } else {
                style
            }
        }
        Text(text = text, color = color, style = fitted, maxLines = 1, softWrap = false)
    }
}

/**
 * Text that wraps as usual but never splits a word: it shrinks only when its
 * longest word is wider than the available width.
 */
@Composable
fun WholeWordsText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current,
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val fitted = remember(text, style, constraints.maxWidth, measurer, density) {
            if (constraints.hasBoundedWidth) {
                text.split(Regex("\\s+"))
                    .map { word -> fitOneLine(word, style, constraints.maxWidth, measurer, density) }
                    .minBy { it.fontSize.value }
            } else {
                style
            }
        }
        Text(text = text, color = color, style = fitted)
    }
}

/** [base], shrunk just enough for [text] to fit [maxWidth] pixels on one line. */
internal fun fitOneLine(
    text: String,
    base: TextStyle,
    maxWidth: Int,
    measurer: TextMeasurer,
    density: Density,
): TextStyle {
    fun width(style: TextStyle): Int =
        measurer.measure(text, style, softWrap = false, maxLines = 1, density = density).size.width

    val baseWidth = width(base)
    if (baseWidth <= maxWidth || maxWidth <= 0) return base

    // Text does not scale perfectly linearly (glyph rounding), so check and nudge.
    var scale = maxWidth / baseWidth.toFloat()
    var style = base.scaledBy(scale, density)
    while (scale > MIN_SCALE && width(style) > maxWidth) {
        scale *= 0.98f
        style = base.scaledBy(scale, density)
    }
    return style
}

/** Stops the nudging when there is practically no room. */
private const val MIN_SCALE = 0.1f

/** Scales in pixels: Android 14's large-text setting makes sp sizes non-linear. */
private fun TextStyle.scaledBy(scale: Float, density: Density): TextStyle = with(density) {
    copy(
        fontSize = (fontSize.toPx() * scale).toSp(),
        lineHeight = if (lineHeight.isSp) (lineHeight.toPx() * scale).toSp() else lineHeight,
        letterSpacing = if (letterSpacing.isSp) (letterSpacing.toPx() * scale).toSp() else letterSpacing,
    )
}
