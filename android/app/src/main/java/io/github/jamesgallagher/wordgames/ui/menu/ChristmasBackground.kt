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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/*
 * The Christmas Eve home screen (D56): a midnight sky with a full moon behind
 * the title's W, twinkling stars, falling snow, and Santa's sleigh flying over
 * a snowy village. Purely decorative, so it has no semantics. Animated values
 * are read only while drawing (nothing recomposes per frame) and stop when the
 * system "remove animations" setting is on; the sleigh then waits in view.
 *
 * The village and sleigh are drawn in a 390-unit-wide design space (the
 * mockup's phone width) scaled to the screen, anchored to the bottom.
 */

private fun c(argb: Long) = Color(argb)

private fun svgPath(d: String): Path = PathParser().parsePathString(d).toPath()

/** One snowflake or star; [x]/[y] are fractions of the screen. */
private class Speck(val x: Float, val y: Float, val radiusDp: Float, val alpha: Float)

/** Golden-ratio scatter: looks random, never clumps, same every launch. */
private fun scatter(count: Int, seed: Float, minRadius: Float, maxRadius: Float, minAlpha: Float, maxAlpha: Float) =
    List(count) { i ->
        Speck(
            x = (i * 0.618034f + seed) % 1f,
            y = (i * 0.381966f + seed * 1.7f) % 1f,
            radiusDp = minRadius + (maxRadius - minRadius) * ((i * 7) % 5) / 4f,
            alpha = minAlpha + (maxAlpha - minAlpha) * ((i * 5) % 9) / 8f,
        )
    }

private val BackSnow = scatter(30, 0.8f, 1f, 3f, 0.4f, 0.85f)
private val FrontSnow = scatter(9, 0.25f, 1.5f, 2.5f, 0.5f, 0.8f)
private val Stars = List(48) { i ->
    Speck(
        x = (i * 0.618034f + 0.6f) % 1f,
        y = (i * 0.754877f + 0.6f) % 1f * 0.55f,
        radiusDp = 0.75f + (i % 3) * 0.4f,
        alpha = 1f,
    )
}

private const val DESIGN_WIDTH = 390f

/** Height of the village scene in design units; its bottom sits behind the footer. */
private const val VILLAGE_HEIGHT = 200f

@Composable
fun ChristmasBackground(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "christmas background")
    val fall = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(30_000, easing = LinearEasing)),
        label = "snow",
    )
    val twinkle = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2_400, easing = LinearEasing)),
        label = "twinkle",
    )
    // Starts and ends with the sleigh in view, so with animations off it
    // still shows (the value then rests at one end).
    val flight = transition.animateFloat(
        initialValue = 0.4f,
        targetValue = 1.4f,
        animationSpec = infiniteRepeatable(tween(22_000, easing = LinearEasing)),
        label = "sleigh",
    )
    val sky = remember {
        Brush.verticalGradient(
            *ChristmasColours.backgroundStops
                .zip(ChristmasColours.background) { stop, colour -> stop to c(colour) }
                .toTypedArray(),
        )
    }

    Canvas(modifier) {
        drawRect(sky)
        drawMoon()
        drawStars(twinkle.value)
        drawVillage(flight.value % 1f, twinkle.value)
        drawSnow(BackSnow, fall.value)
    }
}

/** A few flakes that drift in front of the buttons; draws nothing else and takes no touches. */
@Composable
fun ChristmasSnowFront(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "front snow")
    val fall = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(18_000, easing = LinearEasing)),
        label = "snow",
    )
    Canvas(modifier) { drawSnow(FrontSnow, fall.value) }
}

private fun DrawScope.drawSnow(flakes: List<Speck>, fall: Float) {
    flakes.forEach { flake ->
        drawCircle(
            color = c(ChristmasColours.SNOW).copy(alpha = flake.alpha),
            radius = flake.radiusDp.dp.toPx(),
            center = Offset(size.width * flake.x, size.height * ((flake.y + fall) % 1f)),
        )
    }
}

