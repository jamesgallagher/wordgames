package io.github.jamesgallagher.wordgames.ui.game

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.SavedOutcome
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.repo.WordlePuzzleLoad
import io.github.jamesgallagher.wordgames.data.repo.matchesPuzzle
import io.github.jamesgallagher.wordgames.data.repo.toEngineState
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.WordlePuzzle
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.GuessValidator
import io.github.jamesgallagher.wordgames.domain.game.WordleGame
import io.github.jamesgallagher.wordgames.domain.game.WordleSubmitResult
import io.github.jamesgallagher.wordgames.domain.game.WordleTile
import io.github.jamesgallagher.wordgames.domain.game.wordleFeedback
import io.github.jamesgallagher.wordgames.ui.loadGuarded
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/** One submitted guess row as the board shows it: the word + its source feedback. */
data class WordleRowUi(val guess: String, val feedback: List<WordleTile>)

/** Transient submit feedback shown above the keyboard (never persisted). */
enum class WordleMessage {
    /** The guess was not accepted — "Not in word list" + the row shake. */
    NotInWordList,

    /** The word was already submitted — "Already guessed", no shake, no cost. */
    AlreadyGuessed,
}

/**
 * Everything the playing/ended screen needs, mapped from the engine snapshot.
 * The engine stores the guessed words but **not** the per-tile feedback (by
 * design — see [WordleGame]), so [rows] recomputes each row's feedback with
 * the pure [wordleFeedback].
 */
data class WordleGameUiState(
    val puzzleDate: String,
    val puzzleNumber: Int,
    /** The day's solution, normalised UPPERCASE — revealed on the end screen. */
    val solution: String = "",
    /** Submitted guesses in order, each with its recomputed feedback. */
    val rows: List<WordleRowUi>,
    /** The guess being typed right now (UPPERCASE, 0–5 letters). */
    val currentGuess: String,
    /** Rows consumed (0–6); equals [rows].size for engine-produced states. */
    val guessesUsed: Int,
    /** Guess rows still allowed before the game is lost. */
    val guessesLeft: Int,
    /** Stars earned so far (0–5): the hint and each wrong guess crack one. */
    val stars: Int = WordleGame.MAX_STARS,
    /** Stars the screen has already shown (see [WordleViewModel.onStarsShown]). */
    val starsShown: Int = stars,
    val hintUsed: Boolean = false,
    /** The player gave up to see the answer (D47). */
    val gaveUp: Boolean = false,
    /** Play time so far (D35); while [timerRunning] the screen counts on from it. */
    val elapsedMs: Long = 0,
    /** The clock is running: the game is on screen and not finished. */
    val timerRunning: Boolean = false,
    /** Transient submit message; null when there is nothing to show. */
    val message: WordleMessage? = null,
    /**
     * Increments on every rejected submit so consecutive rejections each
     * re-trigger the row shake (the screen keys its animation on it). Never
     * reset — a monotonic token, not a flag.
     */
    val shakeToken: Long = 0,
    /** Best feedback seen per letter (keyboard key colours), source behaviour. */
    val letterStates: Map<Char, WordleTile> = emptyMap(),
    /**
     * The row index the screen should play the flip reveal on (the most
     * recently accepted submit of THIS ViewModel session). Null on a restore
     * or before any submit — restored games show their rows settled.
     */
    val lastSubmitRow: Int? = null,
)

/**
 * Screen phases mirroring the Connections screen: loading, no-puzzle-yet
 * (repository NotFound — a friendly state, never an error), error, playing,
 * ended.
 */
sealed interface WordleUiState {

    data object Loading : WordleUiState

    /** The server has not scraped today's Wordle puzzle yet (404 is authoritative). */
    data object NoPuzzle : WordleUiState

    data class Error(val message: String) : WordleUiState

    data class Playing(val game: WordleGameUiState) : WordleUiState

    /**
     * Game over: [outcome] is Won or Lost. [showLeaderboardSoon] is true only
     * for a finish that happened **in this session** (not a reopened game):
     * the screen plays the final row's reveal, then shows the Family
     * Leaderboard by itself a few seconds later (D35), then calls
     * [WordleViewModel.onLeaderboardAutoShown].
     */
    data class Ended(
        val game: WordleGameUiState,
        val outcome: GameOutcome,
        val showLeaderboardSoon: Boolean = false,
    ) : WordleUiState
}

