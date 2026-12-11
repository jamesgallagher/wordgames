package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jamesgallagher.wordgames.domain.game.GameColours
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** The three win celebrations; one is picked at random each time so it stays fresh. */
enum class WinCelebration { Fireworks, ThumbsUp, PulsingSolved }

/** Original, light-hearted lines for a lost game (one per day, see [lossQuoteFor]). */
val LOSS_QUOTES: List<String> = listOf(
    "The words were connected. You and the answer, less so.",
    "Plot twist: the puzzle was solving you.",
    "Somewhere, a purple category is laughing.",
    "Four strikes. The tiles are doing a victory lap.",
    "That puzzle went to the gym this morning.",
    "Close! Well… close-ish.",
    "Even the dictionary had to look that one up.",
    "Today the words won. Tomorrow is a rematch.",
)

/** The same quote all day for a given puzzle date, so it doesn't change on every redraw. */
fun lossQuoteFor(puzzleDate: String): String =
    LOSS_QUOTES[Math.floorMod(puzzleDate.hashCode(), LOSS_QUOTES.size)]

/**
 * Original, light-hearted lines for a lost **Wordle** game (one per day, see
 * [wordleLossQuoteFor]). W2 keeps these separate from the Connections
 * [LOSS_QUOTES] so each game's end screen tells its own story; the lines are
 * original (no copyrighted text, no real people's names — privacy rules).
 */
val WORDLE_LOSS_QUOTES: List<String> = listOf(
    "Six guesses, one word. The word won this time.",
    "The letters were right there. Sort of.",
    "Tomorrow's word is already hiding.",
    "You had the vibe; the vowels disagreed.",
    "Grey, grey, grey — the board stayed cold.",
    "So close you could taste it. (Tasted nothing.)",
    "The word slipped away like a fish on a line.",
    "Six tries gone. The word keeps its secret.",
)

/**
 * The Wordle loss quote for a puzzle date — the same all day, so it doesn't
 * change on every redraw (mirrors [lossQuoteFor] for Connections). W4's Wordle
 * end screen calls this for a lost game.
 */
fun wordleLossQuoteFor(puzzleDate: String): String =
    WORDLE_LOSS_QUOTES[Math.floorMod(puzzleDate.hashCode(), WORDLE_LOSS_QUOTES.size)]

/**
 * Plays [pick] over the end screen. [WinCelebration.PulsingSolved] is not an
 * overlay — it sits in the layout above the heading ([SolvedTitle]).
 */
@Composable
fun WinCelebrationOverlay(pick: WinCelebration, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        when (pick) {
            WinCelebration.Fireworks -> Fireworks(Modifier.fillMaxSize())
            WinCelebration.ThumbsUp -> ThumbsUp()
            WinCelebration.PulsingSolved -> Unit
        }
    }
}

private class Spark(val angle: Float, val speed: Float, val colour: Color)

private class Burst(val x: Float, val y: Float, val startsAt: Float, val sparks: List<Spark>)

/** Bursts of sparks in the four category colours, falling with gravity, ~3 s. */
@Composable
private fun Fireworks(modifier: Modifier = Modifier) {
    val colours = remember { (0..3).map { Color(GameColours.swatch(it).argb) } + Color(0xFFF5B800) }
    val bursts = remember {
        List(8) { i ->
            Burst(
                x = Random.nextFloat() * 0.7f + 0.15f,
                y = Random.nextFloat() * 0.35f + 0.12f,
                startsAt = i * 0.09f,
                sparks = List(36) {
                    Spark(
                        angle = (2 * PI * it / 36).toFloat() + Random.nextFloat() * 0.2f,
                        speed = 0.6f + Random.nextFloat() * 0.6f,
                        colour = colours.random(),
                    )
                },
            )
        }
    }
    val time = remember { Animatable(0f) }
    LaunchedEffect(Unit) { time.animateTo(1f, tween(3400, easing = LinearEasing)) }
    Canvas(modifier) {
        val t = time.value
        val reach = size.minDimension * 0.34f
        val sparkRadius = 5.dp.toPx()
        bursts.forEach { burst ->
            val local = ((t - burst.startsAt) / 0.5f).coerceIn(0f, 1f)
            if (local <= 0f || local >= 1f) return@forEach
            val centre = Offset(burst.x * size.width, burst.y * size.height)
            // A bright flash at the centre as the burst opens.
            if (local < 0.15f) {
                drawCircle(Color.White.copy(alpha = 1f - local / 0.15f), radius = sparkRadius * 4f, center = centre)
            }
            val alpha = (1f - local * local).coerceIn(0f, 1f)
            burst.sparks.forEach { spark ->
                fun at(k: Float): Offset {
                    val eased = 1f - (1f - k) * (1f - k)
                    val distance = reach * spark.speed * eased
                    val gravity = size.height * 0.10f * k * k
                    return centre + Offset(cos(spark.angle) * distance, sin(spark.angle) * distance + gravity)
                }
                val head = at(local)
                val tail = at((local - 0.08f).coerceAtLeast(0f))
                drawLine(
                    spark.colour.copy(alpha = alpha * 0.6f),
                    start = tail,
                    end = head,
                    strokeWidth = sparkRadius * 0.9f,
                    cap = androidx.compose.ui.graphics.StrokeCap.Round,
                )
                drawCircle(spark.colour.copy(alpha = alpha), radius = sparkRadius * (1f - local * 0.4f), center = head)
            }
        }
    }
}

