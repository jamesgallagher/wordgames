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
        // W2: the background refresh now also covers today's Wordle puzzle +
        // hint (+ artwork only when the hint carries an image_url). Default the
        // Wordle boundaries to online so the existing Connections-focused runs
        // stay green; the Wordle-path tests below override these.
        api.wordlePuzzleResponse = TestFixtures.wordle()
        api.wordleHintResponse = TestFixtures.wordleHint()
        api.wordleImageResponse = FakeWordGamesApi.imageBytes()
        // T2/T5: the refresh also covers today's Strands puzzle + hint, and the
        // Sidekick artwork only when image_url is set (D43). Default the
        // Strands boundaries to online so the existing runs stay green; the
        // Strands-path tests below override these.
        api.strandsPuzzleResponse = TestFixtures.strands()
        api.strandsHintResponse = TestFixtures.strandsHint()
        // Sudoku follow-up (A1 §13(b) / D7): the refresh also covers today's
        // Sudoku puzzles — one fetch for the day's three difficulties
        // (plan §4.3); Sudoku has no hint endpoint or artwork (plan §1), so
        // the puzzle boundary is the whole surface. Default it to online so
        // the existing runs stay green; the Sudoku-path tests below override
        // these.
        api.sudokuResponse = TestFixtures.sudoku()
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

    // ------------------------------------------------------------------
    // W2: the Wordle refresh path (mirrors the Connections rules exactly)
    // ------------------------------------------------------------------

    @Test
    fun `wordle refresh caches today's puzzle, hint and artwork when online`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        // Wordle boundaries are online by default (setUp).

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        // Wordle puzzle + hint cached under the Melbourne date.
        assertNotNull(db.wordlePuzzleDao().getByDate("2026-12-09"))
        assertNotNull(db.wordleHintDao().getByDate("2026-12-09"))
        // Wordle artwork lands under the GAME-PREFIXED filename, Connections
        // artwork keeps its legacy unprefixed name — same date, no collision.
        assertTrue(File(artworkDir, "hint-wordle-2026-12-09.jpg").isFile)
        assertTrue(File(artworkDir, "hint-2026-12-09.jpg").isFile)
    }

    @Test
    fun `wordle hint without an image url skips the wordle image request`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        // The server says there is no Wordle artwork for today.
        api.wordleHintResponse = TestFixtures.wordleHint().copy(imageUrl = null)

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(0, api.wordleImageCalls)
        assertNotNull(db.wordlePuzzleDao().getByDate("2026-12-09"))
        assertNotNull(db.wordleHintDao().getByDate("2026-12-09"))
    }

    @Test
    fun `wordle not yet scraped today (404) is success, not an error`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        api.wordlePuzzleFailure = FakeWordGamesApi.httpError(404)
        api.wordleHintFailure = FakeWordGamesApi.httpError(404)

        // The server has not scraped Wordle today — not a failure worth backing
        // off on; the periodic run tries again later.
        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(0, db.wordlePuzzleDao().count())
        assertEquals(0, db.wordleHintDao().count())
        // No Wordle artwork request was made: hints 404 → nothing to fetch.
        assertEquals(0, api.wordleImageCalls)
    }

    @Test
    fun `wordle network failure with a cold cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        api.wordlePuzzleFailure = FakeWordGamesApi.offline()
        api.wordleHintFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
    }

    @Test
    fun `wordle served from cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        // Warm the Wordle caches (online by default), then drop the network.
        repository.loadTodayWordlePuzzle()
        repository.loadTodayWordleHint()
        repository.loadTodayWordleArtwork()

        api.wordlePuzzleFailure = FakeWordGamesApi.offline()
        api.wordleHintFailure = FakeWordGamesApi.offline()
        api.wordleImageFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
        assertNotNull(db.wordlePuzzleDao().getByDate("2026-12-09"))
        assertNotNull(db.wordleHintDao().getByDate("2026-12-09"))
    }

    // ------------------------------------------------------------------
    // T2: the Strands refresh path (mirrors the other games' rules exactly).
    // T5 added the Sidekick artwork request, gated on the hint's image_url
    // (T2-N1/D43) — tests at the end of this section.
    // ------------------------------------------------------------------

    @Test
    fun `strands refresh caches today's puzzle and hint when online`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        // Strands boundaries are online by default (setUp).

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        // Strands puzzle + hint cached under the Melbourne date.
        assertNotNull(db.strandsPuzzleDao().getByDate("2026-12-09"))
        assertNotNull(db.strandsHintDao().getByDate("2026-12-09"))
    }

    @Test
    fun `strands not yet made today (404) is success, not an error`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        api.strandsPuzzleFailure = FakeWordGamesApi.httpError(404)
        api.strandsHintFailure = FakeWordGamesApi.httpError(404)

        // The server has not made the Strands board today — not a failure worth
        // backing off on; the periodic run tries again later.
        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(0, db.strandsPuzzleDao().count())
        assertEquals(0, db.strandsHintDao().count())
    }

    @Test
    fun `strands network failure with a cold cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        api.strandsPuzzleFailure = FakeWordGamesApi.offline()
        api.strandsHintFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
    }

    @Test
    fun `strands served from cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        // Warm the Strands caches (online by default), then drop the network.
        repository.loadTodayStrandsPuzzle()
        repository.loadTodayStrandsHint()

        api.strandsPuzzleFailure = FakeWordGamesApi.offline()
        api.strandsHintFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
        assertNotNull(db.strandsPuzzleDao().getByDate("2026-12-09"))
        assertNotNull(db.strandsHintDao().getByDate("2026-12-09"))
    }

    // ------------------------------------------------------------------
    // T5 / T2-N1: the Sidekick artwork refresh (gated on image_url)
    // ------------------------------------------------------------------

    @Test
    fun `a scraped day's image url makes the refresh fetch and cache strands artwork`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        api.strandsHintResponse = TestFixtures.strandsHintScraped()
        api.strandsImageResponse = FakeWordGamesApi.imageBytes()

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(1, api.strandsImageCalls)
        // Game-prefixed file: no collision with the other games' artwork.
        assertTrue(File(artworkDir, "hint-strands-2026-12-09.jpg").isFile)
        assertTrue(File(artworkDir, "hint-wordle-2026-12-09.jpg").isFile)
        assertTrue(File(artworkDir, "hint-2026-12-09.jpg").isFile)
    }

    @Test
    fun `a null strands image url skips the strands artwork request`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        // Generated fallback day (the fixture's image_url is null).
        api.strandsHintResponse = TestFixtures.strandsHint()

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(0, api.strandsImageCalls)
        assertNotNull(db.strandsHintDao().getByDate("2026-12-09"))
    }

    @Test
    fun `a strands artwork 404 (missing article) is success, not an error`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        api.strandsHintResponse = TestFixtures.strandsHintScraped()
        api.strandsImageFailure = FakeWordGamesApi.httpError(404)

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(1, db.strandsHintDao().count())
    }

    @Test
    fun `a strands artwork served from cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        api.strandsHintResponse = TestFixtures.strandsHintScraped()
        api.strandsImageResponse = FakeWordGamesApi.imageBytes()
        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())

        api.strandsImageFailure = FakeWordGamesApi.offline()
        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
        assertTrue(File(artworkDir, "hint-strands-2026-12-09.jpg").isFile)
    }

    // ------------------------------------------------------------------
    // Sudoku follow-up (A1 §13(b) / D7): the Sudoku refresh path. One fetch
    // covers the day's three puzzles (plan §4.3); Sudoku has no hint endpoint
    // or artwork (plan §1), so the puzzle path is the whole surface and the
    // rules mirror the other games' puzzle path exactly.
    // ------------------------------------------------------------------

    @Test
    fun `sudoku refresh caches today's puzzles when online`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        // Sudoku boundary is online by default (setUp).

        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        // One fetch for the day; the write-through lands one row per
        // difficulty (easy/medium/hard) under the Melbourne date.
        assertEquals(1, api.sudokuCalls)
        assertEquals(3, db.sudokuPuzzleDao().countByDate("2026-12-09"))
    }

    @Test
    fun `sudoku not yet scraped today (404) is success, not an error`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        api.sudokuFailure = FakeWordGamesApi.httpError(404)

        // The server has not scraped Sudoku today — not a failure worth
        // backing off on; the periodic run tries again later.
        assertEquals(RefreshOutcome.Success, RefreshTask(repository).run())
        assertEquals(0, db.sudokuPuzzleDao().countByDate("2026-12-09"))
    }

    @Test
    fun `sudoku network failure with a cold cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        api.sudokuFailure = FakeWordGamesApi.offline()

        // The sibling boundaries stay online (setUp defaults) — the Retry
        // comes from the Sudoku outcome alone, proving it is recorded.
        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
        assertEquals(0, db.sudokuPuzzleDao().countByDate("2026-12-09"))
    }

    @Test
    fun `sudoku served from cache asks for a retry`() = runBlocking {
        api.gamesResponse = TestFixtures.games()
        api.puzzleResponse = TestFixtures.puzzle()
        configureOnline()
        // Warm the Sudoku cache (online by default), then drop the network.
        repository.loadTodaySudokuPuzzles()

        api.sudokuFailure = FakeWordGamesApi.offline()

        assertEquals(RefreshOutcome.Retry, RefreshTask(repository).run())
        assertEquals(3, db.sudokuPuzzleDao().countByDate("2026-12-09"))
    }
}
