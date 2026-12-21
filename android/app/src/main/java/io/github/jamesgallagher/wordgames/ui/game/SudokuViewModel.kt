package io.github.jamesgallagher.wordgames.ui.game

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.repo.SudokuPuzzlesLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.repo.matchesPuzzle
import io.github.jamesgallagher.wordgames.data.repo.toEngineState
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.SudokuDay
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import io.github.jamesgallagher.wordgames.domain.game.SudokuGameState
import io.github.jamesgallagher.wordgames.ui.loadGuarded
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Everything the playing / ended screen needs, mapped from the engine snapshot.
 * The engine is the single source of truth for the board, the outcome, the
 * clock and the star rule (D39); this is a read-only projection, never a
 * second copy of the rules.
 *
 * [digits] is the **displayed** board. While the game is in progress it is the
 * givens + reveals + entered digits; only after the game ends is the solution
 * shown (the UI-level spoiler gate, D47/D48).
 */
data class SudokuGameUiState(
    val date: String,
    val difficulty: String,
    val difficultyOptions: List<String>,
    /** 81 displayed digits, row-major (0 = empty). */
    val digits: List<Int> = emptyList(),
    /** 81 givens (0 = blank); fixed for the life of the puzzle. */
    val givens: List<Int> = emptyList(),
    val revealed: Set<Int> = emptySet(),
    val selected: Int? = null,
    /** Duplicate digits (a small red dot), derived from [digits] by [sudokuConflicts]. */
    val conflicts: Set<Int> = emptySet(),
    /** Wrong digits flagged by Check Puzzle (transient, never persisted). */
    val checkedWrongCells: Set<Int> = emptySet(),
    /** Stars shown now: live potential stars in play, earned stars at the end. */
    val stars: Int = SudokuGame.MAX_STARS,
    /** Stars the screen has already shown (see [SudokuViewModel.onStarsShown]). */
    val starsShown: Int = stars,
    val hintsMenuOpened: Boolean = false,
    /** Hints still allowed (Hint + Reveal Cell share the D64 cap of [SudokuGame.MAX_HINTS]). */
    val hintsLeft: Int = SudokuGame.MAX_HINTS,
    /** The player gave up (Reveal Puzzle): 0★, never sent to the leaderboard. */
    val gaveUp: Boolean = false,
    /** Play time so far (D35); while [timerRunning] the screen counts on from it. */
    val elapsedMs: Long = 0,
    /** The clock is running: the board is on screen and the game is not over. */
    val timerRunning: Boolean = false,
    val outcome: GameOutcome = GameOutcome.Ongoing,
    /** Transient feedback for a menu action; null when there is nothing to show. */
    val message: String? = null,
)

/** Screen phases mirroring the sibling games: loading, no-puzzle-yet, error, playing, ended. */
sealed interface SudokuUiState {

    data object Loading : SudokuUiState

    /** The server has not scraped today's three Sudoku puzzles yet (404 is authoritative). */
    data object NoPuzzle : SudokuUiState

    data class Error(val message: String) : SudokuUiState

    data class Playing(val game: SudokuGameUiState) : SudokuUiState

    /**
     * Game over: [outcome] is Won or Lost (Lost includes "Gave up").
     * [showLeaderboardSoon] is true only for a **fresh win** in this session
     * (not a give-up, not a reopened game): the screen shows the result for
     * the D35 moment, then opens the Family Leaderboard by itself and calls
     * [SudokuViewModel.onLeaderboardAutoShown]. A give-up submits nothing
     * (D47/D48), so the board never opens by itself after one — exactly the
     * sibling games' behaviour.
     */
    data class Ended(
        val game: SudokuGameUiState,
        val outcome: GameOutcome,
        val showLeaderboardSoon: Boolean = false,
    ) : SudokuUiState
}

