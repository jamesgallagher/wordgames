package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.TrailsHintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.TrailsPuzzleResponse
import io.github.jamesgallagher.wordgames.domain.game.Cell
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
import java.io.File
import java.time.Instant

/**
 * Trails puzzle/hint repository behaviour (T2 / D7) against a fake HTTP
 * boundary and a real in-memory Room database (AGENTS.md D26: repository, Room
 * and codecs run for real — only HTTP and the clock are fakes). Mirrors
 * [WordleRepositoryTest] exactly: offline-first, 404 → NotFound
 * (authoritative), 429/IOException → cache. T5 added the Sidekick artwork
 * section below (T2-N1/D43): fetch bytes → game-prefixed file cache → local
 * path, with the same 404/cache-fallback rules.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TrailsRepositoryTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09,
    // matching the recorded Trails fixtures.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val today = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = WordGamesDatabase.inMemory(context)
        api = FakeWordGamesApi().apply {
            trailsPuzzleResponse = TestFixtures.trails()
            trailsHintResponse = TestFixtures.trailsHint()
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
            db.trailsPuzzleDao(),
            db.trailsHintDao(),
            db.trailsGameStateDao(),
            db.sudokuPuzzleDao(),
            db.sudokuGameStateDao(),
            FileArtworkCache(context.filesDir),
            clock,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ------------------------------------------------------------------
    // Trails puzzle: offline-first, mirroring the Wordle path exactly
    // ------------------------------------------------------------------

    @Test
    fun `trails puzzle load writes through keyed by the melbourne today`() = runBlocking {
        val result = repository.loadTodayTrailsPuzzle()
        assertTrue(result is TrailsPuzzleLoad.Found)
        val found = result as TrailsPuzzleLoad.Found
        assertFalse(found.fromCache)
        assertEquals(today, found.puzzle.date)
        assertEquals(1, found.puzzle.number)
        assertEquals("Bring a brolly", found.puzzle.clue)
        // The board maps onto the engine's domain types: 8 rows of 6 letters,
        // the crossing word with its display form, themes in the board's order.
        assertEquals(8, found.puzzle.rows.size)
        assertEquals(6, found.puzzle.rows.first().length)
        assertEquals("WETWEATHER", found.puzzle.crossing.word)
        assertEquals("WET WEATHER", found.puzzle.crossingDisplay)
        assertEquals(Cell(0, 0), found.puzzle.crossing.cells.first())
        assertEquals(
            listOf("STORM", "CLOUDS", "PUDDLE", "SPLASH", "DROPLET", "UMBRELLA"),
            found.puzzle.themes.map { it.word },
        )
        assertTrue("WETWEATHER" in found.puzzle.validWords)
        assertNull(found.puzzle.author)
        val stored = db.trailsPuzzleDao().getByDate(today)
        assertNotNull(stored)
        assertEquals(clock.now().toEpochMilli(), stored!!.fetchedAt)
        // The stored payload is the DTO re-encoded: decoding round-trips to the
        // fixture exactly.
        val decoded = WordGamesJson.json.decodeFromString<TrailsPuzzleResponse>(stored.rawJson)
        assertEquals(TestFixtures.trails(), decoded)
    }

    @Test
    fun `offline trails puzzle load falls back to the cache`() = runBlocking {
        repository.loadTodayTrailsPuzzle() // warm the cache
        api.trailsPuzzleFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayTrailsPuzzle()
        assertTrue(result is TrailsPuzzleLoad.Found)
        val found = result as TrailsPuzzleLoad.Found
        assertTrue(found.fromCache)
        assertEquals("WETWEATHER", found.puzzle.crossing.word)
    }

    @Test
    fun `offline trails puzzle load with cold cache fails`() = runBlocking {
        api.trailsPuzzleFailure = FakeWordGamesApi.offline()
        val result = repository.loadTodayTrailsPuzzle()
        assertTrue(result is TrailsPuzzleLoad.Failed)
    }

    @Test
    fun `trails puzzle 404 is a distinct not-found state, not an error`() = runBlocking {
        api.trailsPuzzleFailure = FakeWordGamesApi.httpError(404)
        val result = repository.loadTodayTrailsPuzzle()
        assertEquals(TrailsPuzzleLoad.NotFound, result)
        assertEquals(0, db.trailsPuzzleDao().count())
    }

    @Test
    fun `trails puzzle 404 does not consult the cache — it is authoritative`() = runBlocking {
        repository.loadTodayTrailsPuzzle() // warm the cache
        api.trailsPuzzleFailure = FakeWordGamesApi.httpError(404)

        // Same rule as the other games: 404 wins over the cached payload.
        assertEquals(TrailsPuzzleLoad.NotFound, repository.loadTodayTrailsPuzzle())
    }

    @Test
    fun `rate limited (429) keeps the cached trails puzzle`() = runBlocking {
        repository.loadTodayTrailsPuzzle() // warm the cache
        api.trailsPuzzleFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayTrailsPuzzle()
        assertTrue(result is TrailsPuzzleLoad.Found)
        assertTrue((result as TrailsPuzzleLoad.Found).fromCache)
        assertEquals(1, db.trailsPuzzleDao().count())
    }

    // ------------------------------------------------------------------
    // Trails hint: offline-first
    // ------------------------------------------------------------------

    @Test
    fun `trails hint load writes through keyed by the melbourne today`() = runBlocking {
        val result = repository.loadTodayTrailsHint()
        assertTrue(result is TrailsHintLoad.Found)
        val found = result as TrailsHintLoad.Found
        assertFalse(found.fromCache)
        assertEquals(today, found.hint.date)
        // Rows keep the server's document order (gentle → strong).
        assertEquals(
            listOf("The theme", "Crossing word", "Word lengths", "First letters"),
            found.hint.hints.map { it.label },
        )
        assertEquals("WET WEATHER", found.hint.hints[1].answer)
        // A generated fallback day has no Sidekick artwork (image_url null).
        assertNull(found.hint.imageUrl)
        val stored = db.trailsHintDao().getByDate(today)
        assertNotNull(stored)
        val decoded = WordGamesJson.json.decodeFromString<TrailsHintResponse>(stored!!.rawJson)
        assertEquals(TestFixtures.trailsHint(), decoded)
    }

    @Test
    fun `offline trails hint load falls back to the cache`() = runBlocking {
        repository.loadTodayTrailsHint() // warm the cache
        api.trailsHintFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayTrailsHint()
        assertTrue(result is TrailsHintLoad.Found)
        assertTrue((result as TrailsHintLoad.Found).fromCache)
        assertEquals("Things for wet weather", result.hint.hints.first().answer)
    }

    @Test
    fun `offline trails hint load with cold cache fails`() = runBlocking {
        api.trailsHintFailure = FakeWordGamesApi.offline()
        val result = repository.loadTodayTrailsHint()
        assertTrue(result is TrailsHintLoad.Failed)
    }

    @Test
    fun `trails hint 404 is a distinct not-found state`() = runBlocking {
        api.trailsHintFailure = FakeWordGamesApi.httpError(404)
        assertEquals(TrailsHintLoad.NotFound, repository.loadTodayTrailsHint())
        assertEquals(0, db.trailsHintDao().count())
    }

    @Test
    fun `rate limited (429) keeps the cached trails hint`() = runBlocking {
        repository.loadTodayTrailsHint() // warm the cache
        api.trailsHintFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayTrailsHint()
        assertTrue(result is TrailsHintLoad.Found)
        assertTrue((result as TrailsHintLoad.Found).fromCache)
    }

    @Test
    fun `explicit-date trails loads mirror the today loads`() = runBlocking {
        // loadTrailsPuzzle(date) / loadTrailsHint(date) hit the explicit endpoint.
        assertTrue(repository.loadTrailsPuzzle(today) is TrailsPuzzleLoad.Found)
        assertTrue(repository.loadTrailsHint(today) is TrailsHintLoad.Found)
        // The cached row is keyed by the date.
        assertNotNull(db.trailsPuzzleDao().getByDate(today))
        assertNotNull(db.trailsHintDao().getByDate(today))
    }

    // ------------------------------------------------------------------
    // T5 / T2-N1: Sidekick artwork (mirrors the Wordle artwork path exactly)
    // ------------------------------------------------------------------

    @Test
    fun `trails artwork load writes through under the game-prefixed filename`() = runBlocking {
        api.trailsImageResponse = FakeWordGamesApi.imageBytes()
        val result = repository.loadTodayTrailsArtwork()
        assertTrue(result is ArtworkLoad.Found)
        val found = result as ArtworkLoad.Found
        assertFalse(found.fromCache)
        assertEquals("hint-trails-$today.jpg", File(found.path).name)
        assertTrue(File(found.path).isFile)
        assertEquals(1, api.trailsImageCalls)
        assertEquals(2, File(found.path).readBytes().size)
    }

    @Test
    fun `offline trails artwork load falls back to the cached file`() = runBlocking {
        api.trailsImageResponse = FakeWordGamesApi.imageBytes()
        val first = repository.loadTodayTrailsArtwork() as ArtworkLoad.Found
        api.trailsImageFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayTrailsArtwork()
        assertTrue(result is ArtworkLoad.Found)
        assertTrue((result as ArtworkLoad.Found).fromCache)
        assertEquals(first.path, result.path)
    }

    @Test
    fun `offline trails artwork load with a cold cache fails`() = runBlocking {
        api.trailsImageFailure = FakeWordGamesApi.offline()
        assertTrue(repository.loadTodayTrailsArtwork() is ArtworkLoad.Failed)
    }

    @Test
    fun `trails artwork 404 is a distinct not-found state and ignores the cache`() = runBlocking {
        api.trailsImageResponse = FakeWordGamesApi.imageBytes()
        repository.loadTodayTrailsArtwork() // warm the file cache
        api.trailsImageFailure = FakeWordGamesApi.httpError(404)

        assertEquals(ArtworkLoad.NotFound, repository.loadTodayTrailsArtwork())
    }

    @Test
    fun `rate limited (429) keeps the cached trails artwork`() = runBlocking {
        api.trailsImageResponse = FakeWordGamesApi.imageBytes()
        repository.loadTodayTrailsArtwork()
        api.trailsImageFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayTrailsArtwork()
        assertTrue(result is ArtworkLoad.Found)
        assertTrue((result as ArtworkLoad.Found).fromCache)
    }

    @Test
    fun `explicit-date trails artwork load mirrors the today load`() = runBlocking {
        api.trailsImageResponse = FakeWordGamesApi.imageBytes()
        val result = repository.loadTrailsArtwork(today)
        assertTrue(result is ArtworkLoad.Found)
        assertEquals("hint-trails-$today.jpg", File((result as ArtworkLoad.Found).path).name)
    }

    @Test
    fun `trails artwork never collides with another game's artwork for the same date`() = runBlocking {
        api.trailsImageResponse = FakeWordGamesApi.imageBytes(byteArrayOf(1, 2, 3))
        api.wordleImageResponse = FakeWordGamesApi.imageBytes(byteArrayOf(4, 5, 6))
        val trails = repository.loadTodayTrailsArtwork() as ArtworkLoad.Found
        val wordle = repository.loadTodayWordleArtwork() as ArtworkLoad.Found

        assertFalse(trails.path == wordle.path)
        assertEquals(listOf<Byte>(1, 2, 3), File(trails.path).readBytes().toList())
        assertEquals(listOf<Byte>(4, 5, 6), File(wordle.path).readBytes().toList())
    }
}
