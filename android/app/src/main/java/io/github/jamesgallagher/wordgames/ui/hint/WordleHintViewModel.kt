package io.github.jamesgallagher.wordgames.ui.hint

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.ArtworkLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.repo.WordleHintLoad
import io.github.jamesgallagher.wordgames.ui.loadGuarded
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One clue/answer reveal card on the hint screen (W5, confirmed decision:
 * tap-to-reveal). [revealed] is transient UI state (the confirmed v1 choice:
 * reveals are NOT persisted — reopening the screen the same day re-hides
 * them; the W2 `wordle_hint_reveals` table is left unwired for a later
 * parity pass). One-way reveal: re-tapping keeps it revealed.
 */
data class WordleHintEntryUi(
    val clue: String,
    val answer: String,
    val revealed: Boolean,
)

/**
 * The gated spoiler card (W5): the solution [word] + its definition [text].
 * Gated behind a tap because the hint screen is opened MID-GAME via the bulb —
 * showing the answer outright would end the challenge. One-way reveal.
 */
data class WordleSpoilerUi(
    val word: String,
    val text: String,
    val revealed: Boolean,
)

/**
 * Everything the ready Wordle hint screen needs. The entry list is
 * **variable-length** (the server returns any number of clue/answer pairs in
 * document order — the UI never assumes a fixed count).
 *
 * Artwork (the Wordle contract, unlike Connections): [showArtworkBlock] is
 * false when the payload carries no artwork URL ([io.github.jamesgallagher.wordgames.domain.WordleHint.imageUrl]
 * == null) — the screen then HIDES the artwork block entirely (no placeholder,
 * no request). When the URL is present but the fetch/decode fails,
 * [artworkPath] is null and the shared [ArtworkSection] shows its documented
 * "Artwork unavailable" placeholder.
 */
data class WordleHintContentUi(
    val date: String,
    /** Clue/answer reveal pairs, in the review's document order. */
    val entries: List<WordleHintEntryUi>,
    val spoiler: WordleSpoilerUi,
    /** False when the payload has no artwork URL → hide the block entirely. */
    val showArtworkBlock: Boolean,
    /** Local artwork file path the UI loads offline (D7), or null. */
    val artworkPath: String?,
    /** True when any part was served from cache — offline-cached indicator. */
    val fromCache: Boolean,
)

/**
 * Screen phases mirroring the Connections hint screen: loading, no-hint-yet
 * (repository NotFound — a friendly state, never an error), error + retry,
 * ready.
 */
sealed interface WordleHintUiState {

    data object Loading : WordleHintUiState

    /** The server has not scraped today's Wordle hints yet (404 is authoritative). */
    data object NoHint : WordleHintUiState

    data class Error(val message: String) : WordleHintUiState

    data class Ready(val content: WordleHintContentUi) : WordleHintUiState
}

/**
 * Wordle hint screen ViewModel (W5) — a SEPARATE ViewModel from the
 * Connections [HintViewModel] (the two games' data models differ: variable
 * clue/answer entries + a gated spoiler vs four fixed colour rows). Loads
 * today's hints + artwork through the repository (offline-first; "today" is
 * the injected clock's **Melbourne** date — the repository owns that decision,
 * the ViewModel never touches a clock or HTTP directly).
 *
 * Reveal rules (confirmed decision):
 * - Tapping a clue card reveals **that card's** answer — one-way, no penalty,
 *   no gating; every card is revealable every day.
 * - The spoiler is gated behind its own tap (the biggest spoiler — never shown
 *   outright mid-game).
 * - Reveals are transient in v1 (not persisted).
 */
class WordleHintViewModel(
    private val repository: WordGamesRepository,
) : ViewModel() {

    private val _state = MutableStateFlow<WordleHintUiState>(WordleHintUiState.Loading)
    val state: StateFlow<WordleHintUiState> = _state.asStateFlow()

    init {
        load()
    }

    /** Initial load / retry. */
    fun load() {
        viewModelScope.launch {
            _state.value = WordleHintUiState.Loading
            // Uniform load guard (rule-6 robustness): any unexpected
            // non-cancellation exception — from the hint fetch, the artwork
            // fetch or the publish — ends in the terminal Error state instead
            // of stranding the screen at Loading. Cancellation always
            // propagates ([loadGuarded]).
            loadGuarded(::publishUnexpected) {
                when (val result = repository.loadTodayWordleHint()) {
                    WordleHintLoad.NotFound -> _state.value = WordleHintUiState.NoHint

                    is WordleHintLoad.Failed -> _state.value = WordleHintUiState.Error(result.message)

                    is WordleHintLoad.Found -> ready(result)
                }
            }
        }
    }

    /** Unexpected non-cancellation exception → terminal Error state. */
    private fun publishUnexpected(cause: Exception) {
        _state.value = WordleHintUiState.Error(cause.message ?: "unexpected error")
    }

    private suspend fun ready(result: WordleHintLoad.Found) {
        val hint = result.hint
        // Artwork: fetch ONLY when the payload advertises one (imageUrl !=
        // null); a null URL hides the block entirely (the Wordle contract) and
        // makes no request. A present URL whose fetch fails leaves a null path
        // → the shared ArtworkSection's "Artwork unavailable" placeholder.
        var artworkFromCache = false
        val artworkPath = if (hint.imageUrl != null) {
            val artwork = repository.loadTodayWordleArtwork()
            if (artwork is ArtworkLoad.Found) artworkFromCache = artwork.fromCache
            (artwork as? ArtworkLoad.Found)?.path
        } else {
            null
        }

        _state.value = WordleHintUiState.Ready(
            WordleHintContentUi(
                date = hint.date,
                // Variable-length: the server's document order, no fixed count.
                entries = hint.hints.map { WordleHintEntryUi(it.clue, it.answer, revealed = false) },
                spoiler = WordleSpoilerUi(hint.spoiler.word, hint.spoiler.text, revealed = false),
                showArtworkBlock = hint.imageUrl != null,
                artworkPath = artworkPath,
                fromCache = result.fromCache || artworkFromCache,
            ),
        )
    }

    /**
     * Tap a clue card: reveal that card's answer (one-way, transient). No
     * penalty, no gating — every card is revealable every day.
     */
    fun onEntryRevealTap(index: Int) {
        val ready = _state.value as? WordleHintUiState.Ready ?: return
        val entry = ready.content.entries.getOrNull(index) ?: return
        if (entry.revealed) return // one-way reveal (documented): re-tap keeps it
        val entries = ready.content.entries.mapIndexed { i, e ->
            if (i == index) e.copy(revealed = true) else e
        }
        _state.value = ready.copy(content = ready.content.copy(entries = entries))
    }

    /**
     * Reveal the word + definition (one-way, transient). The screen only calls
     * this once today's game is over — solved, lost or given up (D47).
     */
    fun onSpoilerRevealTap() {
        val ready = _state.value as? WordleHintUiState.Ready ?: return
        if (ready.content.spoiler.revealed) return
        val spoiler = ready.content.spoiler.copy(revealed = true)
        _state.value = ready.copy(content = ready.content.copy(spoiler = spoiler))
    }
}

/** Simple ViewModel factory — manual DI, no Hilt (D29). */
class WordleHintViewModelFactory(
    private val repository: WordGamesRepository,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(WordleHintViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return WordleHintViewModel(repository) as T
    }
}