/**
 * Sudoku game ViewModel (A3) — a faithful mirror of [WordleViewModel] /
 * [StrandsViewModel]: loads the day's three puzzles through the repository
 * (offline-first; "today" is the injected clock's **Melbourne** date — the
 * repository owns that decision) and drives [SudokuGame], mapping its
 * snapshot onto [SudokuUiState]. Digit acceptance, the star rule, the outcome
 * transitions and the play clock are entirely engine-driven.
 *
 * Sudoku-specific responsibilities:
 * - **Three engines, one per difficulty** (plan §0). Each has its own
 *   in-progress state and clock, keyed by (date, difficulty) in
 *   [WordGamesRepository.loadSudokuGame] / [saveSudokuGame] (D30). Switching
 *   difficulty pauses the outgoing clock, persists it, and restores the
 *   incoming game before starting its clock — a player may finish more than
 *   one difficulty in a day.
 * - **Hints/reveals menu**: [onOpenHintsMenu] calls [SudokuGame.openHintsMenu]
 *   (free, D64; each hint / reveal cell costs a star); the five [SudokuMenuAction]s route straight to
 *   the engine, which refuses them until the menu has been opened.
 * - **Clock**: [SudokuGame.startClock] / [pauseClock] / [elapsedMs] with an
 *   injectable monotonic time source (D41); the engine's clock, never a UI
 *   timer. On save the running stretch is folded into a **paused** snapshot
 *   so the repository's own fold cannot double-count (D35) whatever clock
 *   base the repository uses.
 * - **Stars**: [SudokuGame.starsFor] is the only star rule (D39). In play the
 *   screen shows the stars the game would earn if solved now, so each hint
 *   and later time bands visibly crack (D34); at the end it shows
 *   [SudokuGameState.stars], which the engine derived from the same rule
 *   (0 after giving up, floored at 1 on a win).
 * - **Leaderboard (A4)**: a fresh **win** sends the finished game to the
 *   Sudoku board once (D35) through [WordGamesRepository.submitResultIfNeeded]
 *   with this difficulty — the row on disk is saved first, so the result sent
 *   is the one that was saved, and the row's `resultSubmitted` flag keeps it
 *   to one POST. The submit branch re-derives the stars from the restored
 *   engine (D39), never from this screen's live projection. A **give-up
 *   submits nothing** (D47/D48) and the board does not open by itself after
 *   one. After a fresh win the result stays for the D35 moment and the screen
 *   opens the Family Leaderboard by itself ([Ended.showLeaderboardSoon] +
 *   [onLeaderboardAutoShown]); a reopened finished game never auto-opens.
 *   A finish that never reached the board (offline) is retried when the game
 *   is restored, and the Sudoku board's own load retries it too.
 */