private fun DrawScope.drawStars(twinkle: Float) {
    Stars.forEachIndexed { i, star ->
        val alpha = if (i % 3 == 0) {
            0.65f + 0.35f * sin(2 * PI * (twinkle + i * 0.15)).toFloat()
        } else {
            1f
        }
        drawCircle(
            color = c(ChristmasColours.STAR).copy(alpha = alpha),
            radius = star.radiusDp.dp.toPx(),
            center = Offset(size.width * star.x, size.height * star.y),
        )
    }
}

/** The full moon rises behind the title's W (the title is centred, its W 115 dp left of centre). */
private fun DrawScope.drawMoon() {
    val centre = Offset(size.width / 2 - 115.dp.toPx(), 100.dp.toPx())
    val glow = 120.dp.toPx()
    drawCircle(
        brush = Brush.radialGradient(
            listOf(c(ChristmasColours.MOON_GLOW), Color.Transparent),
            center = centre,
            radius = glow,
        ),
        radius = glow,
        center = centre,
    )
    drawCircle(c(ChristmasColours.MOON), 44.dp.toPx(), centre)
    val crater = c(ChristmasColours.MOON_CRATER)
    drawCircle(crater, 7.dp.toPx(), centre + Offset((-16).dp.toPx(), (-12).dp.toPx()))
    drawCircle(crater, 9.dp.toPx(), centre + Offset(12.dp.toPx(), 18.dp.toPx()))
    drawCircle(crater, 4.dp.toPx(), centre + Offset(18.dp.toPx(), (-16).dp.toPx()))
}

/**
 * Hills, pines, houses with lit windows and smoke, the snowy ground, and the
 * sleigh crossing above the rooftops. [flight] runs 0→1 across the screen.
 */
private fun DrawScope.drawVillage(flight: Float, twinkle: Float) {
    // Phone-sized on phones; capped so tablets get a village, not a mural.
    val unit = min(size.width / DESIGN_WIDTH, 1.4f * density)
    val left = (size.width - DESIGN_WIDTH * unit) / 2
    val top = size.height - 40.dp.toPx() - VILLAGE_HEIGHT * unit
    val edge = left / unit // design units from the scene's edge to the screen's

    translate(left, top) {
        scale(unit, unit, pivot = Offset.Zero) {
            drawPath(ground(-edge, DESIGN_WIDTH + edge, 120f, 96f, 112f, 128f, 104f), c(ChristmasColours.HILL))
            drawPine(18f, 130f, 44f)
            drawPine(370f, 124f, 50f)
            drawHouse(36f, 62f, 52f, 30f, listOf(10f to 12f, 40f to 12f), door = true, chimney = 40f)
            drawHouse(118f, 48f, 70f, 26f, listOf(8f to 14f, 28f to 14f, 18f to 40f), chimney = 8f)
            drawHouse(186f, 70f, 46f, 34f, listOf(10f to 14f, 48f to 14f), door = true)
            drawHouse(276f, 54f, 62f, 28f, listOf(9f to 12f, 33f to 12f, 21f to 36f), chimney = 36f)
            drawPath(ground(-edge, DESIGN_WIDTH + edge, 166f, 156f, 164f, 172f, 160f), c(ChristmasColours.SNOW))
            val start = -edge - 130f
            val end = DESIGN_WIDTH + edge + 130f
            translate(start + (end - start) * flight, 30f) { drawSleigh(twinkle) }
        }
    }
}

/** A rolling band from [from] to [to], ending well below the scene. */
private fun ground(from: Float, to: Float, y0: Float, c1: Float, y1: Float, c2: Float, y2: Float) = Path().apply {
    moveTo(from, y0)
    lineTo(0f, y0)
    quadraticTo(100f, c1, 200f, y1)
    quadraticTo(300f, c2, DESIGN_WIDTH, y2)
    lineTo(to, y2)
    lineTo(to, VILLAGE_HEIGHT + 60f)
    lineTo(from, VILLAGE_HEIGHT + 60f)
    close()
}