/**
 * The best feedback seen so far for each letter, across all submitted rows —
 * the keyboard's key colours (source behaviour). Hierarchy:
 * Correct > Present > Absent; a letter that was gray can upgrade to yellow
 * or green on a later guess. Pure function (AGENTS.md D26 — unit-tested with
 * real inputs, no mocks).
 */
fun bestLetterStates(rows: List<Pair<String, List<WordleTile>>>): Map<Char, WordleTile> {
    val rank = mapOf(
        WordleTile.Absent to 0,
        WordleTile.Present to 1,
        WordleTile.Correct to 2,
    )
    val best = HashMap<Char, WordleTile>()
    rows.forEach { (guess, feedback) ->
        guess.forEachIndexed { index, letter ->
            val tile = feedback.getOrNull(index) ?: return@forEachIndexed
            val current = best[letter]
            if (current == null || (rank[tile] ?: 0) > (rank[current] ?: 0)) {
                best[letter] = tile
            }
        }
    }
    return best
}

/**
 * Wordle game ViewModel (W4) — a faithful mirror of [ConnectionsViewModel]:
 * loads today's puzzle through the repository (offline-first; "today" is the
 * injected clock's **Melbourne** date — the repository owns that decision,
 * the ViewModel never touches a clock or HTTP directly) and drives
 * [WordleGame], mapping its snapshot onto [WordleUiState]. Guess acceptance,
 * the star rule and the outcome transitions are entirely engine-driven.
 *
 * Wordle-specific responsibilities the Connections ViewModel does not have:
 * - **Letter typing** ([onTypeLetter]/[onDeleteLetter]) routes through the
 *   engine and persists on every keystroke, so the in-progress guess survives
 *   process death (D30).
 * - **Submit-result feedback**: the engine has no transient feedback field
 *   (feedback lives in [WordleSubmitResult]), so the ViewModel owns the
 *   message + shake token and **clears the message on the next player action**
 *   — the rule-6 stale-flash discipline, applied to the one place a stale
 *   flash could creep in (AGENTS.md rule 6). Neither is persisted.
 * - **Reveal choreography**: [WordleGameUiState.lastSubmitRow] marks the row
 *   the screen animates; a restore starts settled (null).
 *
 * **In-progress state persistence (D30 + W4 fingerprint):** every player
 * action saves the engine snapshot asynchronously into the per-date
 * `wordle_game_states` row; the saved row is restored only when its puzzle
 * identity ([io.github.jamesgallagher.wordgames.data.repo.SavedWordleGameState.matchesPuzzle])
 * matches the served puzzle — a server-side replacement or edit for the same
 * date (or a pre-change row without identity) discards the saved state and
 * starts fresh.
 */
