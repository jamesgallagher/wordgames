package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.db.WordleGameStateEntity
import io.github.jamesgallagher.wordgames.domain.WordlePuzzle
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.WordleGameState
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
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
 * Wordle state codec + persistence tests (W3 card criteria 9–11): the payload
 * round-trips through the real JSON codec, and save/load runs against a **real
 * in-memory Room database** through the real repository (AGENTS.md D26: SQLite
 * is never mocked — only the HTTP boundary and the clock are fakes). Mirrors
 * [GameStateCodecTest] + [WordleRepositoryTest]'s setup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WordleGameStateCodecTest {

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

    /** Mirrors `fixtures/wordle-2026-12-09.json`. */
    private fun puzzle(solution: String = "ZILCH") = WordlePuzzle(
        date = "2026-12-09",
        puzzleNumber = 2001,
        editor = "Sam",
        solution = solution,
        sourceId = 2383,
    )

    private fun midGame() = WordleGameState(
        puzzle = puzzle(),
        guesses = listOf("CRIMP", "CHASE"),
        currentGuess = "SL",
        guessesUsed = 2,
        solved = false,
        outcome = GameOutcome.Ongoing,
        hintUsed = true,
    )

    // ------------------------------------------------------------------
    // Codec round-trip (criterion 9)
    // ------------------------------------------------------------------

    @Test
    fun `engine state round-trips through the persisted payload`() {
        val state = midGame()
        val saved = state.toSaved()

        assertEquals(listOf("CRIMP", "CHASE"), saved.guesses)
        assertEquals("SL", saved.currentGuess)
        assertEquals(2, saved.guessesUsed)
        assertFalse(saved.solved)
        assertEquals(SavedOutcome.Ongoing, saved.outcome)
        assertTrue(saved.hintUsed)
        // Stars snapshot: 5 - 1 hint - 1 (the second wrong guess).
        assertEquals(3, saved.stars)
        // elapsedMs/resultSubmitted are repository-level, not engine state.
        assertEquals(0L, saved.elapsedMs)
        assertFalse(saved.resultSubmitted)

        val restored = saved.toEngineState(puzzle())
        assertEquals(state.puzzle, restored.puzzle)
        assertEquals(state.guesses, restored.guesses)
        assertEquals(state.currentGuess, restored.currentGuess)
        assertEquals(state.guessesUsed, restored.guessesUsed)
        assertEquals(state.solved, restored.solved)
        assertEquals(state.outcome, restored.outcome)
        assertEquals(state.hintUsed, restored.hintUsed)
        // Stars re-derived from the rule, not read back from the snapshot.
        assertEquals(state.stars, restored.stars)
    }

    @Test
    fun `a won state keeps its stars and outcome through the round-trip`() {
        val won = WordleGameState(
            puzzle = puzzle(),
            guesses = listOf("CRIMP", "ZILCH"),
            currentGuess = "",
            guessesUsed = 2,
            solved = true,
            outcome = GameOutcome.Won,
            hintUsed = false,
        )
        val restored = won.toSaved().toEngineState(puzzle())
        assertEquals(GameOutcome.Won, restored.outcome)
        assertTrue(restored.solved)
        // Solved on row 2: the first wrong guess is free (D50).
        assertEquals(5, restored.stars)
    }

    @Test
    fun `a lost state restores with zero stars`() {
        val lost = WordleGameState(
            puzzle = puzzle(),
            guesses = listOf("CRIMP", "CHASE", "SLATE", "AUDIO", "ROUND", "MOUNT"),
            currentGuess = "",
            guessesUsed = 6,
            solved = false,
            outcome = GameOutcome.Lost,
            hintUsed = false,
        )
        val restored = lost.toSaved().toEngineState(puzzle())
        assertEquals(GameOutcome.Lost, restored.outcome)
        assertFalse(restored.solved)
        assertEquals(0, restored.stars) // a loss breaks all (D34)
    }

    @Test
    fun `a corrupt payload degrades gracefully instead of crashing`() {
        val corrupt = SavedWordleGameState(
            guesses = listOf("CRIM", "12345", "SLATE", "slate", "", "ZILCH", "AUDIO", "ROUND", "MOUNT", "STORM"),
            currentGuess = " gl ",
            guessesUsed = 99, // out of range
            solved = false,
            outcome = SavedOutcome.Ongoing,
            hintUsed = false,
        )
        val restored = corrupt.toEngineState(puzzle())
        // Only well-formed five-letter A-Z guesses, distinct, capped at six rows.
        assertEquals(
            listOf("SLATE", "ZILCH", "AUDIO", "ROUND", "MOUNT", "STORM"),
            restored.guesses,
        )
        assertEquals("GL", restored.currentGuess)
        assertEquals(6, restored.guessesUsed) // clamped
    }

    // ------------------------------------------------------------------
    // Repository save/load against a REAL Room database (criterion 10)
    // ------------------------------------------------------------------

    @Test
    fun `save and load round-trip through the real database`() = runBlocking {
        val state = midGame()
        repository.saveWordleGame(date, state, elapsedMs = 123_456)

        val loaded = repository.loadWordleGame(date)
        assertNotNull(loaded)
        assertEquals(listOf("CRIMP", "CHASE"), loaded!!.guesses)
        assertEquals("SL", loaded.currentGuess)
        assertEquals(2, loaded.guessesUsed)
        assertTrue(loaded.hintUsed)
        assertEquals(123_456L, loaded.elapsedMs)
        assertFalse(loaded.resultSubmitted)

        // The row is keyed by the Melbourne date and stamped by the clock.
        val row = db.wordleGameStateDao().getByDate(date)
        assertNotNull(row)
        assertEquals(clock.now().toEpochMilli(), row!!.savedAt)
        // The stored payload is the codec's JSON — it decodes back verbatim.
        assertEquals(
            loaded,
            WordGamesJson.json.decodeFromString(SavedWordleGameState.serializer(), row.stateJson),
        )
    }

    @Test
    fun `a second save overwrites the row and keeps the submitted flag`() = runBlocking {
        repository.saveWordleGame(date, midGame(), elapsedMs = 1_000)

        // Mark the row submitted through the real DAO (real JSON round-trip).
        val row = db.wordleGameStateDao().getByDate(date)!!
        val payload = WordGamesJson.json.decodeFromString(
            SavedWordleGameState.serializer(),
            row.stateJson,
        )
        db.wordleGameStateDao().upsert(
            row.copy(
                stateJson = WordGamesJson.json.encodeToString(
                    SavedWordleGameState.serializer(),
                    payload.copy(resultSubmitted = true),
                ),
            ),
        )

        // Save again (progress after the flag was set): the flag must survive,
        // mirroring the Connections saveGame pattern.
        repository.saveWordleGame(date, midGame().copy(guessesUsed = 3), elapsedMs = 2_000)
        val loaded = repository.loadWordleGame(date)
        assertNotNull(loaded)
        assertTrue(loaded!!.resultSubmitted)
        assertEquals(3, loaded.guessesUsed) // the new snapshot replaced the old
        assertEquals(2_000L, loaded.elapsedMs)
    }

    @Test
    fun `a corrupt stored payload loads as null`() = runBlocking {
        db.wordleGameStateDao().upsert(
            WordleGameStateEntity(date = date, stateJson = "{not json", savedAt = 0),
        )
        assertNull(repository.loadWordleGame(date))
    }

    @Test
    fun `no saved row loads as null`() = runBlocking {
        assertNull(repository.loadWordleGame(date))
        assertEquals(0, db.wordleGameStateDao().count())
    }

    // ------------------------------------------------------------------
    // W4 puzzle identity fingerprint (restore validation — mirrors
    // GameStateCodecTest / SavedGameState.matchesPuzzle). Real codec, no mocks.
    // ------------------------------------------------------------------

    @Test
    fun `toSaved writes the puzzle identity the restore validation reads`() {
        val saved = midGame().toSaved()
        assertEquals("ZILCH", saved.solution)
        assertEquals(2383, saved.sourceId)
        assertEquals(2001, saved.puzzleNumber)
    }

    @Test
    fun `matchesPuzzle is true for the same puzzle`() {
        assertTrue(midGame().toSaved().matchesPuzzle(puzzle()))
    }

    @Test
    fun `a solution edit for the same date invalidates the saved row`() {
        // The server replaces the puzzle (source correction/rescue, scraper re-run):
        // a different word → the saved state references a board that no longer
        // exists → fresh game.
        val saved = midGame().toSaved()
        assertFalse(saved.matchesPuzzle(puzzle(solution = "CRANE")))
    }

    @Test
    fun `an sourceId mismatch when both are present invalidates the saved row`() {
        val saved = midGame().toSaved()
        assertFalse(saved.matchesPuzzle(puzzle().copy(sourceId = 4242)))
    }

    @Test
    fun `a puzzleNumber mismatch when both are real invalidates the saved row`() {
        val saved = midGame().toSaved()
        assertFalse(saved.matchesPuzzle(puzzle().copy(puzzleNumber = 3002)))
    }

    @Test
    fun `a pre-change row without identity is unverifiable — fresh game`() {
        // Exactly the payload shape SavedWordleGameState had before the W4
        // identity change: no solution/sourceId/puzzleNumber fields.
        val preChange = SavedWordleGameState(
            guesses = listOf("CRIMP"),
            currentGuess = "",
            guessesUsed = 1,
            solved = false,
            outcome = SavedOutcome.Ongoing,
            stars = 4,
            hintUsed = false,
        )
        // The real codec decodes it with all three identity fields null.
        assertNull(preChange.solution)
        assertNull(preChange.sourceId)
        assertNull(preChange.puzzleNumber)
        // Unverifiable identity → mismatch → the game starts fresh.
        assertFalse(preChange.matchesPuzzle(puzzle()))
    }

    @Test
    fun `sourceId-null puzzles fall back to the solution fingerprint`() {
        val noId = puzzle().copy(sourceId = null)
        val saved = midGame().toSaved() // saved sourceId = 2383, puzzleNumber = 2001
        // The served puzzle carries no sourceId → the id check is skipped and the
        // solution decides: same word → restore.
        assertTrue(saved.matchesPuzzle(noId))
        // A different word → fresh game (the solution is the fingerprint).
        assertFalse(saved.matchesPuzzle(noId.copy(solution = "CRANE")))
    }

    @Test
    fun `a row saved with the pre-rename id key still restores — the tolerant codec ignores it`() {
        // A saved row written by the OLD app carried the puzzle id under the
        // pre-rename wire key. The payload field is renamed, and the tolerant
        // Json config (ignoreUnknownKeys) is the mechanism — no legacy alias
        // is kept: the old key is an unknown key on decode, so it is ignored
        // and the id field stays null. The solution fingerprint (always
        // written by toSaved) then decides the restore.
        val oldRow = WordGamesJson.json.decodeFromString(
            SavedWordleGameState.serializer(),
            """{"guesses":["CRIMP"],"guessesUsed":1,"solution":"ZILCH","nytId":2383,"puzzleNumber":2001}""",
        )
        assertNull(oldRow.sourceId) // the old key was ignored, not mapped
        assertEquals("ZILCH", oldRow.solution)
        // Fingerprint fallback: the served puzzle carries the same solution →
        // the saved game restores even though its old id key is gone.
        assertTrue(oldRow.matchesPuzzle(puzzle()))
        // A different word → fresh game (the solution is the fingerprint).
        assertFalse(oldRow.matchesPuzzle(puzzle(solution = "CRANE")))
    }

    @Test
    fun `a payload that omits puzzleNumber does not over-invalidate`() {
        // puzzleNumber defaults to 0 ("omitted"); a saved row with a real number
        // must NOT be invalidated merely because the served payload omits it —
        // the solution decides (mirrors the null-sourceId fallback).
        val saved = midGame().toSaved() // saved puzzleNumber = 2001
        assertTrue(saved.matchesPuzzle(puzzle().copy(puzzleNumber = 0)))
    }
}