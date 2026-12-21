package io.github.jamesgallagher.wordgames.ui.menu

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.remote.dto.GamesResponse
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.MainDispatcherRule
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * Menu ViewModel against the real repository + real Room + fake HTTP boundary
 * (AGENTS.md D26: ViewModels and the repository are never mocked).
 *
 * Test determinism (Step 2b): runs under [MainDispatcherRule] — one
 * [kotlinx.coroutines.test.StandardTestDispatcher] for the whole test, every
 * body is a `runTest(rule.testDispatcher)` drained with `advanceUntilIdle()`
 * (no `Thread.sleep`, no deadline polling), ViewModels are created through the
 * rule's ViewModelStore and Room runs on a **direct query executor** — so no
 * background thread can race the teardown.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class GameMenuViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    @Before
    fun setUp() {
        // A direct query executor: Room queries run on the caller's thread, so
        // no Room background thread can race the test teardown (test
        // determinism — the production database keeps its real executors).
        db = WordGamesDatabase.inMemory(
            ApplicationProvider.getApplicationContext(),
            queryExecutor = DIRECT_QUERY_EXECUTOR,
        )
        api = FakeWordGamesApi().apply { gamesResponse = TestFixtures.games() }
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
     * Creates a [GameMenuViewModel] through the rule's ViewModelStore so the
     * rule can clear (cancel) it on finish. Each retrieval uses a unique key.
     */
    private fun viewModel(): GameMenuViewModel {
        val key = "game-menu-view-model-${viewModelCount++}"
        return ViewModelProvider(
            mainDispatcherRule.store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    GameMenuViewModel(repository) as T
            },
        )[key, GameMenuViewModel::class.java]
    }

    /** Drains the test scheduler, then returns the settled state (replaces the
     *  old deadline-polling wait). */
    private suspend fun GameMenuViewModel.awaitSettled(): GameMenuUiState {
        mainDispatcherRule.advanceUntilIdle()
        check(!state.value.loading && !state.value.refreshing) {
            "ViewModel did not settle"
        }
        return state.value
    }

    @Test
    fun `success renders the server list — three games prove the server-driven registry`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            val state = vm.awaitSettled()
            assertFalse(state.loading)
            assertNull(state.errorMessage)
            assertFalse(state.fromCache)
            // Whatever list the server returns is what the menu renders (D13):
            // connections, wordle (unavailable) and the unknown key "strands".
            assertEquals(
                listOf("connections", "wordle", "strands"),
                state.games.map { it.key },
            )
        }

    @Test
    fun `unavailable games are flagged for the disabled row`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            val state = vm.awaitSettled()
            // GameMenuScreen renders available=false rows as disabled "coming soon".
            assertFalse(state.games.first { it.key == "wordle" }.available)
            assertTrue(state.games.first { it.key == "connections" }.available)
            assertTrue(state.games.first { it.key == "strands" }.available)
        }

    @Test
    fun `error state and retry recover`() = runTest(mainDispatcherRule.testDispatcher) {
        api.gamesFailure = FakeWordGamesApi.offline()
        val vm = viewModel()
        val failed = vm.awaitSettled()
        assertNotNull(failed.errorMessage)
        assertTrue(failed.games.isEmpty())
        assertFalse(failed.fromCache)

        // Retry after the server comes back.
        api.gamesFailure = null
        api.gamesResponse = TestFixtures.games()
        vm.refresh()
        val recovered = vm.awaitSettled()
        assertNull(recovered.errorMessage)
        assertFalse(recovered.refreshing)
        assertEquals(3, recovered.games.size)
    }

    @Test
    fun `offline indicator state when serving the cached registry`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // Warm the cache through the real repository first.
            repository.loadGames()

            // Now the network drops: the menu must serve cache + flag offline.
            api.gamesFailure = FakeWordGamesApi.offline()
            val vm = viewModel()
            val state = vm.awaitSettled()

            assertTrue(state.fromCache)
            assertFalse(state.loading)
            assertNull(state.errorMessage)
            assertEquals(3, state.games.size)
        }

    // ------------------------------------------------------------------
    // Rule-6 robustness card (Part 1): unexpected non-cancellation
    // exceptions end in a terminal error state — never stranded Loading.
    // ------------------------------------------------------------------

    /**
     * Class test: a malformed registry payload makes the **real** kotlinx
     * parser throw the genuine SerializationException the production Retrofit
     * converter would raise (AGENTS.md D26 — the parser runs for real; only
     * the HTTP boundary is faked). The menu must publish its terminal error
     * state, never strand at Loading.
     */
    @Test
    fun `malformed registry payload ends in a terminal error state`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.gamesFailure = TestFixtures.malformedPayloadFailure<GamesResponse>(
                "games-malformed.json",
            )
            val vm = viewModel()
            val state = vm.awaitSettled()
            assertFalse(state.loading)
            assertNotNull(state.errorMessage)
            assertTrue(state.games.isEmpty())
        }

    @Test
    fun `refresh also ends in a terminal error on an unexpected exception`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.gamesFailure = TestFixtures.malformedPayloadFailure<GamesResponse>(
                "games-malformed.json",
            )
            val vm = viewModel()
            vm.awaitSettled() // initial load reaches the terminal error state

            vm.refresh()
            val state = vm.awaitSettled()
            assertFalse(state.refreshing)
            assertNotNull(state.errorMessage)
        }

    @Test
    fun `a generic runtime failure at the HTTP boundary also ends in a terminal error`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.gamesFailure = RuntimeException("boom")
            val vm = viewModel()
            val state = vm.awaitSettled()
            assertFalse(state.loading)
            assertEquals("boom", state.errorMessage)
        }

    /**
     * Cancellation must ALWAYS propagate: when the load coroutine is
     * cancelled at its suspension point (here: the HTTP boundary throws the
     * CancellationException a cancelled job produces), no error state is
     * published and nothing crashes — the screen simply stays Loading.
     */
    @Test
    fun `cancellation at the HTTP boundary leaves no error state and does not crash`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.gamesFailure = CancellationException("scope cancelled")
            val vm = viewModel()
            // Let the load coroutine run to completion (as cancelled).
            advanceUntilIdle()
            val state = vm.state.value
            assertTrue(state.loading) // still Loading — no terminal error published
            assertNull(state.errorMessage)
            assertTrue(state.games.isEmpty())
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