package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.jamesgallagher.wordgames.R
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame
import io.github.jamesgallagher.wordgames.domain.game.GameColours
import io.github.jamesgallagher.wordgames.domain.game.GameFeedback

// ---------------------------------------------------------------------------
// Documented UI choices (Connections guess feedback)
// ---------------------------------------------------------------------------
// - **Feedback toast, not inline text**: "Already tried" and "One away…" pop
//   up as a high-contrast pill (inverse surface) floating just above the grid.
//   It overlays the stars/clock area, so the board never jumps down and no
//   tile is covered while the player changes their pick.
// - **Already tried** is the loud one: the pill springs in with a bounce, the
//   four selected tiles shake, and the phone gives a "reject" buzz. It says
//   that no guess was used and offers "See guesses". "One away…" uses the same
//   pill without the shake or buzz.
// - **Timing**: the pill hides by itself after a few seconds (longer when a
//   screen reader or other accessibility service asks for it), or at once on
//   the next tap, as the feedback itself clears on the next action.
// - **Reduced motion** (system animations off): fade only, no bounce or shake.
// - **Previous guesses**: a clock-and-arrow button in the top bar, with a
//   badge counting this puzzle's wrong guesses, opens a bottom sheet listing
//   them oldest first. It never shows a correct answer: a word is coloured only
//   once its group is solved (or the game is over and everything is revealed).

/** How long the "Already tried" pill stays up before hiding itself. */
internal const val ALREADY_TRIED_TOAST_MS = 3_500L

/** How long the "One away…" pill stays up before hiding itself. */
internal const val ONE_AWAY_TOAST_MS = 2_000L

/** Gap between the bottom of the pill and the top of the grid. */
private val TOAST_GAP = 8.dp

const val ALREADY_TRIED_TITLE = "Already tried that!"
const val ALREADY_TRIED_DETAIL = "Same four words as before. No guess used."
const val ONE_AWAY_MESSAGE = "One away\u2026"
const val SEE_GUESSES = "See guesses"
const val PREVIOUS_GUESSES_TITLE = "Your wrong guesses"
const val NO_PREVIOUS_GUESSES = "No wrong guesses yet \u2014 keep it up!"
const val ONE_AWAY_TAG = "One away"
const val JUST_TRIED_AGAIN_TAG = "Just tried again"

/** What the pill says for a piece of feedback; null when nothing is shown. */
fun feedbackToastTitle(feedback: GameFeedback?): String? = when (feedback) {
    GameFeedback.AlreadyGuessed -> ALREADY_TRIED_TITLE
    GameFeedback.OneAway -> ONE_AWAY_MESSAGE
    GameFeedback.Miss, null -> null
}

/** How long the pill stays up for [feedback] before any accessibility adjustment. */
fun feedbackToastMillis(feedback: GameFeedback): Long =
    if (feedback == GameFeedback.AlreadyGuessed) ALREADY_TRIED_TOAST_MS else ONE_AWAY_TOAST_MS

/** "Previous guesses, none yet" / "Previous guesses, 1 wrong guess" / "…, 3 wrong guesses". */
fun previousGuessesButtonDescription(count: Int): String = when (count) {
    0 -> "Previous guesses, none yet"
    1 -> "Previous guesses, 1 wrong guess"
    else -> "Previous guesses, $count wrong guesses"
}

/** "This puzzle only. 2 of 4 guesses used." */
fun previousGuessesSubtitle(count: Int): String =
    "This puzzle only. $count of ${ConnectionsGame.MAX_MISTAKES} guesses used."

/** "Guess 2" heading on a previous-guess card. */
fun previousGuessLabel(number: Int): String = "Guess $number"

/** What a screen reader says for one previous-guess card. */
fun previousGuessDescription(number: Int, guess: PreviousGuess, repeated: Boolean): String =
    buildString {
        append(previousGuessLabel(number))
        append(": ")
        append(guess.words.joinToString(", ") { it.content })
        if (guess.oneAway) append(". One away")
        if (repeated) append(". You just tried this again")
    }

/**
 * The feedback pill. Visible while [feedback] is non-null; it springs in, and
 * fades out (keeping the last text on screen while it does).
 */
