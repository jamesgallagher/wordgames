package io.github.jamesgallagher.wordgames.ui.game

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.StrandsPuzzleLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.repo.matchesPuzzle
import io.github.jamesgallagher.wordgames.data.repo.toEngineState
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_STRANDS
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.game.Cell
import io.github.jamesgallagher.wordgames.domain.game.EarnedHintResult
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.StrandsAnswer
import io.github.jamesgallagher.wordgames.domain.game.StrandsFeedback
import io.github.jamesgallagher.wordgames.domain.game.StrandsGame
import io.github.jamesgallagher.wordgames.domain.game.StrandsGameState
import io.github.jamesgallagher.wordgames.domain.game.StrandsPuzzle
import io.github.jamesgallagher.wordgames.domain.game.StrandsSubmission
import io.github.jamesgallagher.wordgames.ui.loadGuarded
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Everything the Strands board needs, mapped from the engine snapshot (T4).
 * The engine remains the single source of truth: stars, the meter, the hint
 * cap, the found count and the outcome are **derived** in
 * [StrandsGameState], never stored here.
 */
data class StrandsGameUiState(
    val puzzleDate: String,
    val puzzleNumber: Int,
    val clue: String,
    /** 8 strings of 6 upper-case letters. */
    val rows: List<String>,
    /** The crossing word with spaces, for the "crossing word found" toast. */
    val crossingDisplay: String,
    /** Letters being traced right now, in order. */
    val path: List<Cell>,
    val pathWord: String,
    val foundWords: List<String>,
    /** Found answers with their cells, so the board keeps their connector lines. */
    val foundAnswers: List<StrandsFoundWord>,
    /**
     * Answers the player missed, revealed only on a **give-up** (plan §8.2:
     * "Giving up reveals every answer"). Computed as the puzzle's answers
     * minus the engine snapshot's [foundWords], so a win — where every answer
     * was found — never duplicates its found list. Empty while playing.
     */
    val revealedAnswers: List<StrandsFoundWord>,
    val bonusWords: List<String>,
    /** Level-1 hint: the hinted word's letters (empty with no active hint). */
    val hintCells: List<Cell>,
    /** Level-2 hint: the letter order is shown. */
    val hintOrdered: Boolean,
    val hintWord: String?,
    val foundCount: Int,
    /** Includes the crossing word (plan §1.1). */
    val totalCount: Int,
    /** 0–2 of [StrandsGame.WORDS_PER_HINT] (plan §2.1). */
    val meter: Int,
    /** Hints in the bank, capped by the remaining answers (plan §2.4). */
    val hintsAvailable: Int,
    val stars: Int,
    val starsShown: Int,
    val bulbUsed: Boolean,
    val gaveUp: Boolean,
    /** Play time so far (D35); while [timerRunning] the screen counts on from it. */
    val elapsedMs: Long,
    val timerRunning: Boolean,
    /** The most recent submission's outcome, cleared by the next action. */
    val feedback: StrandsFeedback?,
    val feedbackWord: String,
    /**
     * Monotonic token so two identical submissions in a row each replay the
     * toast/word flash (rule-6 stale-flash discipline, as in [WordleViewModel]).
     */
    val feedbackToken: Long,
    /** What the Free hint button just did; cleared by the next player action. */
    val hintNotice: String?,
    val outcome: GameOutcome,
) {
    /** What the board draws as found: after a give-up that is every answer (D48). */
    val boardAnswers: List<StrandsFoundWord> get() = foundAnswers + revealedAnswers
}

/** Screen phases — mirrors [WordleUiState] / [ConnectionsUiState]. */
sealed interface StrandsUiState {
    data object Loading : StrandsUiState

    /** The server has not made today's Strands puzzle yet (404 is authoritative). */
    data object NoPuzzle : StrandsUiState

    data class Error(val message: String) : StrandsUiState

    data class Playing(val game: StrandsGameUiState) : StrandsUiState

    /**
     * Game over: the board freezes and the clock stops. [showEndSequence] is
     * true only when the finish happened in THIS session — the shared D34
     * celebration/loss composables run then, while a reopened finished game
     * shows the settled result with a "View Family Leaderboard" button (D35).
     * [showLeaderboardSoon] drives the 3-second auto-open of the board after a
     * fresh finish; [StrandsViewModel.onLeaderboardAutoShown] clears it so a
     * return to the board never re-opens it.
     */
    data class Ended(
        val game: StrandsGameUiState,
        val outcome: GameOutcome,
        val showEndSequence: Boolean = false,
        val showLeaderboardSoon: Boolean = false,
    ) : StrandsUiState
}

