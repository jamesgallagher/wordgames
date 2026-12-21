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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jamesgallagher.wordgames.R
import io.github.jamesgallagher.wordgames.domain.game.Cell
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.StrandsFeedback
import io.github.jamesgallagher.wordgames.domain.game.StrandsGame
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_DETAIL
import kotlinx.coroutines.delay

/*
 * Strands board screen (T4 board UI + T5 end flow, one-screen layout D54).
 *
 * Layout, top to bottom (D54): the clue and puzzle number ARE the top bar's
 * title; one status line holds the stars, a thin progress rule, "N/M" and the
 * play clock; one line shows the traced word or its feedback; then the Canvas
 * board, which takes whatever height is left (never cut off, never scrolled
 * while playing); and the **Free hint** bar with its three-segment meter
 * under the board — deliberately named and coloured, and kept at the other
 * end of the screen from the top-bar lightbulb, which costs a star (D34).
 * Typography is editorial: serif for the clue and letters, monospaced for the
 * traced word; no new font assets needed.
 *
 * T5 adds the end flow (giving up lives on the hint screen, D48): the D34 loss
 * quote, results, a "View Family Leaderboard" button, and the D35 3-second
 * auto-open after a fresh finish. A reopened finished game shows its settled
 * result with no auto-open. The lightbulb hint screen is a separate T5 screen.
 */

/** Reserved height for the traced-word / toast line (no jumping, D54). */
private val TRACE_SLOT_HEIGHT = 44.dp

/** The clue title shrinks from this size to fit one line (D54)... */
private const val CLUE_TITLE_MAX_SP = 22f

/** ...down to this, and only then ends in an ellipsis. */
private const val CLUE_TITLE_MIN_SP = 15f

/** The muted non-theme word flash duration (plan §1.3). */
private const val FLASH_MS = 900

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StrandsScreen(
    state: StrandsUiState,
    onBack: () -> Unit,
    onHint: () -> Unit,
    onTap: (Cell) -> Unit,
    onDragStart: (Cell?) -> Unit,
    onDragTo: (Cell) -> Unit,
    onRelease: () -> Unit,
    onUseEarnedHint: () -> Unit,
    onRetry: () -> Unit,
    gameName: String = "Strands",
    playerName: String = "",
    onStarsShown: (Int) -> Unit = {},
    onShowLeaderboard: () -> Unit = {},
    onLeaderboardAutoShown: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    val game = when (state) {
                        is StrandsUiState.Playing -> state.game
                        is StrandsUiState.Ended -> state.game
                        else -> null
                    }
                    if (game == null) Text(gameName) else ClueTitle(game, rememberStrandsPalette())
                },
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
                    // cracks a star. T5 wires its Strands hint screen.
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
                StrandsUiState.Loading -> LoadingContent()
                StrandsUiState.NoPuzzle -> NoPuzzleContent()
                is StrandsUiState.Error -> ErrorContent(state.message, onRetry)
                is StrandsUiState.Playing -> BoardContent(
                    game = state.game,
                    onTap = onTap,
                    onDragStart = onDragStart,
                    onDragTo = onDragTo,
                    onRelease = onRelease,
                    onUseEarnedHint = onUseEarnedHint,
                    onStarsShown = onStarsShown,
                    onShowLeaderboard = onShowLeaderboard,
                )

                is StrandsUiState.Ended -> {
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
                            delay(STRANDS_AUTO_SHOW_DELAY_MS.toLong())
                            shown()
                            show()
                        }
                    }
                }
            }

            // Shared D34 celebration: one random sequence on a fresh win,
            // never on a reopened finished game.
            if (state is StrandsUiState.Ended && state.showEndSequence && state.outcome == GameOutcome.Won) {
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
            text = "No Strands puzzle for today yet",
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
    game: StrandsGameUiState,
    onTap: (Cell) -> Unit,
    onDragStart: (Cell?) -> Unit,
    onDragTo: (Cell) -> Unit,
    onRelease: () -> Unit,
    onUseEarnedHint: () -> Unit,
    onStarsShown: (Int) -> Unit,
    onShowLeaderboard: () -> Unit,
    ended: StrandsUiState.Ended? = null,
    playerName: String = "",
) {
    val palette = rememberStrandsPalette()
    if (ended == null) {
        // D54: while playing, everything fits one screen and nothing scrolls.
        // The board gets whatever height the other rows leave, so a short
        // phone or large system text shrinks it rather than hiding rows.
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StatusRow(game, palette, showStars = true, onStarsShown = onStarsShown)
            TraceSlot(game, palette)
            Box(
                // fill = false: the board takes only the height it needs (up
                // to what is left), so the Free hint sits right under it on a
                // tall phone instead of at the bottom edge.
                modifier = Modifier.weight(1f, fill = false).fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                StrandsBoard(
                    game = game,
                    palette = palette,
                    onTap = onTap,
                    onDragStart = onDragStart,
                    onDragTo = onDragTo,
                    onRelease = onRelease,
                    onGestureActive = {},
                )
            }
            Spacer(Modifier.size(8.dp))
            FreeHintButton(game, palette, onUseEarnedHint, Modifier.fillMaxWidth())
            Spacer(Modifier.size(4.dp))
        }
        return
    }

    // The ended screen scrolls: the result, answers and leaderboard button sit
    // below the full-width board. A finished board takes no input, so a drag
    // on it scrolls.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // The EndStrip owns the single star row here (N1 — never two rows).
        StatusRow(game, palette, showStars = false, onStarsShown = onStarsShown)

        if (game.gaveUp) {
            // Straight back from the hint screen: the result must not hide
            // below the tall completed board (D48).
            Spacer(Modifier.size(14.dp))
            Text(
                text = strandsResultTitle(ended.outcome, playerName),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(4.dp))
            Text(
                text = GAVE_UP_DETAIL,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(10.dp))
        } else {
            TraceSlot(game, palette)
        }

        StrandsBoard(
            game = game,
            palette = palette,
            onTap = onTap,
            onDragStart = onDragStart,
            onDragTo = onDragTo,
            onRelease = onRelease,
            onGestureActive = {},
            modifier = Modifier.fillMaxWidth(),
        )

        EndStrip(ended, game, playerName, onStarsShown, onShowLeaderboard)
        Spacer(Modifier.size(12.dp))
    }
}

