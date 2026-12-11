package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import android.os.SystemClock
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.jamesgallagher.wordgames.R
import io.github.jamesgallagher.wordgames.domain.formatPlayTime
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame
import io.github.jamesgallagher.wordgames.domain.game.GameColours
import io.github.jamesgallagher.wordgames.domain.game.GameFeedback
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome

/**
 * Connections game screen (Stage B2), per research §2: solved banners stacked
 * **above** the 4×4 grid, mistake dots, a transient "One away…" flash, and
 * Shuffle / Deselect All / Submit controls. The light-bulb **hint button**
 * (Stage B3, PLAN §6) opens the hint screen; the hint glyph is separate from
 * the launcher icon (Stage B4). No countdown anywhere (card requirement 5); the
 * play clock (D35) counts up, and only while the game is on screen.
 *
 * Documented UI choices:
 * - **Banner stacking**: solved banners render newest-first (top of the stack
 *   directly above the grid), mirroring NYT where the most recent reveal sits
 *   on top.
 * - **Mistake counter**: four dots, filled left-to-right as mistakes are used
 *   (NYT-style), plus a compact "n / 4" label for clarity.
 * - **Feedback flash**: state-driven — "One away…" for [GameFeedback.OneAway],
 *   "You've already tried that!" for [GameFeedback.AlreadyGuessed]; the
 *   engine clears it on the next
 *   player action, so no timer is needed.
 * - **Submit enablement**: enabled only when exactly 4 tiles are selected
 *   (the engine also rejects <4 submissions as Invalid).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionsScreen(
    state: ConnectionsUiState,
    onBack: () -> Unit,
    onHint: () -> Unit,
    onTileTap: (Int) -> Unit,
    onShuffle: () -> Unit,
    onDeselectAll: () -> Unit,
    onSubmit: () -> Unit,
    onRetry: () -> Unit,
    playerName: String = "",
    onStarsShown: (Int) -> Unit = {},
    onShowLeaderboard: () -> Unit = {},
    onLeaderboardAutoShown: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Connections") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to games menu",
                        )
                    }
                },
                actions = {
                    // Light-bulb hint button (Stage B3 / PLAN §6); the hint glyph
                    // is separate from the launcher icon (Stage B4).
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
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when (state) {
                ConnectionsUiState.Loading -> LoadingContent()

                ConnectionsUiState.NoPuzzle -> NoPuzzleContent()

                is ConnectionsUiState.Error -> ErrorContent(state.message, onRetry)

                is ConnectionsUiState.Playing -> PlayingContent(
                    game = state.game,
                    onTileTap = onTileTap,
                    onShuffle = onShuffle,
                    onDeselectAll = onDeselectAll,
                    onSubmit = onSubmit,
                    onStarsShown = onStarsShown,
                )

                is ConnectionsUiState.Ended -> {
                    // D35: after a fresh finish, stay on the result for a moment,
                    // then show the Family Leaderboard by itself.
                    if (state.showLeaderboardSoon) {
                        val show by rememberUpdatedState(onShowLeaderboard)
                        val shown by rememberUpdatedState(onLeaderboardAutoShown)
                        LaunchedEffect(Unit) {
                            kotlinx.coroutines.delay(LEADERBOARD_AUTO_SHOW_DELAY_MS)
                            shown()
                            show()
                        }
                    }
                    EndedContent(state, playerName, onStarsShown, onShowLeaderboard)
                }
            }
        }
    }
}

@Composable
private fun LoadingContent() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
private fun NoPuzzleContent() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "No puzzle for today yet",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text = "Today's Connections puzzle hasn't arrived yet — check back soon.",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ErrorContent(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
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
        TextButton(onClick = onRetry) {
            Text("Retry")
        }
    }
}

@Composable
private fun PlayingContent(
    game: GameUiState,
    onTileTap: (Int) -> Unit,
    onShuffle: () -> Unit,
    onDeselectAll: () -> Unit,
    onSubmit: () -> Unit,
    onStarsShown: (Int) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        // Stars: the hint and every wrong guess crack one (see StarRow).
        StarRow(
            stars = game.stars,
            startStars = game.starsShown,
            onShown = onStarsShown,
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(bottom = 8.dp),
        )

        // Solved banners stack above the grid, newest first (documented).
        game.solvedBanners.forEach { banner ->
            CategoryBanner(banner)
            Spacer(Modifier.size(6.dp))
        }

        // Transient feedback (state-driven; engine clears it on next action).
        val feedbackText = when (game.feedback) {
            GameFeedback.OneAway -> "One away…"
            GameFeedback.AlreadyGuessed -> ALREADY_TRIED_MESSAGE
            GameFeedback.Miss, null -> null
        }
        if (feedbackText != null) {
            Text(
                text = feedbackText,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                textAlign = TextAlign.Center,
            )
        }

        GuessesLeft(guessesLeft = game.guessesLeft)

        PlayClock(
            elapsedMs = game.elapsedMs,
            running = game.timerRunning,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )

        Spacer(Modifier.size(8.dp))

        // 4×4 grid — tiles in display order (board_position order initially;
        // shuffle permutes the display only). Solved tiles have left the board.
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            game.tiles.chunked(4).forEach { rowTiles ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    rowTiles.forEach { tile ->
                        WordTile(
                            tile = tile,
                            selected = game.selected.contains(tile.position),
                            onClick = { onTileTap(tile.position) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.size(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onShuffle) {
                Text("Shuffle")
            }
            TextButton(onClick = onDeselectAll) {
                Text("Deselect All")
            }
            Spacer(Modifier.weight(1f))
            // Submit enabled only with exactly 4 selected (documented rule).
            Button(onClick = onSubmit, enabled = game.selected.size == 4) {
                Text("Submit")
            }
        }
    }
}

/** One solved-category banner: swatch colour + title + member words. */
@Composable
private fun CategoryBanner(banner: SolvedBanner) {
    val swatch = GameColours.swatch(banner.colourIndex)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(color = Color(swatch.argb), shape = RoundedCornerShape(8.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Column {
            Text(
                text = banner.title,
                style = MaterialTheme.typography.titleSmall,
                color = Color.White,
            )
            Text(
                text = banner.words.joinToString(", "),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
            )
        }
    }
}

/**
 * Guesses left before the game is lost: one dot per remaining wrong guess
 * (dots go out as mistakes are made), plus "n guesses left".
 */
@Composable
private fun GuessesLeft(guessesLeft: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        repeat(ConnectionsGame.MAX_MISTAKES) { index ->
            Box(
                modifier = Modifier
                    .padding(horizontal = 3.dp)
                    .size(12.dp)
                    .background(
                        color = if (index < guessesLeft) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        shape = CircleShape,
                    ),
            )
        }
        Spacer(Modifier.size(8.dp))
        Text(
            text = guessesLeftLabel(guessesLeft),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** "1 guess left", "3 guesses left". */
fun guessesLeftLabel(guessesLeft: Int): String =
    if (guessesLeft == 1) "1 guess left" else "$guessesLeft guesses left"

/** One word tile; selected tiles are visually distinct (border + tint). */
@Composable
private fun WordTile(
    tile: BoardTile,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = modifier
            .height(64.dp)
            .background(
                color = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                shape = shape,
            )
            .border(
                width = if (selected) 2.dp else 0.dp,
                color = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    Color.Transparent
                },
                shape = shape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = tile.content,
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

/**
 * End of game. A win plays a random celebration and says "Well done, <name>!"
 * with the stars earned; a loss cracks the remaining stars, plays the
 * "whomp whomp", a quote and "Come back tomorrow to try again". Both then
 * reveal all four categories in difficulty order (D5).
 */
@Composable
private fun EndedContent(
    state: ConnectionsUiState.Ended,
    playerName: String,
    onStarsShown: (Int) -> Unit,
    onShowLeaderboard: () -> Unit,
) {
    val won = state.outcome == GameOutcome.Won
    // A different celebration each time, so it stays fresh.
    val celebration = remember { WinCelebration.entries.random() }
    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (won) {
                if (celebration == WinCelebration.PulsingSolved) {
                    SolvedTitle(Modifier.padding(vertical = 4.dp))
                }
                Text(
                    text = wellDoneLine(playerName),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.size(10.dp))
                StarRow(
                    stars = state.game.stars,
                    startStars = state.game.starsShown,
                    onShown = onStarsShown,
                    starSize = 40.dp,
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    text = starsLine(state.game.stars),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = solvedInLine(state.game.elapsedMs),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            } else {
                StarRow(
                    stars = state.game.stars,
                    startStars = state.game.starsShown,
                    onShown = onStarsShown,
                    starSize = 40.dp,
                )
                Spacer(Modifier.size(12.dp))
                LossAnimation()
                Spacer(Modifier.size(8.dp))
                Text(
                    text = niceTryLine(playerName),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.size(6.dp))
                Text(
                    text = "\u201C${lossQuoteFor(state.game.puzzleDate)}\u201D",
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
            Spacer(Modifier.size(16.dp))

            state.reveal.forEach { category ->
                CategoryBanner(
                    SolvedBanner(
                        colourIndex = category.colourIndex,
                        title = category.title,
                        words = category.words,
                    ),
                )
                Spacer(Modifier.size(6.dp))
            }

            Spacer(Modifier.size(10.dp))
            OutlinedButton(onClick = onShowLeaderboard, modifier = Modifier.fillMaxWidth()) {
                Text(VIEW_LEADERBOARD)
            }
            Spacer(Modifier.size(8.dp))
        }
        if (won) WinCelebrationOverlay(celebration)
    }
}

/** "Well done, Alex!" — or just "Well done!" when no name is saved. */
fun wellDoneLine(playerName: String): String =
    if (playerName.isBlank()) "Well done!" else "Well done, ${playerName.trim()}!"

/** "Nice try, Alex" — or just "Nice try" when no name is saved. */
fun niceTryLine(playerName: String): String =
    if (playerName.isBlank()) "Nice try" else "Nice try, ${playerName.trim()}"

/** "You earned 5 stars — no hint, no mistakes!" and friends. */
fun starsLine(stars: Int): String = when (stars) {
    ConnectionsGame.MAX_STARS -> "You earned all 5 stars \u2014 no hint, no mistakes!"
    1 -> "You earned 1 star."
    else -> "You earned $stars stars."
}

const val COME_BACK_TOMORROW = "Come back tomorrow to try again."

/** The end screen's button to the Family Leaderboard (D35). */
const val VIEW_LEADERBOARD = "View Family Leaderboard"

/** How long a fresh result stays on screen before the leaderboard opens (D35). */
const val LEADERBOARD_AUTO_SHOW_DELAY_MS = 3_000L

/** "Solved in 4:05". */
fun solvedInLine(elapsedMs: Long): String = "Solved in ${formatPlayTime(elapsedMs / 1000)}"

/**
 * The play clock under the guesses (D35): counts up once a second while
 * [running], from [elapsedMs] as last published by the ViewModel.
 */
@Composable
private fun PlayClock(elapsedMs: Long, running: Boolean, modifier: Modifier = Modifier) {
    var shownMs by remember(elapsedMs, running) { mutableLongStateOf(elapsedMs) }
    LaunchedEffect(elapsedMs, running) {
        if (!running) return@LaunchedEffect
        val start = SystemClock.elapsedRealtime()
        while (true) {
            shownMs = elapsedMs + (SystemClock.elapsedRealtime() - start)
            kotlinx.coroutines.delay(250)
        }
    }
    val text = formatPlayTime(shownMs / 1000)
    Text(
        text = "\u23F1 $text",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .padding(top = 4.dp)
            .semantics { contentDescription = "Time $text" },
    )
}

/** Shown when the player re-submits four words they already tried. */
const val ALREADY_TRIED_MESSAGE = "You've already tried that!"
