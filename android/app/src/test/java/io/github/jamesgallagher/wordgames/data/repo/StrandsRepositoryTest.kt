package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.StrandsHintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.StrandsPuzzleResponse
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
 * Strands puzzle/hint repository behaviour (T2 / D7) against a fake HTTP
 * boundary and a real in-memory Room database (AGENTS.md D26: repository, Room
 * and codecs run for real — only HTTP and the clock are fakes). Mirrors
 * [WordleRepositoryTest] exactly: offline-first, 404 → NotFound
 * (authoritative), 429/IOException → cache. T5 added the Sidekick artwork
 * section below (T2-N1/D43): fetch bytes → game-prefixed file cache → local
 * path, with the same 404/cache-fallback rules.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StrandsRepositoryTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09,
    // matching the recorded Strands fixtures.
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
            strandsPuzzleResponse = TestFixtures.strands()
            strandsHintResponse = TestFixtures.strandsHint()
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
            FileArtworkCache(context.filesDir),
            clock,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ------------------------------------------------------------------
    // Strands puzzle: offline-first, mirroring the Wordle path exactly
    // ------------------------------------------------------------------

    @Test
    fun `strands puzzle load writes through keyed by the melbourne today`() = runBlocking {
        val result = repository.loadTodayStrandsPuzzle()
        assertTrue(result is StrandsPuzzleLoad.Found)
        val found = result as StrandsPuzzleLoad.Found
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
        val stored = db.strandsPuzzleDao().getByDate(today)
        assertNotNull(stored)
        assertEquals(clock.now().toEpochMilli(), stored!!.fetchedAt)
        // The stored payload is the DTO re-encoded: decoding round-trips to the
        // fixture exactly.
        val decoded = WordGamesJson.json.decodeFromString<StrandsPuzzleResponse>(stored.rawJson)
        assertEquals(TestFixtures.strands(), decoded)
    }

    @Test
    fun `offline strands puzzle load falls back to the cache`() = runBlocking {
        repository.loadTodayStrandsPuzzle() // warm the cache
        api.strandsPuzzleFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayStrandsPuzzle()
        assertTrue(result is StrandsPuzzleLoad.Found)
        val found = result as StrandsPuzzleLoad.Found
        assertTrue(found.fromCache)
        assertEquals("WETWEATHER", found.puzzle.crossing.word)
    }

    @Test
    fun `offline strands puzzle load with cold cache fails`() = runBlocking {
        api.strandsPuzzleFailure = FakeWordGamesApi.offline()
        val result = repository.loadTodayStrandsPuzzle()
        assertTrue(result is StrandsPuzzleLoad.Failed)
    }

    @Test
    fun `strands puzzle 404 is a distinct not-found state, not an error`() = runBlocking {
        api.strandsPuzzleFailure = FakeWordGamesApi.httpError(404)
        val result = repository.loadTodayStrandsPuzzle()
        assertEquals(StrandsPuzzleLoad.NotFound, result)
        assertEquals(0, db.strandsPuzzleDao().count())
    }

    @Test
    fun `strands puzzle 404 does not consult the cache — it is authoritative`() = runBlocking {
        repository.loadTodayStrandsPuzzle() // warm the cache
        api.strandsPuzzleFailure = FakeWordGamesApi.httpError(404)

        // Same rule as the other games: 404 wins over the cached payload.
        assertEquals(StrandsPuzzleLoad.NotFound, repository.loadTodayStrandsPuzzle())
    }

    @Test
    fun `rate limited (429) keeps the cached strands puzzle`() = runBlocking {
        repository.loadTodayStrandsPuzzle() // warm the cache
        api.strandsPuzzleFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayStrandsPuzzle()
        assertTrue(result is StrandsPuzzleLoad.Found)
        assertTrue((result as StrandsPuzzleLoad.Found).fromCache)
        assertEquals(1, db.strandsPuzzleDao().count())
    }

    // ------------------------------------------------------------------
    // Strands hint: offline-first
    // ------------------------------------------------------------------

    @Test
    fun `strands hint load writes through keyed by the melbourne today`() = runBlocking {
        val result = repository.loadTodayStrandsHint()
        assertTrue(result is StrandsHintLoad.Found)
        val found = result as StrandsHintLoad.Found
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
        val stored = db.strandsHintDao().getByDate(today)
        assertNotNull(stored)
        val decoded = WordGamesJson.json.decodeFromString<StrandsHintResponse>(stored!!.rawJson)
        assertEquals(TestFixtures.strandsHint(), decoded)
    }

    @Test
    fun `offline strands hint load falls back to the cache`() = runBlocking {
        repository.loadTodayStrandsHint() // warm the cache
        api.strandsHintFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayStrandsHint()
        assertTrue(result is StrandsHintLoad.Found)
        assertTrue((result as StrandsHintLoad.Found).fromCache)
        assertEquals("Things for wet weather", result.hint.hints.first().answer)
    }

    @Test
    fun `offline strands hint load with cold cache fails`() = runBlocking {
        api.strandsHintFailure = FakeWordGamesApi.offline()
        val result = repository.loadTodayStrandsHint()
        assertTrue(result is StrandsHintLoad.Failed)
    }

    @Test
    fun `strands hint 404 is a distinct not-found state`() = runBlocking {
        api.strandsHintFailure = FakeWordGamesApi.httpError(404)
        assertEquals(StrandsHintLoad.NotFound, repository.loadTodayStrandsHint())
        assertEquals(0, db.strandsHintDao().count())
    }

    @Test
    fun `rate limited (429) keeps the cached strands hint`() = runBlocking {
        repository.loadTodayStrandsHint() // warm the cache
        api.strandsHintFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayStrandsHint()
        assertTrue(result is StrandsHintLoad.Found)
        assertTrue((result as StrandsHintLoad.Found).fromCache)
    }

    @Test
    fun `explicit-date strands loads mirror the today loads`() = runBlocking {
        // loadStrandsPuzzle(date) / loadStrandsHint(date) hit the explicit endpoint.
        assertTrue(repository.loadStrandsPuzzle(today) is StrandsPuzzleLoad.Found)
        assertTrue(repository.loadStrandsHint(today) is StrandsHintLoad.Found)
        // The cached row is keyed by the date.
        assertNotNull(db.strandsPuzzleDao().getByDate(today))
        assertNotNull(db.strandsHintDao().getByDate(today))
    }

    // ------------------------------------------------------------------
    // T5 / T2-N1: Sidekick artwork (mirrors the Wordle artwork path exactly)
    // ------------------------------------------------------------------

    @Test
    fun `strands artwork load writes through under the game-prefixed filename`() = runBlocking {
        api.strandsImageResponse = FakeWordGamesApi.imageBytes()
        val result = repository.loadTodayStrandsArtwork()
        assertTrue(result is ArtworkLoad.Found)
        val found = result as ArtworkLoad.Found
        assertFalse(found.fromCache)
        assertEquals("hint-strands-$today.jpg", File(found.path).name)
        assertTrue(File(found.path).isFile)
        assertEquals(1, api.strandsImageCalls)
        assertEquals(2, File(found.path).readBytes().size)
    }

    @Test
    fun `offline strands artwork load falls back to the cached file`() = runBlocking {
        api.strandsImageResponse = FakeWordGamesApi.imageBytes()
        val first = repository.loadTodayStrandsArtwork() as ArtworkLoad.Found
        api.strandsImageFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayStrandsArtwork()
        assertTrue(result is ArtworkLoad.Found)
        assertTrue((result as ArtworkLoad.Found).fromCache)
        assertEquals(first.path, result.path)
    }

    @Test
    fun `offline strands artwork load with a cold cache fails`() = runBlocking {
        api.strandsImageFailure = FakeWordGamesApi.offline()
        assertTrue(repository.loadTodayStrandsArtwork() is ArtworkLoad.Failed)
    }

    @Test
    fun `strands artwork 404 is a distinct not-found state and ignores the cache`() = runBlocking {
        api.strandsImageResponse = FakeWordGamesApi.imageBytes()
        repository.loadTodayStrandsArtwork() // warm the file cache
        api.strandsImageFailure = FakeWordGamesApi.httpError(404)

        assertEquals(ArtworkLoad.NotFound, repository.loadTodayStrandsArtwork())
    }

    @Test
    fun `rate limited (429) keeps the cached strands artwork`() = runBlocking {
        api.strandsImageResponse = FakeWordGamesApi.imageBytes()
        repository.loadTodayStrandsArtwork()
        api.strandsImageFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayStrandsArtwork()
        assertTrue(result is ArtworkLoad.Found)
        assertTrue((result as ArtworkLoad.Found).fromCache)
    }

    @Test
    fun `explicit-date strands artwork load mirrors the today load`() = runBlocking {
        api.strandsImageResponse = FakeWordGamesApi.imageBytes()
        val result = repository.loadStrandsArtwork(today)
        assertTrue(result is ArtworkLoad.Found)
        assertEquals("hint-strands-$today.jpg", File((result as ArtworkLoad.Found).path).name)
    }

    @Test
    fun `strands artwork never collides with another game's artwork for the same date`() = runBlocking {
        api.strandsImageResponse = FakeWordGamesApi.imageBytes(byteArrayOf(1, 2, 3))
        api.wordleImageResponse = FakeWordGamesApi.imageBytes(byteArrayOf(4, 5, 6))
        val strands = repository.loadTodayStrandsArtwork() as ArtworkLoad.Found
        val wordle = repository.loadTodayWordleArtwork() as ArtworkLoad.Found

        assertFalse(strands.path == wordle.path)
        assertEquals(listOf<Byte>(1, 2, 3), File(strands.path).readBytes().toList())
        assertEquals(listOf<Byte>(4, 5, 6), File(wordle.path).readBytes().toList())
    }
}
