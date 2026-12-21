package io.github.jamesgallagher.wordgames.ui.hint

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.WordleHintEntryResponse
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.MainDispatcherRule
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.ui.game.WordleGameUiState
import io.github.jamesgallagher.wordgames.ui.game.WordleUiState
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
 * Wordle hint ViewModel against the real repository + real in-memory Room +
 * real file artwork cache + fake HTTP boundary + fixed clock (AGENTS.md D26:
 * repository, Room, codecs and the file cache are never mocked — only the HTTP
 * seam and the clock are fakes). Mirrors [HintViewModelTest]'s structure.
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
class WordleHintViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09,
    // matching the recorded Wordle hint fixture.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val melbourneToday = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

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
            wordleHintResponse = TestFixtures.wordleHint()
            wordleImageResponse = FakeWordGamesApi.imageBytes()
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
            // The artwork cache runs on the test dispatcher, so its file work
            // is drained by advanceUntilIdle() instead of a real IO thread.
            FileArtworkCache(context.filesDir, mainDispatcherRule.testDispatcher),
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
     * Creates a [WordleHintViewModel] through the rule's ViewModelStore so the
     * rule can clear (cancel) it on finish. Each retrieval uses a unique key:
     * "process death" recreations within one test must be NEW ViewModels, not
     * the store's cached instance.
     */
    private fun viewModel(): WordleHintViewModel {
        val key = "wordle-hint-view-model-${viewModelCount++}"
        return ViewModelProvider(
            mainDispatcherRule.store,
            WordleHintViewModelFactory(repository),
        )[key, WordleHintViewModel::class.java]
    }

    /** Drains the test scheduler, then returns the settled state (replaces the
     *  old deadline-polling wait). */
    private suspend fun WordleHintViewModel.awaitSettled(): WordleHintUiState {
        mainDispatcherRule.advanceUntilIdle()
        check(state.value !is WordleHintUiState.Loading) { "ViewModel did not settle" }
        return state.value
    }

    private suspend fun WordleHintViewModel.ready(): WordleHintContentUi {
        val state = awaitSettled()
        check(state is WordleHintUiState.Ready) { "expected Ready, got $state" }
        return state.content
    }

    // ------------------------------------------------------------------
    // Loading: Melbourne date, artwork, cached indicator
    // ------------------------------------------------------------------

    @Test
    fun `today's wordle hints load with clues in document order and the spoiler`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val content = viewModel().ready()
            assertEquals(melbourneToday, content.date)
            // Variable-length clue/answer pairs, in the review's document order.
            assertEquals(2, content.entries.size)
            assertEquals("Give me a consonant", content.entries[0].clue)
            assertEquals("C", content.entries[0].answer)
            assertEquals("Give me a vowel", content.entries[1].clue)
            assertEquals("I", content.entries[1].answer)
            assertTrue(content.entries.none { it.revealed })
            // The spoiler maps too.
            assertEquals("ZILCH", content.spoiler.word)
            assertEquals("Today's word is ZILCH, nothing or zero.", content.spoiler.text)
            assertFalse(content.spoiler.revealed)
            // Artwork: the payload advertises a URL → the block shows + bytes cached.
            assertTrue(content.showArtworkBlock)
            assertNotNull(content.artworkPath)
            assertTrue(File(content.artworkPath!!).isFile)
            assertFalse(content.fromCache)
            assertEquals(1, api.wordleHintCalls)
            assertEquals(1, api.wordleImageCalls)
        }

    @Test
    fun `a variable-length hint list is handled — any number of entries`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // The server returns any number of clue/answer pairs; the UI never
            // assumes a fixed count.
            api.wordleHintResponse = TestFixtures.wordleHint().copy(
                hints = listOf(
                    WordleHintEntryResponse(clue = "First", answer = "A"),
                    WordleHintEntryResponse(clue = "Second", answer = "B"),
                    WordleHintEntryResponse(clue = "Third", answer = "C"),
                ),
            )
            val content = viewModel().ready()
            assertEquals(3, content.entries.size)
            assertEquals(listOf("A", "B", "C"), content.entries.map { it.answer })
        }

    @Test
    fun `a null artwork url hides the block entirely and makes no request`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // The Wordle contract: imageUrl == null → hide the artwork block, no
            // placeholder, and no artwork request at all.
            api.wordleHintResponse = TestFixtures.wordleHint().copy(imageUrl = null)
            val content = viewModel().ready()
            assertFalse(content.showArtworkBlock)
            assertNull(content.artworkPath)
            assertEquals(0, api.wordleImageCalls) // no request made
            // Hints themselves are unaffected.
            assertEquals(2, content.entries.size)
        }

    @Test
    fun `no hints yet (404) is a friendly not-found state, not an error`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.wordleHintFailure = FakeWordGamesApi.httpError(404)
            assertEquals(WordleHintUiState.NoHint, viewModel().awaitSettled())
            // No artwork request when there are no hints at all.
            assertEquals(0, api.wordleImageCalls)
        }

    @Test
    fun `error state and retry recover`() = runTest(mainDispatcherRule.testDispatcher) {
        api.wordleHintFailure = FakeWordGamesApi.offline() // cold cache
        val vm = viewModel()
        val failed = vm.awaitSettled()
        check(failed is WordleHintUiState.Error) { "expected Error, got $failed" }

        // Retry after the server comes back (same ViewModel, mirroring
        // HintViewModelTest).
        api.wordleHintFailure = null
        vm.load()
        val recovered = vm.ready()
        assertEquals(melbourneToday, recovered.date)
    }

    @Test
    fun `offline with a warm hint cache is ready and shows the cached indicator`() =
        runTest(mainDispatcherRule.testDispatcher) {
            repository.loadTodayWordleHint() // warm the cache
            repository.loadTodayWordleArtwork()
            api.wordleHintFailure = FakeWordGamesApi.offline()
            api.wordleImageFailure = FakeWordGamesApi.offline()

            val content = viewModel().ready()
            assertEquals(melbourneToday, content.date)
            assertTrue(content.fromCache) // offline-cached indicator
            assertTrue(content.showArtworkBlock) // the URL is still advertised
            assertNotNull(content.artworkPath) // artwork served from the file cache
            assertTrue(File(content.artworkPath!!).isFile)
        }

    @Test
    fun `missing artwork with a url present leaves a null path — the placeholder shows`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // The payload advertises a URL but the fetch 404s: the block still
            // shows (showArtworkBlock true) with a null path → the shared
            // ArtworkSection's documented "Artwork unavailable" placeholder.
            api.wordleImageFailure = FakeWordGamesApi.httpError(404)
            val content = viewModel().ready()
            assertTrue(content.showArtworkBlock)
            assertNull(content.artworkPath)
            assertEquals(2, content.entries.size) // hints unaffected
        }

    // ------------------------------------------------------------------
    // Reveal behaviour (confirmed decision: tap-to-reveal + gated spoiler)
    // ------------------------------------------------------------------

    @Test
    fun `tapping a clue card reveals that card's answer — one-way, no penalty, no gating`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            vm.ready()

            vm.onEntryRevealTap(0)
            var entries = vm.ready().entries
            assertTrue(entries[0].revealed)
            assertFalse(entries[1].revealed) // other cards unchanged

            vm.onEntryRevealTap(1)
            entries = vm.ready().entries
            assertTrue(entries[1].revealed)

            // Re-tapping a revealed card keeps it revealed (one-way).
            vm.onEntryRevealTap(0)
            assertTrue(vm.ready().entries[0].revealed)
        }

    @Test
    fun `the spoiler is gated — tapping reveals the word and definition, one-way`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            vm.ready()
            assertFalse(vm.ready().spoiler.revealed)

            vm.onSpoilerRevealTap()
            assertTrue(vm.ready().spoiler.revealed)
            // Re-tapping keeps it revealed (one-way).
            vm.onSpoilerRevealTap()
            assertTrue(vm.ready().spoiler.revealed)
        }

    @Test
    fun `reveals are transient in v1 — a fresh ViewModel starts unrevealed`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            vm1.ready()
            vm1.onEntryRevealTap(0)
            vm1.onSpoilerRevealTap()
            assertTrue(vm1.ready().entries[0].revealed)
            assertTrue(vm1.ready().spoiler.revealed)

            // The confirmed v1 choice: reveals are NOT persisted (the W2
            // wordle_hint_reveals table is left unwired). A fresh ViewModel starts
            // clean — nothing was written to the database.
            val vm2 = viewModel()
            val content = vm2.ready()
            assertFalse(content.entries[0].revealed)
            assertFalse(content.spoiler.revealed)
        }

    // ------------------------------------------------------------------
    // Accessibility text (pure functions, same package)
    // ------------------------------------------------------------------

    @Test
    fun `clue card descriptions cover revealed and unrevealed states`() {
        assertEquals(
            "Hint: Give me a consonant. Tap to reveal the answer",
            hintEntryDescription("Give me a consonant", "C", revealed = false),
        )
        assertEquals(
            "Hint: Give me a consonant. Answer: C",
            hintEntryDescription("Give me a consonant", "C", revealed = true),
        )
    }

    @Test
    fun `the answer needs a give-up during play, is free after, and locked without today's game`() {
        val game = WordleGameUiState(
            puzzleDate = "2026-12-09",
            puzzleNumber = 1,
            rows = emptyList(),
            currentGuess = "",
            guessesUsed = 0,
            guessesLeft = 6,
        )
        val playing = WordleUiState.Playing(game)
        val ended = WordleUiState.Ended(game, GameOutcome.Lost)

        assertEquals(SpoilerGate.GiveUpFirst, spoilerGate(playing, "2026-12-09"))
        assertEquals(SpoilerGate.Free, spoilerGate(ended, "2026-12-09"))
        // Yesterday's game, still open after the day rolled over.
        assertEquals(SpoilerGate.Locked, spoilerGate(playing, "2026-12-10"))
        assertEquals(SpoilerGate.Locked, spoilerGate(ended, "2026-12-10"))
        assertEquals(SpoilerGate.Locked, spoilerGate(WordleUiState.Loading, "2026-12-09"))
        assertEquals(SpoilerGate.Locked, spoilerGate(WordleUiState.Error("x"), "2026-12-09"))
    }

    @Test
    fun `spoiler descriptions cover the gate and the reveal`() {
        assertEquals(
            "Spoiler. You've finished today's Wordle, so it's safe to look. Tap to see the word.",
            spoilerDescription("ZILCH", "definition", revealed = false, gate = SpoilerGate.Free),
        )
        assertEquals(
            "Spoiler. Tap to give up and see the answer",
            spoilerDescription("ZILCH", "definition", revealed = false, gate = SpoilerGate.GiveUpFirst),
        )
        assertEquals(
            "Spoiler. The word was ZILCH. definition",
            spoilerDescription("ZILCH", "definition", revealed = true, gate = SpoilerGate.Free),
        )
    }

    // ------------------------------------------------------------------
    // Rule-6 robustness: unexpected failures end in a terminal Error state;
    // cancellation always propagates.
    // ------------------------------------------------------------------

    @Test
    fun `a generic runtime failure at the HTTP boundary ends in a terminal error`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.wordleHintFailure = RuntimeException("boom")
            val state = viewModel().awaitSettled()
            check(state is WordleHintUiState.Error) { "expected Error, got $state" }
            assertEquals("boom", (state as WordleHintUiState.Error).message)
        }

    @Test
    fun `cancellation at the HTTP boundary leaves no error state and does not crash`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.wordleHintFailure = CancellationException("scope cancelled")
            val vm = viewModel()
            advanceUntilIdle()
            check(vm.state.value is WordleHintUiState.Loading) {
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