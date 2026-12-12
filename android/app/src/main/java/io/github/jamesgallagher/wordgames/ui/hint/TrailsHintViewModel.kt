package io.github.jamesgallagher.wordgames.ui.hint

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.ArtworkLoad
import io.github.jamesgallagher.wordgames.data.repo.TrailsHintLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.ui.loadGuarded
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One lightbulb row on the Trails hint screen (T5 / D9): tap a row to reveal
 * its answer, one-way and without penalty. On NYT days the four rows are
 * **derived** gentle → strong (word count, word lengths, first letters,
 * crossing word — research/strands-research.md §4.2); a generated fallback
 * day ships its own four rows including "The theme". The UI never assumes a
 * fixed count or label — it renders the server's document order.
 *
 * Reveals are transient (the same choice as the Wordle hint screen): reopening
 * the screen the same day re-hides them.
 */
data class TrailsHintRowUi(
    val label: String,
    val answer: String,
    val revealed: Boolean,
)

/** Everything the ready Trails hint screen needs. */
data class TrailsHintContentUi(
    val date: String,
    /** The server's rows in document order (gentle → strong). */
    val rows: List<TrailsHintRowUi>,
    /** False when the payload has no artwork URL → hide the block entirely. */
    val showArtworkBlock: Boolean,
    /** Local artwork file path the UI loads offline (D7), or null. */
    val artworkPath: String?,
    /** True when any part was served from cache — offline-cached indicator. */
    val fromCache: Boolean,
)

/** Screen phases mirroring the other hint screens. */
sealed interface TrailsHintUiState {
    data object Loading : TrailsHintUiState

    /** The server has not made today's Trails hints yet (404 is authoritative). */
    data object NoHint : TrailsHintUiState

    data class Error(val message: String) : TrailsHintUiState

    data class Ready(val content: TrailsHintContentUi) : TrailsHintUiState
}

/**
 * Trails hint ViewModel (T5). Loads today's hints through the repository
 * (offline-first; "today" is the injected clock's **Melbourne** date — the
 * repository owns that decision) and **lazily** fetches the Sidekick artwork
 * only when the payload advertises an `image_url` (T2-N1/D43), mirroring
 * [WordleHintViewModel.ready]. The fetch happens when the ViewModel is created
 * on screen open; the background refresh caches the same bytes separately
 * (and likewise only when the hint advertises a URL).
 *
 * A present URL whose bytes cannot be fetched leaves [TrailsHintContentUi.artworkPath]
 * null → the shared [ArtworkSection] shows its "Artwork unavailable"
 * placeholder; a null URL hides the block entirely and makes no request
 * (generated fallback day / missing article — graceful degradation).
 */
class TrailsHintViewModel(
    private val repository: WordGamesRepository,
) : ViewModel() {

    private val _state = MutableStateFlow<TrailsHintUiState>(TrailsHintUiState.Loading)
    val state: StateFlow<TrailsHintUiState> = _state.asStateFlow()

    init {
        load()
    }

    /** Initial load / retry. */
    fun load() {
        viewModelScope.launch {
            _state.value = TrailsHintUiState.Loading
            // Uniform load guard (rule-6 robustness): any unexpected
            // non-cancellation exception ends in the terminal Error state.
            loadGuarded(::publishUnexpected) {
                when (val result = repository.loadTodayTrailsHint()) {
                    TrailsHintLoad.NotFound -> _state.value = TrailsHintUiState.NoHint
                    is TrailsHintLoad.Failed -> _state.value = TrailsHintUiState.Error(result.message)
                    is TrailsHintLoad.Found -> ready(result)
                }
            }
        }
    }

    private fun publishUnexpected(cause: Exception) {
        _state.value = TrailsHintUiState.Error(cause.message ?: "unexpected error")
    }

    private suspend fun ready(result: TrailsHintLoad.Found) {
        val hint = result.hint
        // Lazy artwork fetch: ONLY when the payload advertises one. A null URL
        // hides the block and makes no request (the Sidekick article can be
        // missing on a generated fallback day, D43). A present URL whose fetch
        // fails leaves a null path → the shared placeholder.
        var artworkFromCache = false
        val artworkPath = if (hint.imageUrl != null) {
            val artwork = repository.loadTodayTrailsArtwork()
            if (artwork is ArtworkLoad.Found) artworkFromCache = artwork.fromCache
            (artwork as? ArtworkLoad.Found)?.path
        } else {
            null
        }

        _state.value = TrailsHintUiState.Ready(
            TrailsHintContentUi(
                date = hint.date,
                rows = hint.hints.map { TrailsHintRowUi(it.label, it.answer, revealed = false) },
                showArtworkBlock = hint.imageUrl != null,
                artworkPath = artworkPath,
                fromCache = result.fromCache || artworkFromCache,
            ),
        )
    }

    /** Tap a row: reveal that row's answer (one-way, transient, no penalty). */
    fun onRowRevealTap(index: Int) {
        val ready = _state.value as? TrailsHintUiState.Ready ?: return
        val row = ready.content.rows.getOrNull(index) ?: return
        if (row.revealed) return // one-way reveal: re-tap keeps it
        val rows = ready.content.rows.mapIndexed { i, r ->
            if (i == index) r.copy(revealed = true) else r
        }
        _state.value = ready.copy(content = ready.content.copy(rows = rows))
    }
}

/** Simple ViewModel factory — manual DI, no Hilt (D29). */
class TrailsHintViewModelFactory(
    private val repository: WordGamesRepository,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(TrailsHintViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return TrailsHintViewModel(repository) as T
    }
}
