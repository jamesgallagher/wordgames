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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.jamesgallagher.wordgames.R
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame
import io.github.jamesgallagher.wordgames.domain.game.GameColours
import io.github.jamesgallagher.wordgames.domain.game.GameFeedback
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome

/**
 * Connections game screen (Stage B2), per research §2: solved banners stacked
 * **above** the 4×4 grid, mistake dots, a transient "One away…" flash, and
 * Shuffle / Deselect All / Submit controls. The light-bulb **hint button**
 * (Stage B3, PLAN §6) opens the hint screen; the hint glyph is separate from
 * the launcher icon (Stage B4). No timer — no countdown anywhere (card requirement 5).
 *
 * Documented UI choices:
 * - **Banner stacking**: solved banners render newest-first (top of the stack
 *   directly above the grid), mirroring NYT where the most recent reveal sits
 *   on top.
 * - **Mistake counter**: four dots, filled left-to-right as mistakes are used
 *   (NYT-style), plus a compact "n / 4" label for clarity.
 * - **One-away feedback**: state-driven — shown whenever the ViewModel's
 *   feedback is [GameFeedback.OneAway]; the engine clears it on the next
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
                )

                is ConnectionsUiState.Ended -> EndedContent(state)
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
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        // Solved banners stack above the grid, newest first (documented).
        game.solvedBanners.forEach { banner ->
            CategoryBanner(banner)
            Spacer(Modifier.size(6.dp))
        }

        // Transient feedback (state-driven; engine clears it on next action).
        if (game.feedback == GameFeedback.OneAway) {
            Text(
                text = "One away…",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                textAlign = TextAlign.Center,
            )
        }

        MistakeCounter(mistakes = game.mistakes)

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
 * Mistake counter (documented choice): four dots filled left-to-right as
 * mistakes are used, plus a compact "n / 4" label.
 */
@Composable
private fun MistakeCounter(mistakes: Int) {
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
                        color = if (index < mistakes) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        shape = CircleShape,
                    ),
            )
        }
        Spacer(Modifier.size(8.dp))
        Text(
            text = "$mistakes / ${ConnectionsGame.MAX_MISTAKES}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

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
 * End-of-game results (card requirement 6): outcome, mistakes used, and all
 * four categories revealed in difficulty order — solved ones were already seen
 * as banners; unsolved ones are revealed here. No share/export (out of scope).
 */
@Composable
private fun EndedContent(state: ConnectionsUiState.Ended) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = if (state.outcome == GameOutcome.Won) {
                "Congratulations — you solved today's Connections!"
            } else {
                "Out of mistakes — here was the solution."
            },
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.size(4.dp))
        Text(
            text = "Mistakes used: ${state.game.mistakes} / ${ConnectionsGame.MAX_MISTAKES}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(12.dp))

        // All four categories revealed, difficulty order (D5), newest-solved
        // banners keep their swatch colours from GameColours (single source).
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
    }
}
