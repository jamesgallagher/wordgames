package io.github.jamesgallagher.wordgames.ui.hint

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.jamesgallagher.wordgames.ui.game.StrandsUiState
import io.github.jamesgallagher.wordgames.ui.game.rememberStrandsPalette
import io.github.jamesgallagher.wordgames.ui.game.strandsRevealWord

/** What a screen reader says for one lightbulb row (colour-independent). */
fun strandsHintRowDescription(label: String, answer: String, revealed: Boolean): String =
    if (revealed) "Hint: $label. Answer: $answer"
    else "Hint: $label. Tap to reveal the answer"

/** What the give-up card under the hints shows (D48). */
sealed interface StrandsGiveUpCard {
    /** Still playing: tapping warns, then gives up. */
    data object Offer : StrandsGiveUpCard

    /** Gave up: the answers the player had not found, as shown to the player. */
    data class Answers(val words: List<String>) : StrandsGiveUpCard

    /** Won: says so, because a card that vanishes looks like a fault. */
    data object FoundAll : StrandsGiveUpCard
}

/** The card after a win. */
const val STRANDS_FOUND_ALL = "You found them all. Nothing left to reveal."

/**
 * The card for [game], or null for none: without a loaded game there is
 * nothing to give up. The answers come from the game itself, so another day's
 * hint cannot leak them.
 */
fun strandsGiveUpCard(game: StrandsUiState): StrandsGiveUpCard? = when {
    game is StrandsUiState.Playing -> StrandsGiveUpCard.Offer
    game is StrandsUiState.Ended && game.game.gaveUp -> StrandsGiveUpCard.Answers(
        game.game.revealedAnswers.map { strandsRevealWord(it, game.game.crossingDisplay) },
    )
    game is StrandsUiState.Ended -> StrandsGiveUpCard.FoundAll
    else -> null
}

/** What a screen reader says for the give-up card. */
fun strandsGiveUpDescription(card: StrandsGiveUpCard): String = when (card) {
    StrandsGiveUpCard.Offer -> "Spoiler. ${giveUpPrompt("answers")}"
    is StrandsGiveUpCard.Answers -> "Spoiler. The answers were ${card.words.joinToString(", ")}"
    StrandsGiveUpCard.FoundAll -> "Spoiler. $STRANDS_FOUND_ALL"
}

/**
 * Strands lightbulb hint screen (T5 / D9 / D43). Mirrors [WordleHintScreen]'s
 * states and tap-to-reveal cards, with the four **derived** rows gentle →
 * strong (word count, word lengths, first letters, crossing word) that the
 * server ships in `hints_json` for a scraped day. A generated fallback day
 * ships its own four rows including "The theme" — the list is variable-length,
 * no label or count is assumed.
 *
 * The Sidekick artwork block is **hidden entirely** when the payload has no
 * `image_url` (missing article / fallback day, D43); when present, the shared
 * [ArtworkSection] shows the cached local file or its "Artwork unavailable"
 * placeholder. Our own palette accents the revealed answers (teal), never
 * the source's blue/yellow (D18/D42).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StrandsHintScreen(
    state: StrandsHintUiState,
    /** The game this hint belongs to; decides the [StrandsGiveUpCard]. */
    game: StrandsUiState,
    onBack: () -> Unit,
    onRowRevealTap: (Int) -> Unit,
    /** The player confirmed the warning. */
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
            val card = strandsGiveUpCard(game)
            if (state is StrandsHintUiState.Ready) {
                ReadyContent(state.content, card, onRowRevealTap, onGiveUp)
            } else {
                Box(Modifier.weight(1f)) {
                    when (state) {
                        StrandsHintUiState.NoHint -> NoHintContent()
                        is StrandsHintUiState.Error -> ErrorContent(state.message, onRetry)
                        else -> LoadingContent()
                    }
                }
                // Missing hints must not stop a stuck player from giving up.
                if (card != null) {
                    Box(Modifier.padding(16.dp)) { GiveUpCard(card, onGiveUp) }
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
private fun NoHintContent() {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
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
            text = "Today's Strands hints haven't arrived yet — check back soon.",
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
        TextButton(onClick = onRetry) { Text("Retry") }
    }
}

@Composable
private fun ReadyContent(
    content: StrandsHintContentUi,
    card: StrandsGiveUpCard?,
    onRowRevealTap: (Int) -> Unit,
    onGiveUp: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        if (content.fromCache) {
            Text(
                text = "Showing cached hints — you're offline",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(8.dp))
        }

        // No image_url → no artwork block at all (no placeholder, no request).
        if (content.showArtworkBlock) {
            ArtworkSection(content.artworkPath, "Today's Strands hint artwork")
            Spacer(Modifier.size(20.dp))
        }

        // The four derived rows, in the server's gentle → strong order.
        content.rows.forEachIndexed { index, row ->
            StrandsHintRowCard(row = row, onClick = { onRowRevealTap(index) })
            Spacer(Modifier.size(12.dp))
        }
        if (card != null) GiveUpCard(card, onGiveUp)
        Spacer(Modifier.size(8.dp))
    }
}

/** The spoiler card, styled as Wordle's: warns, gives up, then lists the answers. */
@Composable
private fun GiveUpCard(card: StrandsGiveUpCard, onGiveUp: () -> Unit) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    val offered = card == StrandsGiveUpCard.Offer
    if (confirm && offered) {
        GiveUpDialog(
            gameName = "Strands",
            answer = "answers",
            onConfirm = {
                confirm = false
                onGiveUp()
            },
            onDismiss = { confirm = false },
        )
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(12.dp))
            .clickable(enabled = offered) { confirm = true }
            .semantics(mergeDescendants = true) {
                contentDescription = strandsGiveUpDescription(card)
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(
            text = "Spoiler",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(4.dp))
        when (card) {
            StrandsGiveUpCard.Offer -> Text(
                text = giveUpPrompt("answers"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            StrandsGiveUpCard.FoundAll -> Text(
                text = STRANDS_FOUND_ALL,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            is StrandsGiveUpCard.Answers -> card.words.forEach { word ->
                Text(
                    text = word,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

/** One tap-to-reveal row: label always visible, answer appears on tap. */
@Composable
private fun StrandsHintRowCard(row: StrandsHintRowUi, onClick: () -> Unit) {
    val palette = rememberStrandsPalette()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(palette.navy), RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = strandsHintRowDescription(row.label, row.answer, row.revealed)
            }
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(
            text = row.label,
            style = MaterialTheme.typography.bodyLarge,
            color = Color(palette.cream),
        )
        if (row.revealed) {
            Spacer(Modifier.size(4.dp))
            Text(
                text = row.answer,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = Color(palette.theme), // teal — ours, not the source's blue
            )
        } else {
            Spacer(Modifier.size(4.dp))
            Text(
                text = "Tap to reveal",
                style = MaterialTheme.typography.labelSmall,
                color = Color(palette.tan),
            )
        }
    }
}
