package io.github.jamesgallagher.wordgames.ui.menu

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** A floating letter tile; [x]/[y] are fractions of the screen. */
private data class FloatingTile(
    val letter: String,
    val x: Float,
    val y: Float,
    val sizeDp: Float,
    val tilt: Float,
    val colour: Int,
)

// Mostly around the edges and the lower part, where the buttons leave room.
// Keep letters off the ends of the title: a Z there read as "WORD GAMESZ".
private val FloatingTiles = listOf(
    FloatingTile("A", 0.06f, 0.07f, 44f, -18f, 2),
    FloatingTile("Z", 0.56f, 0.033f, 36f, 16f, 4),
    FloatingTile("Q", 0.02f, 0.30f, 48f, 14f, 4),
    FloatingTile("K", 0.97f, 0.47f, 46f, -14f, 1),
    FloatingTile("E", 0.03f, 0.56f, 44f, -10f, 0),
    FloatingTile("P", 0.19f, 0.77f, 64f, -14f, 3),
    FloatingTile("L", 0.49f, 0.75f, 54f, 9f, 2),
    FloatingTile("A", 0.79f, 0.77f, 68f, 15f, 0),
    FloatingTile("Y", 0.36f, 0.86f, 72f, 11f, 1),
    FloatingTile("!", 0.64f, 0.86f, 58f, -12f, 4),
    FloatingTile("X", 0.06f, 0.87f, 50f, 20f, 2),
    FloatingTile("J", 0.95f, 0.87f, 52f, -20f, 3),
)

private const val RAYS = 14
private const val CONFETTI = 46

/**
 * The home screen's backdrop: a violet-to-magenta gradient, a slowly turning
 * sunburst, confetti, and letter tiles that bob gently. Purely decorative, so
 * it has no semantics. The animated values are read only while drawing, so
 * nothing recomposes per frame, and they stop when the system "remove
 * animations" setting is on.
 */
@Composable
fun HomeBackground(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "home background")
    val spin = transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(180_000, easing = LinearEasing)),
        label = "sunburst",
    )
    val bob = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(7_000, easing = LinearEasing)),
        label = "tiles",
    )

    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val letters = remember(measurer, density) {
        FloatingTiles.map { tile ->
            measurer.measure(
                text = tile.letter,
                style = TextStyle(
                    color = Color(HomeColours.INK),
                    // dp, not sp: the artwork must not outgrow its tile.
                    fontSize = with(density) { (tile.sizeDp * 0.56f).dp.toSp() },
                    fontWeight = FontWeight.Black,
                ),
            )
        }
    }
    val gradient = remember { Brush.verticalGradient(HomeColours.background.map { Color(it) }) }

    Canvas(modifier) {
        drawRect(gradient)
        drawSunburst(spin.value)
        drawConfetti()
        FloatingTiles.forEachIndexed { index, tile ->
            val wave = sin(2 * PI * (bob.value + index * 0.17)).toFloat()
            drawTile(tile, letters[index], wave)
        }
    }
}

private fun DrawScope.drawSunburst(angle: Float) {
    val centre = Offset(size.width / 2, size.height * 0.12f)
    val radius = hypot(size.width, size.height)
    val half = PI / RAYS / 2
    val rays = Path()
    repeat(RAYS) { ray ->
        val middle = 2 * PI * ray / RAYS
        rays.moveTo(centre.x, centre.y)
        for (side in listOf(middle - half, middle + half)) {
            rays.lineTo(
                centre.x + radius * cos(side).toFloat(),
                centre.y + radius * sin(side).toFloat(),
            )
        }
        rays.close()
    }
    rotate(angle, centre) { drawPath(rays, Color.White.copy(alpha = 0.08f)) }
    // A warm glow behind the title.
    val glow = size.width * 0.75f
    drawCircle(
        brush = Brush.radialGradient(
            listOf(Color(0x55FF7DBB), Color.Transparent),
            center = centre,
            radius = glow,
        ),
        radius = glow,
        center = centre,
    )
}

/** Evenly scattered (golden-ratio steps), so it looks random but never clumps. */
private fun DrawScope.drawConfetti() {
    repeat(CONFETTI) { i ->
        val centre = Offset(
            x = size.width * ((i * 0.618034f) % 1f),
            y = size.height * ((i + 0.5f) / CONFETTI),
        )
        val colour = Color(HomeColours.tiles[i % HomeColours.tiles.size]).copy(alpha = 0.6f)
        if (i % 2 == 0) {
            drawCircle(colour, radius = (2 + i % 3).dp.toPx(), center = centre)
        } else {
            val piece = Size(10.dp.toPx(), 4.dp.toPx())
            rotate(i * 47f, centre) {
                drawRoundRect(
                    color = colour,
                    topLeft = centre - Offset(piece.width / 2, piece.height / 2),
                    size = piece,
                    cornerRadius = CornerRadius(2.dp.toPx()),
                )
            }
        }
    }
}

private fun DrawScope.drawTile(tile: FloatingTile, letter: TextLayoutResult, wave: Float) {
    val side = tile.sizeDp.dp.toPx()
    val centre = Offset(size.width * tile.x, size.height * tile.y + wave * 7.dp.toPx())
    val topLeft = centre - Offset(side / 2, side / 2)
    val corner = CornerRadius(side * 0.2f)
    rotate(tile.tilt + wave * 4f, centre) {
        drawRoundRect(
            color = Color(HomeColours.INK).copy(alpha = 0.45f),
            topLeft = topLeft + Offset(0f, side * 0.1f),
            size = Size(side, side),
            cornerRadius = corner,
        )
        drawRoundRect(
            color = Color(HomeColours.tiles[tile.colour]),
            topLeft = topLeft,
            size = Size(side, side),
            cornerRadius = corner,
        )
        drawText(
            letter,
            topLeft = centre - Offset(letter.size.width / 2f, letter.size.height / 2f),
        )
    }
}
