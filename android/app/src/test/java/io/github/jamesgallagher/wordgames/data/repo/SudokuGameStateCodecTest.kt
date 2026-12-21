package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.SudokuGameStateEntity
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import io.github.jamesgallagher.wordgames.domain.game.SudokuGameState
import io.github.jamesgallagher.wordgames.domain.game.SudokuPuzzle
import io.github.jamesgallagher.wordgames.domain.game.SudokuUndoStep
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
 * Sudoku state codec + persistence tests (card A1): the payload round-trips
 * through the real JSON codec, and save/load runs against a **real in-memory
 * Room database** through the real repository (AGENTS.md D26: SQLite is never
 * mocked — only the HTTP boundary and the clock are fakes). Mirrors
 * [WordleGameStateCodecTest]'s setup: the puzzle comes from the recorded
 * fixture, the mid-game snapshot is built through the real A2 engine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SudokuGameStateCodecTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val date = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var repository: WordGamesRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = WordGamesDatabase.inMemory(context)
        repository = WordGamesRepository(
            FakeWordGamesApi(),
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

    /** The fixture's easy puzzle — the engine's play shape (A2). */
    private fun puzzle(): SudokuPuzzle =
        TestFixtures.sudoku().toDomain().puzzles.getValue("easy")

    /** A mid-game snapshot built through the real engine (A2): one digit
     *  entered into the first blank, the hints menu opened, one hint taken. */
    private fun midGameState(): SudokuGameState {
        val puzzle = puzzle()
        val engine = SudokuGame(puzzle, clock = { 1_000_000L })
        val blank = puzzle.givens.indices.first { puzzle.givens[it] == 0 }
        engine.select(blank)
        assertTrue(engine.enterDigit(puzzle.solution[blank]))
        assertTrue(engine.openHintsMenu())
        assertNotNull(engine.hint())
        return engine.state
    }

    // ------------------------------------------------------------------
    // Codec round-trip
    // ------------------------------------------------------------------

    @Test
    fun `engine state round-trips through the persisted payload`() {
        val state = midGameState()
        val saved = state.toSaved(nowMs = 1_000_000L)

        // The persisted payload carries the play primitives ...
        assertEquals(state.entered, saved.entered)
        assertEquals(state.selected, saved.selected)
        assertEquals(state.revealed.toList(), saved.revealed)
        assertEquals(state.undo.map { SavedSudokuUndoStep(it.cell, it.previousDigit) }, saved.undo)
        assertTrue(saved.hintsMenuOpened)
        assertFalse(saved.gaveUp)
        assertEquals(sudokuStructureChecksum(state.puzzle), saved.puzzleChecksum)
        // ... never the derived state (outcome/stars are re-derived, D39).
        assertFalse(saved.resultSubmitted)

        val restored = saved.toEngineState(state.puzzle)
        assertEquals(state.puzzle, restored.puzzle)
        assertEquals(state.entered, restored.entered)
        assertEquals(state.selected, restored.selected)
        assertEquals(state.revealed, restored.revealed)
        assertEquals(state.undo, restored.undo)
        assertEquals(state.hintsMenuOpened, restored.hintsMenuOpened)
        assertEquals(state.gaveUp, restored.gaveUp)
        // Derived state: same engine, same derivation.
        assertEquals(state.outcome, restored.outcome)
        assertEquals(GameOutcome.Ongoing, restored.outcome)
        assertEquals(state.stars, restored.stars)
        assertEquals(state.clockElapsedMs, restored.clockElapsedMs)
    }

    @Test
    fun `the play clock fold drops the running stamp`() {
        // D35: the clock only runs while the game is on screen and the app is
        // in front. A running stretch is folded into clockElapsedMs at save
        // time; the start stamp is never persisted, so a restored game can
        // never count the time the app was away.
        val puzzle = puzzle()
        val engine = SudokuGame(puzzle, clock = { 5_000L })
        engine.startClock() // running stretch starts at 5_000
        val saved = engine.state.toSaved(nowMs = 8_000L) // 3_000 ms running
        assertEquals(3_000L, saved.clockElapsedMs)

        val restored = saved.toEngineState(puzzle)
        assertEquals(3_000L, restored.clockElapsedMs)
        assertNull(restored.clockStartedAt) // always paused on restore
        // The engine's own state is untouched by the fold — it keeps counting
        // from its own stamp (a fixed 5_000 clock → no stretch elapsed yet).
        assertEquals(0L, engine.elapsedMs)
    }

    @Test
    fun `the save fold never bakes a negative stretch when the wall clock moves backwards`() {
        // §13 defensive clamp: toEngineState clamps the restored elapsed time
        // to ≥ 0; toSaved must mirror it — if the wall clock moves backwards
        // between the engine's start stamp and the save, the folded stretch
        // can never go negative.
        val puzzle = puzzle()
        val engine = SudokuGame(puzzle, clock = { 5_000L })
        engine.startClock() // running stretch starts at 5_000
        val saved = engine.state.toSaved(nowMs = 3_000L) // wall clock moved back 2_000
        assertEquals(0L, saved.clockElapsedMs) // clamped, never negative
        val restored = saved.toEngineState(puzzle)
        assertEquals(0L, restored.clockElapsedMs)
        assertEquals(0L, engine.elapsedMs) // the engine's own state is untouched
    }

    @Test
    fun `a solved state restores with its derived stars`() {
        // Fill every blank with its solution digit through the real engine.
        val puzzle = puzzle()
        val engine = SudokuGame(puzzle, clock = { 300_000L })
        engine.startClock()
        for (cell in puzzle.givens.indices) {
            if (puzzle.givens[cell] == 0) {
                engine.select(cell)
                engine.enterDigit(puzzle.solution[cell])
            }
        }
        assertEquals(GameOutcome.Won, engine.state.outcome)

        val restored = engine.state.toSaved(nowMs = 300_000L).toEngineState(puzzle)
        assertEquals(GameOutcome.Won, restored.outcome)
        assertTrue(restored.isSolved)
        // Solved within 300s, hints menu never opened: 5 stars (plan §0).
        assertEquals(5, restored.stars)
        // The clock stopped at the final digit (D35).
        assertNull(restored.clockStartedAt)
    }

    @Test
    fun `a gave-up state restores as lost with zero stars`() {
        val puzzle = puzzle()
        val engine = SudokuGame(puzzle)
        assertTrue(engine.revealPuzzle())

        val restored = engine.state.toSaved(nowMs = 0L).toEngineState(puzzle)
        assertEquals(GameOutcome.Lost, restored.outcome)
        assertTrue(restored.gaveUp)
        assertEquals(0, restored.stars)
    }

    @Test
    fun `a corrupt payload degrades gracefully instead of crashing`() {
        val puzzle = puzzle()
        val blank = puzzle.givens.indices.first { puzzle.givens[it] == 0 }
        val otherBlank = puzzle.givens.indices.first { puzzle.givens[it] == 0 && it != blank }
        val given = puzzle.givens.indices.first { puzzle.givens[it] != 0 }
        val corrupt = SavedSudokuGameState(
            entered = List(SudokuGame.BOARD_SIZE) { 42 } + listOf(-1, 99),
            selected = 999, // off the board
            revealed = listOf(-5, 999, blank, blank, given), // junk, dup, a given
            undo = listOf(
                SavedSudokuUndoStep(999, 42), // off the board
                SavedSudokuUndoStep(blank, 7), // targets a revealed cell — stale
                SavedSudokuUndoStep(otherBlank, 5), // well-formed on a blank
            ),
            hintsMenuOpened = true,
            gaveUp = false,
            clockElapsedMs = -100, // corrupt negative
            resultSubmitted = false,
            puzzleChecksum = sudokuStructureChecksum(puzzle),
        )
        val restored = corrupt.toEngineState(puzzle)
        // Out-of-range digits (and the extra cells) are dropped; a given cell
        // never holds an entry.
        assertEquals(List(SudokuGame.BOARD_SIZE) { 0 }, restored.entered)
        assertNull(restored.selected)
        // Only the real blank survives (duplicate collapsed, given/junk dropped).
        assertEquals(setOf(blank), restored.revealed)
        // The off-board step AND the step targeting the revealed cell are
        // dropped (a reveal locks the cell — its step can never change the
        // board); the well-formed one survives.
        assertEquals(listOf(SudokuUndoStep(otherBlank, 5)), restored.undo)
        // The clock is clamped to non-negative.
        assertEquals(0L, restored.clockElapsedMs)
    }

    @Test
    fun `a restored undo step targeting a revealed cell is dropped`() {
        // §10.2 class fix (codec instance): a row written before the engine's
        // reveal-purge — or a corrupt row — can carry a step targeting a cell
        // that is now locked. toEngineState drops it, so a restored undo()
        // never returns true without a visible board change.
        val puzzle = puzzle()
        val blank = puzzle.givens.indices.first { puzzle.givens[it] == 0 }
        val otherBlank = puzzle.givens.indices.first { puzzle.givens[it] == 0 && it != blank }
        val saved = SavedSudokuGameState(
            entered = List(SudokuGame.BOARD_SIZE) { 0 }.toMutableList()
                .apply { set(blank, puzzle.solution[blank]) },
            revealed = listOf(blank), // the cell is locked …
            undo = listOf(
                SavedSudokuUndoStep(blank, 7), // … but a stale step targets it
                SavedSudokuUndoStep(otherBlank, 3), // a live step on another blank
            ),
            puzzleChecksum = sudokuStructureChecksum(puzzle),
        )
        val restored = saved.toEngineState(puzzle)
        assertEquals(setOf(blank), restored.revealed)
        assertEquals(listOf(SudokuUndoStep(otherBlank, 3)), restored.undo)
    }

    // ------------------------------------------------------------------
    // Repository save/load against a REAL Room database (D30)
    // ------------------------------------------------------------------

    @Test
    fun `save and load round-trip through the real database`() = runBlocking {
        val state = midGameState()
        repository.saveSudokuGame(date, "easy", state)

        val loaded = repository.loadSudokuGame(date, "easy")
        assertNotNull(loaded)
        assertEquals(state.entered, loaded!!.entered)
        assertEquals(state.selected, loaded.selected)
        assertEquals(state.revealed.toList(), loaded.revealed)
        assertTrue(loaded.hintsMenuOpened)
        assertFalse(loaded.gaveUp)
        assertFalse(loaded.resultSubmitted)
        assertEquals(sudokuStructureChecksum(state.puzzle), loaded.puzzleChecksum)

        // The row is keyed by the (date, difficulty) pair and stamped by the
        // clock; the stored payload is the codec's JSON — it decodes verbatim.
        val row = db.sudokuGameStateDao().getByDateAndDifficulty(date, "easy")
        assertNotNull(row)
        assertEquals(clock.now().toEpochMilli(), row!!.savedAt)
        assertEquals(
            loaded,
            WordGamesJson.json.decodeFromString(SavedSudokuGameState.serializer(), row.stateJson),
        )

        // Per-difficulty isolation: a day carries three puzzles, so each
        // difficulty's game is its own row (D30).
        assertNull(repository.loadSudokuGame(date, "hard"))
        repository.saveSudokuGame(date, "hard", state)
        assertNotNull(repository.loadSudokuGame(date, "hard"))
        assertEquals(2, db.sudokuGameStateDao().count())
    }

    @Test
    fun `a second save overwrites the row and keeps the submitted flag`() = runBlocking {
        repository.saveSudokuGame(date, "easy", midGameState())

        // Mark the row submitted through the real DAO (real JSON round-trip —
        // the mark-submitted seam is private until A4's submit path lands).
        val row = db.sudokuGameStateDao().getByDateAndDifficulty(date, "easy")!!
        val payload = WordGamesJson.json.decodeFromString(
            SavedSudokuGameState.serializer(),
            row.stateJson,
        )
        db.sudokuGameStateDao().upsert(
            row.copy(
                stateJson = WordGamesJson.json.encodeToString(
                    SavedSudokuGameState.serializer(),
                    payload.copy(resultSubmitted = true),
                ),
            ),
        )

        // Save again (progress after the flag was set): the flag must survive
        // (A4 submits once), and the new snapshot replaces the old.
        repository.saveSudokuGame(date, "easy", midGameState().copy(selected = null))
        val loaded = repository.loadSudokuGame(date, "easy")
        assertNotNull(loaded)
        assertTrue(loaded!!.resultSubmitted)
        assertNull(loaded.selected) // the new snapshot replaced the old
    }

    @Test
    fun `a corrupt stored payload loads as null`() = runBlocking {
        db.sudokuGameStateDao().upsert(
            SudokuGameStateEntity(
                puzzleDate = date,
                difficulty = "easy",
                stateJson = "{not json",
                savedAt = 0,
            ),
        )
        assertNull(repository.loadSudokuGame(date, "easy"))
    }

    @Test
    fun `no saved row loads as null`() = runBlocking {
        assertNull(repository.loadSudokuGame(date, "easy"))
        assertEquals(0, db.sudokuGameStateDao().count())
    }

    // ------------------------------------------------------------------
    // Puzzle identity fingerprint (restore validation — mirrors the sibling
    // codecs' matchesPuzzle). Real codec, no mocks.
    // ------------------------------------------------------------------

    @Test
    fun `matchesPuzzle is true for the same puzzle`() {
        assertTrue(midGameState().toSaved(nowMs = 0L).matchesPuzzle(puzzle()))
    }

    @Test
    fun `a corrected board for the same date invalidates the saved row`() {
        // source correction re-scraped (or a different reveal order): the saved
        // state references a board that no longer exists → fresh game.
        val saved = midGameState().toSaved(nowMs = 0L)
        val puzzle = puzzle()
        assertFalse(saved.matchesPuzzle(puzzle.copy(hints = puzzle.hints.reversed())))
        assertFalse(
            saved.matchesPuzzle(puzzle.copy(solution = puzzle.solution.map { if (it == 1) 2 else it })),
        )
    }

    @Test
    fun `a row without identity is unverifiable — fresh game`() {
        // A row written without the fingerprint could reference a different
        // board: unverifiable → mismatch → the game starts fresh (mirrors the
        // sibling codecs' pre-change-row rule).
        val preChange = midGameState().toSaved(nowMs = 0L).copy(puzzleChecksum = null)
        assertFalse(preChange.matchesPuzzle(puzzle()))
    }

    @Test
    fun `a re-served identical board still restores`() {
        // The fingerprint is the identity: a re-scrape that serves the same
        // board (same givens/solution/reveal order) keeps the saved game — a
        // version bump alone never over-invalidates it.
        val saved = midGameState().toSaved(nowMs = 0L)
        val puzzle = puzzle()
        assertTrue(saved.matchesPuzzle(puzzle.copy()))
    }
}
