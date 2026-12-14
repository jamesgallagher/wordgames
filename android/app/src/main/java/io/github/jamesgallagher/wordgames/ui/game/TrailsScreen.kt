package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jamesgallagher.wordgames.R
import io.github.jamesgallagher.wordgames.domain.game.Cell
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.TrailsFeedback
import io.github.jamesgallagher.wordgames.domain.game.TrailsGame
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_DETAIL
import kotlinx.coroutines.delay

/*
 * Trails board screen (T4 board UI + T5 end flow).
 *
 * Layout, top to bottom: the shared star row + play clock (as in Connections
 * and Wordle), a navy clue card, the "N of M found" counter with a thin
 * progress rule, the traced word with its feedback toast, the Canvas board,
 * and the **Free hint** button with its three-segment meter — deliberately
 * named and coloured to stay distinct from the top-bar lightbulb, which costs
 * a star (D34). Typography is editorial: serif for the clue and letters,
 * monospaced for the traced word; no new font assets needed.
 *
 * T5 adds the end flow (giving up lives on the hint screen, D48): the D34 loss
 * quote, results, a "View Family Leaderboard" button, and the D35 3-second
 * auto-open after a fresh finish. A reopened finished game shows its settled
 * result with no auto-open. The lightbulb hint screen is a separate T5 screen.
 */

/** Reserved height for the traced-word + toast slot (no jumping). */
private val TRACE_SLOT_HEIGHT = 64.dp

/** The muted non-theme word flash duration (plan §1.3). */
private const val FLASH_MS = 900

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrailsScreen(
    state: TrailsUiState,
    onBack: () -> Unit,
    onHint: () -> Unit,
    onTap: (Cell) -> Unit,
    onDragStart: (Cell?) -> Unit,
    onDragTo: (Cell) -> Unit,
    onRelease: () -> Unit,
    onUseEarnedHint: () -> Unit,
    onRetry: () -> Unit,
    gameName: String = "Trails",
    playerName: String = "",
    onStarsShown: (Int) -> Unit = {},
    onShowLeaderboard: () -> Unit = {},
    onLeaderboardAutoShown: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(gameName) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to games menu",
                        )
                    }
                },
                actions = {
                    // The light-bulb hint (D9/D34): the first open during play
                    // cracks a star. T5 wires its Trails hint screen.
                    IconButton(onClick = onHint) {
                        Icon(
                            painter = painterResource(R.drawable.ic_hint),
                            contentDescription = "Hint",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when (state) {
                TrailsUiState.Loading -> LoadingContent()
                TrailsUiState.NoPuzzle -> NoPuzzleContent()
                is TrailsUiState.Error -> ErrorContent(state.message, onRetry)
                is TrailsUiState.Playing -> BoardContent(
                    game = state.game,
                    onTap = onTap,
                    onDragStart = onDragStart,
                    onDragTo = onDragTo,
                    onRelease = onRelease,
                    onUseEarnedHint = onUseEarnedHint,
                    onStarsShown = onStarsShown,
                    onShowLeaderboard = onShowLeaderboard,
                )

                is TrailsUiState.Ended -> {
                    BoardContent(
                        game = state.game,
                        onTap = onTap,
                        onDragStart = onDragStart,
                        onDragTo = onDragTo,
                        onRelease = onRelease,
                        onUseEarnedHint = onUseEarnedHint,
                        onStarsShown = onStarsShown,
                        onShowLeaderboard = onShowLeaderboard,
                        ended = state,
                        playerName = playerName,
                    )
                    // D35: a FRESH finish shows its result for 3 s, then the
                    // Family Leaderboard opens by itself. A reopened finished
                    // game (showLeaderboardSoon == false) never auto-opens.
                    if (state.showLeaderboardSoon) {
                        val show by rememberUpdatedState(onShowLeaderboard)
                        val shown by rememberUpdatedState(onLeaderboardAutoShown)
                        LaunchedEffect(Unit) {
                            delay(TRAILS_AUTO_SHOW_DELAY_MS.toLong())
                            shown()
                            show()
                        }
                    }
                }
            }

            // Shared D34 celebration: one random sequence on a fresh win,
            // never on a reopened finished game.
            if (state is TrailsUiState.Ended && state.showEndSequence && state.outcome == GameOutcome.Won) {
                val celebration = remember { WinCelebration.entries.random() }
                WinCelebrationOverlay(celebration)
            }
        }
    }
}