class WordleViewModel(
    private val repository: WordGamesRepository,
    /** This install's player (D35); null leaves the leaderboard out. */
    private val player: suspend () -> PlayerIdentity? = { null },
    /** Monotonic milliseconds for the play timer (never the wall clock). */
    private val elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
    /** The bundled guess dictionary — the word-list seam (asset IO boundary). */
    private val loadWordList: suspend () -> Set<String>,
) : ViewModel() {

    private val _state = MutableStateFlow<WordleUiState>(WordleUiState.Loading)
    val state: StateFlow<WordleUiState> = _state.asStateFlow()

    private var game: WordleGame? = null

    /** See [WordleGameUiState.starsShown]. */
    private var starsShown: Int = WordleGame.MAX_STARS

    /** Transient submit feedback — see the class doc; never persisted. */
    private var message: WordleMessage? = null
    private var shakeToken: Long = 0
    private var lastSubmitRow: Int? = null

    // Play timer (D35): it runs only while the game is on screen (the board or
    // its hint) with the app in front, and stops for good when the game ends.
    private var elapsedBeforeMs: Long = 0
    private var runningSinceMs: Long? = null
    private var visible: Boolean = false

    /** The game ended during this session; see [WordleUiState.Ended.showLeaderboardSoon]. */
    private var finishedHere: Boolean = false
    private var leaderboardAutoShown: Boolean = false

    init {
        load()
    }

    /** Initial load / retry. */
    fun load() {
        viewModelScope.launch {
            _state.value = WordleUiState.Loading
            // Uniform load guard (rule-6 robustness): any unexpected
            // non-cancellation exception — from the repository fetch, the
            // word-list seam, the D30 restore or the publish — ends in the
            // terminal Error state instead of stranding the screen at Loading.
            // Cancellation always propagates ([loadGuarded]).
            loadGuarded(::publishUnexpected) {
                when (val result = repository.loadTodayWordlePuzzle()) {
                    is WordlePuzzleLoad.Found -> startGame(result.puzzle)

                    WordlePuzzleLoad.NotFound -> _state.value = WordleUiState.NoPuzzle

                    is WordlePuzzleLoad.Failed -> _state.value = WordleUiState.Error(result.message)
                }
            }
        }
    }

    /** Unexpected non-cancellation exception → terminal Error state. */
    private fun publishUnexpected(cause: Exception) {
        _state.value = WordleUiState.Error(cause.message ?: "unexpected error")
    }

    private suspend fun startGame(puzzle: WordlePuzzle) {
        // The validator is built per puzzle load: the day's solution is always
        // accepted, even when absent from the bundled dictionary (the
        // GuessValidator hard rule). The word list arrives through the seam.
        val words = loadWordList()
        val engine = WordleGame(puzzle, GuessValidator(words, puzzle.solution))
        // D30: restore the in-progress state saved for this date, if any — but
        // only when its puzzle identity matches the served puzzle (the W4
        // fingerprint, mirroring Connections' matchesPuzzle). A different
        // Melbourne date has no row → a fresh game (date roll-over); a
        // server-side replacement/edit for the same date, or a pre-change row
        // without identity → the saved state is discarded and the game starts
        // fresh.
        var restoredElapsed = 0L
        var unsentResult = false
        repository.loadWordleGame(puzzle.date)?.let { saved ->
            if (saved.matchesPuzzle(puzzle)) {
                engine.restore(saved.toEngineState(puzzle))
                restoredElapsed = saved.elapsedMs.coerceAtLeast(0)
                unsentResult = saved.outcome != SavedOutcome.Ongoing && !saved.resultSubmitted
            }
        }
        game = engine
        elapsedBeforeMs = restoredElapsed
        runningSinceMs = null
        finishedHere = false
        // A restore (or a fresh game) shows its rows settled — nothing to animate.
        lastSubmitRow = null
        message = null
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
        repository.submitResultIfNeeded(date, me, GAME_KEY_WORDLE)
    }

    /**
     * The player tapped the hint bulb: the first time during play one star
     * cracks (engine rule). Called before navigating to the hint screen.
     */
    fun onHintOpened() {
        game?.useHint()
        clearTransient()
        publish()
        persist()
    }

    /**
     * The player confirmed giving up on the hint screen (D47). The game ends
     * as a loss and nothing is sent to the leaderboard, so the leaderboard
     * does not open by itself either.
     *
     * @return true when this call ended the game; the answer may then be shown.
     */
    fun onGiveUp(): Boolean {
        val engine = game ?: return false
        if (!engine.giveUp()) return false
        updateTimer()
        clearTransient()
        lastSubmitRow = null
        publish()
        persist()
        return true
    }

    /** The star row finished animating down to [stars]. */
    fun onStarsShown(stars: Int) {
        starsShown = stars
    }

    /** Type a letter (the keyboard's letters); the engine enforces the max-5 rule. */
    fun onTypeLetter(letter: Char) {
        val engine = game ?: return
        engine.typeLetter(letter)
        // Rule 6: the next player action retires any transient feedback.
        clearTransient()
        publish()
        persist()
    }

    /** Backspace: remove the last letter of the in-progress guess. */
    fun onDeleteLetter() {
        val engine = game ?: return
        engine.deleteLetter()
        clearTransient()
        publish()
        persist()
    }

    /**
     * Submit routes through the engine (card criterion 3). The four results:
     * - [WordleSubmitResult.Rejected] → "Not in word list" + the shake token
     *   bumps (no row consumed, the typed guess is kept so the player can fix
     *   it).
     * - [WordleSubmitResult.AlreadyGuessed] → "Already guessed" (no shake, no
     *   row, no star).
     * - Wrong/Won → the row is consumed; [WordleGameUiState.lastSubmitRow]
     *   marks it for the flip reveal; a finished game stops the clock and
     *   sends the result.
     */
    fun onSubmit() {
        val engine = game ?: return
        val wasOngoing = engine.state.outcome == GameOutcome.Ongoing
        val result = engine.submit()
        when (result) {
            WordleSubmitResult.Rejected -> {
                message = WordleMessage.NotInWordList
                shakeToken += 1
            }

            WordleSubmitResult.AlreadyGuessed -> {
                message = WordleMessage.AlreadyGuessed
            }

            is WordleSubmitResult.Wrong,
            is WordleSubmitResult.Won,
            -> {
                message = null
                lastSubmitRow = engine.state.guessesUsed - 1
            }
        }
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

    /** Rule 6: retire the transient message on the next player action. The
     *  shake token is monotonic (never reset) so each rejection re-triggers
     *  the shake; the message alone is what gets cleared. */
    private fun clearTransient() {
        message = null
    }

    /**
     * D30: save the current snapshot for today's date. Async on the
     * ViewModel scope — never blocks the UI thread. Persisted on every
     * keystroke so the in-progress guess survives process death.
     */
    private fun persist(sendResult: Boolean = false) {
        val engine = game ?: return
        val snapshot = engine.state
        val elapsed = elapsedNowMs()
        viewModelScope.launch {
            repository.saveWordleGame(snapshot.puzzle.date, snapshot, elapsed)
            // Saved first, so the result sent is the one on disk.
            if (sendResult) submitResult(snapshot.puzzle.date)
        }
    }

    /** Map the engine snapshot onto UI state (the only place the two meet). */
    private fun publish() {
        val engine = game ?: return
        val snapshot = engine.state
        val solution = snapshot.puzzle.solution.trim().uppercase(Locale.ROOT)
        // The engine stores guesses, not feedback (by design): recompute each
        // row's source feedback with the pure function, then derive the keyboard's
        // best-feedback map from it.
        val rows = snapshot.guesses.map { guess ->
            WordleRowUi(
                guess = guess,
                feedback = wordleFeedback(guess, solution),
            )
        }

        val playing = WordleGameUiState(
            puzzleDate = snapshot.puzzle.date,
            puzzleNumber = snapshot.puzzle.puzzleNumber,
            solution = solution,
            rows = rows,
            currentGuess = snapshot.currentGuess,
            guessesUsed = snapshot.guessesUsed,
            guessesLeft = snapshot.guessesLeft,
            stars = snapshot.stars,
            starsShown = starsShown,
            hintUsed = snapshot.hintUsed,
            gaveUp = snapshot.gaveUp,
            elapsedMs = elapsedNowMs(),
            timerRunning = runningSinceMs != null,
            message = message,
            shakeToken = shakeToken,
            letterStates = bestLetterStates(rows.map { it.guess to it.feedback }),
            lastSubmitRow = lastSubmitRow,
        )
        _state.value = when (snapshot.outcome) {
            GameOutcome.Ongoing -> WordleUiState.Playing(playing)

            GameOutcome.Won, GameOutcome.Lost -> WordleUiState.Ended(
                game = playing,
                outcome = snapshot.outcome,
                showLeaderboardSoon = finishedHere && !leaderboardAutoShown,
            )
        }
    }
}

/** Simple ViewModel factory — manual DI, no Hilt (D29). */
class WordleViewModelFactory(
    private val repository: WordGamesRepository,
    private val player: suspend () -> PlayerIdentity? = { null },
    private val loadWordList: suspend () -> Set<String>,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(WordleViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return WordleViewModel(repository, player, loadWordList = loadWordList) as T
    }
}