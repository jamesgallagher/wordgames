package io.github.jamesgallagher.wordgames.ui.leaderboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.LeaderboardLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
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
 *
 * W4: the board is **game-aware** — [gameKey] selects which board to load and
 * which saved result to send. Connections keeps the deployed no-`game`-parameter
 * behaviour on the leaderboard READ (the server defaults to connections), while
 * the Wordle board passes its key so the result lands on the Wordle board.
 */
class LeaderboardViewModel(
    private val repository: WordGamesRepository,
    private val player: suspend () -> PlayerIdentity?,
    /** Which game's board this is (D35; W4: game-aware). Default Connections. */
    private val gameKey: String = GAME_KEY_CONNECTIONS,
) : ViewModel() {

    private val _state = MutableStateFlow<LeaderboardUiState>(LeaderboardUiState.Loading)
    val state: StateFlow<LeaderboardUiState> = _state.asStateFlow()

    /**
     * The `game` query parameter for the leaderboard read: Connections keeps
     * the deployed behaviour of sending NO parameter (the server defaults to
     * connections — unchanged), every other key (Wordle) sends its key.
     */
    private val readGameKey: String? = gameKey.takeUnless { it == GAME_KEY_CONNECTIONS }

    /** Called each time the screen opens, and by Retry / Refresh. */
    fun load() {
        viewModelScope.launch {
            if (_state.value !is LeaderboardUiState.Loaded) _state.value = LeaderboardUiState.Loading
            loadGuarded({ _state.value = LeaderboardUiState.Error(it.message ?: "unexpected error") }) {
                val me = player()
                // The submit routes by [gameKey] (the repository derives the
                // right saved row + star rule per game); the read carries the
                // game key above so the right board loads.
                val sent = me?.let { repository.submitResultIfNeeded(repository.today(), it, gameKey) }
                _state.value = when (val result = repository.loadLeaderboard(me?.id, readGameKey)) {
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
    /** Which game's board this is (W4: game-aware). Default Connections. */
    private val gameKey: String = GAME_KEY_CONNECTIONS,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(LeaderboardViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return LeaderboardViewModel(repository, player, gameKey) as T
    }
}

/**
 * The Activity-scoped ViewModelStore key for a game's leaderboard ViewModel (B1
 * review fix — bug class: **a shared ViewModel retrieved via the Activity's
 * `viewModel()` without a per-game store key**).
 *
 * One [androidx.activity.ComponentActivity] hosts every screen, so every
 * `viewModel()` call shares the Activity's single ViewModelStore; with a null
 * key the store slot is fixed to the VM's **class name** and the factory runs
 * only on FIRST creation. The leaderboard is the only ViewModel shared across
 * games (the board/hint ViewModels are distinct classes), so without this key
 * whichever leaderboard opened first would permanently fix `gameKey` for the
 * whole process — after the Connections leaderboard, the Wordle leaderboard
 * would serve the Connections board (and an unsent Wordle result would stay
 * unsent). Keying the store slot per game (`"leaderboard-<key>"`) gives each
 * game its own VM with its own factory. [LeaderboardGameKeyingTest] guards the
 * class.
 */
fun leaderboardViewModelKey(gameKey: String): String = "leaderboard-$gameKey"
