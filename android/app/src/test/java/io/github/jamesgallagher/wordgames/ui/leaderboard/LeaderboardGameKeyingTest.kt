package io.github.jamesgallagher.wordgames.ui.leaderboard

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_STRANDS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.WordlePuzzle
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.StrandsGame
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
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
 * B1 review fix — **class test** for "a shared ViewModel retrieved via the
 * Activity-scoped `viewModel()` without a per-game store key".
 *
 * One [androidx.activity.ComponentActivity] hosts every screen, so every
 * `viewModel()` call shares the Activity's single [ViewModelStore]; with a null
 * key the store slot is fixed to the VM's class name and the factory runs only
 * on FIRST creation. The leaderboard is the only ViewModel shared across games,
 * so without [leaderboardViewModelKey] whichever leaderboard opened first would
 * fix `gameKey` process-wide — after the Connections leaderboard, the Wordle
 * leaderboard would serve the Connections board (and an unsent Wordle result
 * would stay unsent).
 *
 * These tests reproduce MainActivity's EXACT retrieval mechanism (a
 * [ViewModelProvider] over a single shared [ViewModelStore] — here the
 * [MainDispatcherRule]'s store, which plays the Activity's store — keyed by
 * [leaderboardViewModelKey], with the per-game factory) and assert the real
 * per-game behaviour. **They fail if the per-game keying regresses**: with a
 * shared slot the second retrieval returns the FIRST game's ViewModel, so the
 * distinctness, board-selection and submission assertions below all break.
 * Real ViewModel/ViewModelProvider/VM machinery + real repository + real Room;
 * only the HTTP boundary and the clock are fakes (AGENTS.md D26).
 *
 * Test determinism (Step 2a): runs under [MainDispatcherRule] — one
 * [kotlinx.coroutines.test.StandardTestDispatcher] for the whole test, every
 * body is a `runTest(rule.testDispatcher)` drained with `advanceUntilIdle()`
 * (no `Thread.sleep`, no deadline polling) and Room runs on a **direct query
 * executor** — so no background thread can race the teardown. The rule's
 * [ViewModelStore] IS the shared store the per-game keying proof runs over.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LeaderboardGameKeyingTest {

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

    /**
     * Retrieve the leaderboard ViewModel for [gameKey] from a shared [store],
     * using the SAME mechanism MainActivity uses: a ViewModelProvider over the
     * store with the per-game factory, keyed by [leaderboardViewModelKey].
     */
    private fun ViewModelStore.leaderboardFor(gameKey: String): LeaderboardViewModel =
        ViewModelProvider(
            this,
            LeaderboardViewModelFactory(repository, { alex }, gameKey),
        )[leaderboardViewModelKey(gameKey), LeaderboardViewModel::class.java]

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
    fun `the two game leaderboards retrieved from one shared store are distinct ViewModels`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // A single shared store — the Activity's one ViewModelStore (here
            // the rule's store, which the rule clears on finish).
            val connections = mainDispatcherRule.store.leaderboardFor(GAME_KEY_CONNECTIONS)
            val wordle = mainDispatcherRule.store.leaderboardFor(GAME_KEY_WORDLE)

            // The per-game keying must yield genuinely distinct ViewModels, not one
            // shared instance. (Under the bug — a shared class-name slot — the second
            // retrieval returns the FIRST game's ViewModel and this fails.)
            assertNotSame("each game needs its own leaderboard ViewModel", connections, wordle)
            // The store keys themselves must differ per game (the slot contract).
            assertNotEquals(
                leaderboardViewModelKey(GAME_KEY_CONNECTIONS),
                leaderboardViewModelKey(GAME_KEY_WORDLE),
            )
        }

    @Test
    fun `the wordle leaderboard still serves the wordle board after the connections one`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // The reviewer's exact bug scenario: Connections opens first, then Wordle.
            val connections = mainDispatcherRule.store.leaderboardFor(GAME_KEY_CONNECTIONS)
            connections.load()
            assertTrue(connections.awaitSettled() is LeaderboardUiState.Loaded)

            val wordle = mainDispatcherRule.store.leaderboardFor(GAME_KEY_WORDLE)
            wordle.load()
            assertTrue(wordle.awaitSettled() is LeaderboardUiState.Loaded)

            // Connections read carries NO game parameter (deployed wire); the Wordle
            // read carries "wordle". Under the bug the Wordle VM would be the
            // Connections one → both reads null → this fails.
            assertEquals(listOf<String?>(null, GAME_KEY_WORDLE), api.leaderboardGames)
        }

    @Test
    fun `each game's leaderboard submits its own finished result`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // Seed a finished Wordle game (won on the first guess, no hint). No
            // Connections game is seeded, so only the Wordle board has a result to send.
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

            val connections = mainDispatcherRule.store.leaderboardFor(GAME_KEY_CONNECTIONS)
            connections.load()
            connections.awaitSettled()

            val wordle = mainDispatcherRule.store.leaderboardFor(GAME_KEY_WORDLE)
            wordle.load()
            wordle.awaitSettled()

            // The Wordle result is sent exactly once, on the Wordle board; the
            // Connections VM (no saved Connections game) sends nothing. Under the bug
            // the single shared VM (Connections factory) would send nothing → fails.
            awaitSubmissions(1)
            val (date, sent) = api.submissions.single()
            assertEquals(melbourneToday, date)
            assertEquals(GAME_KEY_WORDLE, sent.game)
            assertEquals(5, sent.stars) // 5 - 0 wrong - 0 hint
            assertTrue(sent.solved)
            assertEquals(95, sent.seconds)
        }

    // ------------------------------------------------------------------
    // T5 / D40: the Strands board is keyed like every other game's board
    // ------------------------------------------------------------------

    @Test
    fun `the strands leaderboard key is distinct and per-game`() =
        runTest(mainDispatcherRule.testDispatcher) {
            assertEquals("leaderboard-strands", leaderboardViewModelKey(GAME_KEY_STRANDS))
            assertEquals(
                listOf("leaderboard-connections", "leaderboard-wordle", "leaderboard-strands"),
                listOf(GAME_KEY_CONNECTIONS, GAME_KEY_WORDLE, GAME_KEY_STRANDS)
                    .map(::leaderboardViewModelKey),
            )
            val strands = mainDispatcherRule.store.leaderboardFor(GAME_KEY_STRANDS)
            val wordle = mainDispatcherRule.store.leaderboardFor(GAME_KEY_WORDLE)
            assertNotSame("each game needs its own leaderboard ViewModel", strands, wordle)
        }

    // ------------------------------------------------------------------
    // A4 / D40: the Sudoku board is keyed like every other game's board —
    // ONE sudoku board, retrieved from the Activity's shared store without
    // ever fixing another game's gameKey process-wide.
    // ------------------------------------------------------------------

    @Test
    fun `the sudoku leaderboard key is distinct and per-game`() =
        runTest(mainDispatcherRule.testDispatcher) {
            assertEquals("leaderboard-sudoku", leaderboardViewModelKey(GAME_KEY_SUDOKU))
            val sudoku = mainDispatcherRule.store.leaderboardFor(GAME_KEY_SUDOKU)
            val strands = mainDispatcherRule.store.leaderboardFor(GAME_KEY_STRANDS)
            assertNotSame("each game needs its own leaderboard ViewModel", sudoku, strands)
            // The sudoku VM's factory carries the sudoku key, so its load reads
            // the sudoku board (the read itself is proven in
            // LeaderboardViewModelTest).
            sudoku.load()
            assertTrue(sudoku.awaitSettled() is LeaderboardUiState.Loaded)
            assertEquals(GAME_KEY_SUDOKU, api.leaderboardGames.last())
        }

    @Test
    fun `the strands leaderboard reads the current day's strands board`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val strands = mainDispatcherRule.store.leaderboardFor(GAME_KEY_STRANDS)
            strands.load()
            assertTrue(strands.awaitSettled() is LeaderboardUiState.Loaded)
            // D40/D35: the read carries the strands key; the server's
            // /api/leaderboard/today endpoint only serves the current day.
            assertEquals(listOf<String?>(GAME_KEY_STRANDS), api.leaderboardGames)
            assertEquals(listOf<String?>("player-alex-0001"), api.leaderboardPlayers)
        }

    @Test
    fun `the strands leaderboard sends its own finished result on the strands board`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // Warm the strands puzzle cache the submit branch reads to rebuild
            // the engine, then save a REAL won game through the real codec.
            api.strandsPuzzleResponse = TestFixtures.strands()
            repository.loadTodayStrandsPuzzle()
            val puzzle = TestFixtures.strands().toDomain()
            val engine = StrandsGame(puzzle)
            puzzle.answers.forEach { answer ->
                answer.cells.forEach { engine.dragTo(it) }
                engine.release()
            }
            assertEquals(GameOutcome.Won, engine.state.outcome)
            repository.saveStrandsGame(melbourneToday, engine.state, elapsedMs = 95_400)

            val strands = mainDispatcherRule.store.leaderboardFor(GAME_KEY_STRANDS)
            strands.load()
            strands.awaitSettled()
            awaitSubmissions(1)
            val (date, sent) = api.submissions.single()
            assertEquals(melbourneToday, date) // current day only
            assertEquals(GAME_KEY_STRANDS, sent.game)
            assertEquals(5, sent.stars)
            assertTrue(sent.solved)
            assertEquals(95, sent.seconds)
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