/**
 * The clue as the top bar's title (D54): serif clue, then the muted puzzle
 * number. A long clue shrinks to fit one line before it is ever cut short.
 */
@Composable
private fun ClueTitle(game: StrandsGameUiState, palette: StrandsColours.Palette) {
    var fontSize by remember(game.clue) { mutableStateOf(CLUE_TITLE_MAX_SP) }
    var settled by remember(game.clue) { mutableStateOf(false) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.semantics(mergeDescendants = true) {
            contentDescription = "Today's clue: ${game.clue}, puzzle ${game.puzzleNumber}"
        },
    ) {
        Text(
            text = game.clue,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Bold,
            fontSize = fontSize.sp,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout ->
                if (layout.hasVisualOverflow && fontSize > CLUE_TITLE_MIN_SP) {
                    fontSize = (fontSize - 1f).coerceAtLeast(CLUE_TITLE_MIN_SP)
                } else {
                    settled = true
                }
            },
            // Hidden while it steps down, so a long clue never flickers.
            modifier = Modifier
                .weight(1f, fill = false)
                .drawWithContent { if (settled) drawContent() },
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text = "#${game.puzzleNumber}",
            style = MaterialTheme.typography.labelLarge,
            color = Color(palette.tan),
            maxLines = 1,
        )
    }
}

/**
 * The one status line (D54): stars, a thin progress rule, "N/M" (M includes
 * the crossing word) and the play clock. [showStars] is false on the ended
 * screen, whose EndStrip owns the star row.
 */
@Composable
private fun StatusRow(
    game: StrandsGameUiState,
    palette: StrandsColours.Palette,
    showStars: Boolean,
    onStarsShown: (Int) -> Unit,
) {
    val fraction = if (game.totalCount == 0) 0f else game.foundCount.toFloat() / game.totalCount
    val counter = strandsCounterText(game.foundCount, game.totalCount)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showStars) {
            StarRow(
                stars = game.stars,
                startStars = game.starsShown,
                onShown = onStarsShown,
                totalStars = StrandsGame.MAX_STARS,
                starSize = 20.dp,
            )
        }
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
        Text(
            text = strandsCounterShort(game.foundCount, game.totalCount),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.semantics { contentDescription = counter },
        )
        PlayClock(
            elapsedMs = game.elapsedMs,
            running = game.timerRunning,
            modifier = Modifier.padding(bottom = 4.dp),
        )
    }
}

/**
 * The traced word plus a toast for every [StrandsFeedback] outcome. A bonus
 * word also flashes once in the muted colour (plan §1.3); the token makes two
 * identical submissions in a row replay the reveal.
 */
