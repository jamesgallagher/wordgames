package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.PuzzleEntity
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * Offline-first repository behaviour against a fake HTTP boundary and a real
 * in-memory Room database (AGENTS.md D26): cache hit with no network, network
 * failure → cache fallback, 404 → "no puzzle yet", 429 → cache retained.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RepositoryTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09,
    // matching the recorded puzzle fixture.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val today = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    @Before
    fun setUp() {
        db = WordGamesDatabase.inMemory(ApplicationProvider.getApplicationContext())
        api = FakeWordGamesApi().apply {
            gamesResponse = TestFixtures.games()
            puzzleResponse = TestFixtures.puzzle()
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
            FileArtworkCache(ApplicationProvider.getApplicationContext<Application>().filesDir),
            clock,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `successful registry load writes through to the cache`() = runBlocking {
        val result = repository.loadGames()
        assertTrue(result is GamesLoad.Loaded)
        val loaded = result as GamesLoad.Loaded
        assertFalse(loaded.fromCache)
        assertEquals(listOf("connections", "wordle", "strands"), loaded.games.map { it.key })
        assertEquals(3, db.gameDao().count())
        // fetchedAt comes from the injected clock.
        assertEquals(clock.now().toEpochMilli(), db.gameDao().getAll().first().fetchedAt)
    }

    @Test
    fun `offline with a warm cache serves the cached registry`() = runBlocking {
        repository.loadGames() // warm the cache
        api.gamesFailure = FakeWordGamesApi.offline()

        val result = repository.loadGames()
        assertTrue(result is GamesLoad.Loaded)
        val loaded = result as GamesLoad.Loaded
        assertTrue(loaded.fromCache)
        assertEquals(listOf("connections", "wordle", "strands"), loaded.games.map { it.key })
    }

    @Test
    fun `offline with a cold cache reports failure`() = runBlocking {
        api.gamesFailure = FakeWordGamesApi.offline()
        val result = repository.loadGames()
        assertTrue(result is GamesLoad.Failed)
    }

    @Test
    fun `rate limited (429) keeps the cached registry and does not crash`() = runBlocking {
        repository.loadGames() // warm the cache
        api.gamesFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadGames()
        assertTrue(result is GamesLoad.Loaded)
        assertTrue((result as GamesLoad.Loaded).fromCache)
        assertEquals(3, db.gameDao().count())
    }

    @Test
    fun `puzzle 404 is a distinct not-found state, not an error`() = runBlocking {
        api.puzzleFailure = FakeWordGamesApi.httpError(404)

        val result = repository.loadTodayPuzzle()
        assertEquals(PuzzleLoad.NotFound, result)
        assertEquals(0, db.puzzleDao().count())
    }

    @Test
    fun `puzzle load writes through keyed by the melbourne today`() = runBlocking {
        val result = repository.loadTodayPuzzle()
        assertTrue(result is PuzzleLoad.Found)
        val found = result as PuzzleLoad.Found
        assertFalse(found.fromCache)
        assertEquals(today, found.puzzle.date)
        assertNotNull(db.puzzleDao().getByDate(today))
    }

    @Test
    fun `rate limited (429) keeps the cached puzzle`() = runBlocking {
        repository.loadTodayPuzzle() // warm the cache
        api.puzzleFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayPuzzle()
        assertTrue(result is PuzzleLoad.Found)
        val found = result as PuzzleLoad.Found
        assertTrue(found.fromCache)
        assertEquals(today, found.puzzle.date)
    }

    @Test
    fun `offline puzzle load falls back to the cache`() = runBlocking {
        repository.loadTodayPuzzle() // warm the cache
        api.puzzleFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayPuzzle()
        assertTrue(result is PuzzleLoad.Found)
        assertTrue((result as PuzzleLoad.Found).fromCache)
    }

    @Test
    fun `offline puzzle load with cold cache fails`() = runBlocking {
        api.puzzleFailure = FakeWordGamesApi.offline()
        val result = repository.loadTodayPuzzle()
        assertTrue(result is PuzzleLoad.Failed)
    }

    @Test
    fun `cache key follows the injected clock across the melbourne roll-over`() = runBlocking {
        // A clock pinned past the 03:00 Melbourne roll resolves "today" to the next
        // date — the cache lookup must follow the clock, not the payload.
        val nextDayClock = FixedAppClock(Instant.parse("2026-12-09T16:30:00Z")) // 2026-12-10 03:30 AEDT, after the 03:00 roll
        val nextDayRepo =
            WordGamesRepository(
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
        db.puzzleDao().upsert(
            PuzzleEntity(date = "2026-12-10", rawJson = TestFixtures.puzzleRaw(), fetchedAt = 0L),
        )
        api.puzzleFailure = FakeWordGamesApi.offline()

        val result = nextDayRepo.loadTodayPuzzle()
        assertTrue(result is PuzzleLoad.Found)
        val found = result as PuzzleLoad.Found
        assertTrue(found.fromCache)
        // The payload's own date field survives the cache round-trip.
        assertEquals("2026-12-09", found.puzzle.date)
        assertNull(db.puzzleDao().getByDate("2026-12-09"))
    }
}
