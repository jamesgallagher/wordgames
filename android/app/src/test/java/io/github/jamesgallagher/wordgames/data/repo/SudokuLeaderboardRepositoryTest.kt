package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import io.github.jamesgallagher.wordgames.domain.game.SudokuGameState
import io.github.jamesgallagher.wordgames.domain.game.SudokuPuzzle
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * A4's Sudoku leaderboard submit branch, end to end over the **real** engine,
 * codec, repository and Room, with only the HTTP boundary and clock faked
 * (AGENTS.md D26). Mirrors [StrandsLeaderboardRepositoryTest]: the stars come
 * from the restored [SudokuGame]'s derived [SudokuGame.starsFor] (D39's single
 * source — the play screen's live projection is never read back),
 * `solved`/`seconds` from the restored snapshot, `difficulty` rides the
 * request so each completed difficulty is its own board entry (plan §0, S2),
 * and the row's `resultSubmitted` flag keeps a result to one POST (D35).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SudokuLeaderboardRepositoryTest {

    private val today = "2026-12-09"
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val alex = PlayerIdentity("player-alex-0001", "Alex")

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    private val day = TestFixtures.sudoku().toDomain()
    private val easy = day.puzzles.getValue("easy")
    private val medium = day.puzzles.getValue("medium")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = WordGamesDatabase.inMemory(context)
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
            FileArtworkCache(context.filesDir),
            clock,
        )
    }

    @After
    fun tearDown() = db.close()

    /** Solve [puzzle] with the real engine; [elapsedMs] is the play time. */
    private fun wonState(
        puzzle: SudokuPuzzle,
        elapsedMs: Long,
        hintsMenuOpened: Boolean = false,
    ): SudokuGameState {
        var now = 0L
        val engine = SudokuGame(puzzle) { now }
        engine.startClock()
        if (hintsMenuOpened) engine.openHintsMenu() // during play: the one-time star
        now += elapsedMs
        puzzle.givens.forEachIndexed { cell, digit ->
            if (digit == 0) {
                engine.select(cell)
                engine.enterDigit(puzzle.solution[cell])
            }
        }
        assertEquals(GameOutcome.Won, engine.state.outcome)
        return engine.state
    }

    /** Reveal puzzle (give up) with the real engine (D47/D48). */
    private fun gaveUpState(puzzle: SudokuPuzzle): SudokuGameState {
        val engine = SudokuGame(puzzle)
        engine.revealPuzzle()
        assertEquals(GameOutcome.Lost, engine.state.outcome)
        return engine.state
    }

    /** One digit entered, still Ongoing. */
    private fun ongoingState(puzzle: SudokuPuzzle): SudokuGameState {
        val engine = SudokuGame(puzzle)
        val blank = puzzle.givens.indexOfFirst { it == 0 }
        engine.select(blank)
        engine.enterDigit(puzzle.solution[blank])
        assertEquals(GameOutcome.Ongoing, engine.state.outcome)
        return engine.state
    }

    /** Warm the puzzle cache the submit branch reads to rebuild the engine. */
    private suspend fun warmPuzzleCache() {
        assertTrue(repository.loadTodaySudokuPuzzles() is SudokuPuzzlesLoad.Found)
    }

    private suspend fun save(difficulty: String, state: SudokuGameState) =
        repository.saveSudokuGame(today, difficulty, state)

    private suspend fun submit(difficulty: String? = "easy", date: String = today) =
        repository.submitResultIfNeeded(date, alex, GAME_KEY_SUDOKU, difficulty)

    // ------------------------------------------------------------------
    // The sudoku branch: game key, difficulty, stars, solved, seconds, once-only
    // ------------------------------------------------------------------

    @Test
    fun `a won sudoku game submits its difficulty stars solved and seconds on the sudoku board`() =
        runBlocking {
            warmPuzzleCache()
            save("easy", wonState(easy, 299_000))

            assertTrue(submit() is LeaderboardLoad.Loaded)
            val (date, request) = api.submissions.single()
            assertEquals(today, date)
            assertEquals(GAME_KEY_SUDOKU, request.game)
            assertEquals("easy", request.difficulty)
            assertEquals("player-alex-0001", request.playerId)
            assertEquals("Alex", request.name)
            assertEquals(5, request.stars) // SudokuGame.starsFor(true, 299s, no menu)
            assertTrue(request.solved)
            assertEquals(299, request.seconds)

            assertTrue(repository.loadSudokuGame(today, "easy")!!.resultSubmitted)
            assertNull(submit()) // once only
            assertEquals(1, api.submissions.size)
        }

    @Test
    fun `the hints menu star is charged in the submitted result`() = runBlocking {
        warmPuzzleCache()
        save("easy", wonState(easy, 420_000, hintsMenuOpened = true))
        submit()
        // Band 4 (≤7 min) − the one menu star = 3 (the engine's final count).
        assertEquals(3, api.submissions.single().second.stars)
        assertTrue(api.submissions.single().second.solved)
    }

    @Test
    fun `a very slow solve submits one star, never zero`() = runBlocking {
        warmPuzzleCache()
        save("easy", wonState(easy, 920_000)) // ≥15 min → band 1
        submit()
        assertEquals(1, api.submissions.single().second.stars)
        assertTrue(api.submissions.single().second.solved)
    }

    @Test
    fun `a give-up is never sent, on the row or on the board retry scan`() = runBlocking {
        warmPuzzleCache()
        save("easy", gaveUpState(easy))
        assertNull(submit("easy"))
        assertNull(submit(null)) // the board's retry scan refuses it too
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `an unfinished sudoku game sends nothing`() = runBlocking {
        warmPuzzleCache()
        save("easy", ongoingState(easy))
        assertNull(submit())
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `no saved sudoku game sends nothing`() = runBlocking {
        warmPuzzleCache()
        assertNull(submit())
        assertNull(submit(null))
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `no cached sudoku puzzle sends nothing`() = runBlocking {
        // The submit branch needs the cached board to rebuild the engine.
        save("easy", wonState(easy, 299_000))
        assertNull(submit())
        assertTrue(api.submissions.isEmpty())
    }

    // ------------------------------------------------------------------
    // A4 / S2: one board, one entry per completed difficulty
    // ------------------------------------------------------------------

    @Test
    fun `the board retry with no difficulty sends every finished unsent difficulty`() =
        runBlocking {
            warmPuzzleCache()
            val hard = day.puzzles.getValue("hard")
            save("easy", wonState(easy, 299_000))
            save("medium", wonState(medium, 480_000))
            save("hard", ongoingState(hard)) // unfinished: nothing for hard

            // The leaderboard board's load does not know which difficulties
            // were played (null) — the scan sends the two finished rows.
            assertTrue(submit(null) is LeaderboardLoad.Loaded)
            assertEquals(2, api.submissions.size)
            val easyRequest = api.submissions.first { it.second.difficulty == "easy" }.second
            val mediumRequest = api.submissions.first { it.second.difficulty == "medium" }.second
            assertEquals(5, easyRequest.stars)
            assertEquals(299, easyRequest.seconds)
            assertEquals(3, mediumRequest.stars) // 8 min → band 3 (≤10 min)
            assertEquals(480, mediumRequest.seconds)
            assertEquals(GAME_KEY_SUDOKU, easyRequest.game)
            assertEquals(GAME_KEY_SUDOKU, mediumRequest.game)
            assertTrue(repository.loadSudokuGame(today, "easy")!!.resultSubmitted)
            assertTrue(repository.loadSudokuGame(today, "medium")!!.resultSubmitted)
            assertFalse(repository.loadSudokuGame(today, "hard")!!.resultSubmitted)

            // Everything sent: the scan now has nothing left to do.
            assertNull(submit(null))
            assertEquals(2, api.submissions.size)
        }

    @Test
    fun `a failure on any difficulty marks the whole retry pending`() = runBlocking {
        warmPuzzleCache()
        save("easy", wonState(easy, 299_000))
        api.submitFailure = FakeWordGamesApi.offline()

        assertTrue(submit(null) is LeaderboardLoad.Failed)
        assertFalse(repository.loadSudokuGame(today, "easy")!!.resultSubmitted)

        api.submitFailure = null
        assertTrue(submit(null) is LeaderboardLoad.Loaded)
        assertTrue(repository.loadSudokuGame(today, "easy")!!.resultSubmitted)
    }

    // ------------------------------------------------------------------
    // D35: only the current day is accepted; a dead day is marked sent
    // ------------------------------------------------------------------

    @Test
    fun `a 409 (day rolled over) is marked submitted so it can never retry`() = runBlocking {
        warmPuzzleCache()
        save("easy", wonState(easy, 299_000))
        api.submitFailure = FakeWordGamesApi.httpError(409)

        assertTrue(submit() is LeaderboardLoad.Failed)
        assertTrue(repository.loadSudokuGame(today, "easy")!!.resultSubmitted)
        api.submitFailure = null
        assertNull(submit())
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `a 422 is marked submitted as well`() = runBlocking {
        warmPuzzleCache()
        save("easy", wonState(easy, 299_000))
        api.submitFailure = FakeWordGamesApi.httpError(422)

        submit()
        assertTrue(repository.loadSudokuGame(today, "easy")!!.resultSubmitted)
    }

    @Test
    fun `an offline submit is not marked and is retried next time`() = runBlocking {
        warmPuzzleCache()
        save("easy", wonState(easy, 299_000))
        api.submitFailure = FakeWordGamesApi.offline()

        assertTrue(submit() is LeaderboardLoad.Failed)
        assertFalse(repository.loadSudokuGame(today, "easy")!!.resultSubmitted)

        api.submitFailure = null
        assertTrue(submit() is LeaderboardLoad.Loaded)
        assertEquals(1, api.submissions.size)
        assertTrue(repository.loadSudokuGame(today, "easy")!!.resultSubmitted)
        assertNull(submit())
    }

    @Test
    fun `an old date with no cached board is never posted`() = runBlocking {
        // Only the current puzzle day is accepted by the server; the app does
        // not even attempt a board it cannot rebuild (D35).
        warmPuzzleCache()
        save("easy", wonState(easy, 299_000))
        assertNull(submit("easy", date = "2026-12-08"))
        assertNull(submit(null, date = "2026-12-08")) // the scan finds no cached day
        assertTrue(api.submissions.isEmpty())
    }
}