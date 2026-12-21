package io.github.jamesgallagher.wordgames.ui.game

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.PuzzleLoad
import io.github.jamesgallagher.wordgames.data.repo.SavedOutcome
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.repo.matchesPuzzle
import io.github.jamesgallagher.wordgames.data.repo.toEngineState
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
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

/**
 * One word of a previous wrong guess. [colourIndex] is set only when the
 * player already knows the word's group — its category is solved, or the game
 * is over and everything is revealed — so the list never gives away an answer.
 */
data class GuessWord(val content: String, val colourIndex: Int? = null)

/** One earlier wrong guess for this puzzle, as the previous-guesses sheet lists it. */
data class PreviousGuess(
    /** The four words in board order. */
    val words: List<GuessWord>,
    /** The guess was "One away…" (already shown to the player at the time). */
    val oneAway: Boolean,
)

/** Everything the playing/ended screen needs, mapped from the engine snapshot. */
data class GameUiState(
    val puzzleDate: String,
    /** Unsolved tiles in display order — board_position order initially. */
    val tiles: List<BoardTile>,
    /** boardPositions of the selected tiles, in tap order. */
    val selected: List<Int>,
    val mistakes: Int,
    /** Solved banners in **solve order**, first solved on top (D65). */
    val solvedBanners: List<SolvedBanner>,
    /** Transient feedback flash; null when there is nothing to show. */
    val feedback: GameFeedback?,
    /**
     * Goes up by one every time a submission raises [feedback], so the screen
     * replays its animation even when the state is otherwise identical (the
     * same four words resubmitted twice in a row).
     */
    val feedbackToken: Long = 0,
    /** This puzzle's wrong guesses, oldest first (never the correct ones). */
    val previousGuesses: List<PreviousGuess> = emptyList(),
    /**
     * Index in [previousGuesses] of the guess the player just tried again
     * ([GameFeedback.AlreadyGuessed]); null otherwise.
     */
    val repeatedGuessIndex: Int? = null,
    /** Stars earned so far (0–5): the hint and each wrong guess crack one. */
    val stars: Int = ConnectionsGame.MAX_STARS,
    /** Wrong guesses left before the game is lost. */
    val guessesLeft: Int = ConnectionsGame.MAX_MISTAKES,
    /**
     * Stars the screen has already shown. When [stars] is lower, the star row
     * animates the difference cracking and falling away — even after the
     * player comes back from the hint screen — then reports it with
     * [ConnectionsViewModel.onStarsShown]. A restored game starts settled.
     */
    val starsShown: Int = stars,
    /** Play time so far (D35); while [timerRunning] the screen counts on from it. */
    val elapsedMs: Long = 0,
    /** The clock is running: the game is on screen and not finished. */
    val timerRunning: Boolean = false,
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
        /**
         * The game finished just now (not reopened): the screen shows the
         * Family Leaderboard by itself a few seconds later (D35), then calls
         * [ConnectionsViewModel.onLeaderboardAutoShown].
         */
        val showLeaderboardSoon: Boolean = false,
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
    /** This install's player (D35); null leaves the leaderboard out. */
    private val player: suspend () -> PlayerIdentity? = { null },
    /** Monotonic milliseconds for the play timer (never the wall clock). */
    private val elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
) : ViewModel() {

    private val _state = MutableStateFlow<ConnectionsUiState>(ConnectionsUiState.Loading)
    val state: StateFlow<ConnectionsUiState> = _state.asStateFlow()

    private var game: ConnectionsGame? = null

    /** See [GameUiState.starsShown]. */
    private var starsShown: Int = ConnectionsGame.MAX_STARS

    /** See [GameUiState.feedbackToken]. */
    private var feedbackToken: Long = 0

    // Play timer (D35): it runs only while the game is on screen (the board or
    // its hint) with the app in front, and stops for good when the game ends.
    private var elapsedBeforeMs: Long = 0
    private var runningSinceMs: Long? = null
    private var visible: Boolean = false

    /** The game ended during this session; see [ConnectionsUiState.Ended.showLeaderboardSoon]. */
    private var finishedHere: Boolean = false
    private var leaderboardAutoShown: Boolean = false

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
        // EVERY restore, and additionally requires the two sourceIds to agree
        // when both are present. A server-side replacement OR edit for the
        // same date (source correction/rescue puzzle, scraper re-run) or a
        // pre-change row without identity → the saved state is discarded and
        // the game starts fresh.
        var restoredElapsed = 0L
        var unsentResult = false
        repository.loadSavedGame(puzzle.date)?.let { saved ->
            if (saved.matchesPuzzle(puzzle)) {
                saved.toEngineState(puzzle)?.let {
                    engine.restore(it)
                    restoredElapsed = saved.elapsedMs.coerceAtLeast(0)
                    unsentResult = saved.outcome != SavedOutcome.Ongoing && !saved.resultSubmitted
                }
            }
        }
        game = engine
        elapsedBeforeMs = restoredElapsed
        runningSinceMs = null
        finishedHere = false
        updateTimer()
        // A restored game shows its stars as they are — nothing to animate.
        starsShown = engine.state.stars
        publish()
        // A finish that never reached the leaderboard (offline) goes now.
        if (unsentResult) viewModelScope.launch { submitResult(puzzle.date) }
    }

    /**
     * The game is on screen with the app in front (true), or it is not —
     * another screen, minimised, or the phone locked (false). Only time on
     * screen counts towards the solve time (D35).
     */
    fun onGameVisible(isVisible: Boolean) {
        if (visible == isVisible) return
        visible = isVisible
        updateTimer()
        publish()
        if (!isVisible) persist()
    }

    /** The screen has shown the Family Leaderboard after the finish. */
    fun onLeaderboardAutoShown() {
        leaderboardAutoShown = true
        publish()
    }

    /** Starts or stops the clock to match [visible] and the outcome. */
    private fun updateTimer() {
        val now = elapsedRealtime()
        val shouldRun = visible && game?.state?.outcome == GameOutcome.Ongoing
        val since = runningSinceMs
        if (shouldRun && since == null) {
            runningSinceMs = now
        } else if (!shouldRun && since != null) {
            elapsedBeforeMs += (now - since).coerceAtLeast(0)
            runningSinceMs = null
        }
    }

    private fun elapsedNowMs(): Long =
        elapsedBeforeMs + (runningSinceMs?.let { (elapsedRealtime() - it).coerceAtLeast(0) } ?: 0)

    private suspend fun submitResult(date: String) {
        val me = player() ?: return
        repository.submitResultIfNeeded(date, me)
    }

    /**
     * The player tapped the hint bulb: the first time during play one star
     * cracks (engine rule). Called before navigating to the hint screen.
     */
    fun onHintOpened() {
        game?.useHint()
        publish()
        persist()
    }

    /** The star row finished animating down to [stars]. */
    fun onStarsShown(stars: Int) {
        starsShown = stars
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
        val engine = game ?: return
        val wasOngoing = engine.state.outcome == GameOutcome.Ongoing
        engine.submit()
        if (engine.state.feedback != null) feedbackToken += 1
        val finished = wasOngoing && engine.state.outcome != GameOutcome.Ongoing
        if (finished) {
            // The clock stops at the final guess; the result goes to the board.
            updateTimer()
            finishedHere = true
            leaderboardAutoShown = false
        }
        publish()
        persist(sendResult = finished)
    }

    /**
     * D30: save the current snapshot for today's date. Async on the
     * ViewModel scope — never blocks the UI thread. The snapshot carries
     * selection, mistakes, solved categories and outcome; feedback is
     * excluded by [io.github.jamesgallagher.wordgames.data.repo.toSaved].
     */
    private fun persist(sendResult: Boolean = false) {
        val engine = game ?: return
        val snapshot = engine.state
        val elapsed = elapsedNowMs()
        viewModelScope.launch {
            repository.saveGame(snapshot.puzzle.date, snapshot, elapsed)
            // Saved first, so the result sent is the one on disk.
            if (sendResult) submitResult(snapshot.puzzle.date)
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

        // Solve order, first solved on top (D65): the end screen lists them the
        // same way, so the banners never change places when the game ends.
        val banners = snapshot.solved.map { category ->
            SolvedBanner(
                colourIndex = category.colourIndex,
                title = category.title,
                words = category.words.map { it.content },
            )
        }

        val previous = previousGuesses(snapshot)
        val repeatedIndex = if (snapshot.feedback == GameFeedback.AlreadyGuessed) {
            snapshot.wrongGuesses.indexOf(snapshot.selected.toSet()).takeIf { it >= 0 }
        } else {
            null
        }

        val playing = GameUiState(
            puzzleDate = snapshot.puzzle.date,
            tiles = tiles,
            selected = snapshot.selected,
            mistakes = snapshot.mistakes,
            solvedBanners = banners,
            feedback = snapshot.feedback,
            feedbackToken = feedbackToken,
            previousGuesses = previous,
            repeatedGuessIndex = repeatedIndex,
            stars = snapshot.stars,
            guessesLeft = snapshot.guessesLeft,
            starsShown = starsShown,
            elapsedMs = elapsedNowMs(),
            timerRunning = runningSinceMs != null,
        )
        _state.value = when (snapshot.outcome) {
            GameOutcome.Ongoing -> ConnectionsUiState.Playing(playing)

            GameOutcome.Won, GameOutcome.Lost -> ConnectionsUiState.Ended(
                game = playing,
                outcome = snapshot.outcome,
                reveal = reveal(snapshot),
                showLeaderboardSoon = finishedHere && !leaderboardAutoShown,
            )
        }
    }

    /**
     * End-of-game reveal: the categories the player found, in solve order, so
     * finished games can be compared (D65); then, after a loss, the ones they
     * missed in difficulty order (D5).
     */
    private fun reveal(snapshot: ConnectionsGameState): List<RevealedCategory> {
        val solvedIndices = snapshot.solved.map { it.colourIndex }.toSet()
        return (snapshot.solved + snapshot.unsolvedCategories.sortedBy { it.colourIndex })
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

/**
 * This puzzle's wrong guesses for the previous-guesses sheet, oldest first.
 * Words are in board order. A word is coloured only when its group is already
 * known to the player (solved, or the game is over), so nothing is spoiled.
 */
internal fun previousGuesses(snapshot: ConnectionsGameState): List<PreviousGuess> {
    val revealAll = snapshot.outcome != GameOutcome.Ongoing
    val solvedIndices = snapshot.solved.map { it.colourIndex }.toSet()
    val wordAt = snapshot.puzzle.categories
        .flatMap { category -> category.words.map { word -> word to category.colourIndex } }
        .associateBy { (word, _) -> word.boardPosition }
    return snapshot.wrongGuesses.map { guess ->
        PreviousGuess(
            words = guess.sorted().mapNotNull { position ->
                wordAt[position]?.let { (word, colourIndex) ->
                    GuessWord(
                        content = word.content,
                        colourIndex = colourIndex.takeIf { revealAll || it in solvedIndices },
                    )
                }
            },
            oneAway = ConnectionsGame.isOneAway(snapshot.puzzle, guess),
        )
    }
}

/** Simple ViewModel factory — manual DI, no Hilt (D29). */
class ConnectionsViewModelFactory(
    private val repository: WordGamesRepository,
    private val player: suspend () -> PlayerIdentity? = { null },
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(ConnectionsViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return ConnectionsViewModel(repository, player) as T
    }
}