@Composable
private fun LoadingContent() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
private fun NoPuzzleContent() {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "No Trails puzzle for today yet",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text = "Today's board hasn't arrived yet — check back soon.",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ErrorContent(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "Couldn't load today's puzzle",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(16.dp))
        TextButton(onClick = onRetry) { Text("Retry") }
    }
}

@Composable
private fun BoardContent(
    game: TrailsGameUiState,
    onTap: (Cell) -> Unit,
    onDragStart: (Cell?) -> Unit,
    onDragTo: (Cell) -> Unit,
    onRelease: () -> Unit,
    onUseEarnedHint: () -> Unit,
    onStarsShown: (Int) -> Unit,
    onShowLeaderboard: () -> Unit,
    ended: TrailsUiState.Ended? = null,
    playerName: String = "",
) {
    val palette = rememberTrailsPalette()
    // While a trace is in progress the page stops scrolling, so a drag on the
    // board can never turn into a scroll of the chrome above it.
    var gestureActive by remember { mutableStateOf(false) }
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState, enabled = !gestureActive)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Stars + play clock, placed as in Connections/Wordle (D34/D35).
        // Only while playing: the ended screen's EndStrip owns the single
        // star row there (N1 — never two rows on one screen).
        if (ended == null) {
            StarRow(
                stars = game.stars,
                startStars = game.starsShown,
                onShown = onStarsShown,
                totalStars = TrailsGame.MAX_STARS,
                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
            )
        }
        PlayClock(elapsedMs = game.elapsedMs, running = game.timerRunning)

        Spacer(Modifier.size(10.dp))
        ClueCard(game, palette)

        Spacer(Modifier.size(10.dp))
        CounterRow(game, palette)

        if (ended != null && game.gaveUp) {
            // Straight back from the hint screen: the result must not hide
            // below the tall completed board, and the play controls are done
            // with (D48).
            Spacer(Modifier.size(14.dp))
            Text(
                text = trailsResultTitle(ended.outcome, playerName),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(4.dp))
            Text(
                text = GAVE_UP_DETAIL,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
        } else {
            Spacer(Modifier.size(6.dp))
            TraceSlot(game, palette)

            // §7.2: everything the player needs sits ABOVE the board. The board
            // is ~1.33× the screen width tall and a touch on it disables page
            // scroll, so a control below it is unreachable on a short screen (B3).
            Spacer(Modifier.size(8.dp))
            FreeHintButton(game, palette, onUseEarnedHint, Modifier.fillMaxWidth())
            Text(
                text = "Earned with bonus words — never costs a star",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
                textAlign = TextAlign.Center,
            )
        }

        Spacer(Modifier.size(10.dp))
        TrailsBoard(
            game = game,
            palette = palette,
            onTap = onTap,
            onDragStart = onDragStart,
            onDragTo = onDragTo,
            onRelease = onRelease,
            onGestureActive = { gestureActive = it },
        )

        if (ended != null) EndStrip(ended, game, playerName, onStarsShown, onShowLeaderboard)
        Spacer(Modifier.size(12.dp))
    }
}

/** The clue card: navy field, tan overline, serif clue (plan §7.2). */
@Composable
private fun ClueCard(game: TrailsGameUiState, palette: TrailsColours.Palette) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(palette.navy))
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Text(
            text = "TODAY'S CLUE  \u00B7  #${game.puzzleNumber}",
            style = MaterialTheme.typography.labelMedium,
            color = Color(palette.tan),
            letterSpacing = 2.sp,
        )
        Spacer(Modifier.size(6.dp))
        Text(
            text = game.clue,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Bold,
            fontSize = 22.sp,
            color = Color(palette.cream),
        )
    }
}

