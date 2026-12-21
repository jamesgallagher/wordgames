package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.GameStateEntity
import io.github.jamesgallagher.wordgames.data.db.HintEntity
import io.github.jamesgallagher.wordgames.data.db.HintRevealEntity
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGameState
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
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
 * Hint + artwork + local-user-state repository behaviour (Stage B3 / D7 /
 * D30) against a fake HTTP boundary and a real in-memory Room database with a
 * real file artwork cache (AGENTS.md D26: repository, Room, codecs and the
 * file cache run for real — only HTTP and the clock are fakes).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HintRepositoryTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09,
    // matching the recorded hint fixture.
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
            hintResponse = TestFixtures.hint()
            imageResponse = FakeWordGamesApi.imageBytes()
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
    // Hint payload: offline-first, mirroring the puzzle path exactly
    // ------------------------------------------------------------------

    @Test
    fun `hint load writes through keyed by the melbourne today`() = runBlocking {
        val result = repository.loadTodayHint()
        assertTrue(result is HintLoad.Found)
        val found = result as HintLoad.Found
        assertFalse(found.fromCache)
        assertEquals(today, found.hint.date)
        // Words only — the payload's reveal words round-trip, null included.
        assertEquals(listOf("GLANCE", null, "SCALES", "STRING"), found.hint.hints.map { it.word })
        val stored = db.hintDao().getByDate(today)
        assertNotNull(stored)
        assertEquals(clock.now().toEpochMilli(), stored!!.fetchedAt)
        // The stored payload is the DTO re-encoded: decoding it round-trips to
        // exactly the fixture's payload (words included, nulls preserved).
        val decoded = WordGamesJson.json.decodeFromString<HintResponse>(stored.rawJson)
        assertEquals(TestFixtures.hint(), decoded)
    }

    @Test
    fun `offline hint load falls back to the cache`() = runBlocking {
        repository.loadTodayHint() // warm the cache
        api.hintFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayHint()
        assertTrue(result is HintLoad.Found)
        val found = result as HintLoad.Found
        assertTrue(found.fromCache)
        assertEquals(listOf("GLANCE", null, "SCALES", "STRING"), found.hint.hints.map { it.word })
    }

    @Test
    fun `offline hint load with cold cache fails`() = runBlocking {
        api.hintFailure = FakeWordGamesApi.offline()
        val result = repository.loadTodayHint()
        assertTrue(result is HintLoad.Failed)
    }

    @Test
    fun `hint 404 is a distinct not-found state, not an error`() = runBlocking {
        api.hintFailure = FakeWordGamesApi.httpError(404)
        val result = repository.loadTodayHint()
        assertEquals(HintLoad.NotFound, result)
        assertEquals(0, db.hintDao().count())
    }

    @Test
    fun `hint 404 does not consult the cache — it is authoritative`() = runBlocking {
        repository.loadTodayHint() // warm the cache
        api.hintFailure = FakeWordGamesApi.httpError(404)

        // Same rule as puzzles: 404 wins over the cached payload.
        assertEquals(HintLoad.NotFound, repository.loadTodayHint())
    }

    @Test
    fun `rate limited (429) keeps the cached hints`() = runBlocking {
        repository.loadTodayHint() // warm the cache
        api.hintFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayHint()
        assertTrue(result is HintLoad.Found)
        assertTrue((result as HintLoad.Found).fromCache)
        assertEquals(1, db.hintDao().count())
    }

    // ------------------------------------------------------------------
    // Artwork: bytes over HTTP → real file cache → local path (D7)
    // ------------------------------------------------------------------

    @Test
    fun `artwork fetch writes the bytes into the file cache and returns the path`() =
        runBlocking {
            val bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x42)
            api.imageResponse = FakeWordGamesApi.imageBytes(bytes)

            val result = repository.loadTodayArtwork()
            assertTrue(result is ArtworkLoad.Found)
            val found = result as ArtworkLoad.Found
            assertFalse(found.fromCache)
            val file = File(found.path)
            assertTrue(file.isFile)
            assertTrue(bytes.contentEquals(file.readBytes()))
            // The cached path is served back without the network.
            assertEquals(found.path, repository.loadArtwork(today).let {
                (it as ArtworkLoad.Found).path
            })
        }

    @Test
    fun `offline artwork load serves the cached file`() = runBlocking {
        repository.loadTodayArtwork() // warm the file cache
        api.imageFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodayArtwork()
        assertTrue(result is ArtworkLoad.Found)
        val found = result as ArtworkLoad.Found
        assertTrue(found.fromCache)
        assertTrue(File(found.path).isFile)
    }

    @Test
    fun `offline artwork load with no cached file fails`() = runBlocking {
        api.imageFailure = FakeWordGamesApi.offline()
        val result = repository.loadTodayArtwork()
        assertTrue(result is ArtworkLoad.Failed)
    }

    @Test
    fun `artwork 404 is a distinct not-found state`() = runBlocking {
        api.imageFailure = FakeWordGamesApi.httpError(404)
        assertEquals(ArtworkLoad.NotFound, repository.loadTodayArtwork())
    }

    @Test
    fun `rate limited (429) artwork load keeps the cached file`() = runBlocking {
        repository.loadTodayArtwork() // warm the file cache
        api.imageFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodayArtwork()
        assertTrue(result is ArtworkLoad.Found)
        assertTrue((result as ArtworkLoad.Found).fromCache)
    }

    // ------------------------------------------------------------------
    // Local user state (D30): reveal flags + saved game, real Room round-trips
    // ------------------------------------------------------------------

    @Test
    fun `hint reveals persist per date through the real room table`() = runBlocking {
        assertEquals(emptySet<Int>(), repository.loadHintReveals(today))

        repository.saveHintReveals(today, setOf(0, 2))
        assertEquals(setOf(0, 2), repository.loadHintReveals(today))

        // A different date has its own row (per-date persistence).
        assertEquals(emptySet<Int>(), repository.loadHintReveals("2026-12-10"))

        // Overwrite on re-save: the reveal set replaces the previous one.
        repository.saveHintReveals(today, setOf(1))
        assertEquals(setOf(1), repository.loadHintReveals(today))
        assertEquals(1, db.hintRevealDao().count())
    }

    @Test
    fun `saved game state round-trips through the real room table`() = runBlocking {
        assertNull(repository.loadSavedGame(today))

        val puzzle = TestFixtures.puzzle().toDomain()
        val state = ConnectionsGameState(
            puzzle = puzzle,
            selected = listOf(0, 10),
            mistakes = 2,
            solved = listOf(puzzle.categories[1]),
            outcome = GameOutcome.Ongoing,
            feedback = null,
        )
        repository.saveGame(today, state)

        val saved = repository.loadSavedGame(today)
        assertNotNull(saved)
        assertEquals(listOf(0, 10), saved!!.selected)
        assertEquals(2, saved.mistakes)
        assertEquals(listOf(1), saved.solvedColourIndices)
        assertEquals(SavedOutcome.Ongoing, saved.outcome)
        // Puzzle identity (rule-6 robustness card, Part 2): the saved row
        // carries the sourceId and the structure fingerprint of the puzzle it was
        // played against, so a restore can verify it still matches.
        assertEquals(puzzle.sourceId, saved.sourceId)
        assertEquals(puzzleStructureChecksum(puzzle), saved.contentChecksum)
        // The row is keyed by date; a roll-over date finds nothing.
        assertNull(repository.loadSavedGame("2026-12-10"))
    }

    @Test
    fun `a corrupt saved-game payload degrades to null instead of crashing`() = runBlocking {
        db.gameStateDao().upsert(
            GameStateEntity(
                date = today,
                stateJson = "not-json",
                savedAt = 0L,
            ),
        )
        assertNull(repository.loadSavedGame(today))
    }

    @Test
    fun `the hint cache keeps per-date rows without cleanup`() = runBlocking {
        // Two dates cached: both rows survive (no aggressive cleanup — card).
        db.hintDao().upsert(HintEntity(date = "2026-12-09", rawJson = "{}", fetchedAt = 0L))
        db.hintDao().upsert(HintEntity(date = "2026-12-10", rawJson = "{}", fetchedAt = 1L))
        db.hintRevealDao().upsert(
            HintRevealEntity(date = "2026-12-09", colourIndicesJson = "[0]", savedAt = 0L),
        )
        db.hintRevealDao().upsert(
            HintRevealEntity(date = "2026-12-10", colourIndicesJson = "[1]", savedAt = 1L),
        )

        assertEquals(2, db.hintDao().count())
        assertEquals(2, db.hintRevealDao().count())
        assertEquals(setOf(0), repository.loadHintReveals("2026-12-09"))
        assertEquals(setOf(1), repository.loadHintReveals("2026-12-10"))
    }
}