package io.github.jamesgallagher.wordgames.ui.leaderboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.LeaderboardLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.domain.Leaderboard
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.ui.loadGuarded
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface LeaderboardUiState {
    data object Loading : LeaderboardUiState

    /** [resultPending]: this player finished but the result could not be sent yet. */
    data class Loaded(val board: Leaderboard, val resultPending: Boolean) : LeaderboardUiState

    data class Error(val message: String) : LeaderboardUiState
}

/**
 * The Family Leaderboard (D35). Each load first sends this player's finished
 * game if it has not reached the server yet, so the board always includes it
 * when the connection allows.
 */
class LeaderboardViewModel(
    private val repository: WordGamesRepository,
    private val player: suspend () -> PlayerIdentity?,
) : ViewModel() {

    private val _state = MutableStateFlow<LeaderboardUiState>(LeaderboardUiState.Loading)
    val state: StateFlow<LeaderboardUiState> = _state.asStateFlow()

    /** Called each time the screen opens, and by Retry / Refresh. */
    fun load() {
        viewModelScope.launch {
            if (_state.value !is LeaderboardUiState.Loaded) _state.value = LeaderboardUiState.Loading
            loadGuarded({ _state.value = LeaderboardUiState.Error(it.message ?: "unexpected error") }) {
                val me = player()
                val sent = me?.let { repository.submitResultIfNeeded(repository.today(), it) }
                _state.value = when (val result = repository.loadLeaderboard(me?.id)) {
                    is LeaderboardLoad.Loaded -> LeaderboardUiState.Loaded(
                        board = result.board,
                        resultPending = sent is LeaderboardLoad.Failed,
                    )
                    is LeaderboardLoad.Failed -> LeaderboardUiState.Error(result.message)
                }
            }
        }
    }
}

class LeaderboardViewModelFactory(
    private val repository: WordGamesRepository,
    private val player: suspend () -> PlayerIdentity?,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(LeaderboardViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return LeaderboardViewModel(repository, player) as T
    }
}
