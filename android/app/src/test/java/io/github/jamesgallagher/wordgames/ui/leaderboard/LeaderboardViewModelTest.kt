package io.github.jamesgallagher.wordgames.ui.leaderboard

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.data.repo.SudokuPuzzlesLoad
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.WordlePuzzle
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import io.github.jamesgallagher.wordgames.domain.game.SudokuPuzzle
import io.github.jamesgallagher.wordgames.domain.game.WordleGameState
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.MainDispatcherRule
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.Executor

/**
 * The Family Leaderboard ViewModel's W4 game-key threading against the real
 * repository + real in-memory Room + fake HTTP boundary + fixed clock
 * (AGENTS.md D26: only the HTTP seam and the clock are fakes).
 *
 * Test determinism (Step 2a): runs under [MainDispatcherRule] — one
 * [kotlinx.coroutines.test.StandardTestDispatcher] for the whole test, every
 * body is a `runTest(rule.testDispatcher)` drained with `advanceUntilIdle()`
 * (no `Thread.sleep`, no deadline polling), ViewModels are created through the
 * rule's ViewModelStore and Room runs on a **direct query executor** — so no
 * background thread can race the teardown.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LeaderboardViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val melbourneToday = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    private val alex = PlayerIdentity(id = "player-alex-0001", name = "Alex")

    @Before
    fun setUp() {
        // A direct query executor: Room queries run on the caller's thread, so
        // no Room background thread can race the test teardown (test
        // determinism — the production database keeps its real executors).
        db = WordGamesDatabase.inMemory(
            ApplicationProvider.getApplicationContext(),
            queryExecutor = DIRECT_QUERY_EXECUTOR,
        )
        api = FakeWordGamesApi().apply {
            leaderboardResponse = LeaderboardResponse(date = melbourneToday)
        }
        repository = WordGamesRepository(
            api,
            db.gameDao(),
            db.puzzleDao(),
            db.hintDao(),
            db.hintRevealDao(),
            db.gameStateDao(),
            db.wordlePuzzleDao(),
            db.wordleHintDao(),
            db.wordleGameStateDao(),
            db.strandsPuzzleDao(),
            db.strandsHintDao(),
            db.strandsGameStateDao(),
            db.sudokuPuzzleDao(),
            db.sudokuGameStateDao(),
            FileArtworkCache(ApplicationProvider.getApplicationContext<Application>().filesDir),
            clock,
        )
    }

    @After
    fun tearDown() {
        // Drain any viewModelScope work the test body queued but never ran
        // BEFORE the database closes — then close it. The rule's own finish
        // drains again, clears the ViewModel store and resets Main after this.
        mainDispatcherRule.advanceUntilIdle()
        db.close()
    }

    /** Unique store key per retrieval, so every call is a genuinely fresh ViewModel. */
    private var viewModelCount = 0

    /**
     * Creates a [LeaderboardViewModel] for [gameKey] through the rule's
     * ViewModelStore (the store-owner approach proven in
     * `LeaderboardGameKeyingTest`) so the rule can clear (cancel) it on
     * finish. Each retrieval uses a unique key.
     */
    private fun viewModel(
        gameKey: String,
        player: suspend () -> PlayerIdentity? = { alex },
    ): LeaderboardViewModel {
        val key = "leaderboard-view-model-${viewModelCount++}"
        return ViewModelProvider(
            mainDispatcherRule.store,
            LeaderboardViewModelFactory(repository, player, gameKey),
        )[key, LeaderboardViewModel::class.java]
    }

    /** Drains the test scheduler, then returns the settled state (replaces the
     *  old deadline-polling wait). */
    private suspend fun LeaderboardViewModel.awaitSettled(): LeaderboardUiState {
        mainDispatcherRule.advanceUntilIdle()
        check(state.value !is LeaderboardUiState.Loading) { "ViewModel did not settle" }
        return state.value
    }

    /** Drains the test scheduler, then asserts the submission count (replaces polling). */
    private suspend fun TestScope.awaitSubmissions(count: Int) {
        advanceUntilIdle()
        check(api.submissions.size >= count) {
            "expected $count submission(s), got ${api.submissions}"
        }
    }

    @Test
    fun `the connections board reads with no game parameter — the deployed wire behaviour is unchanged`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel(GAME_KEY_CONNECTIONS)
            vm.load()
            assertTrue(vm.awaitSettled() is LeaderboardUiState.Loaded)
            // Connections keeps sending NO `game` query parameter (the server
            // defaults to connections) — the W4 change must not alter this wire.
            assertNull(api.leaderboardGames.last())
            // Nothing finished → nothing submitted.
            assertTrue(api.submissions.isEmpty())
        }

    @Test
    fun `the wordle board reads with the wordle game key`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel(GAME_KEY_WORDLE)
            vm.load()
            assertTrue(vm.awaitSettled() is LeaderboardUiState.Loaded)
            assertEquals(GAME_KEY_WORDLE, api.leaderboardGames.last())
            assertTrue(api.submissions.isEmpty())
        }

    @Test
    fun `the wordle board sends a finished saved result to the wordle board`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // Seed a finished Wordle game (won on the first guess, no hint) with a
            // real DB write; the VM part then runs under the test dispatcher.
            val puzzle = WordlePuzzle(
                date = melbourneToday,
                puzzleNumber = 2001,
                editor = "Sam",
                solution = "ZILCH",
                sourceId = 2383,
            )
            val won = WordleGameState(
                puzzle = puzzle,
                guesses = listOf("ZILCH"),
                currentGuess = "",
                guessesUsed = 1,
                solved = true,
                outcome = GameOutcome.Won,
                hintUsed = false,
            )
            repository.saveWordleGame(melbourneToday, won, elapsedMs = 95_400)

            val vm = viewModel(GAME_KEY_WORDLE)
            vm.load()
            assertTrue(vm.awaitSettled() is LeaderboardUiState.Loaded)
            assertEquals(GAME_KEY_WORDLE, api.leaderboardGames.last())

            awaitSubmissions(1)
            val (date, sent) = api.submissions.single()
            assertEquals(melbourneToday, date)
            assertEquals("player-alex-0001", sent.playerId)
            assertEquals("Alex", sent.name)
            assertEquals(GAME_KEY_WORDLE, sent.game) // lands on the Wordle board
            assertEquals(5, sent.stars) // 5 - 0 wrong - 0 hint
            assertTrue(sent.solved)
            assertEquals(95, sent.seconds)
        }

    @Test
    fun `without a player the board still loads but nothing is submitted`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel(GAME_KEY_WORDLE, player = { null })
            vm.load()
            assertTrue(vm.awaitSettled() is LeaderboardUiState.Loaded)
            assertEquals(GAME_KEY_WORDLE, api.leaderboardGames.last())
            assertTrue(api.submissions.isEmpty())
        }

    // ------------------------------------------------------------------
    // A4 / D40: the Sudoku board — one board, entries tagged by difficulty
    // ------------------------------------------------------------------

    @Test
    fun `the sudoku board reads with the sudoku game key on the current day`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel(GAME_KEY_SUDOKU)
            vm.load()
            assertTrue(vm.awaitSettled() is LeaderboardUiState.Loaded)
            // D40/D35: the read carries the sudoku key, and
            // /api/leaderboard/today only serves the current puzzle day.
            assertEquals(listOf<String?>(GAME_KEY_SUDOKU), api.leaderboardGames)
            assertEquals(listOf<String?>("player-alex-0001"), api.leaderboardPlayers)
            // Nothing finished → nothing submitted.
            assertTrue(api.submissions.isEmpty())
        }

    @Test
    fun `the sudoku board sends every finished difficulty's result on load`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // Seed two finished Sudoku games (easy + medium) through the real
            // engine, codec and Room. The board's load does not know which
            // difficulties were played — the repository's scan sends them,
            // each as its own entry on the one sudoku board (plan §0, S2).
            api.sudokuResponse = TestFixtures.sudoku()
            assertTrue(repository.loadTodaySudokuPuzzles() is SudokuPuzzlesLoad.Found)
            val day = TestFixtures.sudoku().toDomain()
            saveWon("easy", day.puzzles.getValue("easy"), 299_000)
            saveWon("medium", day.puzzles.getValue("medium"), 840_000)

            val vm = viewModel(GAME_KEY_SUDOKU)
            vm.load()
            assertTrue(vm.awaitSettled() is LeaderboardUiState.Loaded)
            assertEquals(GAME_KEY_SUDOKU, api.leaderboardGames.last())

            awaitSubmissions(2)
            assertEquals(2, api.submissions.size)
            api.submissions.forEach { (date, sent) ->
                assertEquals(melbourneToday, date) // current day only
                assertEquals(GAME_KEY_SUDOKU, sent.game)
                assertEquals("player-alex-0001", sent.playerId)
                assertEquals("Alex", sent.name)
                assertTrue(sent.solved)
            }
            val easy = api.submissions.first { it.second.difficulty == "easy" }.second
            val medium = api.submissions.first { it.second.difficulty == "medium" }.second
            assertEquals(5, easy.stars) // ≤10 min, no hints
            assertEquals(299, easy.seconds)
            assertEquals(3, medium.stars) // 14 min → band 3
            assertEquals(840, medium.seconds)
        }

    /** Solve a Sudoku puzzle with the real engine and save the finished row. */
    private suspend fun saveWon(difficulty: String, puzzle: SudokuPuzzle, elapsedMs: Long) {
        var now = 0L
        val engine = SudokuGame(puzzle) { now }
        engine.startClock()
        now += elapsedMs
        puzzle.givens.forEachIndexed { cell, digit ->
            if (digit == 0) {
                engine.select(cell)
                engine.enterDigit(puzzle.solution[cell])
            }
        }
        assertEquals(GameOutcome.Won, engine.state.outcome)
        repository.saveSudokuGame(melbourneToday, difficulty, engine.state)
    }

    private companion object {
        /**
         * Room query executor for tests: runs every query on the caller's
         * thread, so no Room background thread can outlive the test method and
         * race the teardown (test determinism).
         */
        val DIRECT_QUERY_EXECUTOR: Executor = Executor { it.run() }
    }
}