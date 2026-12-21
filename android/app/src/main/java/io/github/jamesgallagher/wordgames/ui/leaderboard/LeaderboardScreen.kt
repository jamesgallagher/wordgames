package io.github.jamesgallagher.wordgames.ui.leaderboard

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jamesgallagher.wordgames.domain.LeaderboardEntry
import io.github.jamesgallagher.wordgames.domain.formatPlayTime
import io.github.jamesgallagher.wordgames.ui.game.StarRow

const val LEADERBOARD_TITLE = "Family Leaderboard"
const val LEADERBOARD_EMPTY = "No one has finished today's puzzle yet."
const val LEADERBOARD_PENDING = "Your result will be added when you're back online."
const val DID_NOT_SOLVE = "Didn't solve"

/**
 * The Family Leaderboard (D35): today's finished games, most stars first,
 * then the fastest; players who did not solve it are listed last. The board
 * starts empty each day at the scrape hour.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LeaderboardScreen(
    state: LeaderboardUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(LEADERBOARD_TITLE) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to the puzzle")
                    }
                },
                actions = {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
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
                LeaderboardUiState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))

                is LeaderboardUiState.Error -> Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        "Couldn't load the leaderboard.",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.size(12.dp))
                    Button(onClick = onRefresh) { Text("Retry") }
                }

                is LeaderboardUiState.Loaded -> LoadedContent(state)
            }
        }
    }
}

@Composable
private fun LoadedContent(state: LeaderboardUiState.Loaded) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
    ) {
        item {
            Text(
                "Today's puzzle",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )
        }
        if (state.resultPending) {
            item {
                Text(
                    LEADERBOARD_PENDING,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            }
        }
        if (state.board.entries.isEmpty()) {
            item {
                Text(
                    LEADERBOARD_EMPTY,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 32.dp),
                    textAlign = TextAlign.Center,
                )
            }
        }
        items(state.board.entries) { entry -> EntryRow(entry) }
    }
}

@Composable
private fun EntryRow(entry: LeaderboardEntry) {
    val background = if (entry.isYou) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(background, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .semantics(mergeDescendants = true) { contentDescription = entryDescription(entry) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = rankBadge(entry.rank),
            fontSize = if (entry.rank <= 3) 26.sp else 18.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(44.dp),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (entry.isYou) "${entry.name} (you)" else entry.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (entry.isYou) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // A4 (S2 board): the Sudoku board tags each entry with the
                // difficulty it was played on; every other game's rows carry
                // no difficulty and show no tag.
                difficultyLabel(entry.difficulty)?.let { tag ->
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = tag,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .background(
                                MaterialTheme.colorScheme.surface,
                                RoundedCornerShape(6.dp),
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            StarRow(stars = entry.stars, startStars = entry.stars, onShown = {}, starSize = 16.dp)
        }
        // A4 polish: the Sudoku chip needs a gap from the solve time, or a row
        // reads "Medium5:05". Only a row WITH a chip gets the spacer, so every
        // non-Sudoku board keeps its old layout exactly.
        val timeGap = entryTimeGap(entry.difficulty)
        if (timeGap > 0.dp) {
            Spacer(Modifier.width(timeGap))
        }
        Text(
            text = resultTime(entry),
            style = MaterialTheme.typography.titleMedium,
            color = if (entry.solved) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

/** 🥇🥈🥉 for the top three, then the number. */
fun rankBadge(rank: Int): String = when (rank) {
    1 -> "🥇"
    2 -> "🥈"
    3 -> "🥉"
    else -> "$rank"
}

/**
 * The entry's difficulty tag as the board shows it (A4/S2: "Easy" / "Medium" /
 * "Hard" on the Sudoku board); null when the entry carries no difficulty —
 * every non-Sudoku row — so those boards render exactly as before.
 */
fun difficultyLabel(difficulty: String?): String? =
    difficulty?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() }

/** The gap between the difficulty chip and the trailing time (8 dp only on Sudoku rows). */
const val DIFFICULTY_TIME_GAP_DP = 8

/** How much room the chip leaves before the time; 0 dp on every non-Sudoku row. */
fun entryTimeGap(difficulty: String?): Dp =
    if (difficultyLabel(difficulty) != null) DIFFICULTY_TIME_GAP_DP.dp else 0.dp

/** The solve time, or "Didn't solve" for a lost game. */
fun resultTime(entry: LeaderboardEntry): String =
    if (entry.solved) formatPlayTime(entry.seconds.toLong()) else DID_NOT_SOLVE

/** What a screen reader says for a row. */
fun entryDescription(entry: LeaderboardEntry): String {
    val who = if (entry.isYou) "${entry.name} (you)" else entry.name
    val stars = if (entry.stars == 1) "1 star" else "${entry.stars} stars"
    val result = if (entry.solved) "solved in ${formatPlayTime(entry.seconds.toLong())}" else "did not solve"
    // A4/S2: the Sudoku board's rows say which difficulty they were played on.
    val difficulty = entry.difficulty
        ?.takeIf { it.isNotBlank() }
        ?.let { ", on ${it.lowercase()}" }
        ?: ""
    return "Rank ${entry.rank}, $who, $stars, $result$difficulty"
}