/**
 * Strands board ViewModel (T4). Loads today's puzzle through the repository
 * (offline-first; "today" is the injected clock's **Melbourne** date — the
 * repository owns that decision) and drives [StrandsGame], mapping its snapshot
 * onto [StrandsUiState]. Tracing, classification, earned hints, stars and the
 * outcome are entirely engine-driven.
 *
 * **Input seam**: [onTap], [onDragStart], [onDragTo] and [onRelease] are the
 * four callbacks the Canvas gesture detector feeds (plan §1.2/§7.2). They
 * delegate to the engine without duplicating a single rule; [onDragStart]
 * resets the path and dismisses the previous toast so a fresh gesture never
 * inherits stale feedback (AGENTS.md rule 6).
 *
 * **Persistence (D30)**: every *meaningful* action saves the engine snapshot
 * through [WordGamesRepository.saveStrandsGame], validated on restore by
 * [matchesPuzzle] (T2's structure fingerprint). A drag cell is transient —
 * the codec drops the path anyway — so it republishes without a DB write; a
 * submission, hint, bulb open, give-up or leaving the screen saves.
 *
 * **Clock (D35)**: starts when the board is on screen with the app in front,
 * counts only then, and stops for good at the last answer or on give-up. The
 * elapsed value is persisted with the game.
 *
 * **T5 end flow**: a fresh finish saves first, then sends this install's
 * result once through [WordGamesRepository.submitResultIfNeeded] with
 * [GAME_KEY_STRANDS] (the repository derives stars from the engine's
 * [StrandsGame.starsFor] — the single source of truth, D39). A finish that
 * never reached the server (offline) is retried on restore. The 3-second
 * auto-open is signalled with [StrandsUiState.Ended.showLeaderboardSoon].
 */
