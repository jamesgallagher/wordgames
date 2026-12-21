package io.github.jamesgallagher.wordgames.ui.game

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.GameStateEntity
import io.github.jamesgallagher.wordgames.data.db.PuzzleEntity
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.data.repo.SavedGameState
import io.github.jamesgallagher.wordgames.data.repo.SavedOutcome
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.repo.puzzleStructureChecksum
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.game.GameFeedback
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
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
 * Connections ViewModel against the real repository + real in-memory Room +
 * fake HTTP boundary + fixed clock (AGENTS.md D26: the repository, engine and
 * parsers are never mocked — only the HTTP seam and the clock are fakes).
 *
 * **Test determinism:** the suite's async `viewModelScope` work (per-action
 * persistence, loads, leaderboard submits) used to outlive each test method
 * and race the next class's `Dispatchers.resetMain()`. This class now runs
 * under [MainDispatcherRule]: `Dispatchers.Main` is a single
 * [kotlinx.coroutines.test.StandardTestDispatcher] for the whole test, every
 * test body is a `runTest(rule.testDispatcher)` that drives time with
 * `advanceUntilIdle()` — no `Thread.sleep`, no deadline polling — and the
 * ViewModels are created through the rule's [androidx.lifecycle.ViewModelStore]
 * (the store-owner approach proven in `LeaderboardGameKeyingTest`) so the rule
 * cancels their scopes before it resets Main. Room runs on a **direct query
 * executor** so no background database thread can race the teardown either.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConnectionsViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" =
    // 2026-12-09, while the UTC date is still 2026-12-08. The cache-seeding
    // tests below therefore prove the Melbourne roll-over drives the lookup.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val melbourneToday = "2026-12-09"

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
        api = FakeWordGamesApi().apply { puzzleResponse = TestFixtures.puzzle() }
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
        // (pending persists) BEFORE the database closes — then close it. The
        // rule's own finish drains again, clears the ViewModel store and
        // resets Dispatchers.Main after this.
        mainDispatcherRule.advanceUntilIdle()
        db.close()
    }

    /** Unique store key per retrieval, so every call is a genuinely fresh ViewModel. */
    private var viewModelCount = 0

    /**
     * Creates a [ConnectionsViewModel] through the rule's [androidx.lifecycle.
     * ViewModelStore] — the ViewModelStore-owner approach proven in
     * `LeaderboardGameKeyingTest` — so the rule can clear (cancel) it on
     * finish. Each retrieval uses a unique key: "process death" recreations
     * within one test must be NEW ViewModels, not the store's cached instance.
     */
    private fun viewModel(
        player: suspend () -> PlayerIdentity? = { null },
        elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
    ): ConnectionsViewModel {
        val key = "connections-view-model-${viewModelCount++}"
        return ViewModelProvider(
            mainDispatcherRule.store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    ConnectionsViewModel(repository, player, elapsedRealtime) as T
            },
        )[key, ConnectionsViewModel::class.java]
    }

    /** The state after the caller has drained the load coroutine (B1/B2 settle check). */
    private fun settled(vm: ConnectionsViewModel): ConnectionsUiState {
        check(vm.state.value !is ConnectionsUiState.Loading) { "ViewModel did not settle" }
        return vm.state.value
    }

    private fun gameOf(state: ConnectionsUiState): GameUiState = when (state) {
        is ConnectionsUiState.Playing -> state.game
        is ConnectionsUiState.Ended -> state.game
        else -> error("expected a game state, got $state")
    }

    /**
     * Drains the test scheduler so the ViewModel's async persist() lands, then
     * reads the saved row back (replaces the old deadline-polling wait).
     */
    private suspend fun TestScope.awaitSavedGame(
        date: String,
        predicate: (SavedGameState) -> Boolean,
    ): SavedGameState {
        advanceUntilIdle()
        val saved = repository.loadSavedGame(date)?.takeIf(predicate)
            ?: error("saved game for $date did not reach the expected state")
        return saved
    }

    /** Drains the test scheduler, then asserts the submission count (replaces polling). */
    private suspend fun TestScope.awaitSubmissions(count: Int) {
        advanceUntilIdle()
        check(api.submissions.size >= count) {
            "expected $count submission(s), got ${api.submissions}"
        }
    }

    // ------------------------------------------------------------------
    // Loading: Melbourne date, offline, not-found, error
    // ------------------------------------------------------------------

    @Test
    fun `today's puzzle loads through the melbourne-date clock`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm))

            assertEquals(melbourneToday, game.puzzleDate)
            assertEquals(16, game.tiles.size)
            // Initial display order: board_position order (research §2).
            assertEquals((0..15).toList(), game.tiles.map { it.position })
            assertEquals(0, game.mistakes)
            assertTrue(game.solvedBanners.isEmpty())
            assertNull(game.feedback)
            assertEquals(1, api.puzzleCalls)
        }

    @Test
    fun `offline with a cache seeded for the melbourne date is still playable`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // Warm the cache through the real repository (keyed 2026-12-09), then
            // drop the network: the game must load and play from cache.
            repository.loadTodayPuzzle()
            api.puzzleFailure = FakeWordGamesApi.offline()

            val vm = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm))
            assertEquals(melbourneToday, game.puzzleDate)
            assertEquals(16, game.tiles.size)

            // Play offline: solve the yellow category end-to-end.
            listOf(0, 10, 12, 15).forEach(vm::onTileTap)
            vm.onSubmit()
            val solved = gameOf(vm.state.value)
            assertEquals(1, solved.solvedBanners.size)
            assertEquals("GLIMPSE", solved.solvedBanners.first().title)
            assertEquals(12, solved.tiles.size) // solved tiles left the board
            assertEquals(0, solved.mistakes)
        }

    @Test
    fun `a cache seeded for the utc date is not used — the melbourne date rules`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // 2026-12-08 is the *UTC* date at the pinned instant; the Melbourne
            // date is 2026-12-09. A lookup keyed on the wrong date must miss.
            db.puzzleDao().upsert(
                PuzzleEntity(date = "2026-12-08", rawJson = TestFixtures.puzzleRaw(), fetchedAt = 0L),
            )
            api.puzzleFailure = FakeWordGamesApi.offline()

            val vm = viewModel()
            advanceUntilIdle()
            val state = settled(vm)
            check(state is ConnectionsUiState.Error) {
                "expected Error (cache miss for the Melbourne date), got $state"
            }
        }

    @Test
    fun `no puzzle yet is a friendly not-found state, not an error`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.puzzleFailure = FakeWordGamesApi.httpError(404)
            val vm = viewModel()
            advanceUntilIdle()
            assertEquals(ConnectionsUiState.NoPuzzle, settled(vm))
        }

    @Test
    fun `error state and retry recover`() = runTest(mainDispatcherRule.testDispatcher) {
        api.puzzleFailure = FakeWordGamesApi.offline() // cold cache
        val vm = viewModel()
        advanceUntilIdle()
        val failed = settled(vm)
        check(failed is ConnectionsUiState.Error) { "expected Error, got $failed" }

        // Retry after the server comes back.
        api.puzzleFailure = null
        vm.load()
        advanceUntilIdle()
        val recovered = gameOf(settled(vm))
        assertEquals(16, recovered.tiles.size)
    }

    // ------------------------------------------------------------------
    // Submit flows end-to-end through the ViewModel
    // ------------------------------------------------------------------

    @Test
    fun `submit flows end to end — solved banner, one away, plain miss, mistake count`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            // Correct submit → banner + tiles leave the board + selection clears.
            listOf(0, 10, 12, 15).forEach(vm::onTileTap)
            vm.onSubmit()
            var game = gameOf(vm.state.value)
            assertEquals(
                listOf(SolvedBanner(0, "GLIMPSE", listOf("GANDER", "LOOK", "PEEP", "GLANCE"))),
                game.solvedBanners,
            )
            assertTrue(game.selected.isEmpty())
            assertEquals(12, game.tiles.size)

            // One away: three SCUBA GEAR + one ZODIAC SYMBOLS.
            listOf(3, 6, 9, 2).forEach(vm::onTileTap)
            vm.onSubmit()
            game = gameOf(vm.state.value)
            assertEquals(GameFeedback.OneAway, game.feedback)
            assertEquals(1, game.mistakes)
            assertEquals(listOf(3, 6, 9, 2), game.selected) // kept for tweaking

            // Plain miss: tap-to-remove one SCUBA word, add a ZODIAC word → 2+2.
            vm.onTileTap(9)
            vm.onTileTap(4)
            vm.onSubmit()
            game = gameOf(vm.state.value)
            assertEquals(GameFeedback.Miss, game.feedback)
            assertEquals(2, game.mistakes)

            // Solve SCUBA GEAR → banners keep solve order, first on top (D65).
            vm.onDeselectAll()
            listOf(3, 6, 9, 14).forEach(vm::onTileTap)
            vm.onSubmit()
            game = gameOf(vm.state.value)
            assertEquals(listOf("GLIMPSE", "SCUBA GEAR"), game.solvedBanners.map { it.title })
            assertEquals(8, game.tiles.size)
            assertNull(game.feedback) // a correct submission clears the flash
        }

    @Test
    fun `selection is capped at four words through the view model`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            listOf(0, 3, 2, 1).forEach(vm::onTileTap)
            vm.onTileTap(5) // fifth word rejected by the engine
            assertEquals(4, gameOf(vm.state.value).selected.size)
        }

    @Test
    fun `shuffle permutes the display only and never affects submissions`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            val before = gameOf(vm.state.value).tiles.map { it.position }.toSet()

            vm.onShuffle()
            val after = gameOf(vm.state.value).tiles.map { it.position }
            // Same tiles, possibly reordered — a permutation, nothing solved/lost.
            assertEquals(before, after.toSet())
            assertEquals(after.size, after.toSet().size)

            // Logic invariance: a correct submission still solves whatever the
            // display order is.
            listOf(0, 10, 12, 15).forEach(vm::onTileTap)
            vm.onSubmit()
            val game = gameOf(vm.state.value)
            assertEquals("GLIMPSE", game.solvedBanners.first().title)
            assertEquals(12, game.tiles.size)
        }

    /**
     * Card requirement 9: the "One away…" flash clears on the next player
     * action. Shuffle is a player action and now lives in the engine, which
     * retires the flash before permuting the display order (AGENTS.md rule 6).
     */
    @Test
    fun `shuffle clears the one away feedback without changing game logic`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            // Three SCUBA GEAR + one ZODIAC SYMBOLS → "One away…".
            listOf(3, 6, 9, 2).forEach(vm::onTileTap)
            vm.onSubmit()
            var game = gameOf(vm.state.value)
            assertEquals(GameFeedback.OneAway, game.feedback)
            assertEquals(1, game.mistakes)
            val tilesBefore = game.tiles.map { it.position }.toSet()

            vm.onShuffle()
            game = gameOf(vm.state.value)
            // The flash is gone, and shuffling changes the display only.
            assertNull(game.feedback)
            assertEquals(tilesBefore, game.tiles.map { it.position }.toSet())
            assertEquals(tilesBefore.size, game.tiles.map { it.position }.toSet().size)
            // Shuffle is not a guess: mistakes, outcome and selection are untouched.
            assertEquals(1, game.mistakes)
            assertEquals(listOf(3, 6, 9, 2), game.selected)
            assertTrue(game.solvedBanners.isEmpty())

            // Suppression is not sticky: the next (different) wrong submission
            // flashes again.
            vm.onTileTap(2)
            vm.onTileTap(4)
            vm.onSubmit()
            game = gameOf(vm.state.value)
            assertEquals(GameFeedback.OneAway, game.feedback)
            assertEquals(2, game.mistakes)
        }

    @Test
    fun `resubmitting the same wrong guess shows already tried without a mistake`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            listOf(3, 6, 9, 2).forEach(vm::onTileTap)
            vm.onSubmit()
            assertEquals(1, gameOf(vm.state.value).mistakes)

            // Same four words, picked again in another order.
            vm.onDeselectAll()
            listOf(2, 9, 6, 3).forEach(vm::onTileTap)
            vm.onSubmit()
            val game = gameOf(vm.state.value)
            assertEquals(GameFeedback.AlreadyGuessed, game.feedback)
            assertEquals(1, game.mistakes)
            assertEquals(listOf(2, 9, 6, 3), game.selected)
        }

    @Test
    fun `each repeat of a wrong guess raises a new feedback token and points at that guess`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            // Guess 1: one away. Guess 2: a plain miss (2+2).
            listOf(3, 6, 9, 2).forEach(vm::onTileTap)
            vm.onSubmit()
            vm.onTileTap(9)
            vm.onTileTap(4)
            vm.onSubmit()
            val afterMisses = gameOf(vm.state.value).feedbackToken
            assertNull(gameOf(vm.state.value).repeatedGuessIndex)

            // Back to guess 1's words: already tried, pointing at guess 1.
            vm.onDeselectAll()
            listOf(2, 3, 6, 9).forEach(vm::onTileTap)
            vm.onSubmit()
            var game = gameOf(vm.state.value)
            assertEquals(GameFeedback.AlreadyGuessed, game.feedback)
            assertEquals(0, game.repeatedGuessIndex)
            assertEquals(afterMisses + 1, game.feedbackToken)

            // Submitting the very same repeat again still bumps the token, so
            // the screen replays the animation although nothing else changed.
            vm.onSubmit()
            game = gameOf(vm.state.value)
            assertEquals(afterMisses + 2, game.feedbackToken)
            assertEquals(2, game.mistakes)

            // Any other action clears the flash and the pointer.
            vm.onShuffle()
            game = gameOf(vm.state.value)
            assertNull(game.feedback)
            assertNull(game.repeatedGuessIndex)
        }

    @Test
    fun `previous guesses list only wrong guesses and colour only solved groups`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            assertTrue(gameOf(vm.state.value).previousGuesses.isEmpty())

            // Wrong (one away: three SCUBA GEAR + one ZODIAC), then a correct
            // guess, which must never appear in the list.
            listOf(9, 3, 6, 2).forEach(vm::onTileTap)
            vm.onSubmit()
            vm.onDeselectAll()
            listOf(0, 10, 12, 15).forEach(vm::onTileTap)
            vm.onSubmit()

            var guesses = gameOf(vm.state.value).previousGuesses
            assertEquals(1, guesses.size)
            assertTrue(guesses[0].oneAway)
            // Board order, and nothing coloured: SCUBA GEAR is not solved yet.
            val words = guesses[0].words
            assertEquals(4, words.size)
            assertTrue(words.all { it.colourIndex == null })

            // Solve SCUBA GEAR: its three words in the old guess now show its colour.
            listOf(3, 6, 9, 14).forEach(vm::onTileTap)
            vm.onSubmit()
            guesses = gameOf(vm.state.value).previousGuesses
            assertEquals(1, guesses.size)
            assertEquals(3, guesses[0].words.count { it.colourIndex != null })
            assertEquals(1, guesses[0].words.count { it.colourIndex == null })
        }

    @Test
    fun `previous guesses survive ViewModel recreation`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val first = viewModel()
            advanceUntilIdle()
            listOf(3, 6, 9, 2).forEach(first::onTileTap)
            first.onSubmit()
            val before = gameOf(first.state.value).previousGuesses
            awaitSavedGame(melbourneToday) { it.wrongGuesses.size == 1 }

            val second = viewModel()
            advanceUntilIdle()
            assertEquals(before, gameOf(settled(second)).previousGuesses)
        }

    /**
     * Cycle-2 regression (stale-feedback class, AGENTS.md rule 6): a rejected
     * fifth-tile tap used to reset the ViewModel's suppression flag and
     * republish the stale "One away…" that the shuffle had just cleared.
     */
    @Test
    fun `a rejected fifth tap after a shuffle cannot resurrect the one away flash`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            listOf(3, 6, 9, 2).forEach(vm::onTileTap)
            vm.onSubmit()
            assertEquals(GameFeedback.OneAway, gameOf(vm.state.value).feedback)

            vm.onShuffle()
            assertNull(gameOf(vm.state.value).feedback)

            vm.onTileTap(4) // fifth word — rejected by the engine, still an action
            val game = gameOf(vm.state.value)
            assertNull(game.feedback)
            assertEquals(listOf(3, 6, 9, 2), game.selected)

            // Not sticky: the next (different) submission's own result flashes again.
            vm.onTileTap(2)
            vm.onTileTap(4)
            vm.onSubmit()
            assertEquals(GameFeedback.OneAway, gameOf(vm.state.value).feedback)
        }

    /**
     * Same class, without the shuffle step: any rejected tap must retire the
     * flash, not revive it (the engine clears feedback before every action).
     */
    @Test
    fun `a rejected fifth tap clears the flash without a shuffle`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            listOf(3, 6, 9, 2).forEach(vm::onTileTap)
            vm.onSubmit()
            assertEquals(GameFeedback.OneAway, gameOf(vm.state.value).feedback)

            vm.onTileTap(4) // fifth word — rejected
            val game = gameOf(vm.state.value)
            assertNull(game.feedback)
            assertEquals(listOf(3, 6, 9, 2), game.selected)
        }

    // ------------------------------------------------------------------
    // End of game → results state
    // ------------------------------------------------------------------

    @Test
    fun `solving all four wins and reveals the categories in solve order`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            // Yellow → purple → blue → green: neither difficulty order nor its reverse.
            val groups = listOf(
                listOf(0, 10, 12, 15), // GLIMPSE
                listOf(1, 5, 7, 11), // SILLY ___
                listOf(2, 4, 8, 13), // ZODIAC SYMBOLS
                listOf(3, 6, 9, 14), // SCUBA GEAR
            )
            groups.forEach { positions ->
                positions.forEach(vm::onTileTap)
                vm.onSubmit()
            }

            val state = vm.state.value
            check(state is ConnectionsUiState.Ended) { "expected Ended, got $state" }
            assertEquals(GameOutcome.Won, state.outcome)
            assertEquals(4, state.reveal.size)
            assertTrue(state.reveal.all { it.solved })
            assertEquals(listOf(0, 3, 2, 1), state.reveal.map { it.colourIndex })
            assertEquals(0, state.game.mistakes)
            assertTrue(state.game.tiles.isEmpty()) // board cleared
        }

    /**
     * Three SCUBA GEAR + a different fourth word each time: four distinct
     * wrong guesses (a repeated guess no longer costs a mistake).
     */
    private fun submitFourDifferentWrongGuesses(vm: ConnectionsViewModel) {
        listOf(2, 4, 8, 13).forEach { fourth ->
            vm.onDeselectAll()
            listOf(3, 6, 9, fourth).forEach(vm::onTileTap)
            vm.onSubmit()
        }
    }

    @Test
    fun `opening the hint cracks a star and is saved with the game`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            assertEquals(5, gameOf(vm.state.value).stars)

            vm.onHintOpened()
            var game = gameOf(vm.state.value)
            assertEquals(4, game.stars)
            // Not animated yet: the star row will crack the fifth star.
            assertEquals(5, game.starsShown)
            awaitSavedGame(melbourneToday) { it.hintUsed }

            vm.onHintOpened() // second open: free
            vm.onStarsShown(4)
            vm.onShuffle()
            game = gameOf(vm.state.value)
            assertEquals(4, game.stars)
            assertEquals(4, game.starsShown)
        }

    @Test
    fun `a restored game shows its stars without replaying the cracks`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()
            vm1.onHintOpened()
            listOf(3, 6, 9, 2).forEach(vm1::onTileTap)
            vm1.onSubmit()
            awaitSavedGame(melbourneToday) { it.hintUsed && it.mistakes == 1 }

            val vm2 = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm2))
            assertEquals(3, game.stars)
            assertEquals(3, game.starsShown)
            assertEquals(3, game.guessesLeft)
        }

    @Test
    fun `losing ends with no stars`() = runTest(mainDispatcherRule.testDispatcher) {
        val vm = viewModel()
        advanceUntilIdle()
        submitFourDifferentWrongGuesses(vm)
        val state = vm.state.value
        check(state is ConnectionsUiState.Ended)
        assertEquals(0, state.game.stars)
        assertEquals(0, state.game.guessesLeft)
    }

    @Test
    fun `four mistakes lose and reveal the unsolved categories`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            submitFourDifferentWrongGuesses(vm)

            val state = vm.state.value
            check(state is ConnectionsUiState.Ended) { "expected Ended, got $state" }
            assertEquals(GameOutcome.Lost, state.outcome)
            assertEquals(4, state.game.mistakes)
            assertEquals(4, state.reveal.size)
            val unsolved = state.reveal.filterNot { it.solved }
            assertEquals(4, unsolved.size) // nothing was solved — all four revealed
            assertEquals(listOf(0, 1, 2, 3), unsolved.map { it.colourIndex })
        }

    @Test
    fun `a lost game lists the solved categories in solve order, then the missed ones by difficulty`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            listOf(
                listOf(1, 5, 7, 11), // SILLY ___ (purple)
                listOf(0, 10, 12, 15), // GLIMPSE (yellow)
            ).forEach { positions ->
                positions.forEach(vm::onTileTap)
                vm.onSubmit()
            }
            submitFourDifferentWrongGuesses(vm) // green and blue tiles only

            val state = vm.state.value
            check(state is ConnectionsUiState.Ended) { "expected Ended, got $state" }
            assertEquals(GameOutcome.Lost, state.outcome)
            assertEquals(
                listOf(3 to true, 0 to true, 1 to false, 2 to false),
                state.reveal.map { it.colourIndex to it.solved },
            )
        }

    // ------------------------------------------------------------------
    // D30 persistence: in-progress state survives process death
    // ------------------------------------------------------------------

    /**
     * The card's process-death proof: play a game with selection, mistakes
     * and a solved category, tear the ViewModel down, construct a NEW
     * ViewModel from the same container/repository (real Room, no mocks) and
     * assert everything is restored exactly — including that the transient
     * "One away…" flash is NOT resurrected (AGENTS.md rule 6).
     */
    @Test
    fun `in-progress state survives ViewModel recreation — mistakes, selection, solved, outcome`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()

            // Solve GLIMPSE, then make one wrong submission ("One away…" flash).
            listOf(0, 10, 12, 15).forEach(vm1::onTileTap)
            vm1.onSubmit()
            listOf(3, 6, 9, 2).forEach(vm1::onTileTap)
            vm1.onSubmit()
            var game = gameOf(vm1.state.value)
            assertEquals(GameFeedback.OneAway, game.feedback)
            assertEquals(1, game.mistakes)
            assertEquals(listOf(3, 6, 9, 2), game.selected)

            // Wait for the async persist of that exact snapshot to land.
            val saved = awaitSavedGame(melbourneToday) {
                it.mistakes == 1 &&
                    it.selected == listOf(3, 6, 9, 2) &&
                    it.solvedColourIndices == listOf(0) &&
                    it.outcome == SavedOutcome.Ongoing
            }
            // Feedback is deliberately not part of the persisted payload.
            // (SavedGameState has no feedback field — asserted structurally here.)

            // Process death: tear vm1 down, build a NEW ViewModel from the same
            // repository/Room. Everything must come back exactly.
            val vm2 = viewModel()
            advanceUntilIdle()
            val restored = gameOf(settled(vm2))
            assertEquals(1, restored.mistakes)
            assertEquals(listOf(3, 6, 9, 2), restored.selected)
            assertEquals(
                listOf(SolvedBanner(0, "GLIMPSE", listOf("GANDER", "LOOK", "PEEP", "GLANCE"))),
                restored.solvedBanners,
            )
            assertNull(restored.feedback) // never resurrect a flash across a restore
            assertEquals(12, restored.tiles.size) // solved tiles stayed off the board
            // Documented choice: displayOrder resets to board-position order on
            // restore (shuffle is presentational and not persisted).
            assertEquals(
                listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 11, 13, 14),
                restored.tiles.map { it.position },
            )
            // The state is Playing (outcome Ongoing), not Ended.
            check(vm2.state.value is ConnectionsUiState.Playing) {
                "expected Playing after restore, got ${vm2.state.value}"
            }
        }

    @Test
    fun `a won game is restored as won, in solve order, after recreation`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()

            // Solve all four categories (yellow, purple, blue, green) → Won.
            val groups = listOf(
                listOf(0, 10, 12, 15), // GLIMPSE
                listOf(1, 5, 7, 11), // SILLY ___
                listOf(2, 4, 8, 13), // ZODIAC SYMBOLS
                listOf(3, 6, 9, 14), // SCUBA GEAR
            )
            groups.forEach { positions ->
                positions.forEach(vm1::onTileTap)
                vm1.onSubmit()
            }
            check(vm1.state.value is ConnectionsUiState.Ended)

            awaitSavedGame(melbourneToday) { it.outcome == SavedOutcome.Won }

            val vm2 = viewModel()
            advanceUntilIdle()
            val state = settled(vm2)
            check(state is ConnectionsUiState.Ended) { "expected Ended after restore, got $state" }
            assertEquals(GameOutcome.Won, state.outcome)
            assertEquals(4, state.reveal.size)
            assertTrue(state.reveal.all { it.solved })
            assertEquals(listOf(0, 3, 2, 1), state.reveal.map { it.colourIndex })
            assertEquals(0, state.game.mistakes)
            assertTrue(state.game.tiles.isEmpty())
        }

    @Test
    fun `a lost game is restored as lost after recreation`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()

            submitFourDifferentWrongGuesses(vm1) // → Lost
            check(vm1.state.value is ConnectionsUiState.Ended)

            awaitSavedGame(melbourneToday) { it.outcome == SavedOutcome.Lost }

            val vm2 = viewModel()
            advanceUntilIdle()
            val state = settled(vm2)
            check(state is ConnectionsUiState.Ended) { "expected Ended after restore, got $state" }
            assertEquals(GameOutcome.Lost, state.outcome)
            assertEquals(4, state.game.mistakes)
            assertEquals(listOf(3, 6, 9, 13), state.game.selected)
            assertEquals(4, state.reveal.filterNot { it.solved }.size)
        }

    @Test
    fun `date roll-over starts a fresh game for the new date and keeps per-date rows`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()

            // Make progress on 2026-12-09 (Melbourne date at the pinned instant).
            listOf(3, 6, 9, 2).forEach(vm1::onTileTap)
            vm1.onSubmit() // one mistake
            awaitSavedGame(melbourneToday) { it.mistakes == 1 }

            // Roll the clock past the 03:00 Melbourne roll → "today" = 2026-12-10.
            val nextDayClock = FixedAppClock(Instant.parse("2026-12-09T16:30:00Z")) // 2026-12-10 03:30 AEDT, after the 03:00 roll
            val nextDayRepo = WordGamesRepository(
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
                nextDayClock,
            )
            // The server serves the payload for the requested (new) date.
            api.puzzleResponse = TestFixtures.puzzle().copy(date = "2026-12-10")

            val vm2 = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm2))
            // A fresh game: no saved row exists for the new date yet.
            assertEquals("2026-12-10", game.puzzleDate)
            assertEquals(0, game.mistakes)
            assertEquals(16, game.tiles.size)
            assertTrue(game.solvedBanners.isEmpty())
            assertTrue(game.selected.isEmpty())
            assertNull(game.feedback)

            // Per-date rows are kept — no aggressive cleanup (card).
            val oldRow = repository.loadSavedGame(melbourneToday)
            assertNotNull(oldRow)
            assertEquals(1, oldRow!!.mistakes)
        }

    // ------------------------------------------------------------------
    // Rule-6 robustness card (Part 1): unexpected non-cancellation
    // exceptions end in a terminal Error state — never stranded Loading.
    // ------------------------------------------------------------------

    /**
     * Class test: a malformed puzzle payload makes the **real** kotlinx
     * parser throw the genuine SerializationException the production Retrofit
     * converter would raise (AGENTS.md D26 — the parser runs for real; only
     * the HTTP boundary is faked). The screen must publish its terminal
     * Error state, never strand at Loading.
     */
    @Test
    fun `malformed puzzle payload ends in a terminal error state`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.puzzleFailure = TestFixtures.malformedPayloadFailure<PuzzleResponse>(
                "puzzle-malformed.json",
            )
            val vm = viewModel()
            advanceUntilIdle()
            val state = settled(vm)
            check(state is ConnectionsUiState.Error) {
                "expected Error (malformed payload), got $state"
            }
        }

    @Test
    fun `a generic runtime failure at the HTTP boundary also ends in a terminal error`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.puzzleFailure = RuntimeException("boom")
            val vm = viewModel()
            advanceUntilIdle()
            val state = settled(vm)
            check(state is ConnectionsUiState.Error) { "expected Error, got $state" }
            assertEquals("boom", (state as ConnectionsUiState.Error).message)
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
            api.puzzleFailure = CancellationException("scope cancelled")
            val vm = viewModel()
            // Let the load coroutine run to completion (as cancelled).
            advanceUntilIdle()
            check(vm.state.value is ConnectionsUiState.Loading) {
                "expected Loading (cancelled load, no error), got ${vm.state.value}"
            }
        }

    // ------------------------------------------------------------------
    // Rule-6 robustness card (Part 2): puzzle-integrity check — a saved
    // game is restored only when it matches the served puzzle's identity.
    // Real Room + real codec, no mocks (AGENTS.md D26).
    //
    // Cycle 2 (incomplete-fingerprint class): the identity fingerprint covers
    // the whole game-relevant structure and is validated on EVERY restore —
    // the tests below prove same-id edits, regrouped boards and title edits
    // cannot restore stale state.
    // ------------------------------------------------------------------

    /**
     * Fixture edit helper (real payload objects, no mocks): moves two words
     * into each other's categories while keeping their board positions — the
     * "same 16 words, regrouped" server-side edit.
     */
    private fun PuzzleResponse.swapWordsBetweenCategories(
        contentA: String,
        contentB: String,
    ): PuzzleResponse {
        val wordA = categories.flatMap { it.words }.first { it.content == contentA }
        val wordB = categories.flatMap { it.words }.first { it.content == contentB }
        val swapped = categories.map { category ->
            val words = category.words.map { word ->
                when (word.content) {
                    contentA -> wordB
                    contentB -> wordA
                    else -> word
                }
            }
            category.copy(words = words)
        }
        return copy(categories = swapped)
    }

    /** Fixture edit helper: renames one category, leaving every word untouched. */
    private fun PuzzleResponse.withTitle(colourIndex: Int, title: String): PuzzleResponse {
        val retitled = categories.map { category ->
            if (category.colourIndex == colourIndex) category.copy(title = title) else category
        }
        return copy(categories = retitled)
    }

    /**
     * The user's check, fixed: the server replaces the puzzle for the same
     * date (source correction/rescue puzzle, scraper re-run) → the saved row's
     * sourceId no longer matches → a NEW ViewModel starts a FRESH game instead
     * of restoring state that references a different board.
     */
    @Test
    fun `a replaced puzzle for the same date starts a fresh game — saved identity no longer matches`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()

            // Make progress: one mistake + a kept selection.
            listOf(3, 6, 9, 2).forEach(vm1::onTileTap)
            vm1.onSubmit()
            val saved = awaitSavedGame(melbourneToday) { it.mistakes == 1 }
            // The saved row carries the puzzle identity (sourceId 1399 from the fixture).
            assertEquals(1399, saved.sourceId)

            // The server now serves a DIFFERENT puzzle for the same date.
            api.puzzleResponse = TestFixtures.puzzle().copy(sourceId = 4242)

            // Process death: a NEW ViewModel must NOT restore the stale state.
            val vm2 = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm2))
            assertEquals(0, game.mistakes)
            assertTrue(game.selected.isEmpty())
            assertTrue(game.solvedBanners.isEmpty())
            assertEquals(16, game.tiles.size) // full fresh board
            check(vm2.state.value is ConnectionsUiState.Playing) {
                "expected Playing (fresh game), got ${vm2.state.value}"
            }
        }

    /**
     * Rule-6 robustness card, cycle 2 — **incomplete fingerprint class,
     * instance 1**: the same puzzle id with an edited board. `matchesPuzzle`
     * used to return on sourceId equality without validating content, so a
     * same-date edit that kept the id (source correction in place, scraper
     * re-run, server-side edit) restored selections/mistakes that reference
     * a different board. The fingerprint must be validated ALWAYS.
     */
    @Test
    fun `a same-sourceId content edit for the same date starts a fresh game`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()

            listOf(3, 6, 9, 2).forEach(vm1::onTileTap)
            vm1.onSubmit()
            val saved = awaitSavedGame(melbourneToday) { it.mistakes == 1 }
            assertEquals(1399, saved.sourceId)

            // The server keeps the SAME date and the SAME source_id (1399) but edits
            // one word: the saved row now references a board that no longer exists.
            api.puzzleResponse = TestFixtures.puzzle().let { puzzle ->
                puzzle.copy(
                    categories = puzzle.categories.map { category ->
                        if (category.colourIndex == 1) {
                            category.copy(
                                words = category.words.map { word ->
                                    if (word.content == "FINS") {
                                        word.copy(content = "FLIPPERS")
                                    } else {
                                        word
                                    }
                                },
                            )
                        } else {
                            category
                        }
                    },
                )
            }

            // Process death: a NEW ViewModel must NOT restore the stale state.
            val vm2 = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm2))
            assertEquals(0, game.mistakes)
            assertTrue(game.selected.isEmpty())
            assertTrue(game.solvedBanners.isEmpty())
            assertEquals(16, game.tiles.size)
            // … and the board is the newly served one, not the saved one.
            assertEquals("FLIPPERS", game.tiles.first { it.position == 3 }.content)
            check(vm2.state.value is ConnectionsUiState.Playing) {
                "expected Playing (fresh game), got ${vm2.state.value}"
            }
        }

    /**
     * Rule-6 robustness card, cycle 2 — **incomplete fingerprint class,
     * instance 2**: same sixteen words and the same board positions, but
     * different category membership. The old sorted-word-text checksum was
     * identical for both boards, so this edit matched and restored stale
     * solved categories/selection. No source_id on either side: the fingerprint
     * alone must decide.
     */
    @Test
    fun `same words regrouped into different categories starts a fresh game`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val noIdPuzzle = TestFixtures.puzzle().copy(sourceId = null)
            api.puzzleResponse = noIdPuzzle

            val vm1 = viewModel()
            advanceUntilIdle()
            listOf(3, 6, 9, 2).forEach(vm1::onTileTap)
            vm1.onSubmit()
            awaitSavedGame(melbourneToday) { it.mistakes == 1 && it.sourceId == null }

            // GLANCE (15) and REGULATOR (14) trade categories; the sixteen word
            // contents and all sixteen board positions are unchanged.
            api.puzzleResponse = noIdPuzzle.swapWordsBetweenCategories("GLANCE", "REGULATOR")

            val vm2 = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm2))
            assertEquals(0, game.mistakes)
            assertTrue(game.selected.isEmpty())
            assertTrue(game.solvedBanners.isEmpty())
            assertEquals(16, game.tiles.size)
            check(vm2.state.value is ConnectionsUiState.Playing) {
                "expected Playing (fresh game), got ${vm2.state.value}"
            }
        }

    /**
     * Rule-6 robustness card, cycle 2 — **incomplete fingerprint class,
     * instance 3**: a title-only edit. Every word, position and grouping is
     * identical and the source_id is unchanged; only the category title changed.
     * The documented choice is that ANY content edit invalidates the saved
     * row: the board the player was looking at is not the board being served.
     */
    @Test
    fun `a title-only edit starts a fresh game`() = runTest(mainDispatcherRule.testDispatcher) {
        val vm1 = viewModel()
        advanceUntilIdle()
        listOf(3, 6, 9, 2).forEach(vm1::onTileTap)
        vm1.onSubmit()
        awaitSavedGame(melbourneToday) { it.mistakes == 1 }

        api.puzzleResponse = TestFixtures.puzzle().withTitle(2, "ZODIAC SIGNS")

        val vm2 = viewModel()
        advanceUntilIdle()
        val game = gameOf(settled(vm2))
        assertEquals(0, game.mistakes)
        assertTrue(game.selected.isEmpty())
        assertTrue(game.solvedBanners.isEmpty())
        assertEquals(16, game.tiles.size)
    }

    /**
     * Positive control for the stronger fingerprint: the SAME puzzle re-served
     * (same source_id, identical structure) must restore exactly — the integrity
     * check must not over-invalidate normal process-death restores.
     */
    @Test
    fun `an unchanged puzzle with the same sourceId still restores exactly`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()
            listOf(0, 10, 12, 15).forEach(vm1::onTileTap)
            vm1.onSubmit() // solves GLIMPSE
            listOf(3, 6, 9, 2).forEach(vm1::onTileTap)
            vm1.onSubmit() // one mistake, selection kept
            awaitSavedGame(melbourneToday) {
                it.mistakes == 1 && it.selected == listOf(3, 6, 9, 2)
            }

            // The server re-serves the identical payload (same date, same source_id).
            api.puzzleResponse = TestFixtures.puzzle()

            val vm2 = viewModel()
            advanceUntilIdle()
            val restored = gameOf(settled(vm2))
            assertEquals(1, restored.mistakes)
            assertEquals(listOf(3, 6, 9, 2), restored.selected)
            assertEquals(
                listOf(SolvedBanner(0, "GLIMPSE", listOf("GANDER", "LOOK", "PEEP", "GLANCE"))),
                restored.solvedBanners,
            )
            assertNull(restored.feedback)
            assertEquals(12, restored.tiles.size)
            check(vm2.state.value is ConnectionsUiState.Playing) {
                "expected Playing (restored game), got ${vm2.state.value}"
            }
        }

    /**
     * Pre-change behaviour (documented choice): a row written before the
     * identity change carries neither identity field — it decodes with both
     * null and is treated as unverifiable → mismatch → fresh game. Correctness
     * first (personal app): restoring state of unverifiable identity could
     * reference a different board.
     */
    @Test
    fun `a pre-change saved row without identity starts a fresh game`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // Exactly the JSON shape SavedGameState had before the identity change.
            db.gameStateDao().upsert(
                GameStateEntity(
                    date = melbourneToday,
                    stateJson =
                        """{"selected":[3,6,9,2],"mistakes":1,"solvedColourIndices":[],"outcome":"Ongoing"}""",
                    savedAt = 0L,
                ),
            )
            // The real codec decodes the pre-change row with null identity fields.
            val decoded = repository.loadSavedGame(melbourneToday)
            assertNotNull(decoded)
            assertNull(decoded!!.sourceId)
            assertNull(decoded.contentChecksum)
            assertEquals(1, decoded.mistakes) // the stale state IS there …

            val vm = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm))
            // … but unverifiable identity → fresh game, not the stale state.
            assertEquals(0, game.mistakes)
            assertTrue(game.selected.isEmpty())
            assertEquals(16, game.tiles.size)
        }

    /**
     * Checksum fallback (sourceId null on both sides): a payload without
     * `source_id` falls back to the structure fingerprint. Same board → match →
     * restore; any structural edit → mismatch → fresh game.
     */
    @Test
    fun `sourceId-null puzzles fall back to the structure fingerprint`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val noIdPuzzle = TestFixtures.puzzle().copy(sourceId = null)
            api.puzzleResponse = noIdPuzzle

            val vm1 = viewModel()
            advanceUntilIdle()
            listOf(3, 6, 9, 2).forEach(vm1::onTileTap)
            vm1.onSubmit()
            val saved = awaitSavedGame(melbourneToday) { it.mistakes == 1 && it.sourceId == null }
            // The fallback identity is the sorted word contents of the fixture.
            assertEquals(
                puzzleStructureChecksum(noIdPuzzle.toDomain()),
                saved.contentChecksum,
            )

            // Same words, still no source_id → checksum match → restore exactly.
            val vm2 = viewModel()
            advanceUntilIdle()
            val restored = gameOf(settled(vm2))
            assertEquals(1, restored.mistakes)
            assertEquals(listOf(3, 6, 9, 2), restored.selected)

            // Different words, still no source_id → checksum mismatch → fresh game.
            api.puzzleResponse = noIdPuzzle.copy(
                categories = noIdPuzzle.categories.mapIndexed { index, category ->
                    if (index == 0) {
                        category.copy(words = category.words.map { it.copy(content = it.content + "X") })
                    } else {
                        category
                    }
                },
            )
            val vm3 = viewModel()
            advanceUntilIdle()
            val fresh = gameOf(settled(vm3))
            assertEquals(0, fresh.mistakes)
            assertTrue(fresh.selected.isEmpty())
            assertEquals(16, fresh.tiles.size)
        }

    // ------------------------------------------------------------------
    // D35: play clock and the Family Leaderboard result
    // ------------------------------------------------------------------

    private val alex = PlayerIdentity(id = "player-alex-0001", name = "Alex")

    /** A hand-turned monotonic clock for the play timer. */
    private class TestTicker(var nowMs: Long = 1_000_000) {
        fun read(): Long = nowMs
    }

    private fun solveAll(vm: ConnectionsViewModel) {
        listOf(
            listOf(1, 5, 7, 11),
            listOf(2, 4, 8, 13),
            listOf(3, 6, 9, 14),
            listOf(0, 10, 12, 15),
        ).forEach { positions ->
            positions.forEach(vm::onTileTap)
            vm.onSubmit()
        }
    }

    @Test
    fun `the clock only runs while the game is on screen`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(player = { alex }, elapsedRealtime = ticker::read)
            advanceUntilIdle()

            ticker.nowMs += 5_000 // not on screen yet: does not count
            vm.onGameVisible(true)
            ticker.nowMs += 30_000
            vm.onGameVisible(false) // minimised
            ticker.nowMs += 600_000 // away for ten minutes: does not count
            vm.onGameVisible(true)
            ticker.nowMs += 12_000
            vm.onTileTap(0)

            val game = gameOf(vm.state.value)
            assertEquals(42_000, game.elapsedMs)
            assertTrue(game.timerRunning)
        }

    @Test
    fun `a win stops the clock and sends stars and time once`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(player = { alex }, elapsedRealtime = ticker::read)
            advanceUntilIdle()
            vm.onGameVisible(true)

            ticker.nowMs += 95_400
            vm.onHintOpened() // 4 stars
            solveAll(vm)
            ticker.nowMs += 60_000 // after the finish: does not count

            val ended = vm.state.value as ConnectionsUiState.Ended
            assertEquals(95_400, ended.game.elapsedMs)
            assertTrue(!ended.game.timerRunning)
            assertTrue(ended.showLeaderboardSoon)

            awaitSubmissions(1)
            val (date, sent) = api.submissions.single()
            assertEquals(melbourneToday, date)
            assertEquals("player-alex-0001", sent.playerId)
            assertEquals("Alex", sent.name)
            assertEquals(4, sent.stars)
            assertTrue(sent.solved)
            assertEquals(95, sent.seconds)
            awaitSavedGame(melbourneToday) { it.resultSubmitted && it.elapsedMs == 95_400L }

            vm.onLeaderboardAutoShown()
            assertTrue(!(vm.state.value as ConnectionsUiState.Ended).showLeaderboardSoon)

            // Reopening the finished game neither re-sends nor auto-shows the board.
            val again = viewModel(player = { alex }, elapsedRealtime = ticker::read)
            advanceUntilIdle()
            val reopened = again.state.value as ConnectionsUiState.Ended
            assertTrue(!reopened.showLeaderboardSoon)
            assertEquals(95_400, reopened.game.elapsedMs)
            advanceUntilIdle()
            assertEquals(1, api.submissions.size)
        }

    @Test
    fun `a loss is sent with no stars`() = runTest(mainDispatcherRule.testDispatcher) {
        val vm = viewModel(player = { alex }, elapsedRealtime = TestTicker()::read)
        advanceUntilIdle()
        submitFourDifferentWrongGuesses(vm)
        awaitSubmissions(1)
        val sent = api.submissions.single().second
        assertEquals(0, sent.stars)
        assertTrue(!sent.solved)
    }

    @Test
    fun `a result that could not be sent goes when the game is reopened`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.submitFailure = FakeWordGamesApi.offline()
            val vm = viewModel(player = { alex }, elapsedRealtime = TestTicker()::read)
            advanceUntilIdle()
            solveAll(vm)
            awaitSavedGame(melbourneToday) { it.outcome == SavedOutcome.Won && !it.resultSubmitted }
            assertTrue(api.submissions.isEmpty())

            api.submitFailure = null
            viewModel(player = { alex }, elapsedRealtime = TestTicker()::read)
            advanceUntilIdle()
            awaitSubmissions(1)
            awaitSavedGame(melbourneToday) { it.resultSubmitted }
        }

    @Test
    fun `a closed day is not retried`() = runTest(mainDispatcherRule.testDispatcher) {
        api.submitFailure = FakeWordGamesApi.httpError(409)
        val vm = viewModel(player = { alex }, elapsedRealtime = TestTicker()::read)
        advanceUntilIdle()
        solveAll(vm)
        awaitSavedGame(melbourneToday) { it.resultSubmitted }
    }

    @Test
    fun `without a player nothing is sent`() = runTest(mainDispatcherRule.testDispatcher) {
        api.leaderboardResponse = LeaderboardResponse(date = melbourneToday)
        val vm = viewModel() // no player
        advanceUntilIdle()
        solveAll(vm)
        awaitSavedGame(melbourneToday) { it.outcome == SavedOutcome.Won }
        advanceUntilIdle()
        assertTrue(api.submissions.isEmpty())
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