@Composable
private fun TraceSlot(game: StrandsGameUiState, palette: StrandsColours.Palette) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(TRACE_SLOT_HEIGHT),
        contentAlignment = Alignment.Center,
    ) {
        // D54: one line — the word being traced, else the latest message,
        // else a short "how to play" prompt (the old "· · ·" read as noise).
        if (game.pathWord.isNotEmpty()) {
            Text(
                text = game.pathWord,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                letterSpacing = 6.sp,
                fontSize = 20.sp,
                maxLines = 1,
                color = Color(palette.navy),
            )
        } else {
            val toastAlpha = remember { Animatable(1f) }
            LaunchedEffect(game.feedbackToken) {
                if (game.feedback != null) {
                    toastAlpha.snapTo(0f)
                    toastAlpha.animateTo(1f, tween(180))
                }
            }
            val text = when {
                game.feedback != null -> strandsFeedbackText(
                    game.feedback, game.feedbackWord, game.crossingDisplay,
                )
                game.hintNotice != null -> game.hintNotice
                else -> null
            }
            Text(
                text = text ?: STRANDS_TRACE_PLACEHOLDER,
                style = if (text != null) {
                    MaterialTheme.typography.bodyMedium
                } else {
                    MaterialTheme.typography.bodySmall
                },
                color = if (game.feedback == StrandsFeedback.NonTheme) {
                    Color(palette.muted)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.graphicsLayer {
                    alpha = if (text != null) toastAlpha.value else 0.8f
                },
            )
        }
        if (game.feedback == StrandsFeedback.NonTheme) {
            WordFlash(game.feedbackWord, game.feedbackToken, palette)
        }
    }
}

/** A bonus word flashes in the muted colour once per submission. */
@Composable
private fun WordFlash(word: String, token: Long, palette: StrandsColours.Palette) {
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
    game: StrandsGameUiState,
    palette: StrandsColours.Palette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val fill = strandsMeterFill(game.meter, game.hintsAvailable)
    val badge = strandsHintBadge(game.hintsAvailable)
    val enabled = strandsHintButtonEnabled(game.hintsAvailable, game.hintOrdered)
    val description = strandsHintButtonDescription(
        game.meter, game.hintsAvailable, game.hintOrdered,
    )
    val gold = Color(palette.hintRing)
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = modifier
            // Grows with large system text, so the meter is never squeezed out.
            .heightIn(min = 44.dp)
            .clip(shape)
            .background(Color(palette.navy).copy(alpha = if (enabled) 1f else 0.72f))
            .border(2.dp, if (enabled) gold else Color(palette.tan).copy(alpha = 0.5f), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // D54: one slim bar — label left, meter right. "Never costs a star"
        // moved from a caption into the spoken label.
        Text(
            text = FREE_HINT_LABEL,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = Color(palette.cream),
            modifier = Modifier.weight(1f),
        )
        Row(
            modifier = Modifier.size(width = 96.dp, height = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
                repeat(StrandsGame.WORDS_PER_HINT) { index ->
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
 * Leaderboard" button (D35). The 3-second auto-open lives in [StrandsScreen].
 */
@Composable
private fun EndStrip(
    ended: StrandsUiState.Ended,
    game: StrandsGameUiState,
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
                totalStars = StrandsGame.MAX_STARS,
            )
        } else if (ended.outcome == GameOutcome.Won) {
            SolvedTitle()
            Text(
                text = strandsResultTitle(ended.outcome, playerName),
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            strandsResultTimeLine(ended.outcome, game.elapsedMs)?.let {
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
                totalStars = StrandsGame.MAX_STARS,
            )
        } else {
            // D34: a give-up breaks every star. The top star row is gated to
            // playing screens (T4 review N1), so this is the ended screen's
            // ONE star row — cracking from what was shown down to zero.
            StarRow(
                stars = game.stars,
                startStars = game.starsShown,
                onShown = onStarsShown,
                totalStars = StrandsGame.MAX_STARS,
            )
            Spacer(Modifier.size(12.dp))
            LossAnimation()
            Spacer(Modifier.size(8.dp))
            // T4-N2 / D34: the daily quote, stable for the puzzle date.
            Text(
                text = strandsLossQuoteLine(game.puzzleDate),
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
            Text(strandsViewLeaderboardLabel())
        }
    }
}

/**
 * The answers the player missed on a give-up, mirroring Connections'
 * category banners: one coloured card per answer. Theme words use our teal,
 * the crossing word our clay (D42), and its spaced display form.
 */
@Composable
private fun RevealedAnswers(game: StrandsGameUiState) {
    if (game.revealedAnswers.isEmpty()) return
    val palette = rememberStrandsPalette()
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
                        text = strandsRevealLabel(answer.crossing),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(palette.cream),
                    )
                    Text(
                        text = strandsRevealWord(answer, game.crossingDisplay),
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
