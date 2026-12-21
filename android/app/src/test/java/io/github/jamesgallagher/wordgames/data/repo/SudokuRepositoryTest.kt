package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.domain.DEFAULT_DAY_ROLL_HOUR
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
 * Sudoku puzzle repository behaviour (A1 / D7) against a fake HTTP boundary
 * and a real in-memory Room database (AGENTS.md D26: repository, Room and the
 * codecs run for real — only HTTP and the clock are fakes). Mirrors
 * [StrandsRepositoryTest] exactly: offline-first, 404 → NotFound
 * (authoritative), 429/IOException → cache. Sudoku has no artwork and no
 * app-called hint endpoint (plan §1: hints are grid-based; the reveal order +
 * solutions ship in the puzzle payload), so the day's three puzzles are the
 * whole surface — one fetch covers the day (plan §4.3).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SudokuRepositoryTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09,
    // matching the recorded Sudoku fixture.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val today = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository
    private var savedRollHour: Int? = null

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = WordGamesDatabase.inMemory(context)
        api = FakeWordGamesApi().apply {
            sudokuResponse = TestFixtures.sudoku()
        }
        repository = repo()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun repo(): WordGamesRepository = WordGamesRepository(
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
        dayRollHour = { savedRollHour ?: DEFAULT_DAY_ROLL_HOUR },
        saveDayRollHour = { savedRollHour = it },
    )

    // ------------------------------------------------------------------
    // The day's puzzles: offline-first, mirroring the Wordle/Strands paths
    // ------------------------------------------------------------------

    @Test
    fun `sudoku load writes through one row per difficulty keyed by the melbourne today`() = runBlocking {
        val result = repository.loadTodaySudokuPuzzles()
        assertTrue(result is SudokuPuzzlesLoad.Found)
        val found = result as SudokuPuzzlesLoad.Found
        assertFalse(found.fromCache)
        assertEquals(today, found.day.date)
        assertEquals(listOf("easy", "medium", "hard"), found.day.difficultyOptions)
        assertEquals(setOf("easy", "medium", "hard"), found.day.puzzles.keys)

        // The engine's play shape per difficulty (plan §4.3): 81 givens +
        // 81 solution digits + the source's reveal order.
        val easy = found.day.puzzles.getValue("easy")
        assertEquals(today, easy.date)
        assertEquals("easy", easy.difficulty)
        assertEquals(81, easy.givens.size)
        assertEquals(81, easy.solution.size)
        assertEquals(43, easy.givens.count { it == 0 })
        assertEquals(43, easy.hints.size)
        assertEquals(57, found.day.puzzles.getValue("medium").givens.count { it == 0 })
        assertEquals(58, found.day.puzzles.getValue("hard").givens.count { it == 0 })

        // The write-through: one row per difficulty, keyed by (date, difficulty).
        assertEquals(3, db.sudokuPuzzleDao().countByDate(today))
        val rows = db.sudokuPuzzleDao().getByDate(today)
        // ORDER BY difficulty ASC → deterministic row order.
        assertEquals(listOf("easy", "hard", "medium"), rows.map { it.difficulty })
        val easyRow = rows.first { it.difficulty == "easy" }
        assertEquals(clock.now().toEpochMilli(), easyRow.fetchedAt)
        assertEquals(2401, easyRow.sourceId)
        assertEquals(0, easyRow.version)
    }

    @Test
    fun `the cached day round-trips to the served day`() = runBlocking {
        val network = repository.loadTodaySudokuPuzzles() as SudokuPuzzlesLoad.Found
        assertFalse(network.fromCache)
        api.sudokuFailure = FakeWordGamesApi.offline()

        val cached = repository.loadTodaySudokuPuzzles() as SudokuPuzzlesLoad.Found
        assertTrue(cached.fromCache)
        // The JSON columns round-trip the whole day: givens, solution and the
        // reveal order come back exactly (offline play, D7).
        assertEquals(network.day, cached.day)
        assertEquals(listOf("easy", "medium", "hard"), cached.day.difficultyOptions)
    }

    @Test
    fun `offline sudoku load with cold cache fails`() = runBlocking {
        api.sudokuFailure = FakeWordGamesApi.offline()
        val result = repository.loadTodaySudokuPuzzles()
        assertTrue(result is SudokuPuzzlesLoad.Failed)
    }

    @Test
    fun `sudoku 404 is a distinct not-found state, not an error`() = runBlocking {
        api.sudokuFailure = FakeWordGamesApi.httpError(404)
        val result = repository.loadTodaySudokuPuzzles()
        assertEquals(SudokuPuzzlesLoad.NotFound, result)
        assertEquals(0, db.sudokuPuzzleDao().countByDate(today))
    }

    @Test
    fun `sudoku 404 does not consult the cache — it is authoritative`() = runBlocking {
        repository.loadTodaySudokuPuzzles() // warm the cache
        api.sudokuFailure = FakeWordGamesApi.httpError(404)

        // Same rule as the other games: 404 wins over the cached payload.
        assertEquals(SudokuPuzzlesLoad.NotFound, repository.loadTodaySudokuPuzzles())
    }

    @Test
    fun `rate limited (429) keeps the cached sudoku puzzles`() = runBlocking {
        repository.loadTodaySudokuPuzzles() // warm the cache
        api.sudokuFailure = FakeWordGamesApi.httpError(429)

        val result = repository.loadTodaySudokuPuzzles()
        assertTrue(result is SudokuPuzzlesLoad.Found)
        assertTrue((result as SudokuPuzzlesLoad.Found).fromCache)
        assertEquals(3, db.sudokuPuzzleDao().countByDate(today))
    }

    @Test
    fun `a re-fetch replaces the whole day — a dropped difficulty cannot linger`() = runBlocking {
        repository.loadTodaySudokuPuzzles() // warm: three rows
        // The server now serves only easy (the replace is transactional, so
        // the stale medium/hard rows cannot linger — GameDao.replaceAll rule).
        val full = TestFixtures.sudoku()
        api.sudokuResponse = full.copy(
            difficultyOptions = listOf("easy"),
            puzzles = mapOf("easy" to full.puzzles.getValue("easy")),
        )

        val result = repository.loadTodaySudokuPuzzles() as SudokuPuzzlesLoad.Found
        assertEquals(listOf("easy"), result.day.difficultyOptions)
        assertEquals(1, db.sudokuPuzzleDao().countByDate(today))
        assertNull(db.sudokuPuzzleDao().getByDate(today).firstOrNull { it.difficulty == "medium" })
        assertNull(db.sudokuPuzzleDao().getByDate(today).firstOrNull { it.difficulty == "hard" })
    }

    @Test
    fun `explicit-date sudoku loads mirror the today loads`() = runBlocking {
        // loadSudokuPuzzles(date) hits the explicit endpoint.
        val result = repository.loadSudokuPuzzles(today)
        assertTrue(result is SudokuPuzzlesLoad.Found)
        assertEquals(today, (result as SudokuPuzzlesLoad.Found).day.date)
        // The cached rows are keyed by the date.
        assertEquals(3, db.sudokuPuzzleDao().countByDate(today))
    }

    @Test
    fun `the sudoku payload's roll hour is remembered like the registry's`() = runBlocking {
        repository.loadTodaySudokuPuzzles()
        assertEquals(3, savedRollHour)
        // A payload reporting a different hour updates it (server-driven, D35).
        api.sudokuResponse = TestFixtures.sudoku().copy(dayRollHour = 5)
        repository.loadTodaySudokuPuzzles()
        assertEquals(5, savedRollHour)
    }

    @Test
    fun `a cached day whose rows cannot be decoded fails instead of crashing`() = runBlocking {
        repository.loadTodaySudokuPuzzles() // warm the cache
        // Corrupt one row's content column past decoding (the real DAO writes
        // it — the cache row is the app's own data, D26: never mocked).
        db.sudokuPuzzleDao().upsertAll(
            db.sudokuPuzzleDao().getByDate(today).map { it.copy(givensJson = "{not json") },
        )
        api.sudokuFailure = FakeWordGamesApi.offline()

        val result = repository.loadTodaySudokuPuzzles()
        assertTrue(result is SudokuPuzzlesLoad.Failed)
    }
}