class StrandsViewModel(
    private val repository: WordGamesRepository,
    /** This install's player (D35); null leaves the leaderboard out. */
    private val player: suspend () -> PlayerIdentity? = { null },
    /** Monotonic milliseconds for the play timer (never the wall clock). */
    private val elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
) : ViewModel() {

    private val _state = MutableStateFlow<StrandsUiState>(StrandsUiState.Loading)
    val state: StateFlow<StrandsUiState> = _state.asStateFlow()

    private var game: StrandsGame? = null

    /** See [StrandsGameUiState.starsShown]. */
    private var starsShown: Int = StrandsGame.MAX_STARS

    /** Transient toast bookkeeping — never persisted. */
    private var feedbackToken: Long = 0
    private var lastSubmission: StrandsSubmission? = null
    private var hintNotice: String? = null

    // Play timer (D35): runs only while the board (or its hint) is on screen
    // with the app in front, and stops for good when the game ends.
    private var elapsedBeforeMs: Long = 0
    private var runningSinceMs: Long? = null
    private var visible: Boolean = false

    /** The game ended during this session; see [StrandsUiState.Ended.showEndSequence]. */
    private var finishedHere: Boolean = false
    private var leaderboardAutoShown: Boolean = false

    init {
        load()
    }

    /** Initial load / retry. */
    fun load() {
        viewModelScope.launch {
            _state.value = StrandsUiState.Loading
            // Uniform guard (rule-6 robustness): any unexpected
            // non-cancellation exception ends in the terminal Error state.
            loadGuarded(::publishUnexpected) {
                when (val result = repository.loadTodayStrandsPuzzle()) {
                    is StrandsPuzzleLoad.Found -> startGame(result.puzzle)
                    StrandsPuzzleLoad.NotFound -> _state.value = StrandsUiState.NoPuzzle
                    is StrandsPuzzleLoad.Failed -> _state.value = StrandsUiState.Error(result.message)
                }
            }
        }
    }

    private fun publishUnexpected(cause: Exception) {
        _state.value = StrandsUiState.Error(cause.message ?: "unexpected error")
    }

    private suspend fun startGame(puzzle: StrandsPuzzle) {
        val engine = StrandsGame(puzzle)
        // D30: restore only when the saved row's structure fingerprint matches
        // the served puzzle (T2). A different Melbourne date has no row; a
        // regenerated board for the same date discards the saved state.
        var restoredElapsed = 0L
        var unsentResult = false
        repository.loadStrandsGame(puzzle.date)?.let { saved ->
            if (saved.matchesPuzzle(puzzle)) {
                engine.restore(saved.toEngineState(puzzle))
                restoredElapsed = saved.elapsedMs.coerceAtLeast(0)
                unsentResult = engine.state.outcome != GameOutcome.Ongoing && !saved.resultSubmitted
            }
        }
        game = engine
        elapsedBeforeMs = restoredElapsed
        runningSinceMs = null
        finishedHere = false
        leaderboardAutoShown = false
        lastSubmission = null
        hintNotice = null
        updateTimer()
        // A restored game shows its stars as they are — nothing to animate.
        starsShown = engine.state.stars
        publish()
        // A finish that never reached the leaderboard (offline) goes now (T5).
        if (unsentResult) viewModelScope.launch { submitResult(puzzle.date) }
    }

    /**
     * The board (or its hint) is on screen with the app in front (true), or
     * not — another screen, minimised, or the phone locked (false).
     */
    fun onGameVisible(isVisible: Boolean) {
        if (visible == isVisible) return
        visible = isVisible
        updateTimer()
        publish()
        if (!isVisible) persist()
    }

    /** The star row finished animating down to [stars]. */
    fun onStarsShown(stars: Int) {
        starsShown = stars
    }

    /** The screen has shown the Family Leaderboard after a fresh finish (D35). */
    fun onLeaderboardAutoShown() {
        leaderboardAutoShown = true
        publish()
    }

    /** Tap mode: extend, cut back, start a new path or submit (engine rule). */
    fun onTap(cell: Cell) {
        val engine = game ?: return
        val wasOngoing = engine.state.outcome == GameOutcome.Ongoing
        engine.tap(cell)
        clearNotice()
        val finished = wasOngoing && engine.state.outcome != GameOutcome.Ongoing
        if (finished) finish()
        publish()
        persist(sendResult = finished)
    }

    /**
     * A drag gesture began at [cell] (null when the finger landed in a gap).
     * The engine's path is reset so a drag always starts a NEW trace; the
     * previous toast is dismissed with it.
     */
    fun onDragStart(cell: Cell?) {
        val engine = game ?: return
        engine.clearPath()
        engine.dismissFeedback()
        clearNotice()
        if (cell != null) engine.dragTo(cell)
        publish()
        persist()
    }

    /** The finger moved onto [cell]; the engine handles backtracking/extension. */
    fun onDragTo(cell: Cell) {
        val engine = game ?: return
        engine.dragTo(cell)
        publish()
        // The path is transient (the codec drops it): no DB write per cell.
    }

    /** The finger lifted after a drag: submit a multi-letter path. */
    fun onRelease() {
        val engine = game ?: return
        val wasOngoing = engine.state.outcome == GameOutcome.Ongoing
        engine.release()
        val finished = wasOngoing && engine.state.outcome != GameOutcome.Ongoing
        if (finished) finish()
        publish()
        persist(sendResult = finished)
    }

    /** The Free hint button (plan §2.2/§2.4); earned hints never cost a star. */
    fun onUseEarnedHint(): EarnedHintResult {
        val engine = game ?: return EarnedHintResult.NotAvailable
        val result = engine.useEarnedHint()
        hintNotice = strandsHintNotice(result)
        publish()
        persist()
        return result
    }

    /**
     * The lightbulb was opened (T5 wires the navigation). The first open
     * during play cracks one star (D34/D42); later opens are free. Stars are
     * the engine's derived value, never recomputed here.
     */
    fun onHintOpened() {
        val engine = game ?: return
        engine.openBulb()
        engine.dismissFeedback()
        clearNotice()
        publish()
        persist()
    }

    /**
     * The player confirmed giving up on the hint screen (D48): all stars
     * break and the clock stops. Nothing is sent to the leaderboard, so it
     * does not open by itself either.
     */
    fun onGiveUp() {
        val engine = game ?: return
        if (!engine.giveUp()) return
        updateTimer()
        clearNotice()
        publish()
        persist()
    }

    /** Clock stops at the last answer (D35); the finish is fresh. */
    private fun finish() {
        updateTimer()
        finishedHere = true
        leaderboardAutoShown = false
    }

    private fun clearNotice() {
        hintNotice = null
    }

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
        repository.submitResultIfNeeded(date, me, GAME_KEY_STRANDS)
    }

    /**
     * D30: save the current snapshot for today's date, async on the VM scope.
     * [sendResult] posts the saved result to the Strands board afterwards, so
     * the row on disk is always the one that gets sent (D35, once only).
     */
    private fun persist(sendResult: Boolean = false) {
        val engine = game ?: return
        val snapshot = engine.state
        val elapsed = elapsedNowMs()
        viewModelScope.launch {
            repository.saveStrandsGame(snapshot.puzzle.date, snapshot, elapsed)
            if (sendResult) submitResult(snapshot.puzzle.date)
        }
    }

    /** Map the engine snapshot onto UI state (the only place the two meet). */
    private fun publish() {
        val engine = game ?: return
        val snapshot = engine.state
        val puzzle = snapshot.puzzle

        // A new submission is a NEW StrandsSubmission instance, even when the
        // word and outcome repeat: identity (not equality) drives the token,
        // so consecutive identical rejections each replay the toast.
        val submission = snapshot.lastSubmission
        if (submission !== lastSubmission) {
            lastSubmission = submission
            if (submission != null) feedbackToken += 1
        }

        /** One answer as the board/end strip draws it. */
        fun answerUi(answer: StrandsAnswer) =
            StrandsFoundWord(
                word = answer.word,
                cells = answer.cells,
                crossing = answer == puzzle.crossing,
            )

        val foundAnswers = snapshot.found.mapNotNull { word ->
            puzzle.answers.firstOrNull { it.word == word }?.let(::answerUi)
        }

        // B1 (T5 review): a give-up reveals EVERY answer, including the ones
        // the player never traced. The engine itself stays untouched (T3
        // baseline): this is a UI-state projection of the puzzle's answers
        // minus the engine's found list. On a win that difference is empty.
        val revealedAnswers = if (snapshot.gaveUp) {
            puzzle.answers.filter { it.word !in snapshot.found }.map(::answerUi)
        } else {
            emptyList()
        }

        val playing = StrandsGameUiState(
            puzzleDate = puzzle.date,
            puzzleNumber = puzzle.number,
            clue = puzzle.clue,
            rows = puzzle.rows,
            crossingDisplay = puzzle.crossingDisplay,
            path = snapshot.path,
            pathWord = snapshot.pathWord,
            foundWords = snapshot.found,
            foundAnswers = foundAnswers,
            revealedAnswers = revealedAnswers,
            bonusWords = snapshot.bonusWords,
            hintCells = snapshot.hintCells,
            hintOrdered = snapshot.hint?.ordered ?: false,
            hintWord = snapshot.hint?.word,
            foundCount = snapshot.foundCount,
            totalCount = snapshot.totalCount,
            meter = snapshot.meter,
            hintsAvailable = snapshot.hintsAvailable,
            stars = snapshot.stars,
            starsShown = starsShown,
            bulbUsed = snapshot.bulbUsed,
            gaveUp = snapshot.gaveUp,
            elapsedMs = elapsedNowMs(),
            timerRunning = runningSinceMs != null,
            feedback = submission?.feedback,
            feedbackWord = submission?.word ?: "",
            feedbackToken = feedbackToken,
            hintNotice = hintNotice,
            outcome = snapshot.outcome,
        )
        _state.value = when (snapshot.outcome) {
            GameOutcome.Ongoing -> StrandsUiState.Playing(playing)
            GameOutcome.Won, GameOutcome.Lost -> StrandsUiState.Ended(
                game = playing,
                outcome = snapshot.outcome,
                showEndSequence = finishedHere,
                showLeaderboardSoon = finishedHere && !leaderboardAutoShown,
            )
        }
    }
}

/** Simple ViewModel factory — manual DI, no Hilt (D29). */
class StrandsViewModelFactory(
    private val repository: WordGamesRepository,
    private val player: suspend () -> PlayerIdentity? = { null },
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(StrandsViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return StrandsViewModel(repository, player) as T
    }
}