private fun DrawScope.drawPine(x: Float, y: Float, h: Float) {
    val w = h * 0.62f
    drawRect(c(ChristmasColours.TRUNK), Offset(x - h * 0.05f, y - h * 0.08f), Size(h * 0.1f, h * 0.12f))
    listOf(Triple(0f, 0.55f, 0.36f), Triple(0.22f, 0.30f, 0.45f), Triple(0.45f, 0.05f, 0.52f)).forEach { (tip, base, half) ->
        val apex = y - h * (1 - tip)
        drawPath(triangle(x, apex, x - w * half, y - h * base, x + w * half, y - h * base), c(ChristmasColours.PINE))
        val snowY = apex + h * 0.13f
        drawPath(triangle(x, apex, x - w * half * 0.35f, snowY, x + w * half * 0.35f, snowY), c(ChristmasColours.SNOW))
    }
}

private fun triangle(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) = Path().apply {
    moveTo(x1, y1)
    lineTo(x2, y2)
    lineTo(x3, y3)
    close()
}

private fun DrawScope.drawHouse(
    x: Float,
    w: Float,
    h: Float,
    roof: Float,
    windows: List<Pair<Float, Float>>,
    door: Boolean = false,
    chimney: Float? = null,
) {
    val base = 170f
    val wall = base - h
    if (chimney != null) {
        drawRect(c(ChristmasColours.HOUSE), Offset(x + chimney, wall - roof - 2), Size(10f, roof))
        drawRoundRect(
            c(ChristmasColours.SNOW),
            Offset(x + chimney - 1, wall - roof - 4),
            Size(12f, 4f),
            CornerRadius(2f),
        )
        val sx = x + chimney + 5
        val sy = wall - roof - 8
        val smoke = Path().apply {
            moveTo(sx, sy)
            relativeQuadraticTo(-8f, -8f, 0f, -16f)
            relativeQuadraticTo(8f, -8f, 0f, -16f)
        }
        drawPath(smoke, c(ChristmasColours.SMOKE), style = Stroke(4f, cap = StrokeCap.Round))
    }
    drawRect(c(ChristmasColours.HOUSE), Offset(x, wall), Size(w, h))
    drawPath(triangle(x - 6, wall, x + w / 2, wall - roof, x + w + 6, wall), c(ChristmasColours.ROOF))
    val roofSnow = Path().apply {
        moveTo(x - 7, wall + 1)
        lineTo(x + w / 2, wall - roof)
        lineTo(x + w + 7, wall + 1)
        lineTo(x + w / 2, wall - roof + 7)
        close()
    }
    drawPath(roofSnow, c(ChristmasColours.SNOW))
    windows.forEach { (wx, wy) ->
        val pane = Offset(x + wx, wall + wy)
        val glowCentre = pane + Offset(6f, 7f)
        drawCircle(
            Brush.radialGradient(listOf(c(ChristmasColours.WINDOW_GLOW), Color.Transparent), glowCentre, 15f),
            radius = 15f,
            center = glowCentre,
        )
        drawRoundRect(c(ChristmasColours.WINDOW), pane, Size(12f, 14f), CornerRadius(1.5f))
        val frame = c(ChristmasColours.HOUSE)
        drawLine(frame, pane + Offset(6f, 0f), pane + Offset(6f, 14f), 1.4f)
        drawLine(frame, pane + Offset(0f, 7f), pane + Offset(12f, 7f), 1.4f)
    }
    if (door) {
        val middle = x + w / 2
        drawRoundRect(c(ChristmasColours.DOOR), Offset(middle - 7, base - 22), Size(14f, 22f), CornerRadius(7f))
        drawCircle(c(ChristmasColours.WREATH), 5f, Offset(middle, base - 13), style = Stroke(3f))
        drawCircle(c(ChristmasColours.BERRY), 1.5f, Offset(middle, base - 8))
    }
}

