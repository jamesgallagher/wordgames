package io.github.jamesgallagher.wordgames.ui.game

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.db.WordleGameStateEntity
import io.github.jamesgallagher.wordgames.data.repo.SavedOutcome
import io.github.jamesgallagher.wordgames.data.repo.SavedWordleGameState
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.WordleTile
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
import java.time.Instant
import java.util.concurrent.Executor

/**
 * Wordle ViewModel against the real repository + real in-memory Room + fake HTTP
 * boundary + fixed clock + injected word list (AGENTS.md D26: the repository,
 * engine, validators and parsers are never mocked — only the HTTP seam, the
 * clock and the word-list asset boundary are fakes). Mirrors
 * [ConnectionsViewModelTest]'s structure.
 *
 * **Test determinism (the split fix's pilot):** the suite's async
 * `viewModelScope` work (per-keystroke persistence, loads) used to outlive each
 * test method and race the next class's `Dispatchers.resetMain()`. This class
 * now runs under [MainDispatcherRule]: `Dispatchers.Main` is a single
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
class WordleViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09,
    // matching the recorded Wordle fixture (solution ZILCH).
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val melbourneToday = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    /** A small injected dictionary (D26 word-list seam): the words tests guess with. */
    private val dictionary = setOf(
        "crimp", "chase", "slate", "audio", "round", "mount", "storm",
        "glare", "place", "stone", "mouse", "house", "eerie", "zilch",
    )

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
        api = FakeWordGamesApi().apply { wordlePuzzleResponse = TestFixtures.wordle() }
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
     * Creates a [WordleViewModel] through the rule's [androidx.lifecycle.
     * ViewModelStore] — the ViewModelStore-owner approach proven in
     * `LeaderboardGameKeyingTest` — so the rule can clear (cancel) it on
     * finish. Each retrieval uses a unique key: "process death" recreations
     * within one test must be NEW ViewModels, not the store's cached instance.
     */
    private fun viewModel(
        player: suspend () -> PlayerIdentity? = { alex },
        elapsedRealtime: () -> Long = { System.currentTimeMillis() },
    ): WordleViewModel {
        val key = "wordle-view-model-${viewModelCount++}"
        return ViewModelProvider(
            mainDispatcherRule.store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    WordleViewModel(repository, player, elapsedRealtime) { dictionary } as T
            },
        )[key, WordleViewModel::class.java]
    }

    /** The state after the caller has drained the load coroutine (B1/B2 settle check). */
    private fun settled(vm: WordleViewModel): WordleUiState {
        check(vm.state.value !is WordleUiState.Loading) { "ViewModel did not settle" }
        return vm.state.value
    }

    private fun gameOf(state: WordleUiState): WordleGameUiState = when (state) {
        is WordleUiState.Playing -> state.game
        is WordleUiState.Ended -> state.game
        else -> error("expected a game state, got $state")
    }

    private fun typeWord(vm: WordleViewModel, word: String) {
        word.uppercase().forEach { vm.onTypeLetter(it) }
    }

    /**
     * Drains the test scheduler so the ViewModel's async persist() lands, then
     * reads the saved row back (replaces the old deadline-polling wait).
     */
    private suspend fun TestScope.awaitSavedWordleGame(
        date: String,
        predicate: (SavedWordleGameState) -> Boolean,
    ): SavedWordleGameState {
        advanceUntilIdle()
        val saved = repository.loadWordleGame(date)?.takeIf(predicate)
            ?: error("saved Wordle game for $date did not reach the expected state")
        return saved
    }

    /** Drains the test scheduler, then asserts the submission count (replaces polling). */
    private suspend fun TestScope.awaitSubmissions(count: Int) {
        advanceUntilIdle()
        check(api.submissions.size >= count) {
            "expected $count submission(s), got ${api.submissions}"
        }
    }

    /** A hand-turned monotonic clock for the play timer. */
    private class TestTicker(var nowMs: Long = 1_000_000) {
        fun read(): Long = nowMs
    }

    // ------------------------------------------------------------------
    // Loading: Melbourne date, offline, not-found, error
    // ------------------------------------------------------------------

    @Test
    fun `today's wordle puzzle loads through the melbourne-date clock`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm))

            assertEquals(melbourneToday, game.puzzleDate)
            assertEquals("ZILCH", game.solution)
            assertTrue(game.rows.isEmpty())
            assertEquals("", game.currentGuess)
            assertEquals(0, game.guessesUsed)
            assertEquals(6, game.guessesLeft)
            assertEquals(5, game.stars)
            assertNull(game.message)
            assertEquals(0L, game.shakeToken)
            assertTrue(game.letterStates.isEmpty())
            assertNull(game.lastSubmitRow)
            assertEquals(1, api.wordlePuzzleCalls)
        }

    @Test
    fun `offline with a cache seeded for the melbourne date is still playable`() =
        runTest(mainDispatcherRule.testDispatcher) {
            repository.loadTodayWordlePuzzle() // warm the cache (keyed 2026-12-09)
            api.wordlePuzzleFailure = FakeWordGamesApi.offline()

            val vm = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm))
            assertEquals(melbourneToday, game.puzzleDate)

            // Play offline: submit one wrong guess.
            typeWord(vm, "CRIMP")
            vm.onSubmit()
            val after = gameOf(vm.state.value)
            assertEquals(1, after.rows.size)
            assertEquals("CRIMP", after.rows[0].guess)
        }

    @Test
    fun `no wordle puzzle yet (404) is a friendly not-found state, not an error`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.wordlePuzzleFailure = FakeWordGamesApi.httpError(404)
            val vm = viewModel()
            advanceUntilIdle()
            assertEquals(WordleUiState.NoPuzzle, settled(vm))
        }

    @Test
    fun `error state and retry recover`() = runTest(mainDispatcherRule.testDispatcher) {
        api.wordlePuzzleFailure = FakeWordGamesApi.offline() // cold cache
        val vm = viewModel()
        advanceUntilIdle()
        val failed = settled(vm)
        check(failed is WordleUiState.Error) { "expected Error, got $failed" }

        api.wordlePuzzleFailure = null
        vm.load()
        advanceUntilIdle()
        val recovered = gameOf(settled(vm))
        assertEquals("ZILCH", recovered.solution)
    }

    // ------------------------------------------------------------------
    // Typing and deleting route through the engine
    // ------------------------------------------------------------------

    @Test
    fun `typing appends letters and the engine caps the guess at five`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            typeWord(vm, "CRIMP")
            assertEquals("CRIMP", gameOf(vm.state.value).currentGuess)
            // A sixth letter is rejected by the engine (the row is full).
            vm.onTypeLetter('X')
            assertEquals("CRIMP", gameOf(vm.state.value).currentGuess)
        }

    @Test
    fun `backspace removes the last typed letter`() = runTest(mainDispatcherRule.testDispatcher) {
        val vm = viewModel()
        advanceUntilIdle()
        typeWord(vm, "CRIMP")
        vm.onDeleteLetter()
        assertEquals("CRIM", gameOf(vm.state.value).currentGuess)
    }

    @Test
    fun `deleting an empty guess is a no-op`() = runTest(mainDispatcherRule.testDispatcher) {
        // A fresh game (clean database for this test) has an empty guess; the
        // engine rejects the delete and nothing changes.
        val vm = viewModel()
        advanceUntilIdle()
        assertEquals("", gameOf(vm.state.value).currentGuess)
        vm.onDeleteLetter()
        assertEquals("", gameOf(vm.state.value).currentGuess)
    }

    // ------------------------------------------------------------------
    // Submit results: Rejected / AlreadyGuessed / Wrong / Won
    // ------------------------------------------------------------------

    @Test
    fun `an invalid word is rejected — message, shake token, no row consumed, guess kept`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            typeWord(vm, "XYZQW") // not a word
            vm.onSubmit()
            var game = gameOf(vm.state.value)
            assertEquals(WordleMessage.NotInWordList, game.message)
            assertEquals(1L, game.shakeToken)
            assertTrue(game.rows.isEmpty()) // no row consumed
            assertEquals("XYZQW", game.currentGuess) // the typed guess is kept
            assertEquals(5, game.stars) // no star cost

            // Rule 6: the next player action retires the transient message; the
            // shake token is monotonic (never reset).
            vm.onTypeLetter('A')
            game = gameOf(vm.state.value)
            assertNull(game.message)
            assertEquals(1L, game.shakeToken)
        }

    @Test
    fun `consecutive rejections each bump the shake token so the shake re-triggers`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            typeWord(vm, "XYZQW")
            vm.onSubmit()
            assertEquals(1L, gameOf(vm.state.value).shakeToken)
            // Submit the same invalid guess again (no action in between).
            vm.onSubmit()
            val game = gameOf(vm.state.value)
            assertEquals(2L, game.shakeToken)
            assertEquals(WordleMessage.NotInWordList, game.message)
        }

    @Test
    fun `a rejected submit's message is cleared by delete, type and hint`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // delete clears it
            run {
                val vm = viewModel()
                advanceUntilIdle()
                typeWord(vm, "XYZQW")
                vm.onSubmit()
                assertEquals(WordleMessage.NotInWordList, gameOf(vm.state.value).message)
                vm.onDeleteLetter()
                assertNull(gameOf(vm.state.value).message)
            }
            // type clears it (a 6th letter is rejected by the engine, but the action
            // still retires the transient message — rule 6).
            run {
                val vm = viewModel()
                advanceUntilIdle()
                typeWord(vm, "XYZQW")
                vm.onSubmit()
                vm.onTypeLetter('A')
                assertNull(gameOf(vm.state.value).message)
            }
            // hint clears it
            run {
                val vm = viewModel()
                advanceUntilIdle()
                typeWord(vm, "XYZQW")
                vm.onSubmit()
                vm.onHintOpened()
                assertNull(gameOf(vm.state.value).message)
            }
        }

    @Test
    fun `an already-guessed word shows the message, consumes no row and costs no star`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            typeWord(vm, "CRIMP")
            vm.onSubmit() // wrong → one row; the first wrong guess is free (D50)
            var game = gameOf(vm.state.value)
            assertEquals(1, game.rows.size)
            assertEquals(5, game.stars)

            // Type the same word again and submit.
            typeWord(vm, "CRIMP")
            vm.onSubmit()
            game = gameOf(vm.state.value)
            assertEquals(WordleMessage.AlreadyGuessed, game.message)
            assertEquals(1, game.rows.size) // no new row
            assertEquals(5, game.stars) // no star cost
            assertEquals(0L, game.shakeToken) // no shake for already-guessed
        }

    @Test
    fun `a first wrong guess consumes a row, keeps all stars, recomputes feedback and marks the row`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            typeWord(vm, "CRIMP")
            vm.onSubmit()
            val game = gameOf(vm.state.value)

            assertEquals(1, game.rows.size)
            assertEquals("CRIMP", game.rows[0].guess)
            // CRIMP vs ZILCH: C yellow, R gray, I yellow, M gray, P gray.
            assertEquals(
                listOf(
                    WordleTile.Present, WordleTile.Absent, WordleTile.Present,
                    WordleTile.Absent, WordleTile.Absent,
                ),
                game.rows[0].feedback,
            )
            assertEquals(1, game.guessesUsed)
            assertEquals(5, game.guessesLeft)
            assertEquals(5, game.stars) // the first wrong guess is free (D50)
            assertEquals(0, game.lastSubmitRow) // the row is marked for the flip reveal
            // Keyboard best-feedback: C/I yellow, R/M/P gray.
            assertEquals(WordleTile.Present, game.letterStates['C'])
            assertEquals(WordleTile.Absent, game.letterStates['R'])
            assertEquals(WordleTile.Present, game.letterStates['I'])
            assertEquals(WordleTile.Absent, game.letterStates['M'])
            assertEquals(WordleTile.Absent, game.letterStates['P'])
        }

    @Test
    fun `a win ends the game, stops the clock and sends the result once with the wordle key`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(elapsedRealtime = ticker::read)
            advanceUntilIdle()
            vm.onGameVisible(true)

            ticker.nowMs += 95_400
            vm.onHintOpened() // 4 stars (hint cracked one)
            typeWord(vm, "ZILCH") // the solution
            vm.onSubmit()
            ticker.nowMs += 60_000 // after the finish: does not count

            val ended = vm.state.value as WordleUiState.Ended
            assertEquals(GameOutcome.Won, ended.outcome)
            assertEquals(95_400L, ended.game.elapsedMs)
            assertFalse(ended.game.timerRunning)
            assertTrue(ended.showLeaderboardSoon)
            assertEquals(4, ended.game.stars) // 5 - 0 wrong - 1 hint

            awaitSubmissions(1)
            val (date, sent) = api.submissions.single()
            assertEquals(melbourneToday, date)
            assertEquals("player-alex-0001", sent.playerId)
            assertEquals("Alex", sent.name)
            assertEquals("wordle", sent.game) // lands on the Wordle board
            assertEquals(4, sent.stars)
            assertTrue(sent.solved)
            assertEquals(95, sent.seconds)
            awaitSavedWordleGame(melbourneToday) { it.resultSubmitted && it.elapsedMs == 95_400L }

            vm.onLeaderboardAutoShown()
            assertFalse((vm.state.value as WordleUiState.Ended).showLeaderboardSoon)

            // Reopening the finished game neither re-sends nor auto-shows the board.
            val again = viewModel(elapsedRealtime = ticker::read)
            advanceUntilIdle()
            val reopened = again.state.value as WordleUiState.Ended
            assertFalse(reopened.showLeaderboardSoon)
            assertEquals(95_400L, reopened.game.elapsedMs)
            advanceUntilIdle()
            assertEquals(1, api.submissions.size)
        }

    @Test
    fun `six wrong guesses lose the game with no stars`() = runTest(mainDispatcherRule.testDispatcher) {
        val vm = viewModel()
        advanceUntilIdle()
        listOf("CRIMP", "CHASE", "SLATE", "AUDIO", "ROUND", "MOUNT").forEach {
            typeWord(vm, it)
            vm.onSubmit()
        }
        val ended = vm.state.value as WordleUiState.Ended
        assertEquals(GameOutcome.Lost, ended.outcome)
        assertEquals(6, ended.game.guessesUsed)
        assertEquals(0, ended.game.guessesLeft)
        assertEquals(0, ended.game.stars) // a loss breaks all (D34)
    }

    // ------------------------------------------------------------------
    // Hint (D34)
    // ------------------------------------------------------------------

    @Test
    fun `opening the hint cracks a star on the first tap and is free after, persisted`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            assertEquals(5, gameOf(vm.state.value).stars)

            vm.onHintOpened()
            var game = gameOf(vm.state.value)
            assertEquals(4, game.stars)
            assertEquals(5, game.starsShown) // not animated yet
            assertTrue(game.hintUsed)
            awaitSavedWordleGame(melbourneToday) { it.hintUsed }

            vm.onHintOpened() // second open: free
            vm.onStarsShown(4)
            // onStarsShown only records the count (like Connections); a following
            // player action republishes it into the state.
            vm.onTypeLetter('C')
            game = gameOf(vm.state.value)
            assertEquals(4, game.stars)
            assertEquals(4, game.starsShown)
        }

    // ------------------------------------------------------------------
    // D30 persistence: in-progress state survives process death + fingerprint
    // ------------------------------------------------------------------

    @Test
    fun `in-progress state survives ViewModel recreation — guesses, typed guess, stars, hint`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()
            vm1.onHintOpened() // hintUsed → 4 stars
            typeWord(vm1, "CRIM") // a partially typed guess (not submitted)
            awaitSavedWordleGame(melbourneToday) { it.currentGuess == "CRIM" && it.hintUsed }

            // Process death: a NEW ViewModel from the same repository/Room.
            val vm2 = viewModel()
            advanceUntilIdle()
            val restored = gameOf(settled(vm2))
            assertEquals("CRIM", restored.currentGuess)
            assertTrue(restored.hintUsed)
            assertEquals(4, restored.stars)
            assertEquals(4, restored.starsShown) // restored games start settled
            assertNull(restored.lastSubmitRow) // nothing to animate on a restore
            check(vm2.state.value is WordleUiState.Playing)
        }

    @Test
    fun `submitted wrong guesses and the lost star survive recreation`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()
            typeWord(vm1, "CRIMP")
            vm1.onSubmit()
            typeWord(vm1, "CHASE")
            vm1.onSubmit() // the second wrong guess cracks a star (D50)
            awaitSavedWordleGame(melbourneToday) { it.guessesUsed == 2 }

            val vm2 = viewModel()
            advanceUntilIdle()
            val restored = gameOf(settled(vm2))
            assertEquals(2, restored.rows.size)
            assertEquals("CRIMP", restored.rows[0].guess)
            assertEquals(2, restored.guessesUsed)
            assertEquals(4, restored.stars)
            assertNull(restored.message) // transient feedback is never persisted
            assertEquals(0L, restored.shakeToken)
            assertNull(restored.lastSubmitRow) // settled on restore
        }

    @Test
    fun `a won game is restored as won — reopened, with no auto-show`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()
            typeWord(vm1, "ZILCH")
            vm1.onSubmit()
            check(vm1.state.value is WordleUiState.Ended)
            awaitSavedWordleGame(melbourneToday) { it.outcome == SavedOutcome.Won }

            val vm2 = viewModel()
            advanceUntilIdle()
            val state = settled(vm2)
            check(state is WordleUiState.Ended) { "expected Ended after restore, got $state" }
            assertEquals(GameOutcome.Won, state.outcome)
            assertFalse(state.showLeaderboardSoon) // reopened → no auto-open
        }

    @Test
    fun `a lost game is restored as lost`() = runTest(mainDispatcherRule.testDispatcher) {
        val vm1 = viewModel()
        advanceUntilIdle()
        listOf("CRIMP", "CHASE", "SLATE", "AUDIO", "ROUND", "MOUNT").forEach {
            typeWord(vm1, it)
            vm1.onSubmit()
        }
        check(vm1.state.value is WordleUiState.Ended)
        awaitSavedWordleGame(melbourneToday) { it.outcome == SavedOutcome.Lost }

        val vm2 = viewModel()
        advanceUntilIdle()
        val state = settled(vm2)
        check(state is WordleUiState.Ended)
        assertEquals(GameOutcome.Lost, state.outcome)
        assertEquals(0, gameOf(state).stars)
    }

    /**
     * The W4 fingerprint: the server replaces the puzzle for the same date (source
     * correction/rescue, scraper re-run) → the saved row's solution no longer
     * matches → a NEW ViewModel starts a FRESH game instead of restoring state
     * that references a different word.
     */
    @Test
    fun `a replaced puzzle for the same date starts a fresh game`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()
            typeWord(vm1, "CRIMP")
            vm1.onSubmit()
            val saved = awaitSavedWordleGame(melbourneToday) { it.guessesUsed == 1 }
            assertEquals("ZILCH", saved.solution)

            // The server now serves a DIFFERENT solution for the same date.
            api.wordlePuzzleResponse = TestFixtures.wordle().copy(solution = "CRANE")

            val vm2 = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm2))
            assertEquals(0, game.guessesUsed) // fresh: no restored rows
            assertTrue(game.rows.isEmpty())
            check(vm2.state.value is WordleUiState.Playing)
        }

    /** Positive control: the SAME puzzle re-served must restore exactly. */
    @Test
    fun `an unchanged puzzle still restores exactly`() = runTest(mainDispatcherRule.testDispatcher) {
        val vm1 = viewModel()
        advanceUntilIdle()
        typeWord(vm1, "CRIMP")
        vm1.onSubmit()
        awaitSavedWordleGame(melbourneToday) { it.guessesUsed == 1 }

        // The server re-serves the identical payload.
        api.wordlePuzzleResponse = TestFixtures.wordle()

        val vm2 = viewModel()
        advanceUntilIdle()
        val restored = gameOf(settled(vm2))
        assertEquals(1, restored.rows.size)
        assertEquals("CRIMP", restored.rows[0].guess)
        assertEquals(5, restored.stars)
    }

    /**
     * sourceId-null puzzles fall back to the solution: same word → restore; a
     * different word → fresh game.
     */
    @Test
    fun `sourceId-null puzzles fall back to the solution fingerprint`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val noId = TestFixtures.wordle().copy(sourceId = null)
            api.wordlePuzzleResponse = noId

            val vm1 = viewModel()
            advanceUntilIdle()
            typeWord(vm1, "CRIMP")
            vm1.onSubmit()
            val saved = awaitSavedWordleGame(melbourneToday) { it.guessesUsed == 1 && it.sourceId == null }
            assertEquals("ZILCH", saved.solution)

            // Same solution, still no source_id → restore.
            val vm2 = viewModel()
            advanceUntilIdle()
            assertEquals(1, gameOf(settled(vm2)).rows.size)

            // A different solution → fresh game.
            api.wordlePuzzleResponse = noId.copy(solution = "CRANE")
            val vm3 = viewModel()
            advanceUntilIdle()
            assertEquals(0, gameOf(settled(vm3)).guessesUsed)
        }

    /**
     * Pre-change behaviour (documented, mirrors Connections): a row written
     * before the W4 identity change carries no solution — it decodes with the
     * identity null and is treated as unverifiable → fresh game.
     */
    @Test
    fun `a pre-change saved row without identity starts a fresh game`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // Exactly the JSON shape SavedWordleGameState had before the W4 change.
            db.wordleGameStateDao().upsert(
                WordleGameStateEntity(
                    date = melbourneToday,
                    stateJson =
                        """{"guesses":["CRIMP"],"currentGuess":"","guessesUsed":1,"solved":false,"outcome":"Ongoing","stars":4,"hintUsed":false,"elapsedMs":0,"resultSubmitted":false}""",
                    savedAt = 0L,
                ),
            )
            // The real codec decodes the pre-change row with a null solution.
            val decoded = repository.loadWordleGame(melbourneToday)
            assertNotNull(decoded)
            assertNull(decoded!!.solution)
            assertEquals(1, decoded.guessesUsed) // the stale state IS there …

            val vm = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm))
            // … but unverifiable identity → fresh game, not the stale state.
            assertEquals(0, game.guessesUsed)
            assertTrue(game.rows.isEmpty())
        }

    // ------------------------------------------------------------------
    // D35: play clock and the leaderboard result
    // ------------------------------------------------------------------

    @Test
    fun `the clock only runs while the game is on screen`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(elapsedRealtime = ticker::read)
            advanceUntilIdle()

            ticker.nowMs += 5_000 // not on screen yet: does not count
            vm.onGameVisible(true)
            ticker.nowMs += 30_000
            vm.onGameVisible(false) // minimised
            ticker.nowMs += 600_000 // away for ten minutes: does not count
            vm.onGameVisible(true)
            ticker.nowMs += 12_000
            vm.onTypeLetter('C')

            val game = gameOf(vm.state.value)
            assertEquals(42_000L, game.elapsedMs)
            assertTrue(game.timerRunning)
        }

    @Test
    fun `a loss is sent with no stars on the wordle board`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel(elapsedRealtime = TestTicker()::read)
            advanceUntilIdle()
            listOf("CRIMP", "CHASE", "SLATE", "AUDIO", "ROUND", "MOUNT").forEach {
                typeWord(vm, it)
                vm.onSubmit()
            }
            awaitSubmissions(1)
            val sent = api.submissions.single().second
            assertEquals(0, sent.stars)
            assertFalse(sent.solved)
            assertEquals("wordle", sent.game)
        }

    @Test
    fun `giving up ends the game with no stars and is never sent, even after reopening`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            settled(vm)
            typeWord(vm, "crimp")
            vm.onSubmit()
            vm.onTypeLetter('s')

            assertTrue(vm.onGiveUp())
            advanceUntilIdle()

            val ended = vm.state.value as WordleUiState.Ended
            assertEquals(GameOutcome.Lost, ended.outcome)
            assertTrue(ended.game.gaveUp)
            assertEquals(0, ended.game.stars)
            assertEquals(1, ended.game.rows.size)
            assertFalse(ended.game.timerRunning)
            assertFalse("the leaderboard does not open by itself", ended.showLeaderboardSoon)
            assertFalse("a finished game cannot be given up", vm.onGiveUp())

            // Reopening keeps the give-up and still sends nothing.
            val reopened = viewModel()
            advanceUntilIdle()
            val restored = reopened.state.value as WordleUiState.Ended
            assertTrue(restored.game.gaveUp)
            assertEquals(0, restored.game.stars)
            // Opening the leaderboard asks the repository to send as well.
            assertNull(repository.submitResultIfNeeded(melbourneToday, alex, "wordle"))
            assertEquals(0, api.submissions.size)
        }

    @Test
    fun `giving up after a win changes nothing`() = runTest(mainDispatcherRule.testDispatcher) {
        val vm = viewModel()
        advanceUntilIdle()
        typeWord(vm, "zilch")
        vm.onSubmit()

        assertFalse(vm.onGiveUp())
        advanceUntilIdle()

        val ended = vm.state.value as WordleUiState.Ended
        assertEquals(GameOutcome.Won, ended.outcome)
        assertFalse(ended.game.gaveUp)
    }

    @Test
    fun `a result that could not be sent goes when the game is reopened`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.submitFailure = FakeWordGamesApi.offline()
            val vm = viewModel(elapsedRealtime = TestTicker()::read)
            advanceUntilIdle()
            typeWord(vm, "ZILCH")
            vm.onSubmit()
            awaitSavedWordleGame(melbourneToday) {
                it.outcome == SavedOutcome.Won && !it.resultSubmitted
            }
            assertTrue(api.submissions.isEmpty())

            api.submitFailure = null
            val vm2 = viewModel(elapsedRealtime = TestTicker()::read)
            advanceUntilIdle()
            awaitSubmissions(1)
            awaitSavedWordleGame(melbourneToday) { it.resultSubmitted }
        }

    @Test
    fun `without a player nothing is sent`() = runTest(mainDispatcherRule.testDispatcher) {
        val vm = viewModel(player = { null }) // no player
        advanceUntilIdle()
        typeWord(vm, "ZILCH")
        vm.onSubmit()
        awaitSavedWordleGame(melbourneToday) { it.outcome == SavedOutcome.Won }
        advanceUntilIdle()
        assertTrue(api.submissions.isEmpty())
    }

    // ------------------------------------------------------------------
    // Rule-6 robustness: unexpected failures end in a terminal Error state;
    // cancellation always propagates.
    // ------------------------------------------------------------------

    @Test
    fun `a generic runtime failure at the HTTP boundary ends in a terminal error`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.wordlePuzzleFailure = RuntimeException("boom")
            val vm = viewModel()
            advanceUntilIdle()
            val state = settled(vm)
            check(state is WordleUiState.Error) { "expected Error, got $state" }
            assertEquals("boom", (state as WordleUiState.Error).message)
        }

    @Test
    fun `cancellation at the HTTP boundary leaves no error state and does not crash`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.wordlePuzzleFailure = CancellationException("scope cancelled")
            val vm = viewModel()
            advanceUntilIdle()
            check(vm.state.value is WordleUiState.Loading) {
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