/** "N of M found" with a thin progress rule (M includes the crossing word). */
@Composable
private fun CounterRow(game: TrailsGameUiState, palette: TrailsColours.Palette) {
    val fraction = if (game.totalCount == 0) 0f else game.foundCount.toFloat() / game.totalCount
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = trailsCounterText(game.foundCount, game.totalCount),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            fontFamily = FontFamily.Monospace,
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Color(palette.tan).copy(alpha = 0.35f)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(3.dp))
                    .background(Color(palette.cream)),
            )
        }
    }
}

/**
 * The traced word plus a toast for every [TrailsFeedback] outcome. A bonus
 * word also flashes once in the muted colour (plan §1.3); the token makes two
 * identical submissions in a row replay the reveal.
 */
@Composable
private fun TraceSlot(game: TrailsGameUiState, palette: TrailsColours.Palette) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(TRACE_SLOT_HEIGHT),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = game.pathWord.ifEmpty { "\u00B7 \u00B7 \u00B7" },
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                letterSpacing = 6.sp,
                fontSize = 20.sp,
                color = if (game.pathWord.isEmpty()) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    Color(palette.navy)
                },
            )
            val toastAlpha = remember { Animatable(1f) }
            LaunchedEffect(game.feedbackToken) {
                if (game.feedback != null) {
                    toastAlpha.snapTo(0f)
                    toastAlpha.animateTo(1f, tween(180))
                }
            }
            val text = when {
                game.feedback != null -> trailsFeedbackText(
                    game.feedback, game.feedbackWord, game.crossingDisplay,
                )
                game.hintNotice != null -> game.hintNotice
                else -> null
            }
            if (text != null) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (game.feedback == TrailsFeedback.NonTheme) {
                        Color(palette.muted)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    textAlign = TextAlign.Center,
                    modifier = Modifier.graphicsLayer { alpha = toastAlpha.value },
                )
            }
        }
        if (game.feedback == TrailsFeedback.NonTheme) {
            WordFlash(game.feedbackWord, game.feedbackToken, palette)
        }
    }
}

/** A bonus word flashes in the muted colour once per submission. */
@Composable
private fun WordFlash(word: String, token: Long, palette: TrailsColours.Palette) {
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(token) {
        alpha.snapTo(1f)
        alpha.animateTo(0f, tween(FLASH_MS))
    }
    Text(
        text = word,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        letterSpacing = 8.sp,
        fontSize = 26.sp,
        color = Color(palette.muted),
        modifier = Modifier.graphicsLayer { this.alpha = alpha.value },
    )
}

/**
 * The **Free hint** button: three-segment meter, gold when a hint is ready,
 * and a "×N" badge when more than one is banked. Its TalkBack label follows
 * plan §2.1, and the caption keeps it distinct from the star-costing bulb.
 */
@Composable
private fun FreeHintButton(
    game: TrailsGameUiState,
    palette: TrailsColours.Palette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fill = trailsMeterFill(game.meter, game.hintsAvailable)
    val badge = trailsHintBadge(game.hintsAvailable)
    val enabled = trailsHintButtonEnabled(game.hintsAvailable, game.hintOrdered)
    val description = trailsHintButtonDescription(
        game.meter, game.hintsAvailable, game.hintOrdered,
    )
    val gold = Color(palette.hintRing)
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            // Grows with large system text, so the meter is never squeezed out.
            .heightIn(min = 58.dp)
            .clip(shape)
            .background(Color(palette.navy).copy(alpha = if (enabled) 1f else 0.72f))
            .border(2.dp, if (enabled) gold else Color(palette.tan).copy(alpha = 0.5f), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = FREE_HINT_LABEL,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = Color(palette.cream),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                repeat(TrailsGame.WORDS_PER_HINT) { index ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(
                                if (index < fill) gold else Color(palette.tan).copy(alpha = 0.35f),
                            ),
                    )
                }
            }
        }
        if (badge != null) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(gold),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = badge,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(palette.navy),
                )
            }
        }
    }
}

