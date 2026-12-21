package io.github.jamesgallagher.wordgames.ui.hint

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.ArtworkLoad
import io.github.jamesgallagher.wordgames.data.repo.HintLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.ui.loadGuarded
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One hint row on the screen (D9): a colour swatch from [GameColours] plus
 * the reveal state. [word] is the source's exact stored word - `null` means the source has
 * not published it (documented state: the row is present, tapping shows a
 * "not published yet" message). [revealed] is persisted per date through the
 * D30 mechanism (the `hint_reveals` Room table), so reopening the screen the
 * same day shows previously revealed words. [notPublished] is transient UI
 * state (tapped a null-word row) and is never persisted.
 */
data class HintRowUi(
    val colourIndex: Int,
    val word: String?,
    val revealed: Boolean,
    val notPublished: Boolean,
)

/** Everything the ready hint screen needs (D9: words only — never category
 *  titles; the titles are the hidden answer). */
data class HintContentUi(
    val date: String,
    /** Exactly four rows, colourIndex 0–3 (D5 difficulty order). */
    val rows: List<HintRowUi>,
    /** Local artwork file path the UI loads offline (D7), or null. */
    val artworkPath: String?,
    /** True when any part was served from cache — offline-cached indicator. */
    val fromCache: Boolean,
)

/**
 * Screen phases mirroring the game screen: loading, no-hint-yet (repository
 * NotFound — a friendly state, never an error), error + retry, ready.
 */
sealed interface HintUiState {

    data object Loading : HintUiState

    /** The server has not scraped today's hints yet (404 is authoritative). */
    data object NoHint : HintUiState

    data class Error(val message: String) : HintUiState

    data class Ready(val content: HintContentUi) : HintUiState
}

/**
 * Hint screen ViewModel (Stage B3 / D9). Loads today's hints + artwork +
 * persisted reveal flags through the repository (offline-first; "today" is
 * the injected clock's **Melbourne** date — the repository owns that
 * decision, the ViewModel never touches a clock or HTTP directly).
 *
 * Reveal rules (D9 + research §5b):
 * - Tapping a colour row reveals **that colour's** stored word — one-way
 *   (re-tapping keeps it revealed), no penalty, no gating; all four are
 *   revealable every day.
 * - The revealed set persists per puzzle date (D30 mechanism).
 * - A null word (the source has not published it) shows a "not published yet"
 *   message and persists nothing — there is no word to reveal.
 *
 * **Never exposes category titles** — the words only (D9 / §5b).
 */
class HintViewModel(
    private val repository: WordGamesRepository,
) : ViewModel() {

    private val _state = MutableStateFlow<HintUiState>(HintUiState.Loading)
    val state: StateFlow<HintUiState> = _state.asStateFlow()

    init {
        load()
    }

    /** Initial load / retry. */
    fun load() {
        viewModelScope.launch {
            _state.value = HintUiState.Loading
            // Uniform load guard (rule-6 robustness card): any unexpected
            // non-cancellation exception — from the hint fetch, the artwork
            // fetch or the reveal-flags read — ends in the terminal Error
            // state instead of stranding the screen at Loading. Cancellation
            // always propagates ([loadGuarded]). Documented consequence: an
            // *unexpected* artwork failure now surfaces as the screen Error
            // (previously it stranded at Loading); the repository's mapped
            // artwork states (404 / HttpException / IOException → Failed)
            // still render the "Artwork unavailable" placeholder unchanged.
            loadGuarded(::publishUnexpected) {
                when (val result = repository.loadTodayHint()) {
                    HintLoad.NotFound -> _state.value = HintUiState.NoHint

                    is HintLoad.Failed -> _state.value = HintUiState.Error(result.message)

                    is HintLoad.Found -> ready(result)
                }
            }
        }
    }

    /** Unexpected non-cancellation exception → terminal Error state. */
    private fun publishUnexpected(cause: Exception) {
        _state.value = HintUiState.Error(cause.message ?: "unexpected error")
    }

    private suspend fun ready(result: HintLoad.Found) {
        val artwork = repository.loadTodayArtwork()
        val revealed = repository.loadHintReveals(result.hint.date)

        // Always exactly four rows (D5: colourIndex 0–3); a payload entry
        // missing for an index behaves like a null word.
        val wordByIndex = result.hint.hints.associateBy { it.colourIndex }
        val rows = (0..3).map { index ->
            HintRowUi(
                colourIndex = index,
                word = wordByIndex[index]?.word,
                revealed = revealed.contains(index),
                notPublished = false,
            )
        }

        _state.value = HintUiState.Ready(
            HintContentUi(
                date = result.hint.date,
                rows = rows,
                artworkPath = (artwork as? ArtworkLoad.Found)?.path,
                fromCache = result.fromCache ||
                    (artwork is ArtworkLoad.Found && artwork.fromCache),
            ),
        )
    }

    /**
     * Tap a colour row: reveal that colour's word (one-way, persisted per
     * date) or — when the source has not published the word — show the documented
     * "not published yet" state without persisting anything.
     */
    fun onRevealTap(colourIndex: Int) {
        val ready = _state.value as? HintUiState.Ready ?: return
        val row = ready.content.rows.firstOrNull { it.colourIndex == colourIndex } ?: return

        if (row.word == null) {
            // Documented null-word state: row present, reveal shows a
            // not-published-yet message; nothing is persisted.
            _state.value = ready.copy(
                content = ready.content.copy(
                    rows = ready.content.rows.map {
                        if (it.colourIndex == colourIndex) it.copy(notPublished = true) else it
                    },
                ),
            )
            return
        }

        if (row.revealed) return // one-way reveal (documented): re-tap keeps it

        val rows = ready.content.rows.map {
            if (it.colourIndex == colourIndex) it.copy(revealed = true) else it
        }
        _state.value = ready.copy(content = ready.content.copy(rows = rows))

        // Persist the revealed set for this date (D30 mechanism) — async,
        // never blocks the UI thread.
        val revealedIndices = rows.filter { it.revealed }.map { it.colourIndex }.toSet()
        viewModelScope.launch {
            repository.saveHintReveals(ready.content.date, revealedIndices)
        }
    }
}

/** Simple ViewModel factory — manual DI, no Hilt (D29). */
class HintViewModelFactory(
    private val repository: WordGamesRepository,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(HintViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return HintViewModel(repository) as T
    }
}