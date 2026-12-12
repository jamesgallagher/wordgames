package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_TRAILS
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.TrailsGame
import io.github.jamesgallagher.wordgames.domain.game.TrailsGameState
import io.github.jamesgallagher.wordgames.domain.game.TrailsPuzzle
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
 * T5's Trails leaderboard submit branch, end to end over the **real** engine,
 * codec, repository and Room, with only the HTTP boundary and clock faked
 * (AGENTS.md D26). Mirrors the Wordle submit seam in
 * [LeaderboardRepositoryTest]: stars come from [TrailsGame.starsFor] (D39's
 * single source), `solved`/`seconds` from the restored snapshot, and the
 * row's `resultSubmitted` flag keeps a result to one POST (D35).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TrailsLeaderboardRepositoryTest {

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
        api = FakeWordGamesApi().apply { trailsPuzzleResponse = TestFixtures.trails() }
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
            FileArtworkCache(context.filesDir),
            clock,
        )
    }

    @After
    fun tearDown() = db.close()

    private fun puzzle(): TrailsPuzzle = TestFixtures.trails().toDomain()

    /** Trace every answer (in order) with the real engine. */
    private fun wonState(puzzle: TrailsPuzzle, bulb: Boolean = false): TrailsGameState {
        val game = TrailsGame(puzzle)
        if (bulb) game.openBulb()
        puzzle.answers.forEach { answer ->
            answer.cells.forEach { game.dragTo(it) }
            game.release()
        }
        assertEquals(GameOutcome.Won, game.state.outcome)
        return game.state
    }

    private fun lostState(puzzle: TrailsPuzzle): TrailsGameState {
        val game = TrailsGame(puzzle)
        game.giveUp()
        assertEquals(GameOutcome.Lost, game.state.outcome)
        return game.state
    }

    /** Warm the puzzle cache the submit branch reads to rebuild the engine. */
    private suspend fun warmPuzzleCache() {
        assertTrue(repository.loadTodayTrailsPuzzle() is TrailsPuzzleLoad.Found)
    }

    private suspend fun save(state: TrailsGameState, elapsedMs: Long = 90_000) =
        repository.saveTrailsGame(today, state, elapsedMs)

    private suspend fun submit(date: String = today) =
        repository.submitResultIfNeeded(date, alex, GAME_KEY_TRAILS)

    // ------------------------------------------------------------------
    // The trails branch: game key, stars, solved, seconds, once-only
    // ------------------------------------------------------------------

    @Test
    fun `a won trails game submits five stars and solved on the trails board`() = runBlocking {
        warmPuzzleCache()
        save(wonState(puzzle()))

        assertTrue(submit() is LeaderboardLoad.Loaded)
        val (date, request) = api.submissions.single()
        assertEquals(today, date)
        assertEquals(GAME_KEY_TRAILS, request.game)
        assertEquals("player-alex-0001", request.playerId)
        assertEquals("Alex", request.name)
        assertEquals(5, request.stars) // TrailsGame.starsFor(false, false)
        assertTrue(request.solved)
        assertEquals(90, request.seconds)

        assertTrue(repository.loadTrailsGame(today)!!.resultSubmitted)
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
    fun `a give-up submits zero stars and not solved`() = runBlocking {
        warmPuzzleCache()
        save(lostState(puzzle()), elapsedMs = 12_050)
        submit()
        val request = api.submissions.single().second
        assertEquals(GAME_KEY_TRAILS, request.game)
        assertEquals(0, request.stars) // starsFor(true, ...)
        assertFalse(request.solved)
        assertEquals(12, request.seconds)
    }

    @Test
    fun `a give-up after a bulb still submits zero stars`() = runBlocking {
        warmPuzzleCache()
        val game = TrailsGame(puzzle())
        game.openBulb()
        game.giveUp()
        save(game.state)
        submit()
        assertEquals(0, api.submissions.single().second.stars)
    }

    @Test
    fun `an unfinished trails game sends nothing`() = runBlocking {
        warmPuzzleCache()
        val game = TrailsGame(puzzle())
        puzzle().answers.first().cells.forEach { game.dragTo(it) }
        game.release() // one answer found, still Ongoing
        assertEquals(GameOutcome.Ongoing, game.state.outcome)
        save(game.state)

        assertNull(submit())
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `no saved trails game sends nothing`() = runBlocking {
        warmPuzzleCache()
        assertNull(submit())
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `no cached trails puzzle sends nothing`() = runBlocking {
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
        assertTrue(repository.loadTrailsGame(today)!!.resultSubmitted)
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
        assertTrue(repository.loadTrailsGame(today)!!.resultSubmitted)
    }

    @Test
    fun `an offline submit is not marked and is retried next time`() = runBlocking {
        warmPuzzleCache()
        save(wonState(puzzle()))
        api.submitFailure = FakeWordGamesApi.offline()

        assertTrue(submit() is LeaderboardLoad.Failed)
        assertFalse(repository.loadTrailsGame(today)!!.resultSubmitted)

        api.submitFailure = null
        assertTrue(submit() is LeaderboardLoad.Loaded)
        assertEquals(1, api.submissions.size)
        assertTrue(repository.loadTrailsGame(today)!!.resultSubmitted)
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
