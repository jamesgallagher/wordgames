package io.github.jamesgallagher.wordgames.ui.hint

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.jamesgallagher.wordgames.domain.game.GameColours

/**
 * Hint screen (Stage B3, decision D9 — the final design): title **"Hint"**,
 * below it the **daily artwork image** (D3), below that **4 colour rows**
 * from [GameColours] (B2's single source — reused, never redefined).
 * Tapping a colour row reveals that colour's hint word in ALL CAPS beneath
 * the row (research §5b behaviour); all four are revealable every day with
 * **no penalty and no gating**. Reveals persist per puzzle date.
 *
 * Documented UI choices:
 * - **No boilerplate paragraph** (D9 explicitly drops the source's static
 *   "Need a Hint?" explainer text).
 * - **Plain colour rows**: the source's asymmetric labels ("Straightforward" /
 *   "Tricky") are NOT required by D9 — each row shows its swatch + the
 *   difficulty name from GameColours, nothing more.
 * - **Words only**: category titles are the hidden answer and are never
 *   shown here (D9 / §5b).
 * - **Null word** (the source has not published it): the row is present; tapping
 *   it shows "Not published yet" (the ViewModel's documented state).
 * - **Artwork**: loaded from the local file cache with no new dependency —
 *   `BitmapFactory.decodeFile` on IO → Compose `ImageBitmap`. A missing or
 *   undecodable artwork shows a documented "Artwork unavailable" placeholder.
 * - **Offline-cached indicator**: a small line above the artwork when the
 *   content came from cache (mirrors the game screen's state style).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HintScreen(
    state: HintUiState,
    onBack: () -> Unit,
    onRevealTap: (Int) -> Unit,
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
                HintUiState.Loading -> LoadingContent()

                HintUiState.NoHint -> NoHintContent()

                is HintUiState.Error -> ErrorContent(state.message, onRetry)

                is HintUiState.Ready -> ReadyContent(state.content, onRevealTap)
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
            text = "Today's hint words haven't arrived yet — check back soon.",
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
private fun ReadyContent(content: HintContentUi, onRevealTap: (Int) -> Unit) {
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

        ArtworkSection(content.artworkPath, "Today's Connections companion artwork")

        Spacer(Modifier.size(20.dp))

        // 4 colour rows, difficulty order (D5), words only (D9).
        content.rows.forEach { row ->
            HintRow(row = row, onRevealTap = onRevealTap)
            Spacer(Modifier.size(12.dp))
        }
    }
}

/**
 * One colour row: swatch + difficulty name (plain rows — documented: the source's
 * asymmetric labels are not required by D9). Tapping reveals that colour's
 * word beneath the row in ALL CAPS (§5b); a null word shows the documented
 * "Not published yet" state.
 */
@Composable
private fun HintRow(row: HintRowUi, onRevealTap: (Int) -> Unit) {
    val swatch = GameColours.swatch(row.colourIndex)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onRevealTap(row.colourIndex) }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .background(Color(swatch.argb), RoundedCornerShape(6.dp)),
            )
            Text(
                text = swatch.name,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        val word = row.word
        when {
            row.revealed && word != null -> Text(
                // §5b: the revealed word appears beneath the row in ALL CAPS.
                text = word.uppercase(),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(start = 40.dp, top = 2.dp, bottom = 4.dp),
            )

            word == null && row.notPublished -> Text(
                text = "Not published yet",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 40.dp, top = 2.dp, bottom = 4.dp),
            )
        }
    }
}