/** A big thumbs up that springs in, wiggles, then fades out. */
@Composable
private fun ThumbsUp() {
    val scale = remember { Animatable(0f) }
    val tilt = remember { Animatable(-30f) }
    val fade = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        coroutineScope {
            launch { scale.animateTo(1f, spring(dampingRatio = 0.35f, stiffness = Spring.StiffnessLow)) }
            launch { tilt.animateTo(0f, spring(dampingRatio = 0.3f, stiffness = Spring.StiffnessLow)) }
        }
        delay(1200)
        fade.animateTo(0f, tween(600))
    }
    Text(
        text = "👍",
        fontSize = 140.sp,
        modifier = Modifier
            .padding(top = 80.dp)
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                rotationZ = tilt.value
                alpha = fade.value
            },
    )
}

/** "Solved!" at the top of the end screen: pops in, pulses for a few seconds, then stays. */
@Composable
fun SolvedTitle(modifier: Modifier = Modifier) {
    val pop = remember { Animatable(0f) }
    val pulse = remember { Animatable(1f) }
    LaunchedEffect(Unit) {
        pop.animateTo(1f, spring(dampingRatio = 0.4f, stiffness = Spring.StiffnessLow))
        repeat(4) {
            pulse.animateTo(1.15f, tween(380))
            pulse.animateTo(1f, tween(380))
        }
    }
    Text(
        text = "Solved!",
        fontSize = 52.sp,
        fontWeight = FontWeight.Black,
        color = Color(0xFFF5B800),
        textAlign = TextAlign.Center,
        modifier = modifier.graphicsLayer {
            val scale = pop.value * pulse.value
            scaleX = scale
            scaleY = scale
        },
    )
}

/**
 * The "whomp whomp" for a lost game: the words drop in and squash on landing,
 * one at a time, while a sad face droops and wobbles.
 */
@Composable
fun LossAnimation(modifier: Modifier = Modifier) {
    val first = remember { Animatable(-300f) }
    val second = remember { Animatable(-300f) }
    val droop = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        val drop = spring<Float>(dampingRatio = 0.4f, stiffness = Spring.StiffnessMediumLow)
        first.animateTo(0f, drop)
        second.animateTo(0f, drop)
        droop.animateTo(1f, tween(900))
    }
    val wobble = rememberInfiniteTransition(label = "wobble")
    val sway by wobble.animateFloat(
        initialValue = -8f,
        targetValue = 8f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "sway",
    )
    Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row {
            WhompWord("Whomp", first.value)
            WhompWord(" whomp…", second.value)
        }
        Box(Modifier.height(8.dp))
        Text(
            text = "😵‍💫",
            fontSize = 72.sp,
            modifier = Modifier.graphicsLayer {
                rotationZ = sway * droop.value + 12f * droop.value
                translationY = 18f * droop.value
                scaleY = 1f - 0.12f * droop.value
            },
        )
    }
}

@Composable
private fun WhompWord(word: String, offsetY: Float) {
    // Squash as it lands: flatter the closer it is to the floor while moving.
    val squash = if (offsetY > -40f && offsetY != 0f) 0.8f else 1f
    Text(
        text = word,
        style = MaterialTheme.typography.headlineMedium,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.graphicsLayer {
            translationY = offsetY
            scaleY = squash
            scaleX = 2f - squash
        },
    )
}