@Composable
internal fun FeedbackToast(
    feedback: GameFeedback?,
    reduceMotion: Boolean,
    onSeeGuesses: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Keep the last shown feedback so the exit animation still has its text.
    var shown by remember { mutableStateOf(feedback) }
    if (feedback != null) shown = feedback

    AnimatedVisibility(
        visible = feedback != null,
        modifier = modifier,
        enter = if (reduceMotion) {
            fadeIn(tween(150))
        } else {
            fadeIn(tween(120)) + scaleIn(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                initialScale = 0.6f,
            )
        },
        exit = if (reduceMotion) {
            fadeOut(tween(150))
        } else {
            fadeOut(tween(220)) + scaleOut(tween(220), targetScale = 0.9f)
        },
    ) {
        val kind = shown ?: return@AnimatedVisibility
        val title = feedbackToastTitle(kind) ?: return@AnimatedVisibility
        val alreadyTried = kind == GameFeedback.AlreadyGuessed
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            shadowElevation = 8.dp,
            modifier = Modifier
                .widthIn(max = 440.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            Row(
                modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (alreadyTried) {
                    Icon(
                        painter = painterResource(R.drawable.ic_history),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.inversePrimary,
                        modifier = Modifier.size(28.dp),
                    )
                    Spacer(Modifier.size(12.dp))
                }
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(end = 8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    if (alreadyTried) {
                        Text(
                            text = ALREADY_TRIED_DETAIL,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (alreadyTried) {
                    TextButton(
                        onClick = onSeeGuesses,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.inversePrimary,
                        ),
                    ) {
                        Text(SEE_GUESSES, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

/**
 * Places the content above the top of its parent, [gap] clear of it, without
 * taking up any height — so the pill floats over the stars/clock area and the
 * board below never moves.
 */
internal fun Modifier.floatAboveParent(gap: Dp = TOAST_GAP): Modifier =
    this
        .zIndex(1f)
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints.copy(minHeight = 0))
            layout(placeable.width, 0) {
                placeable.place(0, -placeable.height - gap.roundToPx())
            }
        }

/** Top-bar button that opens the previous-guesses sheet; the badge counts wrong guesses. */
@Composable
internal fun PreviousGuessesButton(count: Int, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = previousGuessesButtonDescription(count) },
    ) {
        BadgedBox(
            badge = {
                if (count > 0) {
                    Badge { Text("$count") }
                }
            },
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_history),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/**
 * Bottom sheet listing this puzzle's wrong guesses, oldest first. The guess
 * the player just tried again ([repeatedIndex]) is outlined and tagged.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PreviousGuessesSheet(
    guesses: List<PreviousGuess>,
    repeatedIndex: Int?,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column {
                Text(
                    text = PREVIOUS_GUESSES_TITLE,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = previousGuessesSubtitle(guesses.size),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (guesses.isEmpty()) {
                Text(
                    text = NO_PREVIOUS_GUESSES,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            }
            guesses.forEachIndexed { index, guess ->
                PreviousGuessCard(
                    number = index + 1,
                    guess = guess,
                    repeated = index == repeatedIndex,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PreviousGuessCard(number: Int, guess: PreviousGuess, repeated: Boolean) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = if (repeated) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier
            .fillMaxWidth()
            .clearAndSetSemantics {
                contentDescription = previousGuessDescription(number, guess, repeated)
            },
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = previousGuessLabel(number),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (repeated) {
                    Tag(
                        text = JUST_TRIED_AGAIN_TAG,
                        container = MaterialTheme.colorScheme.primary,
                        content = MaterialTheme.colorScheme.onPrimary,
                    )
                }
                if (guess.oneAway) {
                    Spacer(Modifier.size(6.dp))
                    Tag(
                        text = ONE_AWAY_TAG,
                        container = MaterialTheme.colorScheme.tertiaryContainer,
                        content = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
            }
            Spacer(Modifier.size(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                guess.words.forEach { word -> GuessWordChip(word) }
            }
        }
    }
}

/** One word of a previous guess: neutral, or its group's colour once that is known. */
@Composable
private fun GuessWordChip(word: GuessWord) {
    val colourIndex = word.colourIndex
    val container = if (colourIndex != null) {
        Color(GameColours.swatch(colourIndex).argb)
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val content = if (colourIndex != null) Color.White else MaterialTheme.colorScheme.onSurface
    Box(
        modifier = Modifier
            .background(container, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(
            text = word.content,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = content,
        )
    }
}

@Composable
private fun Tag(text: String, container: Color, content: Color) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = content,
        modifier = Modifier
            .background(container, RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}
