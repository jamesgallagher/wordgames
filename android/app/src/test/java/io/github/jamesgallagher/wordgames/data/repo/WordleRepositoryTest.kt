package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.WordleHintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.WordlePuzzleResponse
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Wordle puzzle/hint/artwork repository behaviour (W2 / D7) against a fake HTTP
 * boundary and a real in-memory Room database with a real file artwork cache
 * (AGENTS.md D26: repository, Room, codecs and the file cache run for real —
 * only HTTP and the clock are fakes). Mirrors [HintRepositoryTest] exactly:
 * offline-first, 404 → NotFound (authoritative), 429/IOException → cache.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WordleRepositoryTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09,
    // matching the recorded Wordle fixtures.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val today = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository
    private lateinit var artworkDir: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = WordGamesDatabase.inMemory(context)
        api = FakeWordGamesApi().apply {
            wordlePuzzleResponse = TestFixtures.wordle()
            wordleHintResponse = TestFixtures.wordleHint()
            wordleImageResponse = FakeWordGamesApi.imageBytes()
        }
        artworkDir = File(context.filesDir, "hint-artwork")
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
        // Keep the shared Robolectric files dir clean between tests.
        artworkDir.deleteRecursively()
    }

    // ------------------------------------------------------------------
    // Wordle puzzle: offline-first, mirroring the Connections path exactly
    // ------------------------------------------------------------------

    @Test
    fun `wordle puzzle load writes through keyed by the melbourne today`() = runBlocking {
        val result = repository.loadTodayWordlePuzzle()
        assertTrue(result is WordlePuzzleLoad.Found)
        val found = result as WordlePuzzleLoad.Found
        assertFalse(found.fromCache)
        assertEquals(today, found.puzzle.date)
        assertEquals("ZILCH", found.puzzle.solution)
        val stored = db.wordlePuzzleDao().getByDate(today)
        assertNotNull(stored)
        assertEquals(clock.now().toEpochMilli(), stored!!.fetchedAt)
        // The stored payload is the DTO re-encoded: decoding round-trips to the
        // fixture exactly.
        val decoded = WordGamesJson.json.decodeFromString<WordlePuzzleResponse>(stored.rawJson)
        assertEquals(TestFixtures.wordle(), decoded)
    }

    @Test
    fun `offline wordle puzzle load falls back to the cache`() = runBlocking {
        repository.loadTodayWordlePuzzle() // warm the cache
        api.wordlePuzzleFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayWordlePuzzle()
        assertTrue(result is WordlePuzzleLoad.Found)
        val found = result as WordlePuzzleLoad.Found
        assertTrue(found.fromCache)
        assertEquals("ZILCH", found.puzzle.solution)
    }

    @Test
    fun `offline wordle puzzle load with cold cache fails`() = runBlocking {
        api.wordlePuzzleFailure = FakeWordGamesApi.offline()
        val result = repository.loadTodayWordlePuzzle()
        assertTrue(result is WordlePuzzleLoad.Failed)
    }

    @Test
    fun `wordle puzzle 404 is a distinct not-found state, not an error`() = runBlocking {
        api.wordlePuzzleFailure = FakeWordGamesApi.httpError(404)
        val result = repository.loadTodayWordlePuzzle()
        assertEquals(WordlePuzzleLoad.NotFound, result)
        assertEquals(0, db.wordlePuzzleDao().count())
    }

    @Test
    fun `wordle puzzle 404 does not consult the cache — it is authoritative`() = runBlocking {
        repository.loadTodayWordlePuzzle() // warm the cache
        api.wordlePuzzleFailure = FakeWordGamesApi.httpError(404)

        // Same rule as Connections puzzles: 404 wins over the cached payload.
        assertEquals(WordlePuzzleLoad.NotFound, repository.loadTodayWordlePuzzle())
    }

    @Test
    fun `rate limited (429) keeps the cached wordle puzzle`() = runBlocking {
        repository.loadTodayWordlePuzzle() // warm the cache
        api.wordlePuzzleFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayWordlePuzzle()
        assertTrue(result is WordlePuzzleLoad.Found)
        assertTrue((result as WordlePuzzleLoad.Found).fromCache)
        assertEquals(1, db.wordlePuzzleDao().count())
    }

    // ------------------------------------------------------------------
    // Wordle hint: offline-first
    // ------------------------------------------------------------------

    @Test
    fun `wordle hint load writes through keyed by the melbourne today`() = runBlocking {
        val result = repository.loadTodayWordleHint()
        assertTrue(result is WordleHintLoad.Found)
        val found = result as WordleHintLoad.Found
        assertFalse(found.fromCache)
        assertEquals(today, found.hint.date)
        // Clues keep the server's document order; the spoiler maps too.
        assertEquals(listOf("C", "I"), found.hint.hints.map { it.answer })
        assertEquals("ZILCH", found.hint.spoiler.word)
        val stored = db.wordleHintDao().getByDate(today)
        assertNotNull(stored)
        val decoded = WordGamesJson.json.decodeFromString<WordleHintResponse>(stored!!.rawJson)
        assertEquals(TestFixtures.wordleHint(), decoded)
    }

    @Test
    fun `offline wordle hint load falls back to the cache`() = runBlocking {
        repository.loadTodayWordleHint() // warm the cache
        api.wordleHintFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayWordleHint()
        assertTrue(result is WordleHintLoad.Found)
        assertTrue((result as WordleHintLoad.Found).fromCache)
        assertEquals("ZILCH", result.hint.spoiler.word)
    }

    @Test
    fun `offline wordle hint load with cold cache fails`() = runBlocking {
        api.wordleHintFailure = FakeWordGamesApi.offline()
        val result = repository.loadTodayWordleHint()
        assertTrue(result is WordleHintLoad.Failed)
    }

    @Test
    fun `wordle hint 404 is a distinct not-found state`() = runBlocking {
        api.wordleHintFailure = FakeWordGamesApi.httpError(404)
        assertEquals(WordleHintLoad.NotFound, repository.loadTodayWordleHint())
        assertEquals(0, db.wordleHintDao().count())
    }

    @Test
    fun `rate limited (429) keeps the cached wordle hint`() = runBlocking {
        repository.loadTodayWordleHint() // warm the cache
        api.wordleHintFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayWordleHint()
        assertTrue(result is WordleHintLoad.Found)
        assertTrue((result as WordleHintLoad.Found).fromCache)
    }

    // ------------------------------------------------------------------
    // Wordle artwork: bytes → game-prefixed file cache (no same-date collision)
    // ------------------------------------------------------------------

    @Test
    fun `wordle artwork fetch writes the bytes under the game-prefixed path`() = runBlocking {
        val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x42)
        api.wordleImageResponse = FakeWordGamesApi.imageBytes(bytes)

        val result = repository.loadTodayWordleArtwork()
        assertTrue(result is ArtworkLoad.Found)
        val found = result as ArtworkLoad.Found
        assertFalse(found.fromCache)
        val file = File(found.path)
        assertTrue(file.isFile)
        assertTrue(bytes.contentEquals(file.readBytes()))
        // Game-prefixed filename: distinct from the Connections artwork file.
        assertEquals(File(artworkDir, "hint-wordle-$today.jpg").absolutePath, found.path)
    }

    @Test
    fun `offline wordle artwork load serves the cached file`() = runBlocking {
        repository.loadTodayWordleArtwork() // warm the file cache
        api.wordleImageFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayWordleArtwork()
        assertTrue(result is ArtworkLoad.Found)
        assertTrue((result as ArtworkLoad.Found).fromCache)
        assertTrue(File(result.path).isFile)
    }

    @Test
    fun `wordle artwork 404 is a distinct not-found state`() = runBlocking {
        api.wordleImageFailure = FakeWordGamesApi.httpError(404)
        assertEquals(ArtworkLoad.NotFound, repository.loadTodayWordleArtwork())
    }

    @Test
    fun `explicit-date wordle loads mirror the today loads`() = runBlocking {
        // loadWordlePuzzle(date) / loadWordleHint(date) hit the explicit endpoint.
        assertTrue(repository.loadWordlePuzzle(today) is WordlePuzzleLoad.Found)
        assertTrue(repository.loadWordleHint(today) is WordleHintLoad.Found)
        // The cached row is keyed by the date.
        assertNotNull(db.wordlePuzzleDao().getByDate(today))
        assertNotNull(db.wordleHintDao().getByDate(today))
    }
}