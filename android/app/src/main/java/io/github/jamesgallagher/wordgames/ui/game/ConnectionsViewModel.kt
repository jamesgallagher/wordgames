package io.github.jamesgallagher.wordgames.ui.game

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.PuzzleLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.domain.Puzzle
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGameState
import io.github.jamesgallagher.wordgames.domain.game.GameFeedback
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One board tile in display order. Shuffle permutes this list — nothing else. */
data class BoardTile(val position: Int, val content: String)

/** A solved category as the banner above the grid shows it (research §2). */
data class SolvedBanner(val colourIndex: Int, val title: String, val words: List<String>)

/** One revealed category on the end-of-game results screen (card requirement 6). */
data class RevealedCategory(
    val colourIndex: Int,
    val title: String,
    val words: List<String>,
    /** True when the player found this category during play. */
    val solved: Boolean,
)

/** Everything the playing/ended screen needs, mapped from the engine snapshot. */
data class GameUiState(
    val puzzleDate: String,
    /** Unsolved tiles in display order — board_position order initially. */
    val tiles: List<BoardTile>,
    /** boardPositions of the selected tiles, in tap order. */
    val selected: List<Int>,
    val mistakes: Int,
    /** Solved banners, **newest first** — the documented stacking order. */
    val solvedBanners: List<SolvedBanner>,
    /** Transient feedback flash; null when there is nothing to show. */
    val feedback: GameFeedback?,
)

/**
 * Screen phases (card requirement 3): loading, no-puzzle-yet (repository
 * NotFound — a friendly state, never an error), error, playing, ended.
 */
sealed interface ConnectionsUiState {

    data object Loading : ConnectionsUiState

    /** The server has not scraped today's puzzle yet (404 is authoritative). */
    data object NoPuzzle : ConnectionsUiState

    data class Error(val message: String) : ConnectionsUiState

    data class Playing(val game: GameUiState) : ConnectionsUiState

    /** Game over: [outcome] is Won or Lost; [reveal] lists all four categories. */
    data class Ended(
        val game: GameUiState,
        val outcome: GameOutcome,
        val reveal: List<RevealedCategory>,
    ) : ConnectionsUiState
}

/**
 * Connections game ViewModel. Loads today's puzzle through the repository
 * (offline-first; "today" is the injected clock's **Melbourne** date — the
 * repository owns that decision, the ViewModel never touches a clock or HTTP
 * directly) and drives [ConnectionsGame], mapping its snapshot onto
 * [ConnectionsUiState]. Selection, mistake, feedback/display-order and outcome
 * transitions are entirely engine-driven (card requirements 2 and 3).
 *
 * Shuffle and the feedback lifecycle live in the engine, not here: the
 * snapshot is the single source of truth, so this ViewModel only maps it (no
 * suppression flags, no parallel display list) — see AGENTS.md rule 6.
 *
 * In-progress game state lives in this ViewModel only; it is deliberately
 * **not** persisted across app restarts (out of scope for B2 — flagged in
 * the card report; persistence is scheduled for B3/B4 per D30).
 */
class ConnectionsViewModel(
    private val repository: WordGamesRepository,
) : ViewModel() {

    private val _state = MutableStateFlow<ConnectionsUiState>(ConnectionsUiState.Loading)
    val state: StateFlow<ConnectionsUiState> = _state.asStateFlow()

    private var game: ConnectionsGame? = null

    init {
        load()
    }

    /** Initial load / retry. */
    fun load() {
        viewModelScope.launch {
            _state.value = ConnectionsUiState.Loading
            when (val result = repository.loadTodayPuzzle()) {
                is PuzzleLoad.Found -> startGame(result.puzzle)

                PuzzleLoad.NotFound -> _state.value = ConnectionsUiState.NoPuzzle

                is PuzzleLoad.Failed -> _state.value = ConnectionsUiState.Error(result.message)
            }
        }
    }

    private fun startGame(puzzle: Puzzle) {
        game = ConnectionsGame(puzzle)
        publish()
    }

    /**
     * Tap-to-select / tap-to-deselect; the engine enforces the max-4 rule and
     * clears the previous feedback flash — accepted or rejected.
     */
    fun onTileTap(boardPosition: Int) {
        game?.toggle(boardPosition)
        publish()
    }

    /**
     * Shuffle — the engine permutes the display order of the unsolved tiles
     * and clears any feedback flash (both are snapshot state, so this only
     * delegates and republishes).
     */
    fun onShuffle() {
        game?.shuffle()
        publish()
    }

    /** Deselect All. */
    fun onDeselectAll() {
        game?.deselectAll()
        publish()
    }

    /** Submit routes through the engine (card requirement 3). */
    fun onSubmit() {
        game?.submit()
        publish()
    }

    /** Map the engine snapshot onto UI state (the only place the two meet). */
    private fun publish() {
        val engine = game ?: return
        val snapshot = engine.state

        val wordAt = snapshot.puzzle.categories
            .flatMap { category -> category.words }
            .associate { it.boardPosition to it.content }
        val tiles = snapshot.displayOrder.map { position ->
            BoardTile(position = position, content = wordAt[position].orEmpty())
        }

        // Banner stacking order (documented): newest solved first — NYT puts
        // the most recent reveal on top of the stack above the grid.
        val banners = snapshot.solved.asReversed().map { category ->
            SolvedBanner(
                colourIndex = category.colourIndex,
                title = category.title,
                words = category.words.map { it.content },
            )
        }

        val playing = GameUiState(
            puzzleDate = snapshot.puzzle.date,
            tiles = tiles,
            selected = snapshot.selected,
            mistakes = snapshot.mistakes,
            solvedBanners = banners,
            feedback = snapshot.feedback,
        )
        _state.value = when (snapshot.outcome) {
            GameOutcome.Ongoing -> ConnectionsUiState.Playing(playing)

            GameOutcome.Won -> ConnectionsUiState.Ended(playing, GameOutcome.Won, reveal(snapshot))

            GameOutcome.Lost -> ConnectionsUiState.Ended(playing, GameOutcome.Lost, reveal(snapshot))
        }
    }

    /** End-of-game reveal: all four categories in difficulty order (D5). */
    private fun reveal(snapshot: ConnectionsGameState): List<RevealedCategory> {
        val solvedIndices = snapshot.solved.map { it.colourIndex }.toSet()
        return snapshot.puzzle.categories
            .sortedBy { it.colourIndex }
            .map { category ->
                RevealedCategory(
                    colourIndex = category.colourIndex,
                    title = category.title,
                    words = category.words.map { it.content },
                    solved = category.colourIndex in solvedIndices,
                )
            }
    }
}

/** Simple ViewModel factory — manual DI, no Hilt (D29). */
class ConnectionsViewModelFactory(
    private val repository: WordGamesRepository,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(ConnectionsViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return ConnectionsViewModel(repository) as T
    }
}
