package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_STRANDS
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.StrandsGame
import io.github.jamesgallagher.wordgames.domain.game.StrandsGameState
import io.github.jamesgallagher.wordgames.domain.game.StrandsPuzzle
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
 * T5's Strands leaderboard submit branch, end to end over the **real** engine,
 * codec, repository and Room, with only the HTTP boundary and clock faked
 * (AGENTS.md D26). Mirrors the Wordle submit seam in
 * [LeaderboardRepositoryTest]: stars come from [StrandsGame.starsFor] (D39's
 * single source), `solved`/`seconds` from the restored snapshot, and the
 * row's `resultSubmitted` flag keeps a result to one POST (D35).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StrandsLeaderboardRepositoryTest {

    private val today = "2026-12-09"
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val alex = PlayerIdentity("player-alex-0001", "Alex")

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = WordGamesDatabase.inMemory(context)
        api = FakeWordGamesApi().apply { strandsPuzzleResponse = TestFixtures.strands() }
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

    private fun puzzle(): StrandsPuzzle = TestFixtures.strands().toDomain()

    /** Trace every answer (in order) with the real engine. */
    private fun wonState(puzzle: StrandsPuzzle, bulb: Boolean = false): StrandsGameState {
        val game = StrandsGame(puzzle)
        if (bulb) game.openBulb()
        puzzle.answers.forEach { answer ->
            answer.cells.forEach { game.dragTo(it) }
            game.release()
        }
        assertEquals(GameOutcome.Won, game.state.outcome)
        return game.state
    }

    private fun lostState(puzzle: StrandsPuzzle): StrandsGameState {
        val game = StrandsGame(puzzle)
        game.giveUp()
        assertEquals(GameOutcome.Lost, game.state.outcome)
        return game.state
    }

    /** Warm the puzzle cache the submit branch reads to rebuild the engine. */
    private suspend fun warmPuzzleCache() {
        assertTrue(repository.loadTodayStrandsPuzzle() is StrandsPuzzleLoad.Found)
    }

    private suspend fun save(state: StrandsGameState, elapsedMs: Long = 90_000) =
        repository.saveStrandsGame(today, state, elapsedMs)

    private suspend fun submit(date: String = today) =
        repository.submitResultIfNeeded(date, alex, GAME_KEY_STRANDS)

    // ------------------------------------------------------------------
    // The strands branch: game key, stars, solved, seconds, once-only
    // ------------------------------------------------------------------

    @Test
    fun `a won strands game submits five stars and solved on the strands board`() = runBlocking {
        warmPuzzleCache()
        save(wonState(puzzle()))

        assertTrue(submit() is LeaderboardLoad.Loaded)
        val (date, request) = api.submissions.single()
        assertEquals(today, date)
        assertEquals(GAME_KEY_STRANDS, request.game)
        assertEquals("player-alex-0001", request.playerId)
        assertEquals("Alex", request.name)
        assertEquals(5, request.stars) // StrandsGame.starsFor(false, false)
        assertTrue(request.solved)
        assertEquals(90, request.seconds)

        assertTrue(repository.loadStrandsGame(today)!!.resultSubmitted)
        assertNull(submit()) // once only
        assertEquals(1, api.submissions.size)
    }

    @Test
    fun `a used lightbulb costs exactly one star in the submitted result`() = runBlocking {
        warmPuzzleCache()
        save(wonState(puzzle(), bulb = true))
        submit()
        assertEquals(4, api.submissions.single().second.stars) // starsFor(false, true)
        assertTrue(api.submissions.single().second.solved)
    }

    @Test
    fun `a give-up is never sent`() = runBlocking {
        warmPuzzleCache()
        save(lostState(puzzle()))
        assertNull(submit())
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `an unfinished strands game sends nothing`() = runBlocking {
        warmPuzzleCache()
        val game = StrandsGame(puzzle())
        puzzle().answers.first().cells.forEach { game.dragTo(it) }
        game.release() // one answer found, still Ongoing
        assertEquals(GameOutcome.Ongoing, game.state.outcome)
        save(game.state)

        assertNull(submit())
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `no saved strands game sends nothing`() = runBlocking {
        warmPuzzleCache()
        assertNull(submit())
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `no cached strands puzzle sends nothing`() = runBlocking {
        // The submit branch needs the cached board to rebuild the engine.
        save(wonState(puzzle()))
        assertNull(submit())
        assertTrue(api.submissions.isEmpty())
    }

    // ------------------------------------------------------------------
    // D35: only the current day is accepted; a dead day is marked sent
    // ------------------------------------------------------------------

    @Test
    fun `a 409 (day rolled over) is marked submitted so it can never retry`() = runBlocking {
        warmPuzzleCache()
        save(wonState(puzzle()))
        api.submitFailure = FakeWordGamesApi.httpError(409)

        assertTrue(submit() is LeaderboardLoad.Failed)
        assertTrue(repository.loadStrandsGame(today)!!.resultSubmitted)
        api.submitFailure = null
        assertNull(submit())
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `a 422 is marked submitted as well`() = runBlocking {
        warmPuzzleCache()
        save(wonState(puzzle()))
        api.submitFailure = FakeWordGamesApi.httpError(422)

        submit()
        assertTrue(repository.loadStrandsGame(today)!!.resultSubmitted)
    }

    @Test
    fun `an offline submit is not marked and is retried next time`() = runBlocking {
        warmPuzzleCache()
        save(wonState(puzzle()))
        api.submitFailure = FakeWordGamesApi.offline()

        assertTrue(submit() is LeaderboardLoad.Failed)
        assertFalse(repository.loadStrandsGame(today)!!.resultSubmitted)

        api.submitFailure = null
        assertTrue(submit() is LeaderboardLoad.Loaded)
        assertEquals(1, api.submissions.size)
        assertTrue(repository.loadStrandsGame(today)!!.resultSubmitted)
        assertNull(submit())
    }

    @Test
    fun `an old date with no cached board is never posted`() = runBlocking {
        // Only the current puzzle day is accepted by the server; the app does
        // not even attempt a board it cannot rebuild (D35).
        save(wonState(puzzle()))
        assertNull(submit("2026-12-08"))
        assertTrue(api.submissions.isEmpty())
    }
}
