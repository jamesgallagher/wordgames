package io.github.jamesgallagher.wordgames.ui.hint

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.TrailsHintEntryResponse
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.MainDispatcherRule
import io.github.jamesgallagher.wordgames.testing.TestFixtures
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
import java.io.File
import java.time.Instant
import java.util.concurrent.Executor

/**
 * T5 Trails hint ViewModel against the real repository + real in-memory Room +
 * real file artwork cache + fake HTTP boundary + fixed clock (AGENTS.md D26:
 * only the HTTP seam and the clock are fakes). Mirrors [WordleHintViewModelTest].
 *
 * Determinism (D41): [MainDispatcherRule] owns Dispatchers.Main and the
 * ViewModelStore; every body is `runTest(rule.testDispatcher)` drained with
 * `advanceUntilIdle()` — no sleeping, no polling.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TrailsHintViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val melbourneToday = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = WordGamesDatabase.inMemory(context, queryExecutor = DIRECT_QUERY_EXECUTOR)
        api = FakeWordGamesApi().apply {
            trailsHintResponse = TestFixtures.trailsHintNyt()
            trailsImageResponse = FakeWordGamesApi.imageBytes()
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
            db.trailsPuzzleDao(),
            db.trailsHintDao(),
            db.trailsGameStateDao(),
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
        mainDispatcherRule.advanceUntilIdle()
        db.close()
    }

    private var viewModelCount = 0

    /** A fresh ViewModel per retrieval = a fresh hint-screen open. */
    private fun viewModel(): TrailsHintViewModel {
        val key = "trails-hint-view-model-${viewModelCount++}"
        return ViewModelProvider(
            mainDispatcherRule.store,
            TrailsHintViewModelFactory(repository),
        )[key, TrailsHintViewModel::class.java]
    }

    private suspend fun TrailsHintViewModel.awaitSettled(): TrailsHintUiState {
        mainDispatcherRule.advanceUntilIdle()
        check(state.value !is TrailsHintUiState.Loading) { "ViewModel did not settle" }
        return state.value
    }

    private suspend fun TrailsHintViewModel.ready(): TrailsHintContentUi {
        val state = awaitSettled()
        check(state is TrailsHintUiState.Ready) { "expected Ready, got $state" }
        return state.content
    }

    // ------------------------------------------------------------------
    // The four derived rows (D43, gentle → strong)
    // ------------------------------------------------------------------

    @Test
    fun `the four derived rows load in the server's gentle to strong order`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val content = viewModel().ready()
            assertEquals(melbourneToday, content.date)
            assertEquals(
                listOf("Word count", "Word lengths", "First letters", "Crossing word"),
                content.rows.map { it.label },
            )
            assertEquals(
                listOf(
                    "6 theme words plus the crossing word",
                    "5, 6, 6, 6, 7, 8",
                    "C, D, P, S, S, U",
                    "WET WEATHER",
                ),
                content.rows.map { it.answer },
            )
            assertTrue(content.rows.none { it.revealed })
            assertEquals(1, api.trailsHintCalls)
        }

    @Test
    fun `a generated fallback day's own rows also render verbatim`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // No "The theme" row on NYT days, but a fallback day still ships
            // four rows of its own — the UI assumes neither label nor count.
            api.trailsHintResponse = TestFixtures.trailsHint()
            val content = viewModel().ready()
            assertEquals(
                listOf("The theme", "Crossing word", "Word lengths", "First letters"),
                content.rows.map { it.label },
            )
        }

    @Test
    fun `a variable-length hint list is handled without assuming four rows`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.trailsHintResponse = TestFixtures.trailsHintNyt().copy(
                hints = listOf(
                    TrailsHintEntryResponse("Word count", "2 theme words plus the crossing word"),
                    TrailsHintEntryResponse("Crossing word", "WET WEATHER"),
                ),
            )
            val content = viewModel().ready()
            assertEquals(2, content.rows.size)
            assertEquals(listOf("Word count", "Crossing word"), content.rows.map { it.label })
        }

    @Test
    fun `tapping a row reveals only that row and is one-way`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            vm.ready()
            vm.onRowRevealTap(2)
            val rows = (vm.state.value as TrailsHintUiState.Ready).content.rows
            assertEquals(listOf(false, false, true, false), rows.map { it.revealed })
            vm.onRowRevealTap(2) // re-tap keeps it
            vm.onRowRevealTap(0)
            val after = (vm.state.value as TrailsHintUiState.Ready).content.rows
            assertEquals(listOf(true, false, true, false), after.map { it.revealed })
            assertEquals("C, D, P, S, S, U", after[2].answer)
        }

    @Test
    fun `the row TalkBack description changes on reveal`() {
        assertEquals(
            "Hint: Word lengths. Tap to reveal the answer",
            trailsHintRowDescription("Word lengths", "5, 6, 6", false),
        )
        assertEquals(
            "Hint: Word lengths. Answer: 5, 6, 6",
            trailsHintRowDescription("Word lengths", "5, 6, 6", true),
        )
    }

    // ------------------------------------------------------------------
    // Sidekick artwork (T2-N1 / D43): lazy fetch + graceful degradation
    // ------------------------------------------------------------------

    @Test
    fun `opening the screen with a found image url lazily fetches and caches the artwork`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val content = viewModel().ready()
            assertTrue(content.showArtworkBlock)
            assertNotNull(content.artworkPath)
            assertTrue(File(content.artworkPath!!).isFile)
            assertEquals("hint-trails-$melbourneToday.jpg", File(content.artworkPath!!).name)
            assertFalse(content.fromCache)
            assertEquals(1, api.trailsImageCalls) // exactly one fetch on open
            // Revealing rows never re-fetches the artwork (lazy, once per open).
            val vm = viewModel()
            vm.ready()
            vm.onRowRevealTap(0)
            assertEquals(2, api.trailsImageCalls) // the second open, not the tap
        }

    @Test
    fun `a null artwork url hides the block entirely and makes no request`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // Missing Sidekick article / generated fallback day (D43).
            api.trailsHintResponse = TestFixtures.trailsHintNyt().copy(imageUrl = null)
            val content = viewModel().ready()
            assertFalse(content.showArtworkBlock)
            assertNull(content.artworkPath)
            assertEquals(0, api.trailsImageCalls)
            assertEquals(4, content.rows.size) // hints themselves unaffected
        }

    @Test
    fun `an advertised artwork that 404s degrades to the shared placeholder`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.trailsImageFailure = FakeWordGamesApi.httpError(404)
            val content = viewModel().ready()
            assertTrue(content.showArtworkBlock)
            assertNull(content.artworkPath) // ArtworkSection shows "Artwork unavailable"
            assertEquals(4, content.rows.size)
        }

    @Test
    fun `an artwork fetch failure with a cached file serves it offline`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val first = viewModel().ready()
            assertNotNull(first.artworkPath)
            api.trailsImageFailure = FakeWordGamesApi.offline()
            api.trailsHintFailure = FakeWordGamesApi.offline()

            val content = viewModel().ready()
            assertTrue(content.fromCache)
            assertTrue(content.showArtworkBlock)
            assertEquals(first.artworkPath, content.artworkPath)
        }

    @Test
    fun `an artwork fetch failure with a cold cache still shows the rows`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.trailsImageFailure = FakeWordGamesApi.offline()
            val content = viewModel().ready()
            assertTrue(content.showArtworkBlock)
            assertNull(content.artworkPath)
            assertEquals(4, content.rows.size)
        }

    // ------------------------------------------------------------------
    // Screen phases + load guard
    // ------------------------------------------------------------------

    @Test
    fun `no hints yet (404) is a friendly not-found state, not an error`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.trailsHintFailure = FakeWordGamesApi.httpError(404)
            assertEquals(TrailsHintUiState.NoHint, viewModel().awaitSettled())
        }

    @Test
    fun `a failed hint load is an error state and retry recovers`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.trailsHintFailure = FakeWordGamesApi.offline()
            val vm = viewModel()
            val failed = vm.awaitSettled()
            check(failed is TrailsHintUiState.Error) { "expected Error, got $failed" }

            api.trailsHintFailure = null
            vm.load()
            advanceUntilIdle()
            assertEquals(4, (vm.state.value as TrailsHintUiState.Ready).content.rows.size)
        }

    @Test
    fun `an unexpected load exception ends in the terminal error state`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.trailsHintFailure = IllegalStateException("malformed payload")
            val state = viewModel().awaitSettled()
            check(state is TrailsHintUiState.Error) { "expected Error, got $state" }
            assertEquals("malformed payload", state.message)
        }

    private companion object {
        val DIRECT_QUERY_EXECUTOR = Executor { it.run() }
    }
}
