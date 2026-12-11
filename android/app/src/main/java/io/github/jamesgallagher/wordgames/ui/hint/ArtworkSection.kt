package io.github.jamesgallagher.wordgames.ui.hint

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Artwork decoding phases. **Loading and failure are deliberately distinct**
 * states (AGENTS.md rule 6): a null bitmap used to mean both "still decoding"
 * and "these bytes are not an image", so a corrupt file left the screen
 * spinning forever instead of showing the documented placeholder.
 *
 * Shared by the Connections and Wordle hint screens (W4 lift — one
 * implementation; only the [contentDescription] differs per game).
 */
internal sealed interface ArtworkUiState {

    /** Decoding on IO — the only state that shows a spinner. */
    data object Loading : ArtworkUiState

    /** No file, or the bytes are not a decodable image — documented placeholder. */
    data object Unavailable : ArtworkUiState

    /** Decoded successfully. */
    data class Loaded(val image: ImageBitmap) : ArtworkUiState
}

/**
 * Decode [path] with the platform decoder. Real decode only — invalid or
 * corrupt bytes return null from `BitmapFactory.decodeFile`, which is the
 * failure branch; a throw (e.g. file vanished between listing and reading)
 * lands there too. Kept pure and top-level so it is unit-testable with real
 * bytes under Robolectric (no mock of our own code, D26).
 */
internal fun decodeArtwork(path: String): ArtworkUiState =
    runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }
        .getOrNull()
        ?.let { ArtworkUiState.Loaded(it) }
        ?: ArtworkUiState.Unavailable

/**
 * The daily artwork (D3). Decoded from the local file cache on IO with no
 * new dependency (OkHttp-fetched bytes are already on disk via the
 * repository's [io.github.jamesgallagher.wordgames.data.artwork.ArtworkCache]).
 * A null path or a decode failure shows the documented "Artwork unavailable"
 * placeholder; only the in-flight decode shows a spinner.
 *
 * [contentDescription] names the artwork for screen readers ("Today's
 * Connections companion artwork" / "Today's Wordle hint artwork"). The
 * **Wordle** screen hides this block entirely when the payload carries no
 * artwork URL (the Wordle contract) — that decision is made by the caller,
 * before [ArtworkSection] is composed.
 */
@Composable
fun ArtworkSection(
    path: String?,
    contentDescription: String,
    modifier: Modifier = Modifier,
    /**
     * Dispatcher for the decode — [Dispatchers.IO] in production (unchanged);
     * tests inject a deterministic test dispatcher so the decode runs on the
     * test scheduler.
     */
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    if (path == null) {
        ArtworkPlaceholder()
        return
    }

    val state = produceState<ArtworkUiState>(initialValue = ArtworkUiState.Loading, path) {
        value = withContext(ioDispatcher) { decodeArtwork(path) }
    }.value

    when (state) {
        ArtworkUiState.Loading -> ArtworkBox(modifier) { CircularProgressIndicator() }

        ArtworkUiState.Unavailable -> ArtworkPlaceholder(modifier)

        is ArtworkUiState.Loaded -> Image(
            bitmap = state.image,
            contentDescription = contentDescription,
            modifier = modifier
                .fillMaxWidth()
                .height(240.dp),
            contentScale = ContentScale.Fit,
        )
    }
}

/** The documented "Artwork unavailable" placeholder (missing or undecodable). */
@Composable
private fun ArtworkPlaceholder(modifier: Modifier = Modifier) {
    ArtworkBox(modifier) {
        Text(
            text = "Artwork unavailable",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Fixed-size rounded frame shared by the artwork states. */
@Composable
private fun ArtworkBox(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(240.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}