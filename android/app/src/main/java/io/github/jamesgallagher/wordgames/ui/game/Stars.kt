package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val StarGold = Color(0xFFF5B800)
private val StarGoldEdge = Color(0xFFC98F00)

/**
 * The outline of an empty slot. A4 polish: the old 20%-alpha grey was almost
 * invisible on a light surface, so a zero-star result (the five outlines on
 * every game's loss screen) read as nothing at all. Solid mid-grey clears the
 * 3:1 non-text contrast floor on BOTH the light and dark game surfaces (D58);
 * [StarsTest] guards the class.
 */
internal const val STAR_EMPTY_ARGB = 0xFF909090L
private val StarEmpty = Color(STAR_EMPTY_ARGB)
private val CrackColour = Color(0xFF5A3E00)

/** How long one star takes to crack and fall, and the gap between stars. */
private const val CRACK_MILLIS = 900
private const val STAGGER_MILLIS = 260L

/**
 * Default total star count for [StarRow] (D34: Connections **and** Wordle both
 * start a game with five stars). The row is no longer coupled to
 * [io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame.MAX_STARS] —
 * a game passes its own total, and the default keeps Connections identical.
 */
const val DEFAULT_TOTAL_STARS: Int = 5

/**
 * Initial crack progress per star slot, given the total slot count
 * ([totalStars]), the stars the player still holds ([stars]) and the stars the
 * screen last showed ([startStars]). `0` = whole star, `1` = fully fallen away.
 *
 * A slot is whole when its index is below **both** counts (the player still
 * holds it); otherwise it is already fallen. Extracted from [StarRow] so the
 * parameterised total is unit-testable without a Compose host (AGENTS.md D26 —
 * the row's logic runs for real; only rendering is out of unit-test scope).
 */
internal fun starSlotProgress(totalStars: Int, stars: Int, startStars: Int): List<Float> =
    List(totalStars) { index ->
        if (index < startStars.coerceAtLeast(stars)) 0f else 1f
    }

/**
 * The star row. Lost stars crack down the middle and their two halves tumble
 * away, one after another from the right.
 *
 * [startStars] is how many the player last saw (the screen may be new — e.g.
 * back from the hint screen — so this comes from the ViewModel); every star
 * between [stars] and [startStars] is animated, then [onShown] reports [stars].
 *
 * W2: [totalStars] parameterises the row so it is no longer coupled to
 * Connections — a game passes its own total (D34: Connections and Wordle both
 * start at five, so the default keeps Connections identical).
 */
@Composable
fun StarRow(
    stars: Int,
    startStars: Int,
    onShown: (Int) -> Unit,
    modifier: Modifier = Modifier,
    starSize: Dp = 30.dp,
    totalStars: Int = DEFAULT_TOTAL_STARS,
) {
    val total = totalStars
    // 0 = whole star, 1 = fully fallen away. Initial values: what was last seen.
    val progress = remember {
        starSlotProgress(total, stars, startStars).map { slot -> Animatable(slot) }
    }
    LaunchedEffect(stars) {
        coroutineScope {
            var order = 0
            for (index in total - 1 downTo 0) {
                val target = if (index < stars) 0f else 1f
                val slot = progress[index]
                if (slot.value == target) continue
                if (target == 0f) {
                    slot.snapTo(0f) // stars never come back in play; just show it
                    continue
                }
                val wait = order++ * STAGGER_MILLIS
                launch {
                    delay(wait)
                    slot.animateTo(1f, tween(CRACK_MILLIS, easing = FastOutLinearInEasing))
                }
            }
        }
        onShown(stars)
    }
    Row(
        modifier = modifier.semantics { contentDescription = "$stars of $total stars" },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        progress.forEach { slot ->
            Canvas(Modifier.size(starSize)) { drawStarSlot(slot.value) }
        }
    }
}

/** A five-point star filling the draw area. */
private fun DrawScope.starPath(): Path {
    val cx = size.width / 2f
    val cy = size.height / 2f + size.height * 0.04f
    val outer = size.minDimension / 2f
    val inner = outer * 0.45f
    return Path().apply {
        for (i in 0 until 10) {
            val r = if (i % 2 == 0) outer else inner
            val angle = -PI / 2 + i * PI / 5
            val x = cx + (r * cos(angle)).toFloat()
            val y = cy + (r * sin(angle)).toFloat()
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }
}

private fun DrawScope.drawWholeStar(path: Path) {
    drawPath(path, StarGold)
    drawPath(path, StarGoldEdge, style = Stroke(width = size.minDimension * 0.05f))
}

/**
 * [p] 0 → whole star; 0–0.3 a zigzag crack spreads down the middle;
 * 0.3–1 the halves split, spin and drop out of sight while fading.
 * An empty outline marks the slot underneath.
 */
private fun DrawScope.drawStarSlot(p: Float) {
    val path = starPath()
    // A whole gold star has no grey outline behind it; the visible empty-slot
    // rim only belongs to an empty (or cracking) slot.
    if (p >= 1f) {
        drawPath(path, StarEmpty, style = Stroke(width = size.minDimension * 0.05f))
        return
    }
    if (p <= 0f) {
        drawWholeStar(path)
        return
    }
    drawPath(path, StarEmpty, style = Stroke(width = size.minDimension * 0.05f))
    val crackPhase = (p / 0.3f).coerceIn(0f, 1f)
    val fall = ((p - 0.3f) / 0.7f).coerceIn(0f, 1f)
    val alpha = 1f - fall
    val drop = size.height * 2.2f * fall * fall
    val spread = size.width * 0.35f * fall
    val spin = 40f * fall
    val mid = size.width / 2f

    // Left half.
    translate(left = -spread, top = drop) {
        rotate(degrees = -spin, pivot = Offset(mid, size.height)) {
            clipRect(right = mid) {
                drawPath(path, StarGold.copy(alpha = alpha))
                drawPath(path, StarGoldEdge.copy(alpha = alpha), style = Stroke(width = size.minDimension * 0.05f))
            }
        }
    }
    // Right half.
    translate(left = spread, top = drop * 0.85f) {
        rotate(degrees = spin, pivot = Offset(mid, size.height)) {
            clipRect(left = mid) {
                drawPath(path, StarGold.copy(alpha = alpha))
                drawPath(path, StarGoldEdge.copy(alpha = alpha), style = Stroke(width = size.minDimension * 0.05f))
            }
        }
    }
    // The crack: a zigzag down the middle, growing from the top.
    if (fall < 1f) {
        val crack = Path().apply {
            val steps = 5
            moveTo(mid, 0f)
            for (i in 1..steps) {
                val y = size.height * crackPhase * i / steps
                val x = mid + (if (i % 2 == 0) -1 else 1) * size.width * 0.07f
                lineTo(x, y)
            }
        }
        drawPath(crack, CrackColour.copy(alpha = alpha), style = Stroke(width = size.minDimension * 0.06f))
    }
}
