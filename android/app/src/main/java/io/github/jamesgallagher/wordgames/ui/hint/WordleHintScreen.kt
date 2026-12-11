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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** What a screen reader says for a clue/answer card (colour-independent). */
fun hintEntryDescription(clue: String, answer: String, revealed: Boolean): String =
    if (revealed) "Hint: $clue. Answer: $answer"
    else "Hint: $clue. Tap to reveal the answer"

/** What a screen reader says for the gated spoiler card. */
fun spoilerDescription(word: String, text: String, revealed: Boolean): String =
    if (revealed) "Spoiler. The word was $word. $text"
    else "Spoiler. Tap to reveal the word and definition"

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
    onBack: () -> Unit,
    onEntryRevealTap: (Int) -> Unit,
    onSpoilerRevealTap: () -> Unit,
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
                    onEntryRevealTap = onEntryRevealTap,
                    onSpoilerRevealTap = onSpoilerRevealTap,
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
    onEntryRevealTap: (Int) -> Unit,
    onSpoilerRevealTap: () -> Unit,
) {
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
        SpoilerCard(spoiler = content.spoiler, onClick = onSpoilerRevealTap)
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

/**
 * The gated spoiler card: labelled and gated behind a tap (the hint screen is
 * opened mid-game, so the answer is never shown outright). On reveal, the
 * solution word + its definition appear.
 */
@Composable
private fun SpoilerCard(spoiler: WordleSpoilerUi, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = spoilerDescription(spoiler.word, spoiler.text, spoiler.revealed)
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
                text = "Tap to reveal the word and definition",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}