/**
 * A fresh finish stops the board and plays the shared D34 sequences; a
 * reopened finished game shows the settled result with a "View Family
 * Leaderboard" button (D35). The 3-second auto-open lives in [TrailsScreen].
 */
@Composable
private fun EndStrip(
    ended: TrailsUiState.Ended,
    game: TrailsGameUiState,
    playerName: String,
    onStarsShown: (Int) -> Unit,
    onShowLeaderboard: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (ended.outcome == GameOutcome.Won && !ended.showEndSequence) {
            // Reopened finished game: settled result, no celebration.
            Text(
                text = "Finished board",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(8.dp))
            StarRow(
                stars = game.stars,
                startStars = game.starsShown,
                onShown = onStarsShown,
                totalStars = TrailsGame.MAX_STARS,
            )
        } else if (ended.outcome == GameOutcome.Won) {
            SolvedTitle()
            Text(
                text = trailsResultTitle(ended.outcome, playerName),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            trailsResultTimeLine(ended.outcome, game.elapsedMs)?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.size(8.dp))
            StarRow(
                stars = game.stars,
                startStars = game.starsShown,
                onShown = onStarsShown,
                totalStars = TrailsGame.MAX_STARS,
            )
        } else {
            // D34: a give-up breaks every star. The top star row is gated to
            // playing screens (T4 review N1), so this is the ended screen's
            // ONE star row — cracking from what was shown down to zero.
            StarRow(
                stars = game.stars,
                startStars = game.starsShown,
                onShown = onStarsShown,
                totalStars = TrailsGame.MAX_STARS,
            )
            Spacer(Modifier.size(12.dp))
            LossAnimation()
            Spacer(Modifier.size(8.dp))
            // T4-N2 / D34: the daily quote, stable for the puzzle date.
            Text(
                text = trailsLossQuoteLine(game.puzzleDate),
                style = MaterialTheme.typography.bodyLarge,
                fontStyle = FontStyle.Italic,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(6.dp))
            Text(
                text = COME_BACK_TOMORROW,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center,
            )
        }
        // Plan §8.2: a give-up REVEALS EVERY ANSWER — the ones the player
        // missed are the whole reason for paying 0 stars. Shown on every ended
        // screen with a reveal (fresh loss and a reopened given-up board);
        // a win has nothing to reveal, so its found list is never duplicated.
        RevealedAnswers(game)
        Spacer(Modifier.size(16.dp))
        // D35: a finished puzzle (fresh OR reopened) always offers the board.
        OutlinedButton(onClick = onShowLeaderboard, modifier = Modifier.fillMaxWidth()) {
            Text(trailsViewLeaderboardLabel())
        }
    }
}

/**
 * The answers the player missed on a give-up, mirroring Connections'
 * category banners: one coloured card per answer. Theme words use our teal,
 * the crossing word our clay (D42), and its spaced display form.
 */
@Composable
private fun RevealedAnswers(game: TrailsGameUiState) {
    if (game.revealedAnswers.isEmpty()) return
    val palette = rememberTrailsPalette()
    Column(modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Text(
            text = "The answers",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(8.dp))
        game.revealedAnswers.forEach { answer ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Color(if (answer.crossing) palette.crossing else palette.theme),
                        RoundedCornerShape(8.dp),
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Column {
                    Text(
                        text = trailsRevealLabel(answer.crossing),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(palette.cream),
                    )
                    Text(
                        text = trailsRevealWord(answer, game.crossingDisplay),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color(palette.letterOnFill),
                    )
                }
            }
            Spacer(Modifier.size(6.dp))
        }
    }
}
