package io.github.jamesgallagher.wordgames.work

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * Refresh worker logic with fake boundaries only (fake HTTP + fake clock;
 * the repository and Room run for real — AGENTS.md D26). RefreshWorker
 * itself is a thin CoroutineWorker adapter over [RefreshTask].
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RefreshTaskTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → today = 2026-12-09.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    @Before
    fun setUp() {
        db = WordGamesDatabase.inMemory(ApplicationProvider.getApplicationContext())
        api = FakeWordGamesApi()
        repository = WordGamesRepository(api, db.gameDao(), db.puzzleDao(), clock)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `successful refresh caches registry and today's puzzle`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(3, db.gameDao().count())
        assertNotNull(db.puzzleDao().getByDate("2026-12-09"))
    }

    @Test
    fun `network failure with cold cache asks for a retry`() = runBlocking {
        api.gamesFailure = FakeWordGamesApi.offline()
        api.puzzleFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
    }

    @Test
    fun `network failure serving from cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        repository.loadGames()
        repository.loadTodayPuzzle()

        api.gamesFailure = FakeWordGamesApi.offline()
        api.puzzleFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
    }

    @Test
    fun `today not yet scraped (404) is success, not an error`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleFailure = FakeWordGamesApi.httpError(404)

        // The server simply has not scraped today yet — the periodic run
        // tries again later; this is not a failure worth backing off on.
        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(3, db.gameDao().count())
        assertEquals(0, db.puzzleDao().count())
    }

    @Test
    fun `rate limited (429) asks for a retry but keeps the caches`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        repository.loadGames()
        repository.loadTodayPuzzle()

        api.gamesFailure = FakeWordGamesApi.httpError(429)
        api.puzzleFailure = FakeWordGamesApi.httpError(429)

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
        assertEquals(3, db.gameDao().count())
        assertNotNull(db.puzzleDao().getByDate("2026-12-09"))
    }
}