class SudokuViewModel(
    private val repository: WordGamesRepository,
    /** This install's player (D35); null leaves the leaderboard out. */
    private val player: suspend () -> PlayerIdentity? = { null },
    /** Monotonic milliseconds for the engine's play clock (never a UI timer). */
    private val monotonicClock: () -> Long = { SystemClock.elapsedRealtime() },
) : ViewModel() {

    private val _state = MutableStateFlow<SudokuUiState>(SudokuUiState.Loading)
    val state: StateFlow<SudokuUiState> = _state.asStateFlow()

    private var day: SudokuDay? = null

    /** One engine (and therefore one play clock and one restored game) per difficulty. */
    private val engines = LinkedHashMap<String, SudokuGame>()

    private var difficulty: String = ""
    private var visible: Boolean = false
    private var starsShown: Int = SudokuGame.MAX_STARS

    /** Transient menu feedback — never persisted (rule-6 stale-flash discipline). */
    private var message: String? = null
    private var checkedWrongCells: Set<Int> = emptySet()

    /**
     * D35 fresh-finish tracking, **per difficulty**: a player may finish more
     * than one difficulty in a day (plan §0), and each fresh win gets its own
     * result moment + auto-open. [finishedHere] holds the difficulties whose
     * game was won in THIS ViewModel session (a restore never counts);
     * [autoShownHere] the ones whose post-finish auto-open has already fired,
     * so a reopened finished game never opens the board by itself.
     */
    private val finishedHere = mutableSetOf<String>()
    private val autoShownHere = mutableSetOf<String>()

    init {
        load()
    }

    /** Initial load / retry. */
    fun load() {
        viewModelScope.launch {
            _state.value = SudokuUiState.Loading
            // Uniform load guard (rule-6 robustness): an unexpected
            // non-cancellation exception — from the fetch, the D30 restore or
            // the publish — ends in the terminal Error state.
            loadGuarded(::publishUnexpected) {
                when (val result = repository.loadTodaySudokuPuzzles()) {
                    is SudokuPuzzlesLoad.Found -> startDay(result.day)
                    SudokuPuzzlesLoad.NotFound -> _state.value = SudokuUiState.NoPuzzle
                    is SudokuPuzzlesLoad.Failed -> _state.value = SudokuUiState.Error(result.message)
                }
            }
        }
    }

    private fun publishUnexpected(cause: Exception) {
        _state.value = SudokuUiState.Error(cause.message ?: "unexpected error")
    }

    private suspend fun startDay(loaded: SudokuDay) {
        val first = loaded.difficultyOptions.firstOrNull { it in loaded.puzzles }
            ?: loaded.puzzles.keys.firstOrNull()
        if (first == null) {
            _state.value = SudokuUiState.NoPuzzle // a day with no playable puzzle
            return
        }
        day = loaded
        engines.clear()
        difficulty = first
        message = null
        checkedWrongCells = emptySet()
        // A fresh load starts a fresh session: restores never count as fresh
        // finishes (D35), so the auto-open signal starts clear.
        finishedHere.clear()
        autoShownHere.clear()
        val engine = engineFor(first)
        if (visible) engine.startClock()
        starsShown = displayStars(engine.state, engine)
        publish()
    }

    /**
     * Restores (or creates) one difficulty's engine — once per ViewModel
     * session. A restored game that finished **offline** (its row says the
     * result never reached the board) sends it now (D35, mirroring the
     * siblings' startGame retry); a give-up row sends nothing (the submit
     * branch enforces D47/D48).
     */
    private suspend fun engineFor(key: String): SudokuGame {
        engines[key]?.let { return it }
        val puzzle = day?.puzzles?.get(key) ?: error("no Sudoku puzzle for $key")
        val engine = SudokuGame(puzzle, monotonicClock)
        // D30: restore only when the saved row's structure fingerprint matches
        // the served puzzle (corrected / re-scraped board → fresh game).
        var unsentResult = false
        repository.loadSudokuGame(puzzle.date, key)?.let { saved ->
            if (saved.matchesPuzzle(puzzle)) engine.restore(saved.toEngineState(puzzle))
            unsentResult = engine.state.outcome != GameOutcome.Ongoing && !saved.resultSubmitted
        }
        engines[key] = engine
        if (unsentResult) viewModelScope.launch { submitResult(puzzle.date, key) }
        return engine
    }

    /**
     * The game is on screen with the app in front (true), or it is not —
     * another screen, minimised, or the phone locked (false). Only time on
     * screen counts towards the solve time (D35).
     */
    fun onGameVisible(isVisible: Boolean) {
        if (visible == isVisible) return
        visible = isVisible
        val engine = engines[difficulty]
        if (isVisible) engine?.startClock() else engine?.pauseClock()
        publish()
        if (!isVisible) persist()
    }

    /** The star row finished animating down to [stars]. */
    fun onStarsShown(stars: Int) {
        starsShown = stars
    }

    /** The screen has shown the Family Leaderboard after a fresh win (D35). */
    fun onLeaderboardAutoShown() {
        autoShownHere += difficulty
        publish()
    }

    /**
     * A display-only republish while the board is on screen: the engine's
     * clock (never a UI timer) is read again, so a time-band star cracks at
     * the moment it passes instead of only on the next player action (D34).
     * No state changes and nothing is persisted.
     */
    fun onTick() {
        if (!visible || engines[difficulty]?.state?.outcome != GameOutcome.Ongoing) return
        publish()
    }

    /**
     * Pick one of the day's three difficulties. Its own game (and clock) is
     * restored from the (date, difficulty) row; the outgoing game's clock is
     * paused and saved first, so switching never loses progress or counts time
     * spent on the other puzzle.
     */
    fun onDifficulty(key: String) {
        val loaded = day ?: return
        if (key == difficulty || key !in loaded.puzzles) return
        val outgoing = engines[difficulty] ?: return
        outgoing.pauseClock()
        persist()
        difficulty = key
        viewModelScope.launch {
            val engine = engineFor(key)
            if (visible) engine.startClock()
            starsShown = displayStars(engine.state, engine)
            message = null
            checkedWrongCells = emptySet()
            publish()
        }
    }

    // --- board controls (free: never cost a star, plan §0) ------------------

    /** Aim the number pad at [cell] (givens included — the UI disables the pad there). */
    fun onSelectCell(cell: Int) { act { it.select(cell) } }

    /** Enter [digit] (1–9) into the selected cell; the engine owns rejections. */
    fun onEnterDigit(digit: Int) { act { it.enterDigit(digit) } }

    /** Erase (the keypad's ✕). */
    fun onErase() { act { it.erase() } }

    /** Undo the last player edit. */
    fun onUndo() { act { it.undo() } }

    /** Reset puzzle: free, keeps reveals / the menu flag / the clock (engine rule). */
    fun onResetPuzzle() { act { it.resetPuzzle() } }

    // --- hints/reveals menu (plan §0, §3) -----------------------------------

    /** The 💡 menu opened: free (D64); hints and reveal cell cost the stars. */
    fun onOpenHintsMenu(): Boolean = act { it.openHintsMenu() }

    /** One of the five menu items; [SudokuMenuAction.RevealPuzzle] is handled here too. */
    fun onMenuAction(action: SudokuMenuAction): Boolean = when (action) {
        SudokuMenuAction.Hint -> act {
            val cell = it.hint()
            message = when {
                cell != null -> SUDOKU_HINT_MESSAGE
                it.state.hintsLeft == 0 -> SUDOKU_HINTS_USED_UP
                else -> SUDOKU_HINT_NOTHING
            }
            cell != null
        }

        SudokuMenuAction.CheckCell -> act {
            message = when (it.checkCell()) {
                true -> SUDOKU_CHECK_CELL_CORRECT
                false -> SUDOKU_CHECK_CELL_WRONG
                null -> SUDOKU_CHECK_CELL_NOTHING
            }
            false // nothing on the board changed
        }

        SudokuMenuAction.CheckPuzzle -> act {
            val wrong = it.checkPuzzle()
            checkedWrongCells = wrong.toSet()
            message = sudokuCheckPuzzleMessage(wrong.size)
            false
        }

        SudokuMenuAction.RevealCell -> act {
            val cell = it.state.selected
            val revealed = cell != null && it.revealCell(cell)
            message = when {
                revealed -> SUDOKU_REVEAL_CELL_MESSAGE
                it.state.hintsLeft == 0 -> SUDOKU_HINTS_USED_UP
                else -> SUDOKU_REVEAL_CELL_NOTHING
            }
            revealed
        }

        SudokuMenuAction.RevealPuzzle -> onGiveUp()
    }

    /**
     * The player confirmed "Give up and see the answers?" (D47/D48 wording).
     * Reveal Puzzle ends the game as a loss with 0★ and **nothing is submitted
     * to the leaderboard** (D47/D48 — the submit branch refuses a gave-up row),
     * so the Family Leaderboard does not open by itself either; the engine owns
     * the terminal transition.
     *
     * @return true when this call ended the game; the answers may then be shown.
     */
    fun onGiveUp(): Boolean {
        val engine = engines[difficulty] ?: return false
        if (!engine.revealPuzzle()) return false
        clearTransient()
        publish()
        persist()
        return true
    }

    // --- internals -----------------------------------------------------------

    /**
     * Every player action goes through here: retire the transient feedback
     * (rule 6), run [block] on the engine, republish and persist the snapshot
     * when the board actually changed. A **fresh win** (the board went from
     * Ongoing to Won inside [block] — the final digit, or a hint/reveal that
     * completed it) also marks the finish for the D35 auto-open and sends the
     * result: the snapshot is saved first so the row on disk is the one that
     * gets posted (D35, once only — the row's `resultSubmitted` flag keeps a
     * finish from being sent twice).
     */
    private inline fun act(block: (SudokuGame) -> Boolean): Boolean {
        val engine = engines[difficulty] ?: return false
        clearTransient()
        val wasOngoing = engine.state.outcome == GameOutcome.Ongoing
        val changed = block(engine)
        // A give-up never routes through here (onGiveUp owns it), so any
        // Ongoing → Won transition inside [block] is a fresh win.
        val won = wasOngoing && engine.state.outcome == GameOutcome.Won
        if (won) {
            finishedHere += difficulty
            autoShownHere -= difficulty
        }
        publish()
        if (changed) persist(sendResult = won)
        return changed
    }

    private fun clearTransient() {
        message = null
        checkedWrongCells = emptySet()
    }

    /**
     * D30: save the current engine for its (date, difficulty). The running
     * clock stretch is folded into a **paused** snapshot so the repository's
     * own fold is a no-op and no clock base is assumed (D35/D41).
     * [sendResult] posts the saved result to the Sudoku board afterwards (a
     * fresh win, A4), so the row on disk is always the one that gets sent.
     */
    private fun persist(sendResult: Boolean = false) {
        val engine = engines[difficulty] ?: return
        val snapshot = engine.state.copy(
            clockElapsedMs = engine.elapsedMs,
            clockStartedAt = null,
        )
        viewModelScope.launch {
            repository.saveSudokuGame(snapshot.puzzle.date, snapshot.puzzle.difficulty, snapshot)
            if (sendResult) submitResult(snapshot.puzzle.date, snapshot.puzzle.difficulty)
        }
    }

    /**
     * A4 (D35): the finished game goes to the Sudoku board **once**, with this
     * difficulty — the repository re-derives the stars from the restored
     * engine (D39) and the row's `resultSubmitted` flag keeps it to one POST.
     * No player (name not set yet) leaves the leaderboard out, exactly like
     * the siblings.
     */
    private suspend fun submitResult(date: String, difficulty: String) {
        val me = player() ?: return
        repository.submitResultIfNeeded(date, me, GAME_KEY_SUDOKU, difficulty)
    }

    /**
     * Stars come from the engine's single rule (D39): in play they are what a
     * solve right now would earn, so each hint and later time bands crack;
     * at the end the engine's own derived count (0 on give-up, ≥1 on a win).
     */
    private fun displayStars(snapshot: SudokuGameState, engine: SudokuGame): Int =
        if (snapshot.outcome == GameOutcome.Ongoing) {
            SudokuGame.starsFor(
                solved = true,
                elapsedMs = engine.elapsedMs,
                hintsUsed = snapshot.hintsUsed,
            )
        } else {
            snapshot.stars
        }

    /** Map the engine snapshot onto UI state (the only place the two meet). */
    private fun publish() {
        val engine = engines[difficulty] ?: return
        val snapshot = engine.state
        val ended = snapshot.outcome != GameOutcome.Ongoing
        // D47: the solution is visible only once the game is over.
        val digits = List(SudokuGame.BOARD_SIZE) { cell ->
            if (ended) snapshot.puzzle.solution[cell] else engine.digitAt(cell)
        }
        val game = SudokuGameUiState(
            date = snapshot.puzzle.date,
            difficulty = snapshot.puzzle.difficulty,
            difficultyOptions = day?.difficultyOptions.orEmpty(),
            digits = digits,
            givens = snapshot.puzzle.givens,
            revealed = snapshot.revealed,
            selected = if (ended) null else snapshot.selected,
            conflicts = sudokuConflicts(digits),
            checkedWrongCells = if (ended) emptySet() else checkedWrongCells,
            stars = displayStars(snapshot, engine),
            starsShown = starsShown,
            hintsMenuOpened = snapshot.hintsMenuOpened,
            hintsLeft = snapshot.hintsLeft,
            gaveUp = snapshot.gaveUp,
            elapsedMs = engine.elapsedMs,
            timerRunning = snapshot.clockStartedAt != null,
            outcome = snapshot.outcome,
            message = message,
        )
        _state.value = when (snapshot.outcome) {
            GameOutcome.Ongoing -> SudokuUiState.Playing(game)
            GameOutcome.Won, GameOutcome.Lost -> SudokuUiState.Ended(
                game = game,
                outcome = snapshot.outcome,
                // D35: only a fresh win in this session opens the board by
                // itself (a give-up submits nothing and never auto-opens; a
                // reopened finished game shows its settled result + button).
                showLeaderboardSoon = difficulty in finishedHere && difficulty !in autoShownHere,
            )
        }
    }
}

/** Simple ViewModel factory — manual DI, no Hilt (D29). */
class SudokuViewModelFactory(
    private val repository: WordGamesRepository,
    private val player: suspend () -> PlayerIdentity? = { null },
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(SudokuViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return SudokuViewModel(repository, player) as T
    }
}