private val SleighRunner = svgPath("M4 30 Q2 38 12 38 L40 38 Q46 38 46 34")
private val SleighBody = svgPath("M8 32 L8 22 Q8 18 14 18 L34 18 Q40 18 40 24 L40 30 Q40 32 36 32 Z")
private val SantaBody = svgPath("M18 18 Q24 8 30 18 Z")
private val ReindeerHead = svgPath("M6 18 L11 11 L15 11 L13 14 L9 19 Z")
private val ReindeerAntlers = svgPath("M12 11 L10 4 M10 6 L7 4 M13 11 L16 4 M15 6 L18 5")
private val ReindeerLegs = svgPath("M-6 22 L-12 27 M-3 23 L-7 29 M5 22 L11 27 M3 23 L8 29")
private val Reins = svgPath("M40 26 L50 24 M40 28 L106 20")

/** Santa, his sack and three reindeer in silhouette, led by a red nose, trailing stardust. */
private fun DrawScope.drawSleigh(twinkle: Float) {
    val ink = c(ChristmasColours.SILHOUETTE)
    repeat(12) { i ->
        val alpha = 0.65f + 0.35f * sin(2 * PI * (twinkle + i * 0.12)).toFloat()
        drawCircle(
            c(ChristmasColours.STARDUST).copy(alpha = alpha),
            radius = 1.8f - i * 0.1f,
            center = Offset(-6f - i * 9f, 30f + (i % 3) * 3f - i * 0.8f),
        )
    }
    drawPath(SleighRunner, ink, style = Stroke(2f))
    drawPath(SleighBody, ink)
    drawCircle(ink, 5f, Offset(24f, 13f))
    drawPath(SantaBody, ink)
    drawOval(ink, Offset(7f, 9f), Size(14f, 12f))
    drawPath(Reins, ink, style = Stroke(1f))
    listOf(96f, 72f, 48f).forEachIndexed { k, x ->
        translate(x, -k * 3f) {
            drawOval(ink, Offset(-9f, 15.8f), Size(18f, 8.4f))
            drawPath(ReindeerHead, ink)
            drawPath(ReindeerAntlers, ink, style = Stroke(1.4f, cap = StrokeCap.Round))
            drawPath(ReindeerLegs, ink, style = Stroke(1.8f, cap = StrokeCap.Round))
        }
    }
    drawCircle(c(ChristmasColours.RUDOLPH), 2.2f, Offset(111f, 9f))
}

private val HatCone = svgPath("M5 40 Q10 9 36 6 Q55 5 60 27 Q51 18 44 20 Q50 30 54 40 Z")
private val HatShade = svgPath("M36 6 Q55 5 60 27 Q55 21 49 20 Q46 10 36 6 Z")

/**
 * A Santa hat perched on a title tile, drawn over the tile's top-left corner
 * and tipped to the left. [tile] is the tile's side; the drawing scope is the
 * tile face. The hat is drawn in a 64×52 box, as in the approved mockup.
 */
fun DrawScope.drawSantaHat(tile: Float) {
    val k = tile / 56f // the mockup's tile was 56 px
    val box = Size(58f * k, 48f * k)
    translate(-12f * k, -31f * k) {
        rotate(-14f, pivot = Offset(box.width / 2, box.height / 2)) {
            scale(box.width / 64f, box.height / 52f, pivot = Offset.Zero) {
                drawPath(HatCone, c(ChristmasColours.HAT))
                drawPath(HatShade, c(ChristmasColours.HAT_SHADE))
                drawRoundRect(c(ChristmasColours.HAT_FUR), Offset(1f, 35f), Size(57f, 14f), CornerRadius(7f))
                val fur = c(ChristmasColours.HAT_FUR_SHADE)
                drawCircle(fur, 1.6f, Offset(12f, 42f))
                drawCircle(fur, 1.6f, Offset(28f, 40f))
                drawCircle(fur, 1.6f, Offset(44f, 43f))
                drawCircle(c(ChristmasColours.HAT_FUR), 7.5f, Offset(60f, 29f))
                drawCircle(fur, 2f, Offset(58f, 27f))
            }
        }
    }
}
