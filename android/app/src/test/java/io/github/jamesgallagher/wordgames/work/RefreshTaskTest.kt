package io.github.jamesgallagher.wordgames.work

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

/**
 * Refresh worker logic with fake boundaries only (fake HTTP + fake clock;
 * the repository and Room run for real — AGENTS.md D26). RefreshWorker
 * itself is a thin CoroutineWorker adapter over [RefreshTask].
 *
 * Stage B3: the refresh now covers today's hints + artwork alongside the
 * registry and puzzle (D7), so every test configures those boundaries too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RefreshTaskTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → today = 2026-12-09.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository
    private lateinit var artworkDir: File

    @Before
    fun setUp() {
        db = WordGamesDatabase.inMemory(ApplicationProvider.getApplicationContext())
        api = FakeWordGamesApi()
        artworkDir = File(
            ApplicationProvider.getApplicationContext<Application>().filesDir,
            "hint-artwork",
        )
        repository = WordGamesRepository(
            api,
            db.gameDao(),
            db.puzzleDao(),
            db.hintDao(),
            db.hintRevealDao(),
            db.gameStateDao(),
            FileArtworkCache(ApplicationProvider.getApplicationContext<Application>().filesDir),
            clock,
        )
    }

    @After
    fun tearDown() {
        db.close()
        // Keep the shared Robolectric files dir clean between tests.
        artworkDir.deleteRecursively()
    }

    /** Configure the hint + artwork boundaries for a fully-online run. */
    private fun configureOnline() {
        api.hintResponse = TestFixtures.hint()
        api.imageResponse = FakeWordGamesApi.imageBytes()
    }

    @Test
    fun `successful refresh caches registry, today's puzzle, hints and artwork`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(3, db.gameDao().count())
        assertNotNull(db.puzzleDao().getByDate("2026-12-09"))
        // Hints cached under the Melbourne date; artwork bytes on disk.
        assertNotNull(db.hintDao().getByDate("2026-12-09"))
        assertTrue(File(artworkDir, "hint-2026-12-09.jpg").isFile)
    }

    @Test
    fun `network failure with cold cache asks for a retry`() = runBlocking {
        api.gamesFailure = FakeWordGamesApi.offline()
        api.puzzleFailure = FakeWordGamesApi.offline()
        api.hintFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
    }

    @Test
    fun `network failure serving from cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        repository.loadGames()
        repository.loadTodayPuzzle()
        repository.loadTodayHint()
        repository.loadTodayArtwork()

        api.gamesFailure = FakeWordGamesApi.offline()
        api.puzzleFailure = FakeWordGamesApi.offline()
        api.hintFailure = FakeWordGamesApi.offline()
        api.imageFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
    }

    @Test
    fun `today not yet scraped (404) is success, not an error`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleFailure = FakeWordGamesApi.httpError(404)
        api.hintFailure = FakeWordGamesApi.httpError(404)

        // The server simply has not scraped today yet — the periodic run
        // tries again later; this is not a failure worth backing off on.
        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(3, db.gameDao().count())
        assertEquals(0, db.puzzleDao().count())
        assertEquals(0, db.hintDao().count())
        // No artwork request was made: hints 404 → nothing to fetch.
        assertEquals(0, api.imageCalls)
    }

    @Test
    fun `rate limited (429) asks for a retry but keeps the caches`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        repository.loadGames()
        repository.loadTodayPuzzle()
        repository.loadTodayHint()
        repository.loadTodayArtwork()

        api.gamesFailure = FakeWordGamesApi.httpError(429)
        api.puzzleFailure = FakeWordGamesApi.httpError(429)
        api.hintFailure = FakeWordGamesApi.httpError(429)
        api.imageFailure = FakeWordGamesApi.httpError(429)

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
        assertEquals(3, db.gameDao().count())
        assertNotNull(db.puzzleDao().getByDate("2026-12-09"))
        assertNotNull(db.hintDao().getByDate("2026-12-09"))
    }

    // ------------------------------------------------------------------
    // Stage B3: hint + artwork refresh rules (mirror the puzzle path)
    // ------------------------------------------------------------------

    @Test
    fun `hint 404 with a scraped puzzle is success, not an error`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        api.hintFailure = FakeWordGamesApi.httpError(404)

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(0, db.hintDao().count())
        assertEquals(0, api.imageCalls)
    }

    @Test
    fun `artwork 404 (no artwork today) is success, not an error`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        api.hintResponse = TestFixtures.hint() // fixture carries a non-null image_url
        api.imageFailure = FakeWordGamesApi.httpError(404)

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(1, db.hintDao().count())
    }

    @Test
    fun `hint network failure with a warm hint cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        repository.loadTodayHint() // warm the hint cache

        api.hintFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
        assertNotNull(db.hintDao().getByDate("2026-12-09"))
    }

    @Test
    fun `hint network failure with a cold cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        api.hintFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
    }

    @Test
    fun `hint payload without an artwork url skips the image request`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        // Same fixture, but the server says there is no artwork for today.
        api.hintResponse = TestFixtures.hint().copy(imageUrl = null)

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(0, api.imageCalls)
    }
}