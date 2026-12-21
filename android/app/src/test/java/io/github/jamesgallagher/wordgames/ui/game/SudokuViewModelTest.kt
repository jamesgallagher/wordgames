package io.github.jamesgallagher.wordgames.ui.game

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.data.repo.SavedSudokuGameState
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import io.github.jamesgallagher.wordgames.domain.game.SudokuPuzzle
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
 * Sudoku ViewModel (A3) against the real engine, real repository and real
 * in-memory Room, with only the HTTP boundary and the clocks faked
 * (AGENTS.md D26). Mirrors [WordleViewModelTest]'s harness: [MainDispatcherRule]
 * is the ONLY timing mechanism (D41) — `runTest` + `advanceUntilIdle`, no
 * sleeps, no polling, no retries — and a direct Room query executor keeps
 * database threads from racing teardown.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SudokuViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09,
    // matching the recorded Sudoku fixture.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val melbourneToday = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    private val day = TestFixtures.sudoku().toDomain()
    private val easy = day.puzzles.getValue("easy")
    private val medium = day.puzzles.getValue("medium")
    /** This install's player (D35); the id is random per install in production. */
    private val alex = PlayerIdentity(id = "player-alex-0001", name = "Alex")
    // Not the source's first hint cell, so a reveal and a player entry never collide.
    private val blank: Int = (0 until SudokuGame.BOARD_SIZE).first { cell ->
        easy.givens[cell] == 0 && cell != easy.hints[0]
    }
    private val given = easy.givens.indexOfFirst { it != 0 }

    @Before
    fun setUp() {
        db = WordGamesDatabase.inMemory(
            ApplicationProvider.getApplicationContext(),
            queryExecutor = DIRECT_QUERY_EXECUTOR,
        )
        api = FakeWordGamesApi().apply { sudokuResponse = TestFixtures.sudoku() }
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
        // Drain pending persists before the database closes.
        mainDispatcherRule.advanceUntilIdle()
        db.close()
    }

    private var viewModelCount = 0

    /** A hand-turned monotonic clock for the engine's play clock (D41). */
    private class TestTicker(var nowMs: Long = 1_000_000L) {
        fun read(): Long = nowMs
    }

    private fun viewModel(
        ticker: TestTicker = TestTicker(),
        player: suspend () -> PlayerIdentity? = { alex },
    ): SudokuViewModel {
        val key = "sudoku-view-model-${viewModelCount++}"
        return ViewModelProvider(
            mainDispatcherRule.store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    SudokuViewModel(repository, player, ticker::read) as T
            },
        )[key, SudokuViewModel::class.java]
    }

    /** Drains the test scheduler, then asserts the submission count (D41: no polling). */
    private suspend fun TestScope.awaitSubmissions(count: Int) {
        advanceUntilIdle()
        check(api.submissions.size >= count) {
            "expected $count submission(s), got ${api.submissions}"
        }
    }

    private fun settled(vm: SudokuViewModel): SudokuUiState {
        check(vm.state.value !is SudokuUiState.Loading) { "ViewModel did not settle" }
        return vm.state.value
    }

    private fun gameOf(state: SudokuUiState): SudokuGameUiState = when (state) {
        is SudokuUiState.Playing -> state.game
        is SudokuUiState.Ended -> state.game
        else -> error("expected a game state, got $state")
    }

    private fun playing(vm: SudokuViewModel): SudokuGameUiState = gameOf(settled(vm))

    /** A digit guaranteed wrong at [cell]. */
    private fun wrongDigit(cell: Int, puzzle: SudokuPuzzle = easy): Int =
        puzzle.solution[cell] % 9 + 1

    /** Fills every blank with its solution digit through the real engine. */
    private fun fillAll(vm: SudokuViewModel, puzzle: SudokuPuzzle = easy) {
        puzzle.givens.forEachIndexed { cell, digit ->
            if (digit == 0) {
                vm.onSelectCell(cell)
                vm.onEnterDigit(puzzle.solution[cell])
            }
        }
    }

    private suspend fun TestScope.awaitSaved(
        difficulty: String,
        predicate: (SavedSudokuGameState) -> Boolean,
    ): SavedSudokuGameState {
        advanceUntilIdle()
        return repository.loadSudokuGame(melbourneToday, difficulty)?.takeIf(predicate)
            ?: error("saved Sudoku game for $difficulty did not reach the expected state")
    }

    // ------------------------------------------------------------------
    // Loading: the Melbourne day, offline cache, 404, error + retry
    // ------------------------------------------------------------------

    @Test
    fun `today's three puzzles load through the melbourne clock`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            val game = playing(vm)

            assertEquals(melbourneToday, game.date)
            assertEquals("easy", game.difficulty)
            assertEquals(listOf("easy", "medium", "hard"), game.difficultyOptions)
            assertEquals(easy.givens, game.digits) // no spoiler while playing (D47)
            assertEquals(easy.givens, game.givens)
            assertEquals(81, game.digits.size)
            assertEquals(SudokuGame.MAX_STARS, game.stars)
            assertTrue(game.revealed.isEmpty())
            assertNull(game.selected)
            assertFalse(game.timerRunning)
            assertEquals(0L, game.elapsedMs)
            assertEquals(GameOutcome.Ongoing, game.outcome)
            assertEquals(1, api.sudokuCalls)
        }

    @Test
    fun `no puzzles yet (404) is a friendly state, and an offline cold cache is an error that retries`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.sudokuFailure = FakeWordGamesApi.httpError(404)
            val notFound = viewModel()
            advanceUntilIdle()
            assertEquals(SudokuUiState.NoPuzzle, settled(notFound))

            api.sudokuFailure = FakeWordGamesApi.offline()
            val failed = viewModel()
            advanceUntilIdle()
            check(settled(failed) is SudokuUiState.Error)

            api.sudokuFailure = null
            failed.load()
            advanceUntilIdle()
            assertEquals(easy.givens, playing(failed).digits)
        }

    @Test
    fun `offline play works from the cached day`() =
        runTest(mainDispatcherRule.testDispatcher) {
            repository.loadTodaySudokuPuzzles() // warm the cache
            api.sudokuFailure = FakeWordGamesApi.offline()

            val vm = viewModel()
            advanceUntilIdle()
            val game = playing(vm)
            assertEquals(melbourneToday, game.date)
            vm.onSelectCell(blank)
            vm.onEnterDigit(easy.solution[blank])
            assertEquals(easy.solution[blank], playing(vm).digits[blank])
        }

    // ------------------------------------------------------------------
    // Board controls: entry + rejections, erase, undo, reset, conflicts
    // ------------------------------------------------------------------

    @Test
    fun `digit entry fills the selected blank and the engine's rejections are visible`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()

            // No selection yet: an entry is rejected by the engine.
            vm.onEnterDigit(5)
            assertEquals(easy.givens, playing(vm).digits)

            vm.onSelectCell(blank)
            assertEquals(blank, playing(vm).selected)
            vm.onEnterDigit(easy.solution[blank])
            assertEquals(easy.solution[blank], playing(vm).digits[blank])

            // The same digit again, out-of-range digits and a given cell: no-op.
            vm.onEnterDigit(easy.solution[blank])
            vm.onEnterDigit(0)
            vm.onEnterDigit(10)
            vm.onSelectCell(given)
            vm.onEnterDigit(wrongDigit(given))
            assertEquals(easy.givens[given], playing(vm).digits[given])
            assertEquals(easy.solution[blank], playing(vm).digits[blank])
            assertEquals(5, playing(vm).stars) // free controls never crack stars
        }

    @Test
    fun `erase and undo revert player edits`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onSelectCell(blank)
            vm.onEnterDigit(easy.solution[blank])
            vm.onErase()
            assertEquals(0, playing(vm).digits[blank])
            vm.onUndo()
            assertEquals(easy.solution[blank], playing(vm).digits[blank])
            vm.onUndo()
            assertEquals(0, playing(vm).digits[blank])
            // Nothing left to undo: no crash, no change.
            vm.onUndo()
            assertEquals(0, playing(vm).digits[blank])
        }

    @Test
    fun `reset is free and keeps reveals, the hint star and the clock`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(ticker)
            advanceUntilIdle()
            vm.onGameVisible(true)
            ticker.nowMs += 30_000
            vm.onOpenHintsMenu() // free (D64)
            vm.onMenuAction(SudokuMenuAction.Hint) // reveals hints[0]: 4 stars
            val revealed = easy.hints[0]
            vm.onSelectCell(blank)
            vm.onEnterDigit(easy.solution[blank])

            vm.onResetPuzzle()
            val game = playing(vm)
            assertEquals(0, game.digits[blank]) // own entered digit cleared
            assertEquals(easy.solution[revealed], game.digits[revealed]) // reveal kept
            assertTrue(revealed in game.revealed)
            assertTrue(game.hintsMenuOpened)
            assertEquals(4, game.stars) // still 4, not 5
            assertEquals(30_000L, game.elapsedMs) // clock kept
            assertTrue(game.timerRunning)
        }

    @Test
    fun `duplicate digits are marked with red-dot conflicts`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            val peer = (0 until 81).first { it != blank && easy.givens[it] == 0 && sudokuArePeers(blank, it) }
            vm.onSelectCell(blank)
            vm.onEnterDigit(9)
            vm.onSelectCell(peer)
            vm.onEnterDigit(9)
            val game = playing(vm)
            assertTrue(blank in game.conflicts)
            assertTrue(peer in game.conflicts)
            assertTrue(game.checkedWrongCells.isEmpty())
        }

    // ------------------------------------------------------------------
    // Hints/reveals menu: the one-time star and all five actions
    // ------------------------------------------------------------------

    @Test
    fun `opening the hints menu is free, each hint costs a star and is persisted`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            assertEquals(5, playing(vm).stars)
            assertEquals(5, playing(vm).starsShown) // not animated yet

            assertTrue(vm.onOpenHintsMenu())
            var game = playing(vm)
            assertEquals(5, game.stars) // D64: opening the menu is free
            assertTrue(game.hintsMenuOpened)
            assertFalse(vm.onOpenHintsMenu()) // already open

            // The checks are free too.
            vm.onMenuAction(SudokuMenuAction.CheckPuzzle)
            assertEquals(5, playing(vm).stars)

            assertTrue(vm.onMenuAction(SudokuMenuAction.Hint))
            game = playing(vm)
            assertEquals(4, game.stars)
            assertEquals(5, game.starsShown) // the crack is still to play
            awaitSaved("easy") { it.revealed.size == 1 }

            assertTrue(vm.onMenuAction(SudokuMenuAction.Hint))
            assertEquals(3, playing(vm).stars) // every hint costs one
            vm.onStarsShown(3)
            vm.onSelectCell(blank) // a later action republishes starsShown
            game = playing(vm)
            assertEquals(3, game.stars)
            assertEquals(3, game.starsShown)
        }

    @Test
    fun `after four hints the hint items are refused with a used-up message`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onOpenHintsMenu()
            assertEquals(4, playing(vm).hintsLeft)
            repeat(4) { assertTrue(vm.onMenuAction(SudokuMenuAction.Hint)) }
            assertEquals(0, playing(vm).hintsLeft)
            assertEquals(1, playing(vm).stars)

            assertFalse(vm.onMenuAction(SudokuMenuAction.Hint))
            assertEquals(SUDOKU_HINTS_USED_UP, playing(vm).message)
            val blank2 = easy.givens.indices.first { easy.givens[it] == 0 && it !in playing(vm).revealed }
            vm.onSelectCell(blank2)
            assertFalse(vm.onMenuAction(SudokuMenuAction.RevealCell))
            assertEquals(SUDOKU_HINTS_USED_UP, playing(vm).message)
            assertEquals(4, playing(vm).revealed.size)
        }

    @Test
    fun `menu actions are refused until the menu is opened`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onMenuAction(SudokuMenuAction.Hint)
            assertTrue(playing(vm).revealed.isEmpty())
            assertEquals(SUDOKU_HINT_NOTHING, playing(vm).message)
            vm.onMenuAction(SudokuMenuAction.CheckCell)
            assertEquals(SUDOKU_CHECK_CELL_NOTHING, playing(vm).message)

            vm.onOpenHintsMenu()
            vm.onMenuAction(SudokuMenuAction.Hint)
            assertEquals(easy.hints[0], playing(vm).revealed.single())
        }

    @Test
    fun `hint reveals cells in source order`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onOpenHintsMenu()
            repeat(3) { vm.onMenuAction(SudokuMenuAction.Hint) }
            val game = playing(vm)
            assertEquals(easy.hints.take(3).toSet(), game.revealed)
            assertEquals(SUDOKU_HINT_MESSAGE, game.message)
            easy.hints.take(3).forEach { assertEquals(easy.solution[it], game.digits[it]) }
            // One star per hint (D64): three hints → two stars.
            assertEquals(2, game.stars)
        }

    @Test
    fun `check cell says whether the selected digit is correct`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onOpenHintsMenu()
            vm.onMenuAction(SudokuMenuAction.CheckCell)
            assertEquals(SUDOKU_CHECK_CELL_NOTHING, playing(vm).message) // nothing selected

            vm.onSelectCell(blank)
            vm.onMenuAction(SudokuMenuAction.CheckCell)
            assertEquals(SUDOKU_CHECK_CELL_NOTHING, playing(vm).message) // empty blank

            vm.onEnterDigit(easy.solution[blank])
            vm.onMenuAction(SudokuMenuAction.CheckCell)
            assertEquals(SUDOKU_CHECK_CELL_CORRECT, playing(vm).message)

            vm.onEnterDigit(wrongDigit(blank))
            vm.onMenuAction(SudokuMenuAction.CheckCell)
            assertEquals(SUDOKU_CHECK_CELL_WRONG, playing(vm).message)
        }

    @Test
    fun `check puzzle flags wrong digits and the flags clear on the next action`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onOpenHintsMenu()
            val blanks = (0 until 81).filter { easy.givens[it] == 0 }
            val first = blanks[0]
            val second = blanks[1]
            vm.onSelectCell(first)
            vm.onEnterDigit(wrongDigit(first))
            vm.onSelectCell(second)
            vm.onEnterDigit(wrongDigit(second))

            vm.onMenuAction(SudokuMenuAction.CheckPuzzle)
            var game = playing(vm)
            assertEquals(setOf(first, second), game.checkedWrongCells)
            assertEquals(sudokuCheckPuzzleMessage(2), game.message)

            // Rule 6: the next player action retires the transient flags.
            vm.onSelectCell(first)
            game = playing(vm)
            assertTrue(game.checkedWrongCells.isEmpty())
            assertNull(game.message)
        }

    @Test
    fun `reveal cell reveals the selected blank`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onOpenHintsMenu()
            vm.onMenuAction(SudokuMenuAction.RevealCell)
            assertEquals(SUDOKU_REVEAL_CELL_NOTHING, playing(vm).message)

            vm.onSelectCell(blank)
            vm.onMenuAction(SudokuMenuAction.RevealCell)
            val game = playing(vm)
            assertTrue(blank in game.revealed)
            assertEquals(easy.solution[blank], game.digits[blank])
            assertEquals(SUDOKU_REVEAL_CELL_MESSAGE, game.message)
            // A locked reveal cannot be erased or overwritten.
            vm.onErase()
            vm.onEnterDigit(wrongDigit(blank))
            assertEquals(easy.solution[blank], playing(vm).digits[blank])
        }

    @Test
    fun `reveal puzzle gives up with zero stars and submits nothing`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onSelectCell(blank)
            vm.onEnterDigit(easy.solution[blank])

            assertTrue(vm.onMenuAction(SudokuMenuAction.RevealPuzzle))
            val ended = settled(vm) as SudokuUiState.Ended
            assertEquals(GameOutcome.Lost, ended.outcome)
            assertTrue(ended.game.gaveUp)
            assertEquals(0, ended.game.stars)
            assertEquals(easy.solution, ended.game.digits) // answers free after the end
            assertFalse(ended.game.timerRunning)
            assertFalse("the leaderboard does not open by itself", ended.showLeaderboardSoon)
            assertEquals(listOf("easy", "medium", "hard"), ended.game.difficultyOptions)
            assertFalse("a finished game cannot be given up", vm.onGiveUp())

            advanceUntilIdle()
            assertTrue("nothing is sent to the leaderboard", api.submissions.isEmpty())

            // Reopening keeps "Gave up" and still submits nothing.
            val reopened = viewModel()
            advanceUntilIdle()
            val restored = settled(reopened) as SudokuUiState.Ended
            assertTrue(restored.game.gaveUp)
            assertEquals(0, restored.game.stars)
            assertEquals(easy.solution, restored.game.digits)
            assertTrue(api.submissions.isEmpty())
        }

    // ------------------------------------------------------------------
    // Win, stars (starsFor) and the play clock
    // ------------------------------------------------------------------

    @Test
    fun `solving wins, stops the clock and earns the stars starsFor gives`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(ticker)
            advanceUntilIdle()
            vm.onGameVisible(true)
            ticker.nowMs += 299_000
            fillAll(vm)
            ticker.nowMs += 60_000 // after the final digit: does not count

            val ended = settled(vm) as SudokuUiState.Ended
            assertEquals(GameOutcome.Won, ended.outcome)
            assertEquals(299_000L, ended.game.elapsedMs)
            assertFalse(ended.game.timerRunning)
            assertEquals(SudokuGame.starsFor(true, 299_000, 0), ended.game.stars)
            assertEquals(5, ended.game.stars)
            assertEquals(easy.solution, ended.game.digits)
            assertFalse(ended.game.gaveUp)
            assertTrue("a fresh win signals the D35 auto-open", ended.showLeaderboardSoon)

            // A4 (D35): the win goes to the Sudoku board once — the difficulty
            // it was played on, the engine's final stars and the final seconds
            // (the stretch after the final digit never counts).
            awaitSubmissions(1)
            val (date, sent) = api.submissions.single()
            assertEquals(melbourneToday, date)
            assertEquals("player-alex-0001", sent.playerId)
            assertEquals("Alex", sent.name)
            assertEquals(GAME_KEY_SUDOKU, sent.game)
            assertEquals("easy", sent.difficulty)
            assertEquals(5, sent.stars)
            assertTrue(sent.solved)
            assertEquals(299, sent.seconds)
            awaitSaved("easy") { it.resultSubmitted }
        }

    @Test
    fun `a win through the Hint menu goes to the board like any other win`() =
        runTest(mainDispatcherRule.testDispatcher) {
            // The final-digit fill is not the only win path: a hint/reveal that
            // completes the board routes through the same act() win→submit
            // logic (A4 review note). Fill every blank but the last in the
            // source's order — one hint then wins the board.
            val ticker = TestTicker()
            val vm = viewModel(ticker)
            advanceUntilIdle()
            vm.onGameVisible(true)
            val last = easy.hints.last()
            easy.givens.forEachIndexed { cell, digit ->
                if (digit == 0 && cell != last) {
                    vm.onSelectCell(cell)
                    vm.onEnterDigit(easy.solution[cell])
                }
            }
            assertTrue(vm.onOpenHintsMenu()) // free (D64)
            assertTrue(vm.onMenuAction(SudokuMenuAction.Hint))

            val ended = settled(vm) as SudokuUiState.Ended
            assertEquals(GameOutcome.Won, ended.outcome)
            assertEquals(0L, ended.game.elapsedMs) // the ticker never moved
            assertEquals(SudokuGame.starsFor(true, 0L, 1), ended.game.stars)
            assertEquals(4, ended.game.stars) // band 5 − 1 hint (D64)
            assertTrue("the Hint path signals the D35 auto-open", ended.showLeaderboardSoon)

            awaitSubmissions(1)
            val sent = api.submissions.single().second
            assertEquals(GAME_KEY_SUDOKU, sent.game)
            assertEquals("easy", sent.difficulty)
            assertEquals(4, sent.stars) // the engine's final count (D39)
            assertTrue(sent.solved)
            assertEquals(0, sent.seconds)
            awaitSaved("easy") { it.resultSubmitted }
        }

    @Test
    fun `live stars crack with hints and time bands and a slow solve keeps one`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(ticker)
            advanceUntilIdle()
            vm.onGameVisible(true)
            ticker.nowMs += 780_000 // ≤13 min → 4 stars
            vm.onTick() // the display republish reads the engine's clock
            assertEquals(4, playing(vm).stars)
            vm.onOpenHintsMenu()
            assertEquals(4, playing(vm).stars) // opening the menu is free
            vm.onMenuAction(SudokuMenuAction.Hint)
            assertEquals(3, playing(vm).stars) // the hint star cracks at once
            ticker.nowMs += 440_000 // over 17 min → band 1, floored at 1
            vm.onTick()
            assertEquals(1, playing(vm).stars)

            fillAll(vm)
            val ended = settled(vm) as SudokuUiState.Ended
            assertEquals(GameOutcome.Won, ended.outcome)
            assertEquals(SudokuGame.starsFor(true, 1_220_000, 1), ended.game.stars)
            assertEquals(1, ended.game.stars) // a solved game never scores zero
            assertEquals(1_220_000L, ended.game.elapsedMs)
        }

    @Test
    fun `the clock only runs while the board is on screen`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(ticker)
            advanceUntilIdle()

            ticker.nowMs += 5_000 // not on screen yet
            vm.onGameVisible(true)
            ticker.nowMs += 30_000
            vm.onGameVisible(false) // minimised
            ticker.nowMs += 600_000 // away for ten minutes: does not count
            vm.onGameVisible(true)
            ticker.nowMs += 12_000
            vm.onSelectCell(blank)
            var game = playing(vm)
            assertEquals(42_000L, game.elapsedMs)
            assertTrue(game.timerRunning)

            vm.onGameVisible(false)
            game = playing(vm)
            assertEquals(42_000L, game.elapsedMs)
            assertFalse(game.timerRunning)
        }

    // ------------------------------------------------------------------
    // Leaderboard integration (A4): submit once per fresh win (D35),
    // the engine's final stars, per-difficulty entries, auto-open signal
    // ------------------------------------------------------------------

    @Test
    fun `the submitted stars are the engine's final count, the hint star included`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(ticker)
            advanceUntilIdle()
            vm.onGameVisible(true)
            ticker.nowMs += 780_000 // ≤13 min → band 4
            vm.onOpenHintsMenu() // free
            vm.onMenuAction(SudokuMenuAction.Hint) // one hint cracks the band → 3
            fillAll(vm)

            awaitSubmissions(1)
            val sent = api.submissions.single().second
            // NOT the live starsFor(solved=true, …) projection the play screen
            // shows — the engine's FINAL derived count (D39, A4 criterion 2).
            assertEquals(3, sent.stars)
            assertTrue(sent.solved)
            assertEquals(780, sent.seconds)
            assertEquals("easy", sent.difficulty)
            assertEquals(GAME_KEY_SUDOKU, sent.game)
        }

    @Test
    fun `finishing two difficulties in a day submits both on their own entries`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(ticker)
            advanceUntilIdle()
            vm.onGameVisible(true)
            ticker.nowMs += 299_000
            fillAll(vm) // easy won first
            awaitSubmissions(1)

            // Plan §0: a player may finish more than one difficulty in a day —
            // each completed difficulty is its own board entry (S2).
            vm.onDifficulty("medium")
            advanceUntilIdle()
            assertEquals("medium", playing(vm).difficulty)
            ticker.nowMs += 840_000 // medium's own clock: ≤15 min → band 3
            fillAll(vm, medium)

            awaitSubmissions(2)
            val easySent = api.submissions.first { it.second.difficulty == "easy" }.second
            val mediumSent = api.submissions.first { it.second.difficulty == "medium" }.second
            assertEquals(5, easySent.stars)
            assertEquals(299, easySent.seconds)
            assertEquals(3, mediumSent.stars)
            assertEquals(840, mediumSent.seconds)
            assertTrue(mediumSent.solved)
            assertEquals(GAME_KEY_SUDOKU, mediumSent.game)
            assertEquals("player-alex-0001", mediumSent.playerId)
            assertEquals("Alex", mediumSent.name)
            awaitSaved("easy") { it.resultSubmitted }
            awaitSaved("medium") { it.resultSubmitted }
        }

    @Test
    fun `a reopened finished game neither re-sends nor auto-shows the board`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            fillAll(vm)
            awaitSubmissions(1)
            vm.onLeaderboardAutoShown()
            assertFalse((settled(vm) as SudokuUiState.Ended).showLeaderboardSoon)

            // Process death: a NEW ViewModel restores the finished game.
            val again = viewModel()
            advanceUntilIdle()
            val reopened = settled(again) as SudokuUiState.Ended
            assertEquals(GameOutcome.Won, reopened.outcome)
            assertFalse("a reopened game never auto-opens", reopened.showLeaderboardSoon)
            advanceUntilIdle()
            assertEquals("the row's flag keeps it to one POST", 1, api.submissions.size)
            awaitSaved("easy") { it.resultSubmitted }
        }

    @Test
    fun `an offline win is retried when the game is restored`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.submitFailure = FakeWordGamesApi.offline()
            val vm = viewModel()
            advanceUntilIdle()
            fillAll(vm)
            advanceUntilIdle()
            assertTrue("offline: nothing reached the board", api.submissions.isEmpty())
            awaitSaved("easy") { !it.resultSubmitted }

            // Back online: opening the board again restores the finished game
            // and its unsent result goes out via the sudoku branch (A4).
            api.submitFailure = null
            val again = viewModel()
            advanceUntilIdle()
            awaitSubmissions(1)
            assertEquals(GAME_KEY_SUDOKU, api.submissions.single().second.game)
            assertEquals("easy", api.submissions.single().second.difficulty)
            awaitSaved("easy") { it.resultSubmitted }
            assertFalse((settled(again) as SudokuUiState.Ended).showLeaderboardSoon)
        }

    @Test
    fun `each fresh win gets its own auto-open signal, once`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(ticker)
            advanceUntilIdle()
            vm.onGameVisible(true)
            fillAll(vm) // easy won
            var ended = settled(vm) as SudokuUiState.Ended
            assertTrue("the D35 3 s auto-open signal", ended.showLeaderboardSoon)
            vm.onLeaderboardAutoShown()
            ended = settled(vm) as SudokuUiState.Ended
            assertFalse("shown once", ended.showLeaderboardSoon)

            // A second difficulty's fresh win gets its own signal (plan §0).
            vm.onDifficulty("medium")
            advanceUntilIdle()
            fillAll(vm, medium)
            ended = settled(vm) as SudokuUiState.Ended
            assertTrue(ended.showLeaderboardSoon)
            vm.onLeaderboardAutoShown()
            assertFalse((settled(vm) as SudokuUiState.Ended).showLeaderboardSoon)

            // Back on easy: its signal was already spent → no re-open.
            vm.onDifficulty("easy")
            advanceUntilIdle()
            assertFalse((settled(vm) as SudokuUiState.Ended).showLeaderboardSoon)
        }

    @Test
    fun `without a player the win still saves but nothing is submitted`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel(player = { null })
            advanceUntilIdle()
            fillAll(vm)
            advanceUntilIdle()
            assertTrue(api.submissions.isEmpty())
            awaitSaved("easy") { it.entered[blank] == easy.solution[blank] }
            awaitSaved("easy") { !it.resultSubmitted }
        }

    // ------------------------------------------------------------------
    // D30 persistence and difficulty switching
    // ------------------------------------------------------------------

    @Test
    fun `in-progress state survives ViewModel recreation per date and difficulty`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm1 = viewModel(ticker)
            advanceUntilIdle()
            vm1.onGameVisible(true)
            ticker.nowMs += 12_000
            vm1.onOpenHintsMenu()
            vm1.onMenuAction(SudokuMenuAction.Hint)
            vm1.onSelectCell(blank)
            vm1.onEnterDigit(easy.solution[blank])
            awaitSaved("easy") { it.hintsMenuOpened && it.entered[blank] == easy.solution[blank] }

            // Process death: a NEW ViewModel from the same repository/Room.
            val vm2 = viewModel(ticker)
            advanceUntilIdle()
            val restored = playing(vm2)
            assertEquals(easy.solution[blank], restored.digits[blank])
            assertEquals(blank, restored.selected)
            assertEquals(setOf(easy.hints[0]), restored.revealed)
            assertTrue(restored.hintsMenuOpened)
            assertEquals(4, restored.stars)
            assertEquals(4, restored.starsShown) // restored games start settled
            assertEquals(12_000L, restored.elapsedMs)
            assertFalse(restored.timerRunning) // clock resumes only on screen
            assertNull(restored.message)
            assertTrue(restored.checkedWrongCells.isEmpty())
        }

    @Test
    fun `a replaced puzzle for the same date starts a fresh game`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()
            vm1.onSelectCell(blank)
            vm1.onEnterDigit(easy.solution[blank])
            awaitSaved("easy") { it.entered[blank] == easy.solution[blank] }

            // The server re-serves a corrected board (different givens).
            val original = TestFixtures.sudoku()
            api.sudokuResponse = original.copy(
                puzzles = original.puzzles.toMutableMap().apply {
                    put("easy", getValue("easy").copy(givens = medium.givens))
                },
            )

            val vm2 = viewModel()
            advanceUntilIdle()
            assertEquals(medium.givens, playing(vm2).digits) // fresh, no stale entry
        }

    @Test
    fun `difficulty switching keeps a separate game and clock per difficulty`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val ticker = TestTicker()
            val vm = viewModel(ticker)
            advanceUntilIdle()
            vm.onGameVisible(true)
            ticker.nowMs += 20_000
            vm.onSelectCell(blank)
            vm.onEnterDigit(easy.solution[blank])

            vm.onDifficulty("medium")
            advanceUntilIdle()
            var game = playing(vm)
            assertEquals("medium", game.difficulty)
            assertEquals(medium.givens, game.digits)
            assertEquals(listOf("easy", "medium", "hard"), game.difficultyOptions)
            assertEquals(0L, game.elapsedMs) // a fresh difficulty has its own clock
            assertEquals(5, game.stars) // a fresh difficulty starts at five
            assertTrue(game.timerRunning) // still on screen → its clock runs

            val mediumBlank = medium.givens.indexOfFirst { it == 0 }
            vm.onSelectCell(mediumBlank)
            vm.onEnterDigit(medium.solution[mediumBlank])
            awaitSaved("medium") { it.entered[mediumBlank] == medium.solution[mediumBlank] }

            // Switching back restores easy's own progress.
            vm.onDifficulty("easy")
            advanceUntilIdle()
            game = playing(vm)
            assertEquals("easy", game.difficulty)
            assertEquals(easy.solution[blank], game.digits[blank])
            assertEquals(20_000L, game.elapsedMs)
        }

    @Test
    fun `an unknown difficulty is ignored`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm = viewModel()
            advanceUntilIdle()
            vm.onDifficulty("expert")
            advanceUntilIdle()
            assertEquals("easy", playing(vm).difficulty)
        }

    // ------------------------------------------------------------------
    // Result screens and rule-6 robustness
    // ------------------------------------------------------------------

    @Test
    fun `a won game is restored as won and keeps the completed board`() =
        runTest(mainDispatcherRule.testDispatcher) {
            val vm1 = viewModel()
            advanceUntilIdle()
            fillAll(vm1)
            check(settled(vm1) is SudokuUiState.Ended)
            awaitSaved("easy") { !it.gaveUp && it.entered[blank] == easy.solution[blank] }

            val vm2 = viewModel()
            advanceUntilIdle()
            val state = settled(vm2)
            check(state is SudokuUiState.Ended) { "expected Ended after restore, got $state" }
            assertEquals(GameOutcome.Won, state.outcome)
            assertEquals(easy.solution, state.game.digits)
            assertEquals(SudokuGame.starsFor(true, 0, 0), state.game.stars)
        }

    @Test
    fun `a generic failure at the HTTP boundary ends in a terminal error, cancellation stays quiet`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.sudokuFailure = RuntimeException("boom")
            val vm = viewModel()
            advanceUntilIdle()
            val state = settled(vm)
            check(state is SudokuUiState.Error) { "expected Error, got $state" }
            assertEquals("boom", (state as SudokuUiState.Error).message)

            api.sudokuFailure = CancellationException("scope cancelled")
            val cancelled = viewModel()
            advanceUntilIdle()
            check(cancelled.state.value is SudokuUiState.Loading) {
                "expected Loading (cancelled load), got ${cancelled.state.value}"
            }
        }

    private companion object {
        val DIRECT_QUERY_EXECUTOR: Executor = Executor { it.run() }
    }
}
