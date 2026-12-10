package io.github.jamesgallagher.wordgames.ui.game

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.PuzzleLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.repo.matchesPuzzle
import io.github.jamesgallagher.wordgames.data.repo.toEngineState
import io.github.jamesgallagher.wordgames.domain.Puzzle
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGameState
import io.github.jamesgallagher.wordgames.domain.game.GameFeedback
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.ui.loadGuarded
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
 * **In-progress state persistence (D30, Stage B3):** every player action
 * saves the engine snapshot asynchronously (never blocking the UI thread)
 * into the per-date `game_states` Room row; when the screen loads today's
 * puzzle the saved state is restored before the first publish. Feedback is
 * transient and is never persisted; a date roll-over finds no row for the
 * new date and starts a fresh game (per-date rows are kept, no cleanup).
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
            // Uniform load guard (rule-6 robustness card): any unexpected
            // non-cancellation exception — from the repository fetch, the
            // D30 restore or the publish — ends in the terminal Error state
            // instead of stranding the screen at Loading. Cancellation
            // always propagates ([loadGuarded]).
            loadGuarded(::publishUnexpected) {
                when (val result = repository.loadTodayPuzzle()) {
                    is PuzzleLoad.Found -> startGame(result.puzzle)

                    PuzzleLoad.NotFound -> _state.value = ConnectionsUiState.NoPuzzle

                    is PuzzleLoad.Failed -> _state.value = ConnectionsUiState.Error(result.message)
                }
            }
        }
    }

    /** Unexpected non-cancellation exception → terminal Error state. */
    private fun publishUnexpected(cause: Exception) {
        _state.value = ConnectionsUiState.Error(cause.message ?: "unexpected error")
    }

    private suspend fun startGame(puzzle: Puzzle) {
        val engine = ConnectionsGame(puzzle)
        // D30: restore the in-progress state saved for this date, if any.
        // A different Melbourne date has no row → a fresh game (date
        // roll-over). Puzzle-integrity check (rule-6 robustness card,
        // Part 2): the saved row is only restored when it was written for
        // THIS puzzle — [SavedGameState.matchesPuzzle] validates the saved
        // structure fingerprint (colour assignment, titles, group membership,
        // word content and board positions) against the served payload on
        // EVERY restore, and additionally requires the two nytIds to agree
        // when both are present. A server-side replacement OR edit for the
        // same date (NYT correction/rescue puzzle, scraper re-run) or a
        // pre-change row without identity → the saved state is discarded and
        // the game starts fresh.
        repository.loadSavedGame(puzzle.date)?.let { saved ->
            if (saved.matchesPuzzle(puzzle)) {
                saved.toEngineState(puzzle)?.let { engine.restore(it) }
            }
        }
        game = engine
        publish()
    }

    /**
     * Tap-to-select / tap-to-deselect; the engine enforces the max-4 rule and
     * clears the previous feedback flash — accepted or rejected.
     */
    fun onTileTap(boardPosition: Int) {
        game?.toggle(boardPosition)
        publish()
        persist()
    }

    /**
     * Shuffle — the engine permutes the display order of the unsolved tiles
     * and clears any feedback flash (both are snapshot state, so this only
     * delegates and republishes). Shuffle is presentational and is NOT part
     * of the persisted state (documented in [SavedGameState]).
     */
    fun onShuffle() {
        game?.shuffle()
        publish()
        persist()
    }

    /** Deselect All. */
    fun onDeselectAll() {
        game?.deselectAll()
        publish()
        persist()
    }

    /** Submit routes through the engine (card requirement 3). */
    fun onSubmit() {
        game?.submit()
        publish()
        persist()
    }

    /**
     * D30: save the current snapshot for today's date. Async on the
     * ViewModel scope — never blocks the UI thread. The snapshot carries
     * selection, mistakes, solved categories and outcome; feedback is
     * excluded by [io.github.jamesgallagher.wordgames.data.repo.toSaved].
     */
    private fun persist() {
        val engine = game ?: return
        val snapshot = engine.state
        viewModelScope.launch {
            repository.saveGame(snapshot.puzzle.date, snapshot)
        }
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
