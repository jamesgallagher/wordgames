package io.github.jamesgallagher.wordgames.ui.hint

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.MainDispatcherRule
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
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
import java.io.File
import java.time.Instant
import java.util.concurrent.Executor

/**
 * Hint ViewModel against the real repository + real in-memory Room + real
 * file artwork cache + fake HTTP boundary + fixed clock (AGENTS.md D26:
 * repository, Room, codecs and the file cache are never mocked — only the HTTP
 * seam and the clock are fakes).
 *
 * Test determinism (Step 2a): runs under [MainDispatcherRule] — one
 * [kotlinx.coroutines.test.StandardTestDispatcher] for the whole test, every
 * body is a `runTest(rule.testDispatcher)` drained with `advanceUntilIdle()`
 * (no `Thread.sleep`, no deadline polling), ViewModels are created through the
 * rule's ViewModelStore, Room runs on a **direct query executor** and the
 * artwork cache on the test dispatcher — so no background thread can race the
 * teardown.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HintViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" =
    // 2026-12-09, matching the recorded hint fixture.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val melbourneToday = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository
    private lateinit var artworkDir: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        // A direct query executor: Room queries run on the caller's thread, so
        // no Room background thread can race the test teardown (test
        // determinism — the production database keeps its real executors).
        db = WordGamesDatabase.inMemory(
            context,
            queryExecutor = DIRECT_QUERY_EXECUTOR,
        )
        api = FakeWordGamesApi().apply {
            hintResponse = TestFixtures.hint()
            imageResponse = FakeWordGamesApi.imageBytes()
        }
        artworkDir = File(context.filesDir, "hint-artwork")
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
            // The artwork cache runs on the test dispatcher, so its file work
            // is drained by advanceUntilIdle() instead of a real IO thread.
            FileArtworkCache(context.filesDir, mainDispatcherRule.testDispatcher),
            clock,
        )
    }

    @After
    fun tearDown() {
        // Drain any viewModelScope work the test body queued but never ran
        // BEFORE the database closes — then close it and clean the artwork
        // directory. The rule's own finish drains again, clears the ViewModel
        // store and resets Main after this.
        mainDispatcherRule.advanceUntilIdle()
        db.close()
        artworkDir.deleteRecursively()
    }

    /** Unique store key per retrieval, so every call is a genuinely fresh ViewModel. */
    private var viewModelCount = 0

    /**
     * Creates a [HintViewModel] through the rule's ViewModelStore so the rule
     * can clear (cancel) it on finish. Each retrieval uses a unique key:
     * "process death" recreations within one test must be NEW ViewModels, not
     * the store's cached instance.
     */
    private fun viewModel(): HintViewModel {
        val key = "hint-view-model-${viewModelCount++}"
        return ViewModelProvider(
            mainDispatcherRule.store,
            HintViewModelFactory(repository),
        )[key, HintViewModel::class.java]
    }

    /** Drains the test scheduler, then returns the settled state (replaces the
     *  old deadline-polling wait). */
    private suspend fun HintViewModel.awaitSettled(): HintUiState {
        mainDispatcherRule.advanceUntilIdle()
        check(state.value !is HintUiState.Loading) { "ViewModel did not settle" }
        return state.value
    }

    private suspend fun HintViewModel.ready(): HintContentUi {
        val state = awaitSettled()
        check(state is HintUiState.Ready) { "expected Ready, got $state" }
        return state.content
    }

    /**
     * Drains the test scheduler so the ViewModel's async persist() lands, then
     * asserts the persisted reveal set (replaces the old polling wait).
     */
    private suspend fun TestScope.awaitRevealsSaved(date: String, expected: Set<Int>) {
        advanceUntilIdle()
        val saved = repository.loadHintReveals(date)
        assertEquals(expected, saved)
    }

    // ------------------------------------------------------------------
    // Loading: Melbourne date, artwork, cached indicator
    // ------------------------------------------------------------------

    @Test
    fun `today's hints load through the melbourne-date clock with artwork`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            val content = vm.ready()

            assertEquals(melbourneToday, content.date)
            // Exactly four rows in difficulty order (D5), words only (D9 — no
            // category titles anywhere in the hint UI state).
            assertEquals(listOf(0, 1, 2, 3), content.rows.map { it.colourIndex })
            assertEquals(listOf("GLANCE", null, "SCALES", "STRING"), content.rows.map { it.word })
            assertTrue(content.rows.all { !it.revealed && !it.notPublished })
            assertFalse(content.fromCache)
            // Artwork: bytes fetched and cached to a real file the UI can load.
            assertNotNull(content.artworkPath)
            assertTrue(File(content.artworkPath!!).isFile)
            assertEquals(1, api.hintCalls)
            assertEquals(1, api.imageCalls)
        }

    @Test
    fun `no hints yet (404) is a friendly not-found state, not an error`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.hintFailure = FakeWordGamesApi.httpError(404)
            val vm = viewModel()
            assertEquals(HintUiState.NoHint, vm.awaitSettled())
            // No artwork request when there are no hints at all.
            assertEquals(0, api.imageCalls)
        }

    @Test
    fun `error state and retry recover`() = runTest(mainDispatcherRule.testDispatcher) {
        api.hintFailure = FakeWordGamesApi.offline() // cold cache
        val vm = viewModel()
        val failed = vm.awaitSettled()
        check(failed is HintUiState.Error) { "expected Error, got $failed" }

        // Retry after the server comes back.
        api.hintFailure = null
        vm.load()
        val recovered = vm.ready()
        assertEquals(melbourneToday, recovered.date)
        assertEquals(4, recovered.rows.size)
    }

    @Test
    fun `offline with a warm hint cache is ready and shows the cached indicator`() =
        runTest(mainDispatcherRule.testDispatcher) {
            repository.loadTodayHint() // warm the cache
            repository.loadTodayArtwork()
            api.hintFailure = FakeWordGamesApi.offline()
            api.imageFailure = FakeWordGamesApi.offline()

            val vm = viewModel()
            val content = vm.ready()
            assertEquals(melbourneToday, content.date)
            assertTrue(content.fromCache) // offline-cached indicator
            assertNotNull(content.artworkPath) // artwork served from the file cache
            assertTrue(File(content.artworkPath!!).isFile)
        }

    @Test
    fun `missing artwork is a documented state — rows still load`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.imageFailure = FakeWordGamesApi.httpError(404)
            val vm = viewModel()
            val content = vm.ready()
            assertNull(content.artworkPath) // UI shows the "Artwork unavailable" placeholder
            assertEquals(4, content.rows.size)
            // Hints themselves are not affected by the missing artwork.
            assertFalse(content.fromCache)
        }

    // ------------------------------------------------------------------
    // Reveal behaviour (D9 / §5b)
    // ------------------------------------------------------------------

    @Test
    fun `tapping a colour row reveals that colour's word — no penalty, no gating`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            vm.ready()

            // Every row is revealable, in any order, repeatedly (all 4, no gating).
            vm.onRevealTap(2) // blue
            var rows = vm.ready().rows
            assertTrue(rows[2].revealed)
            assertEquals("SCALES", rows[2].word)
            assertFalse(rows[0].revealed) // other rows unchanged
            assertFalse(rows[1].revealed)
            assertFalse(rows[3].revealed)

            vm.onRevealTap(0)
            vm.onRevealTap(3)
            rows = vm.ready().rows
            assertTrue(rows[0].revealed)
            assertTrue(rows[3].revealed)
            // Re-tapping a revealed row keeps it revealed (one-way reveal).
            vm.onRevealTap(0)
            assertTrue(vm.ready().rows[0].revealed)
        }

    @Test
    fun `a null word row shows the not-published-yet state and persists nothing`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            vm.ready()

            // Colour 1 (green) has word == null in the fixture.
            vm.onRevealTap(1)
            val rows = vm.ready().rows
            assertTrue(rows[1].notPublished)
            assertFalse(rows[1].revealed) // nothing was revealed — nothing persisted
            // Other rows are unaffected.
            assertFalse(rows[0].notPublished)

            // The transient flag is not persisted: a fresh ViewModel starts clean.
            awaitRevealsSaved(melbourneToday, emptySet())
            val fresh = viewModel().ready()
            assertFalse(fresh.rows[1].notPublished)
            assertFalse(fresh.rows[1].revealed)
        }

    /**
     * Process-death equivalent for reveals (D30 mechanism): reveal through
     * one ViewModel, tear it down, construct a NEW ViewModel from the same
     * container/repository — previously revealed words must be restored.
     * Real Room, no mocks.
     */
    @Test
    fun `reveals persist across ViewModel recreation on the same date`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            vm1.ready()
            // Reveal one at a time and let each persist() land, so the stored
            // set is deterministic regardless of Room executor ordering.
            vm1.onRevealTap(0) // GLANCE
            awaitRevealsSaved(melbourneToday, setOf(0))
            vm1.onRevealTap(2) // SCALES
            awaitRevealsSaved(melbourneToday, setOf(0, 2))

            // Tear the first ViewModel down (process death) and rebuild from the
            // same repository/Room — the reveals must come back.
            val vm2 = viewModel()
            val rows = vm2.ready().rows
            assertTrue(rows[0].revealed)
            assertTrue(rows[2].revealed)
            assertFalse(rows[1].revealed)
            assertFalse(rows[3].revealed)
        }

    // ------------------------------------------------------------------
    // Rule-6 robustness card (Part 1): unexpected non-cancellation
    // exceptions end in a terminal Error state — never stranded Loading.
    // ------------------------------------------------------------------

    /**
     * Class test: a malformed hint payload makes the **real** kotlinx parser
     * throw the genuine SerializationException the production Retrofit
     * converter would raise (AGENTS.md D26 — the parser runs for real; only
     * the HTTP boundary is faked). The screen must publish its terminal
     * Error state, never strand at Loading.
     */
    @Test
    fun `malformed hint payload ends in a terminal error state`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.hintFailure = TestFixtures.malformedPayloadFailure<HintResponse>(
                "hint-malformed.json",
            )
            val vm = viewModel()
            val state = vm.awaitSettled()
            check(state is HintUiState.Error) {
                "expected Error (malformed payload), got $state"
            }
        }

    @Test
    fun `a generic runtime failure at the HTTP boundary also ends in a terminal error`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.hintFailure = RuntimeException("boom")
            val vm = viewModel()
            val state = vm.awaitSettled()
            check(state is HintUiState.Error) { "expected Error, got $state" }
            assertEquals("boom", (state as HintUiState.Error).message)
        }

    /**
     * Cancellation must ALWAYS propagate: when the load coroutine is
     * cancelled at its suspension point (here: the HTTP boundary throws the
     * CancellationException a cancelled job produces), no Error state is
     * published and nothing crashes — the screen simply stays Loading.
     */
    @Test
    fun `cancellation at the HTTP boundary leaves no error state and does not crash`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.hintFailure = CancellationException("scope cancelled")
            val vm = viewModel()
            // Let the load coroutine run to completion (as cancelled).
            advanceUntilIdle()
            check(vm.state.value is HintUiState.Loading) {
                "expected Loading (cancelled load, no error), got ${vm.state.value}"
            }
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