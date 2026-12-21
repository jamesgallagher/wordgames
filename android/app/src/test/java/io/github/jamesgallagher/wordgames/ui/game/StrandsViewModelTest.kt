package io.github.jamesgallagher.wordgames.ui.game

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.repo.SavedStrandsGameState
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.remote.dto.StrandsPuzzleResponse
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.game.Cell
import io.github.jamesgallagher.wordgames.domain.game.EarnedHintResult
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.StrandsFeedback
import io.github.jamesgallagher.wordgames.domain.game.StrandsGame
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.MainDispatcherRule
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import io.github.jamesgallagher.wordgames.ui.hint.StrandsGiveUpCard
import io.github.jamesgallagher.wordgames.ui.hint.strandsGiveUpCard
import io.github.jamesgallagher.wordgames.ui.hint.strandsGiveUpDescription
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
 * T4 board ViewModel against the real repository + real in-memory Room + fake
 * HTTP boundary + fixed clock (AGENTS.md D26: only the HTTP seam and the clock
 * are fakes; the repository, codecs and [StrandsGame] engine run for real).
 * Mirrors [WordleViewModelTest]'s deterministic harness: [MainDispatcherRule]
 * owns Dispatchers.Main and the ViewModelStore, time is driven by
 * `runTest` + `advanceUntilIdle()` — no sleeping, no polling (D41).
 *
 * The board is the recorded 8×6 Strands fixture; [bonusPaths] are real adjacent
 * traces on that board whose words are in the served `valid_words` (the fixture
 * is extended at the HTTP boundary with five more traceable words so hint
 * banking can be exercised past the first earned hint).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StrandsViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09,
    // matching the recorded Strands fixture.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val melbourneToday = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    /** This install's player (D35); the id is random per install in production. */
    private val alex = PlayerIdentity(id = "player-alex-0001", name = "Alex")

    /** A hand-turned monotonic clock for the play timer. */
    private class TestTicker(var nowMs: Long = 1_000_000) {
        fun read(): Long = nowMs
    }

    /** Adjacent traces on the fixture board that spell valid non-theme words. */
    private val bonusPaths: Map<String, List<Cell>> = mapOf(
        "ADDLE" to cells(3 to 0, 4 to 1, 5 to 1, 5 to 2, 5 to 3),
        "ADDU" to cells(3 to 0, 4 to 1, 5 to 1, 6 to 2),
        "ADDER" to cells(3 to 0, 4 to 1, 5 to 1, 6 to 0, 7 to 0),
        "ADDERS" to cells(3 to 0, 4 to 1, 5 to 1, 6 to 0, 7 to 0, 7 to 1),
        "PUDD" to cells(6 to 1, 6 to 2, 5 to 1, 4 to 1),
        "DULL" to cells(5 to 1, 6 to 2, 5 to 2, 4 to 3),
        "PULL" to cells(6 to 1, 6 to 2, 5 to 2, 4 to 3),
        "DUEL" to cells(4 to 1, 3 to 1, 2 to 2, 2 to 3),
        "PLEA" to cells(3 to 3, 4 to 3, 5 to 3, 6 to 4),
    )

    /** The recorded payload plus the extra traceable words (fake HTTP seam). */
    private fun richFixture(): StrandsPuzzleResponse {
        val base = TestFixtures.strands()
        return base.copy(validWords = (base.validWords + bonusPaths.keys).distinct())
    }

    private fun cells(vararg pairs: Pair<Int, Int>): List<Cell> =
        pairs.map { (row, col) -> Cell(row, col) }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = WordGamesDatabase.inMemory(context, queryExecutor = DIRECT_QUERY_EXECUTOR)
        api = FakeWordGamesApi().apply { strandsPuzzleResponse = richFixture() }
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
            FileArtworkCache(context.filesDir),
            clock,
        )
    }

    @After
    fun tearDown() {
        mainDispatcherRule.advanceUntilIdle()
        db.close()
    }

    private var viewModelCount = 0

    private fun viewModel(elapsedRealtime: () -> Long = { System.currentTimeMillis() }): StrandsViewModel {
        val key = "strands-view-model-${viewModelCount++}"
        return ViewModelProvider(
            mainDispatcherRule.store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    StrandsViewModel(repository, { alex }, elapsedRealtime) as T
            },
        )[key, StrandsViewModel::class.java]
    }

    private fun settled(vm: StrandsViewModel): StrandsUiState {
        check(vm.state.value !is StrandsUiState.Loading) { "ViewModel did not settle" }
        return vm.state.value
    }

    private fun gameOf(state: StrandsUiState): StrandsGameUiState = when (state) {
        is StrandsUiState.Playing -> state.game
        is StrandsUiState.Ended -> state.game
        else -> error("expected a game state, got $state")
    }

    /** Tap each letter then tap the last one again to submit (plan §1.2). */
    private fun traceByTaps(vm: StrandsViewModel, path: List<Cell>) {
        path.forEach { vm.onTap(it) }
        vm.onTap(path.last())
    }

    /** One drag gesture: down on the first cell, move through the rest, release. */
    private fun traceByDrag(vm: StrandsViewModel, path: List<Cell>) {
        vm.onDragStart(path.first())
        path.drop(1).forEach { vm.onDragTo(it) }
        vm.onRelease()
    }

    private fun findBonus(vm: StrandsViewModel, vararg words: String) {
        words.forEach { traceByTaps(vm, bonusPaths.getValue(it)) }
    }

    /** The exact cell path of an answer on the recorded board. */
    private fun answerCells(word: String): List<Cell> {
        val fixture = TestFixtures.strands()
        val answer = when (word) {
            "WETWEATHER" -> fixture.crossing
            else -> fixture.themes.first { it.word == word }
        }
        return answer!!.cells.map { Cell(it[0], it[1]) }
    }

    private fun findAnswer(vm: StrandsViewModel, word: String) = traceByTaps(vm, answerCells(word))

    /** A 25-cell snake — long enough for the TooLong outcome (plan §1.2). */
    private fun longSnake(): List<Cell> = (0..4).flatMap { row ->
        (0..5).map { col -> Cell(row, if (row % 2 == 0) col else 5 - col) }
    }

    private suspend fun TestScope.awaitSaved(date: String = melbourneToday): SavedStrandsGameState {
        advanceUntilIdle()
        return repository.loadStrandsGame(date) ?: error("no saved Strands game for $date")
    }

    /** Drains the scheduler, then asserts the submission count (no polling). */
    private suspend fun TestScope.awaitSubmissions(count: Int) {
        advanceUntilIdle()
        check(api.submissions.size >= count) {
            "expected $count submission(s), got ${api.submissions}"
        }
    }

    /** Find all seven answers in order (the last one wins the game). */
    private fun win(vm: StrandsViewModel) {
        listOf(
            "STORM", "CLOUDS", "PUDDLE", "SPLASH", "DROPLET", "UMBRELLA", "WETWEATHER",
        ).forEach { findAnswer(vm, it) }
    }

    private companion object {
        val DIRECT_QUERY_EXECUTOR = Executor { it.run() }
    }

    // ------------------------------------------------------------------
    // Loading: Melbourne date, offline, not-found, error, uniform guard
    // ------------------------------------------------------------------

    @Test
    fun `today's strands board loads through the melbourne-date clock`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(vm))

            assertEquals(melbourneToday, game.puzzleDate)
            assertEquals(1, game.puzzleNumber)
            assertEquals("Bring a brolly", game.clue)
            assertEquals(8, game.rows.size)
            assertEquals(6, game.rows.first().length)
            assertEquals("WET WEATHER", game.crossingDisplay)
            assertTrue(game.path.isEmpty())
            assertEquals("", game.pathWord)
            assertTrue(game.foundWords.isEmpty())
            assertTrue(game.foundAnswers.isEmpty())
            assertTrue(game.bonusWords.isEmpty())
            assertEquals(0, game.foundCount)
            assertEquals(7, game.totalCount) // 6 themes + the crossing word
            assertEquals(0, game.meter)
            assertEquals(0, game.hintsAvailable)
            assertEquals(5, game.stars)
            assertFalse(game.bulbUsed)
            assertNull(game.feedback)
            assertNull(game.hintNotice)
            assertFalse(game.timerRunning)
            assertEquals(GameOutcome.Ongoing, game.outcome)
            assertEquals(1, api.strandsPuzzleCalls)
        }

    @Test
    fun `offline with a cache seeded for the melbourne date is still playable`() =
        runTest(mainDispatcherRule.testDispatcher) {
            repository.loadTodayStrandsPuzzle() // warm the cache
            api.strandsPuzzleFailure = FakeWordGamesApi.offline()

            val vm = viewModel()
            advanceUntilIdle()
            assertEquals(melbourneToday, gameOf(settled(vm)).puzzleDate)
            findBonus(vm, "ADDLE")
            assertEquals(StrandsFeedback.NonTheme, gameOf(vm.state.value).feedback)
        }

    @Test
    fun `no strands puzzle yet (404) is a friendly not-found state`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.strandsPuzzleFailure = FakeWordGamesApi.httpError(404)
            val vm = viewModel()
            advanceUntilIdle()
            assertEquals(StrandsUiState.NoPuzzle, settled(vm))
        }

    @Test
    fun `error state and retry recover`() = runTest(mainDispatcherRule.testDispatcher) {
        api.strandsPuzzleFailure = FakeWordGamesApi.offline() // cold cache
        val vm = viewModel()
        advanceUntilIdle()
        check(settled(vm) is StrandsUiState.Error) { "expected Error, got ${vm.state.value}" }

        api.strandsPuzzleFailure = null
        vm.load()
        advanceUntilIdle()
        assertEquals(melbourneToday, gameOf(settled(vm)).puzzleDate)
    }

    @Test
    fun `an unexpected load exception ends in the terminal error state`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.strandsPuzzleFailure = IllegalStateException("malformed payload")
            val vm = viewModel()
            advanceUntilIdle()
            val state = settled(vm)
            check(state is StrandsUiState.Error) { "expected Error, got $state" }
            assertEquals("malformed payload", state.message)
        }

    // ------------------------------------------------------------------
    // Feedback lifecycle: a toast for every outcome, cleared next action
    // ------------------------------------------------------------------

    @Test
    fun `too short has a toast and the next tap retires it`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            traceByTaps(vm, cells(0 to 0, 0 to 1, 0 to 2))
            val game = gameOf(vm.state.value)
            assertEquals(StrandsFeedback.TooShort, game.feedback)
            assertEquals("WTH", game.feedbackWord)
            assertEquals("Too short — at least 4 letters", strandsFeedbackText(game.feedback!!, game.feedbackWord))
            assertEquals(1, game.feedbackToken)

            vm.onTap(Cell(3, 0))
            assertNull(gameOf(vm.state.value).feedback)
            assertTrue(gameOf(vm.state.value).path.isNotEmpty())
        }

    @Test
    fun `a 25-letter drag is reported as too long and its path cleared`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            traceByDrag(vm, longSnake().take(25))
            assertEquals(StrandsFeedback.TooLong, gameOf(vm.state.value).feedback)
            assertTrue(gameOf(vm.state.value).path.isEmpty())
        }

    @Test
    fun `a non-word has the not-in-word-list toast`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            traceByTaps(vm, cells(0 to 0, 0 to 1, 0 to 2, 0 to 3))
            assertEquals(StrandsFeedback.NotAWord, gameOf(vm.state.value).feedback)
            assertEquals("Not in the word list", strandsFeedbackText(StrandsFeedback.NotAWord, "WTHS"))
        }

    @Test
    fun `a repeated word is already found and does not feed the meter`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, "ADDLE", "ADDLE")
            val game = gameOf(vm.state.value)
            assertEquals(StrandsFeedback.AlreadyFound, game.feedback)
            assertEquals(listOf("ADDLE"), game.bonusWords)
            assertEquals(1, game.meter)
        }

    @Test
    fun `a bonus word reports NonTheme, feeds the meter and flashes`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, "ADDLE")
            val game = gameOf(vm.state.value)
            assertEquals(StrandsFeedback.NonTheme, game.feedback)
            assertEquals("ADDLE", game.feedbackWord)
            assertEquals(listOf("ADDLE"), game.bonusWords)
            assertEquals(1, game.meter)
            assertEquals(0, game.hintsAvailable)
            assertEquals(1L, game.feedbackToken)
        }

    @Test
    fun `a theme word fills its cells and keeps its connector path`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findAnswer(vm, "STORM")
            val game = gameOf(vm.state.value)
            assertEquals(StrandsFeedback.Theme, game.feedback)
            assertEquals(listOf("STORM"), game.foundWords)
            assertEquals(1, game.foundCount)
            assertEquals(1, game.foundAnswers.size)
            assertEquals("STORM", game.foundAnswers[0].word)
            assertFalse(game.foundAnswers[0].crossing)
            assertEquals(answerCells("STORM"), game.foundAnswers[0].cells)
            assertEquals("STORM found!", strandsFeedbackText(game.feedback!!, game.feedbackWord))
        }

    @Test
    fun `the crossing word fills with the second colour and uses its display form`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findAnswer(vm, "WETWEATHER")
            val game = gameOf(vm.state.value)
            assertEquals(StrandsFeedback.Crossing, game.feedback)
            assertEquals(1, game.foundAnswers.size)
            assertTrue(game.foundAnswers[0].crossing)
            assertEquals(answerCells("WETWEATHER"), game.foundAnswers[0].cells)
            assertEquals(
                "WET WEATHER — the crossing word!",
                strandsFeedbackText(game.feedback!!, game.feedbackWord, game.crossingDisplay),
            )
        }

    @Test
    fun `identical submissions each replay the toast token`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            traceByTaps(vm, cells(0 to 0, 0 to 1, 0 to 2))
            val first = gameOf(vm.state.value).feedbackToken
            traceByTaps(vm, cells(0 to 0, 0 to 1, 0 to 2))
            val second = gameOf(vm.state.value).feedbackToken
            assertEquals(first + 1, second)
            assertEquals(StrandsFeedback.TooShort, gameOf(vm.state.value).feedback)
        }

    @Test
    fun `a fresh drag gesture retires the previous toast and any hint notice`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, "ADDLE", "ADDU", "ADDER")
            assertEquals(EarnedHintResult.Circled, vm.onUseEarnedHint())
            assertNotNull(gameOf(vm.state.value).hintNotice)

            vm.onDragStart(null) // finger landed in a gap
            assertNull(gameOf(vm.state.value).feedback)
            assertNull(gameOf(vm.state.value).hintNotice)
            assertTrue(gameOf(vm.state.value).path.isEmpty())
        }

    @Test
    fun `bulb, hint and give-up each retire a stale toast`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, "ADDLE")
            assertEquals(StrandsFeedback.NonTheme, gameOf(vm.state.value).feedback)
            vm.onHintOpened()
            assertNull(gameOf(vm.state.value).feedback)

            findBonus(vm, "ADDU", "ADDER")
            assertEquals(EarnedHintResult.Circled, vm.onUseEarnedHint())
            findBonus(vm, "ADDERS")
            vm.onGiveUp()
            assertNull(gameOf(vm.state.value).feedback)
            assertNull(gameOf(vm.state.value).hintNotice)
        }

    // ------------------------------------------------------------------
    // Tap and drag path semantics (plan §1.2/§7.2)
    // ------------------------------------------------------------------

    @Test
    fun `tap mode extends the path and shows the traced word`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            listOf(Cell(3, 0), Cell(4, 1), Cell(5, 1), Cell(5, 2)).forEach { vm.onTap(it) }
            assertEquals("ADDL", gameOf(vm.state.value).pathWord)
            assertEquals(4, gameOf(vm.state.value).path.size)
        }

    @Test
    fun `tapping the last selected letter submits`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            traceByTaps(vm, bonusPaths.getValue("ADDLE"))
            assertEquals(StrandsFeedback.NonTheme, gameOf(vm.state.value).feedback)
            assertTrue(gameOf(vm.state.value).path.isEmpty())
        }

    @Test
    fun `tapping a letter already in the path cuts back to it`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            listOf(Cell(3, 0), Cell(4, 1), Cell(5, 1), Cell(5, 2)).forEach { vm.onTap(it) }
            vm.onTap(Cell(4, 1))
            assertEquals("AD", gameOf(vm.state.value).pathWord)
            assertEquals(cells(3 to 0, 4 to 1), gameOf(vm.state.value).path)
        }

    @Test
    fun `tapping the only selected letter again clears the path`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onTap(Cell(3, 0))
            vm.onTap(Cell(3, 0))
            assertTrue(gameOf(vm.state.value).path.isEmpty())
            assertNull(gameOf(vm.state.value).feedback)
        }

    @Test
    fun `tapping a non-adjacent letter starts a new path there`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onTap(Cell(3, 0))
            vm.onTap(Cell(0, 5))
            assertEquals(listOf(Cell(0, 5)), gameOf(vm.state.value).path)
            assertEquals("L", gameOf(vm.state.value).pathWord)
        }

    @Test
    fun `a drag extends and release submits`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            traceByDrag(vm, bonusPaths.getValue("ADDU"))
            assertEquals(StrandsFeedback.NonTheme, gameOf(vm.state.value).feedback)
            assertEquals("ADDU", gameOf(vm.state.value).feedbackWord)
        }

    @Test
    fun `dragging back onto the previous cell steps back one letter`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onDragStart(Cell(3, 0))
            vm.onDragTo(Cell(4, 1))
            vm.onDragTo(Cell(5, 1))
            assertEquals("ADD", gameOf(vm.state.value).pathWord)
            vm.onDragTo(Cell(4, 1)) // backtrack
            assertEquals("AD", gameOf(vm.state.value).pathWord)
            vm.onDragTo(Cell(5, 1))
            vm.onDragTo(Cell(5, 2))
            vm.onDragTo(Cell(5, 3))
            vm.onRelease()
            assertEquals(StrandsFeedback.NonTheme, gameOf(vm.state.value).feedback)
            assertEquals("ADDLE", gameOf(vm.state.value).feedbackWord)
        }

    @Test
    fun `a drag start discards a path built by taps`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            listOf(Cell(3, 0), Cell(4, 1), Cell(5, 1)).forEach { vm.onTap(it) }
            assertEquals("ADD", gameOf(vm.state.value).pathWord)
            vm.onDragStart(Cell(0, 0)) // a new gesture starts a NEW trace
            assertEquals(listOf(Cell(0, 0)), gameOf(vm.state.value).path)
            vm.onRelease()
            assertTrue(gameOf(vm.state.value).path.isEmpty())
            assertNull(gameOf(vm.state.value).feedback)
        }

    @Test
    fun `a drag that starts in a gap picks up the first registered cell`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onDragStart(null)
            bonusPaths.getValue("ADDU").forEach { vm.onDragTo(it) }
            assertEquals("ADDU", gameOf(vm.state.value).pathWord)
            vm.onRelease()
            assertEquals(StrandsFeedback.NonTheme, gameOf(vm.state.value).feedback)
        }

    @Test
    fun `a one-letter drag release just clears the path`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onDragStart(Cell(3, 0))
            vm.onRelease()
            assertTrue(gameOf(vm.state.value).path.isEmpty())
            assertNull(gameOf(vm.state.value).feedback)
        }

    @Test
    fun `letters of found answers stay selectable for bonus words`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findAnswer(vm, "STORM") // cell (7,1) = S becomes found
            findBonus(vm, "ADDERS") // its last letter reuses that S
            val game = gameOf(vm.state.value)
            assertEquals(StrandsFeedback.NonTheme, game.feedback)
            assertEquals(listOf("STORM"), game.foundWords)
            assertEquals(listOf("ADDERS"), game.bonusWords)
            assertEquals(answerCells("STORM"), game.foundAnswers.single().cells)
            assertEquals(
                StrandsCellVisual.FoundTheme,
                strandsCellVisual(Cell(7, 1), game.path, game.foundAnswers),
            )
        }

    // ------------------------------------------------------------------
    // Hint meter, banking, cap and the two-level hint visuals
    // ------------------------------------------------------------------

    @Test
    fun `three bonus words fill the meter and bank one free hint`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, "ADDLE", "ADDU", "ADDER")
            val game = gameOf(vm.state.value)
            assertEquals(3, game.bonusWords.size)
            assertEquals(0, game.meter)
            assertEquals(1, game.hintsAvailable)
            assertNull(strandsHintBadge(game.hintsAvailable))
            assertEquals(3, strandsMeterFill(game.meter, game.hintsAvailable))
            assertEquals(5, game.stars) // earned hints never cost a star
        }

    @Test
    fun `nine bonus words bank three hints and show the badge`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, *bonusPaths.keys.toTypedArray())
            val game = gameOf(vm.state.value)
            assertEquals(9, game.bonusWords.size)
            assertEquals(0, game.meter)
            assertEquals(3, game.hintsAvailable)
            assertEquals("×3", strandsHintBadge(game.hintsAvailable))
        }

    @Test
    fun `level one circles the shortest unfound theme word`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, "ADDLE", "ADDU", "ADDER")
            assertEquals(EarnedHintResult.Circled, vm.onUseEarnedHint())
            val game = gameOf(vm.state.value)
            assertEquals("STORM", game.hintWord)
            assertEquals(answerCells("STORM"), game.hintCells)
            assertFalse(game.hintOrdered)
            assertEquals(0, game.hintsAvailable)
            assertEquals("A word's letters are circled", game.hintNotice)
            assertEquals(5, game.stars)
            assertEquals(
                "S, row 8 column 2, in free hint",
                strandsCellDescription(game.rows[7][1], 7, 1, StrandsCellVisual.Plain, hinted = true),
            )
        }

    @Test
    fun `level two shows the same word's letter order`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, "ADDLE", "ADDU", "ADDER")
            assertEquals(EarnedHintResult.Circled, vm.onUseEarnedHint())
            findBonus(vm, "PUDD", "DULL", "PULL")
            assertEquals(EarnedHintResult.Ordered, vm.onUseEarnedHint())
            val game = gameOf(vm.state.value)
            assertEquals("STORM", game.hintWord)
            assertEquals(answerCells("STORM"), game.hintCells)
            assertTrue(game.hintOrdered)
            assertEquals("Now follow the letter order", game.hintNotice)
            assertEquals(5, game.stars)
            assertEquals(
                "Free hint, 0 out of 3 non-theme words found, Find the hinted word first, earned with bonus words, never costs a star",
                strandsHintButtonDescription(game.meter, game.hintsAvailable, game.hintOrdered),
            )
        }

    @Test
    fun `a third tap at level two spends nothing and says to find the hinted word`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, "ADDLE", "ADDU", "ADDER")
            vm.onUseEarnedHint()
            findBonus(vm, "PUDD", "DULL", "PULL")
            vm.onUseEarnedHint()
            assertEquals(0, gameOf(vm.state.value).hintsAvailable)
            assertTrue(strandsHintButtonEnabled(0, hintOrdered = true))
            assertEquals(EarnedHintResult.FindHintedWordFirst, vm.onUseEarnedHint())
            assertEquals(FIND_HINTED_WORD_FIRST, gameOf(vm.state.value).hintNotice)
            assertEquals(2, awaitSaved().hintsUsed)
        }

    @Test
    fun `finding the hinted word clears the active hint`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, "ADDLE", "ADDU", "ADDER")
            vm.onUseEarnedHint()
            findAnswer(vm, "STORM")
            val game = gameOf(vm.state.value)
            assertNull(game.hintWord)
            assertTrue(game.hintCells.isEmpty())
            assertFalse(game.hintOrdered)
            assertEquals(1, game.foundCount)
            assertEquals("STORM", game.foundAnswers.single().word)
        }

    @Test
    fun `hints are capped by the answers still to find`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            // Six theme answers found → only the crossing word remains, so at
            // most two hint levels can ever help (plan §2.4).
            listOf("STORM", "CLOUDS", "PUDDLE", "SPLASH", "DROPLET", "UMBRELLA").forEach {
                findAnswer(vm, it)
            }
            findBonus(vm, *bonusPaths.keys.toTypedArray()) // 9 bonus → 3 earned
            assertEquals(2, gameOf(vm.state.value).hintsAvailable)
            assertEquals(EarnedHintResult.Circled, vm.onUseEarnedHint())
            assertEquals("WETWEATHER", gameOf(vm.state.value).hintWord)
            assertEquals(1, gameOf(vm.state.value).hintsAvailable)
            assertEquals(EarnedHintResult.Ordered, vm.onUseEarnedHint())
            assertEquals(0, gameOf(vm.state.value).hintsAvailable)
        }

    @Test
    fun `the crossing word is hinted only after every theme word`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            listOf("STORM", "CLOUDS", "PUDDLE", "SPLASH", "DROPLET", "UMBRELLA").forEach {
                findAnswer(vm, it)
            }
            findBonus(vm, "ADDLE", "ADDU", "ADDER")
            vm.onUseEarnedHint()
            val game = gameOf(vm.state.value)
            assertEquals("WETWEATHER", game.hintWord)
            assertEquals(answerCells("WETWEATHER"), game.hintCells)
            assertFalse(game.hintOrdered)
        }

    @Test
    fun `the hint button's TalkBack description follows the meter`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findBonus(vm, "ADDLE")
            val game = gameOf(vm.state.value)
            assertEquals(
                "Free hint, 1 out of 3 non-theme words found, earned with bonus words, never costs a star",
                strandsHintButtonDescription(game.meter, game.hintsAvailable, game.hintOrdered),
            )
        }

    // ------------------------------------------------------------------
    // Stars, bulb and clock (D34/D35)
    // ------------------------------------------------------------------

    @Test
    fun `the first lightbulb open cracks one star and is persisted`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onHintOpened()
            assertEquals(4, gameOf(vm.state.value).stars)
            assertTrue(gameOf(vm.state.value).bulbUsed)
            vm.onHintOpened()
            assertEquals(4, gameOf(vm.state.value).stars)
            assertTrue(awaitSaved().bulbUsed)
        }

    @Test
    fun `the clock runs only while the board is visible and keeps its elapsed time`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(elapsedRealtime = ticker::read)
            advanceUntilIdle()
            assertFalse(gameOf(vm.state.value).timerRunning)

            ticker.nowMs += 5_000 // not on screen yet: does not count
            vm.onGameVisible(true)
            assertTrue(gameOf(vm.state.value).timerRunning)
            ticker.nowMs += 30_000
            vm.onGameVisible(false) // minimised
            assertFalse(gameOf(vm.state.value).timerRunning)
            assertEquals(30_000L, gameOf(vm.state.value).elapsedMs)
            ticker.nowMs += 600_000 // away for ten minutes: does not count
            vm.onGameVisible(true)
            ticker.nowMs += 12_000
            vm.onTap(Cell(3, 0)) // publishes the running clock

            val game = gameOf(vm.state.value)
            assertEquals(42_000L, game.elapsedMs)
            assertTrue(game.timerRunning)
            assertEquals(42_000L, awaitSaved().elapsedMs)
        }

    @Test
    fun `the clock stops at the last answer and the board ends`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(elapsedRealtime = ticker::read)
            advanceUntilIdle()
            vm.onGameVisible(true)
            listOf(
                "STORM", "CLOUDS", "PUDDLE", "SPLASH", "DROPLET", "UMBRELLA", "WETWEATHER",
            ).forEach { findAnswer(vm, it) }
            val state = vm.state.value
            check(state is StrandsUiState.Ended) { "expected Ended, got $state" }
            assertEquals(GameOutcome.Won, state.outcome)
            assertTrue(state.showEndSequence) // shared D34 celebration runs
            assertEquals(7, state.game.foundCount)
            assertFalse(state.game.timerRunning)
            assertEquals(5, state.game.stars)
            ticker.nowMs += 60_000
            assertEquals(0L, gameOf(vm.state.value).elapsedMs) // frozen after the win
        }

    @Test
    fun `giving up breaks every star and stops the clock`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(elapsedRealtime = ticker::read)
            advanceUntilIdle()
            vm.onGameVisible(true)
            ticker.nowMs += 4_000
            vm.onGiveUp()
            val state = vm.state.value
            check(state is StrandsUiState.Ended) { "expected Ended, got $state" }
            assertEquals(GameOutcome.Lost, state.outcome)
            assertEquals(0, state.game.stars)
            assertTrue(state.game.gaveUp)
            assertFalse(state.game.timerRunning)
            ticker.nowMs += 60_000
            assertEquals(4_000L, gameOf(vm.state.value).elapsedMs)
            assertEquals(4_000L, awaitSaved().elapsedMs)
        }

    // ------------------------------------------------------------------
    // D30 persistence through the screen's ViewModel
    // ------------------------------------------------------------------

    @Test
    fun `state save and restore round-trip through a fresh view model`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(elapsedRealtime = ticker::read)
            advanceUntilIdle()
            vm.onGameVisible(true)
            findAnswer(vm, "STORM")
            findBonus(vm, "ADDLE", "ADDU", "ADDER")
            vm.onUseEarnedHint() // level-1 hint on CLOUDS (STORM is found)
            vm.onHintOpened()
            ticker.nowMs += 9_000
            vm.onGameVisible(false)
            val saved = awaitSaved()
            assertEquals(listOf("STORM"), saved.found)
            assertEquals(listOf("ADDLE", "ADDU", "ADDER"), saved.bonusWords)
            assertEquals("CLOUDS", saved.hintWord)
            assertFalse(saved.hintOrdered)
            assertTrue(saved.bulbUsed)
            assertEquals(9_000L, saved.elapsedMs)
            assertNotNull(saved.boardChecksum)

            val reopened = viewModel(elapsedRealtime = ticker::read)
            advanceUntilIdle()
            val game = gameOf(settled(reopened))
            assertEquals(listOf("STORM"), game.foundWords)
            assertEquals(listOf("ADDLE", "ADDU", "ADDER"), game.bonusWords)
            assertEquals("CLOUDS", game.hintWord)
            assertEquals(answerCells("CLOUDS"), game.hintCells)
            assertFalse(game.hintOrdered)
            assertEquals(4, game.stars)
            assertTrue(game.bulbUsed)
            assertEquals(9_000L, game.elapsedMs)
            assertEquals(listOf("STORM"), game.foundAnswers.map { it.word })
            assertTrue(game.path.isEmpty())
            assertNull(game.feedback) // a restore never resurrects a flash
            assertNull(game.hintNotice)
            assertEquals(GameOutcome.Ongoing, game.outcome)
        }

    @Test
    fun `a reopened finished game shows settled state without the celebration`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            listOf(
                "STORM", "CLOUDS", "PUDDLE", "SPLASH", "DROPLET", "UMBRELLA", "WETWEATHER",
            ).forEach { findAnswer(vm, it) }
            awaitSaved()

            val reopened = viewModel()
            advanceUntilIdle()
            val state = settled(reopened)
            check(state is StrandsUiState.Ended) { "expected Ended, got $state" }
            assertEquals(GameOutcome.Won, state.outcome)
            assertFalse(state.showEndSequence)
            assertEquals(7, state.game.foundCount)
            assertFalse(state.game.timerRunning)
        }

    @Test
    fun `a regenerated board invalidates the saved state`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findAnswer(vm, "STORM")
            findBonus(vm, "ADDLE")
            awaitSaved()

            // The server regenerated the day: the fingerprint no longer matches.
            api.strandsPuzzleResponse = richFixture().copy(clue = "A different clue")
            val reopened = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(reopened))
            assertEquals("A different clue", game.clue)
            assertTrue(game.foundWords.isEmpty())
            assertTrue(game.bonusWords.isEmpty())
            assertNull(game.hintWord)
            assertEquals(0, game.meter)
        }

    // ------------------------------------------------------------------
    // Accessibility: cell labels built from the UI state
    // ------------------------------------------------------------------

    @Test
    fun `the UI state can describe every cell to TalkBack`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findAnswer(vm, "STORM")
            val game = gameOf(vm.state.value)
            assertEquals(
                "W, row 1 column 1",
                strandsCellDescription(game.rows[0][0], 0, 0),
            )
            assertEquals(
                "S, row 8 column 2, found theme word",
                strandsCellDescription(
                    game.rows[7][1], 7, 1,
                    strandsCellVisual(Cell(7, 1), game.path, game.foundAnswers),
                ),
            )
            assertEquals(
                "L, row 8 column 6",
                strandsCellDescription(game.rows[7][5], 7, 5),
            )
            assertEquals("1 of 7 found", strandsCounterText(game.foundCount, game.totalCount))
        }

    // ------------------------------------------------------------------
    // T5 end flow: bulb, give-up, leaderboard submit, 3 s auto-open, reopen
    // ------------------------------------------------------------------

    @Test
    fun `the first bulb open cracks one star and later opens are free, including in the result`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onHintOpened()
            assertEquals(4, gameOf(vm.state.value).stars)
            vm.onHintOpened()
            assertEquals(4, gameOf(vm.state.value).stars)
            win(vm)
            val ended = vm.state.value as StrandsUiState.Ended
            assertEquals(GameOutcome.Won, ended.outcome)
            assertEquals(4, ended.game.stars) // engine's derived value, not recomputed
            awaitSubmissions(1)
            assertEquals(4, api.submissions.single().second.stars)
        }

    @Test
    fun `a win sends the result once with the strands key and marks it submitted`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(elapsedRealtime = ticker::read)
            advanceUntilIdle()
            vm.onGameVisible(true)
            ticker.nowMs += 95_400
            win(vm)

            val ended = vm.state.value as StrandsUiState.Ended
            assertEquals(GameOutcome.Won, ended.outcome)
            assertFalse(ended.game.timerRunning)
            assertTrue(ended.showEndSequence) // shared D34 celebration
            assertTrue(ended.showLeaderboardSoon) // the 3 s auto-open signal
            assertEquals(95_400L, ended.game.elapsedMs)

            awaitSubmissions(1)
            val (date, sent) = api.submissions.single()
            assertEquals(melbourneToday, date)
            assertEquals("player-alex-0001", sent.playerId)
            assertEquals("Alex", sent.name)
            assertEquals("strands", sent.game)
            assertEquals(5, sent.stars) // StrandsGame.starsFor (no bulb)
            assertTrue(sent.solved)
            assertEquals(95, sent.seconds)
            assertTrue(awaitSaved().resultSubmitted)

            vm.onLeaderboardAutoShown()
            assertFalse((vm.state.value as StrandsUiState.Ended).showLeaderboardSoon)
        }

    @Test
    fun `giving up breaks every star and is never sent, even after reopening`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(elapsedRealtime = ticker::read)
            advanceUntilIdle()
            vm.onGameVisible(true)
            ticker.nowMs += 12_050
            vm.onHintOpened() // a bulb before giving up still ends at 0 stars
            vm.onGiveUp()

            val ended = vm.state.value as StrandsUiState.Ended
            assertEquals(GameOutcome.Lost, ended.outcome)
            assertEquals(0, ended.game.stars)
            assertTrue(ended.game.gaveUp)
            assertFalse(ended.game.timerRunning)
            assertFalse("the leaderboard does not open by itself", ended.showLeaderboardSoon)
            assertEquals("0 of 7 found", strandsCounterText(ended.game.foundCount, ended.game.totalCount))

            advanceUntilIdle()
            val again = viewModel()
            advanceUntilIdle()
            assertTrue(gameOf(settled(again)).gaveUp)
            assertTrue(api.submissions.isEmpty())
        }

    @Test
    fun `a reopened finished game neither re-sends nor auto-shows the board`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            win(vm)
            awaitSubmissions(1)
            vm.onLeaderboardAutoShown()

            val again = viewModel()
            advanceUntilIdle()
            val reopened = again.state.value as StrandsUiState.Ended
            assertFalse(reopened.showLeaderboardSoon) // no 3 s auto-open
            assertFalse(reopened.showEndSequence) // settled result + button
            assertEquals(VIEW_LEADERBOARD, strandsViewLeaderboardLabel())
            assertEquals(7, reopened.game.foundCount)
            advanceUntilIdle()
            assertEquals(1, api.submissions.size)
        }

    @Test
    fun `an offline finish is retried when the game is restored`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.submitFailure = FakeWordGamesApi.offline()
            val vm = viewModel()
            advanceUntilIdle()
            win(vm)
            advanceUntilIdle()
            assertTrue(api.submissions.isEmpty()) // offline: nothing reached the server
            assertFalse(awaitSaved().resultSubmitted)

            // Back online: opening the board again restores the finished game
            // and its unsent result goes out via the strands branch.
            api.submitFailure = null
            val again = viewModel()
            advanceUntilIdle()
            awaitSubmissions(1)
            assertEquals("strands", api.submissions.single().second.game)
            assertTrue(awaitSaved().resultSubmitted)
            assertFalse((again.state.value as StrandsUiState.Ended).showLeaderboardSoon)
        }

    // ------------------------------------------------------------------
    // T5 review B1: a give-up reveals every answer (plan §8.2)
    // ------------------------------------------------------------------

    @Test
    fun `a give-up exposes the complete answer set - found plus revealed`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            // The player found only two of the seven answers before giving up.
            findAnswer(vm, "STORM")
            findAnswer(vm, "CLOUDS")
            assertTrue(gameOf(vm.state.value).revealedAnswers.isEmpty()) // hidden in play
            assertEquals(2, gameOf(vm.state.value).boardAnswers.size)
            vm.onGiveUp()

            val game = gameOf(vm.state.value)
            assertTrue(game.gaveUp)
            assertEquals(listOf("STORM", "CLOUDS"), game.foundWords)
            assertEquals(2, game.foundAnswers.size)
            assertEquals(
                listOf("PUDDLE", "SPLASH", "DROPLET", "UMBRELLA", "WETWEATHER"),
                game.revealedAnswers.map { it.word },
            )
            // Found + revealed = EVERY answer on the fixture board, no gaps,
            // no duplicates — this is the reveal the player paid 0 stars for.
            assertEquals(
                listOf(
                    "STORM", "CLOUDS", "PUDDLE", "SPLASH", "DROPLET", "UMBRELLA", "WETWEATHER",
                ),
                game.foundWords + game.revealedAnswers.map { it.word },
            )
            assertEquals(game.totalCount, game.foundWords.size + game.revealedAnswers.size)
            // The board is drawn complete: every letter belongs to an answer.
            assertEquals(game.rows.sumOf { it.length }, game.boardAnswers.flatMap { it.cells }.toSet().size)
            // The crossing answer is revealed with its cells and spaced form.
            val crossing = game.revealedAnswers.single { it.crossing }
            assertEquals("WETWEATHER", crossing.word)
            assertEquals(answerCells("WETWEATHER"), crossing.cells)
            assertEquals("WET WEATHER", strandsRevealWord(crossing, game.crossingDisplay))
            assertEquals("Crossing word", strandsRevealLabel(true))
            assertTrue(game.revealedAnswers.filterNot { it.crossing }.all { it.cells.isNotEmpty() })
        }

    @Test
    fun `the hint screen offers giving up in play and lists the missed answers after`() =
        runTest(mainDispatcherRule.testDispatcher) {
            assertNull(strandsGiveUpCard(StrandsUiState.Loading))
            val vm = viewModel()
            advanceUntilIdle()
            findAnswer(vm, "STORM")
            val offer = strandsGiveUpCard(vm.state.value)!!
            assertEquals(StrandsGiveUpCard.Offer, offer)
            assertEquals("Spoiler. Tap to give up and see the answers", strandsGiveUpDescription(offer))

            vm.onGiveUp()
            assertEquals(
                StrandsGiveUpCard.Answers(
                    listOf("CLOUDS", "PUDDLE", "SPLASH", "DROPLET", "UMBRELLA", "WET WEATHER").sorted(),
                ),
                (strandsGiveUpCard(vm.state.value) as StrandsGiveUpCard.Answers)
                    .let { card -> card.copy(words = card.words.sorted()) },
            )
        }

    @Test
    fun `after a win the card says there is nothing left to reveal`() = runTest(mainDispatcherRule.testDispatcher) {
        val vm = viewModel()
        advanceUntilIdle()
        win(vm)
        val card = strandsGiveUpCard(vm.state.value)!!
        assertEquals(StrandsGiveUpCard.FoundAll, card)
        assertEquals(
            "Spoiler. You found them all. Nothing left to reveal.",
            strandsGiveUpDescription(card),
        )
    }

    @Test
    fun `a win does not duplicate its found list in the reveal`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            win(vm)
            val game = gameOf(vm.state.value)
            assertEquals(7, game.foundWords.size)
            assertEquals(7, game.foundAnswers.size)
            assertEquals(emptyList<StrandsFoundWord>(), game.revealedAnswers)
        }

    @Test
    fun `answers stay hidden while playing and only appear after a give-up`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findAnswer(vm, "STORM")
            assertEquals(emptyList<StrandsFoundWord>(), gameOf(vm.state.value).revealedAnswers)
            findBonus(vm, "ADDLE", "ADDU", "ADDER")
            assertEquals(emptyList<StrandsFoundWord>(), gameOf(vm.state.value).revealedAnswers)
            vm.onGiveUp()
            assertEquals(6, gameOf(vm.state.value).revealedAnswers.size)
        }

    @Test
    fun `a reopened given-up board still reveals the missed answers`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            findAnswer(vm, "PUDDLE")
            vm.onGiveUp()
            awaitSaved()

            val again = viewModel()
            advanceUntilIdle()
            val game = gameOf(settled(again))
            assertTrue(game.gaveUp)
            assertEquals(listOf("PUDDLE"), game.foundWords)
            assertEquals(6, game.revealedAnswers.size)
            assertFalse((again.state.value as StrandsUiState.Ended).showEndSequence)
        }
}
