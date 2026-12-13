package io.github.jamesgallagher.wordgames.ui.hint

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.jamesgallagher.wordgames.ui.game.WordleUiState

/** What a screen reader says for a clue/answer card (colour-independent). */
fun hintEntryDescription(clue: String, answer: String, revealed: Boolean): String =
    if (revealed) "Hint: $clue. Answer: $answer"
    else "Hint: $clue. Tap to reveal the answer"

/** What tapping the unrevealed spoiler card does (D47). */
enum class SpoilerGate {
    /** Today's game is still being played: seeing the answer means giving up, after a warning. */
    GiveUpFirst,

    /** Today's game is over: the answer costs nothing. */
    Free,

    /** Today's game is not loaded, so giving up could not be recorded: no reveal. */
    Locked,
}

/**
 * The gate for a hint of [hintDate]. A game of another date (the day rolled
 * over while the app was open) must not unlock today's answer.
 */
fun spoilerGate(game: WordleUiState, hintDate: String): SpoilerGate = when {
    game is WordleUiState.Playing && game.game.puzzleDate == hintDate -> SpoilerGate.GiveUpFirst
    game is WordleUiState.Ended && game.game.puzzleDate == hintDate -> SpoilerGate.Free
    else -> SpoilerGate.Locked
}

/** The prompt on the unrevealed spoiler card. */
fun spoilerPrompt(gate: SpoilerGate): String = when (gate) {
    SpoilerGate.GiveUpFirst -> "Tap to give up and see the answer"
    SpoilerGate.Free -> "Tap to reveal the word and definition"
    SpoilerGate.Locked -> "Available once today's puzzle has loaded"
}

/** The give-up warning (D47). */
const val GIVE_UP_TITLE = "Give up and see the answer?"
const val GIVE_UP_WARNING =
    "Today's Wordle will end as \u201CGave up\u201D, not solved. You'll lose all your stars " +
        "and won't be on today's leaderboard.\n\nYou can't undo this."
const val GIVE_UP_CONFIRM = "Give up"
const val GIVE_UP_CANCEL = "Keep playing"

/** What a screen reader says for the gated spoiler card. */
fun spoilerDescription(word: String, text: String, revealed: Boolean, gate: SpoilerGate): String =
    if (revealed) "Spoiler. The word was $word. $text"
    else "Spoiler. ${spoilerPrompt(gate)}"

/**
 * Wordle hint screen (W5, confirmed decision: tap-to-reveal hints + a gated
 * spoiler). Structurally different from the Connections hint: NO [GameColours]
 * rows — instead a **variable-length** list of clue/answer cards (tap reveals
 * that card's answer) and a **gated spoiler** card (the biggest spoiler,
 * never shown outright mid-game). The artwork block is **hidden entirely**
 * when the payload carries no artwork URL (the Wordle contract); when a URL is
 * present it reuses the shared [ArtworkSection] decode pattern.
 *
 * Mirrors the Connections hint screen's states: Loading / NoHint / Error +
 * Retry / Ready, and its offline-cached indicator.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WordleHintScreen(
    state: WordleHintUiState,
    /** The game this hint belongs to; decides the [SpoilerGate]. */
    game: WordleUiState,
    onBack: () -> Unit,
    onEntryRevealTap: (Int) -> Unit,
    onSpoilerRevealTap: () -> Unit,
    /** The player confirmed the warning: end the game, then reveal. */
    onGiveUp: () -> Unit,
    onRetry: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Hint") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to the game",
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
                WordleHintUiState.Loading -> LoadingContent()

                WordleHintUiState.NoHint -> NoHintContent()

                is WordleHintUiState.Error -> ErrorContent(state.message, onRetry)

                is WordleHintUiState.Ready -> ReadyContent(
                    content = state.content,
                    gate = spoilerGate(game, state.content.date),
                    onEntryRevealTap = onEntryRevealTap,
                    onSpoilerRevealTap = onSpoilerRevealTap,
                    onGiveUp = onGiveUp,
                )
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
private fun NoHintContent() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "No hints for today yet",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text = "Today's Wordle hints haven't arrived yet — check back soon.",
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
            text = "Couldn't load today's hints",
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
private fun ReadyContent(
    content: WordleHintContentUi,
    gate: SpoilerGate,
    onEntryRevealTap: (Int) -> Unit,
    onSpoilerRevealTap: () -> Unit,
    onGiveUp: () -> Unit,
) {
    var confirmGiveUp by rememberSaveable { mutableStateOf(false) }
    if (confirmGiveUp && gate == SpoilerGate.GiveUpFirst) {
        GiveUpDialog(
            onConfirm = {
                confirmGiveUp = false
                onGiveUp()
            },
            onDismiss = { confirmGiveUp = false },
        )
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        if (content.fromCache) {
            // Offline-cached indicator (D7): content served from cache.
            Text(
                text = "Showing cached hints — you're offline",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(8.dp))
        }

        // The Wordle contract: hide the artwork block entirely when the payload
        // carries no artwork URL (no placeholder, no request).
        if (content.showArtworkBlock) {
            ArtworkSection(content.artworkPath, "Today's Wordle hint artwork")
            Spacer(Modifier.size(20.dp))
        }

        // Variable-length clue/answer cards, document order, tap-to-reveal.
        content.entries.forEachIndexed { index, entry ->
            HintEntryCard(entry = entry, onClick = { onEntryRevealTap(index) })
            Spacer(Modifier.size(12.dp))
        }

        // The gated spoiler (the biggest spoiler — never shown outright).
        SpoilerCard(
            spoiler = content.spoiler,
            gate = gate,
            onClick = {
                when (gate) {
                    SpoilerGate.GiveUpFirst -> if (!content.spoiler.revealed) confirmGiveUp = true
                    SpoilerGate.Free -> onSpoilerRevealTap()
                    SpoilerGate.Locked -> Unit
                }
            },
        )
        Spacer(Modifier.size(8.dp))
    }
}

/**
 * One clue/answer card: the clue is always visible; tapping reveals that
 * card's answer beneath it (one-way, no penalty, no gating). A subtle card
 * surface marks the tap target.
 */
@Composable
private fun HintEntryCard(entry: WordleHintEntryUi, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = hintEntryDescription(entry.clue, entry.answer, entry.revealed)
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(
            text = entry.clue,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (entry.revealed) {
            Spacer(Modifier.size(4.dp))
            Text(
                text = entry.answer,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** Warns that seeing the answer ends the game as "Gave up" (D47). */
@Composable
private fun GiveUpDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(GIVE_UP_TITLE) },
        text = { Text(GIVE_UP_WARNING) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) { Text(GIVE_UP_CONFIRM) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(GIVE_UP_CANCEL) }
        },
    )
}

/**
 * The gated spoiler card: labelled and gated behind a tap (the hint screen is
 * opened mid-game, so the answer is never shown outright). On reveal, the
 * solution word + its definition appear.
 */
@Composable
private fun SpoilerCard(spoiler: WordleSpoilerUi, gate: SpoilerGate, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(12.dp))
            .clickable(enabled = gate != SpoilerGate.Locked, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription =
                    spoilerDescription(spoiler.word, spoiler.text, spoiler.revealed, gate)
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(
            text = "Spoiler",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(4.dp))
        if (spoiler.revealed) {
            Text(
                text = spoiler.word,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.size(4.dp))
            Text(
                text = spoiler.text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        } else {
            Text(
                text = spoilerPrompt(gate),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}