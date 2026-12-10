package io.github.jamesgallagher.wordgames.ui.menu

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.GamesLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.domain.Game
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** UI state for the games menu (server-driven registry, D13). */
data class GameMenuUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val games: List<Game> = emptyList(),
    /** True when the network failed and the list came from the offline cache. */
    val fromCache: Boolean = false,
    /** Set when the network failed *and* the cache is empty — show retry. */
    val errorMessage: String? = null,
)

/**
 * Games-menu ViewModel. Talks only to the repository (never HTTP/Room
 * directly), so it is exercised end-to-end in tests with a fake API seam and
 * a real Room database.
 */
class GameMenuViewModel(
    private val repository: WordGamesRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(GameMenuUiState())
    val state: StateFlow<GameMenuUiState> = _state.asStateFlow()

    init {
        load()
    }

    /** Initial / retry load. */
    fun load() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, errorMessage = null) }
            publish(runCatching { repository.loadGames() })
        }
    }

    /** Manual refresh action (top-bar button). */
    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(refreshing = true) }
            publish(runCatching { repository.loadGames() })
        }
    }

    private suspend fun publish(result: Result<GamesLoad>) {
        // Defensive: the repository already handles HttpException/IOException,
        // but a malformed payload must not crash the menu either.
        _state.update { state ->
            when (val load = result.getOrNull()) {
                is GamesLoad.Loaded -> state.copy(
                    loading = false,
                    refreshing = false,
                    games = load.games,
                    fromCache = load.fromCache,
                    errorMessage = null,
                )

                is GamesLoad.Failed -> state.copy(
                    loading = false,
                    refreshing = false,
                    errorMessage = load.message,
                )

                null -> state.copy(
                    loading = false,
                    refreshing = false,
                    errorMessage = result.exceptionOrNull()?.message ?: "unexpected error",
                )
            }
        }
    }
}

/** Simple ViewModel factory — manual DI, no Hilt (D29). */
class GameMenuViewModelFactory(
    private val repository: WordGamesRepository,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(GameMenuViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return GameMenuViewModel(repository) as T
    }
}
