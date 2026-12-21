package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.StrandsGameStateEntity
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.game.ActiveHint
import io.github.jamesgallagher.wordgames.domain.game.Cell
import io.github.jamesgallagher.wordgames.domain.game.EarnedHintResult
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.StrandsEvent
import io.github.jamesgallagher.wordgames.domain.game.StrandsFeedback
import io.github.jamesgallagher.wordgames.domain.game.StrandsGame
import io.github.jamesgallagher.wordgames.domain.game.StrandsGameState
import io.github.jamesgallagher.wordgames.domain.game.StrandsPuzzle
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
 * Strands state codec + persistence tests (T2 / D30): the payload round-trips
 * through the real JSON codec, save/load runs against a **real in-memory Room
 * database** through the real repository, and the full save → restore →
 * [StrandsGame.restore] loop is exercised with the real engine (AGENTS.md D26:
 * SQLite, codecs and the engine run for real — only the HTTP boundary and the
 * clock are fakes). Mirrors [WordleGameStateCodecTest]'s setup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StrandsGameStateCodecTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" = 2026-12-09.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val date = "2026-12-09"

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

    /** The fixture board mapped through the real DTO → domain mapping. */
    private fun puzzle(): StrandsPuzzle = TestFixtures.strands().toDomain()

    /** A mid-game state: two answers found, bonus words banked, one hint level shown. */
    private fun midGame() = StrandsGameState(
        puzzle = puzzle(),
        found = listOf("STORM", "CLOUDS"),
        bonusWords = listOf("ADDER", "ADDLE"),
        hint = ActiveHint("PUDDLE", ordered = false),
        hintsUsed = 1,
        bulbUsed = true,
        events = listOf(StrandsEvent.Theme, StrandsEvent.Theme, StrandsEvent.Hint),
    )

    /** Tap every cell of an answer, then tap the last one again to submit. */
    private fun StrandsGame.find(word: String) {
        trace(state.puzzle.answers.first { it.word == word }.cells)
    }

    /**
     * Trace an explicit cell path and submit it (tap the last cell again).
     * Bonus words have no served cell paths, so the test traces them off the
     * fixture board directly.
     */
    private fun StrandsGame.trace(cells: List<Cell>) {
        cells.forEach { tap(it) }
        tap(cells.last())
    }

    // ------------------------------------------------------------------
    // Codec round-trip (found answers, bonus words, active hint,
    // hints used, bulbUsed, gaveUp - plus the event log, losslessly)
    // ------------------------------------------------------------------

    @Test
    fun `engine state round-trips through the persisted payload`() {
        val state = midGame()
        val saved = state.toSaved()

        assertEquals(listOf("STORM", "CLOUDS"), saved.found)
        assertEquals(listOf("ADDER", "ADDLE"), saved.bonusWords)
        assertEquals("PUDDLE", saved.hintWord)
        assertFalse(saved.hintOrdered)
        assertEquals(1, saved.hintsUsed)
        assertTrue(saved.bulbUsed)
        assertFalse(saved.gaveUp)
        assertEquals(listOf("Theme", "Theme", "Hint"), saved.events)
        // elapsedMs/resultSubmitted are repository-level, not engine state.
        assertEquals(0L, saved.elapsedMs)
        assertFalse(saved.resultSubmitted)

        val restored = saved.toEngineState(puzzle())
        assertEquals(state.puzzle, restored.puzzle)
        assertEquals(state.found, restored.found)
        assertEquals(state.bonusWords, restored.bonusWords)
        assertEquals(state.hint, restored.hint)
        assertEquals(state.hintsUsed, restored.hintsUsed)
        assertEquals(state.bulbUsed, restored.bulbUsed)
        assertEquals(state.gaveUp, restored.gaveUp)
        assertEquals(state.events, restored.events)
        // Transient state is never persisted: path and feedback stay empty.
        assertTrue(restored.path.isEmpty())
        assertNull(restored.lastSubmission)
        // Outcome and stars are derived by the engine, not stored: 2 of 7
        // answers found, bulb used → 4 stars, still ongoing.
        assertEquals(GameOutcome.Ongoing, restored.outcome)
        assertEquals(4, restored.stars)
    }

    @Test
    fun `an ordered hint survives the round-trip`() {
        val state = midGame().copy(hint = ActiveHint("PUDDLE", ordered = true), hintsUsed = 2)
        val restored = state.toSaved().toEngineState(puzzle())
        assertEquals(ActiveHint("PUDDLE", ordered = true), restored.hint)
        assertEquals(2, restored.hintsUsed)
    }

    @Test
    fun `a won state restores with its derived outcome and stars`() {
        val won = midGame().copy(
            found = puzzle().answers.map { it.word },
            hint = null,
            events = puzzle().answers.map {
                if (it.word == puzzle().crossing.word) StrandsEvent.Crossing else StrandsEvent.Theme
            },
        )
        val restored = won.toSaved().toEngineState(puzzle())
        assertEquals(GameOutcome.Won, restored.outcome)
        // Bulb used during play → 4 stars (a solved game keeps at least 1).
        assertEquals(4, restored.stars)
        // STORM (a theme word) was found first, not the crossing word.
        assertFalse(restored.crossingFirst)
    }

    @Test
    fun `a gave-up state restores lost with zero stars`() {
        val gaveUp = midGame().copy(gaveUp = true, hint = null)
        val restored = gaveUp.toSaved().toEngineState(puzzle())
        assertEquals(GameOutcome.Lost, restored.outcome)
        assertEquals(0, restored.stars) // a loss breaks all (D34/D42)
    }

    @Test
    fun `a corrupt payload degrades gracefully instead of crashing`() {
        val corrupt = SavedStrandsGameState(
            found = listOf("STORM", "NOTAN ANSWER", "STORM", "CLOUDS"),
            bonusWords = listOf("ADDER", "ZZZZZZ", "ADDER", "STORM"),
            hintWord = "NOTAN ANSWER",
            hintOrdered = true,
            hintsUsed = -3, // out of range
            bulbUsed = false,
            gaveUp = false,
            events = listOf("Theme", "BOGUS", "Hint"),
        )
        val restored = corrupt.toEngineState(puzzle())
        // Only answers on this board, distinct, in order.
        assertEquals(listOf("STORM", "CLOUDS"), restored.found)
        // Bonus words: on the board's valid list, never an answer, each once.
        assertEquals(listOf("ADDER"), restored.bonusWords)
        // A hint naming no answer is cleared.
        assertNull(restored.hint)
        assertEquals(0, restored.hintsUsed) // clamped to non-negative
        // Unknown event names are dropped; known ones survive in order.
        assertEquals(listOf(StrandsEvent.Theme, StrandsEvent.Hint), restored.events)
    }

    // ------------------------------------------------------------------
    // Repository save/load against a REAL Room database
    // ------------------------------------------------------------------

    @Test
    fun `save and load round-trip through the real database`() = runBlocking {
        val state = midGame()
        repository.saveStrandsGame(date, state, elapsedMs = 123_456)

        val loaded = repository.loadStrandsGame(date)
        assertNotNull(loaded)
        assertEquals(listOf("STORM", "CLOUDS"), loaded!!.found)
        assertEquals(listOf("ADDER", "ADDLE"), loaded.bonusWords)
        assertEquals("PUDDLE", loaded.hintWord)
        assertFalse(loaded.hintOrdered)
        assertEquals(1, loaded.hintsUsed)
        assertTrue(loaded.bulbUsed)
        assertEquals(123_456L, loaded.elapsedMs)
        assertFalse(loaded.resultSubmitted)

        // The row is keyed by the Melbourne date and stamped by the clock.
        val row = db.strandsGameStateDao().getByDate(date)
        assertNotNull(row)
        assertEquals(clock.now().toEpochMilli(), row!!.savedAt)
        // The stored payload is the codec's JSON — it decodes back verbatim.
        assertEquals(
            loaded,
            WordGamesJson.json.decodeFromString(SavedStrandsGameState.serializer(), row.stateJson),
        )
    }

    @Test
    fun `a second save overwrites the row and keeps the submitted flag`() = runBlocking {
        repository.saveStrandsGame(date, midGame(), elapsedMs = 1_000)

        // Mark the row submitted through the real DAO (real JSON round-trip).
        val row = db.strandsGameStateDao().getByDate(date)!!
        val payload = WordGamesJson.json.decodeFromString(
            SavedStrandsGameState.serializer(),
            row.stateJson,
        )
        db.strandsGameStateDao().upsert(
            row.copy(
                stateJson = WordGamesJson.json.encodeToString(
                    SavedStrandsGameState.serializer(),
                    payload.copy(resultSubmitted = true),
                ),
            ),
        )

        // Save again (progress after the flag was set): the flag must survive,
        // mirroring the Connections/Wordle saveGame pattern.
        repository.saveStrandsGame(date, midGame().copy(found = listOf("STORM")), elapsedMs = 2_000)
        val loaded = repository.loadStrandsGame(date)
        assertNotNull(loaded)
        assertTrue(loaded!!.resultSubmitted)
        assertEquals(listOf("STORM"), loaded.found) // the new snapshot replaced the old
        assertEquals(2_000L, loaded.elapsedMs)
    }

    @Test
    fun `a corrupt stored payload loads as null`() = runBlocking {
        db.strandsGameStateDao().upsert(
            StrandsGameStateEntity(date = date, stateJson = "{not json", savedAt = 0),
        )
        assertNull(repository.loadStrandsGame(date))
    }

    @Test
    fun `no saved row loads as null`() = runBlocking {
        assertNull(repository.loadStrandsGame(date))
        assertEquals(0, db.strandsGameStateDao().count())
    }

    // ------------------------------------------------------------------
    // Puzzle identity fingerprint (restore validation — mirrors
    // SavedGameState.matchesPuzzle / SavedWordleGameState.matchesPuzzle).
    // ------------------------------------------------------------------

    @Test
    fun `toSaved writes the puzzle identity the restore validation reads`() {
        val saved = midGame().toSaved()
        assertEquals(1, saved.number)
        assertNotNull(saved.boardChecksum)
    }

    @Test
    fun `matchesPuzzle is true for the same puzzle`() {
        assertTrue(midGame().toSaved().matchesPuzzle(puzzle()))
    }

    @Test
    fun `a regenerated board for the same date invalidates the saved row`() {
        // The server regenerates an unserved day (admin regenerate / generator
        // bump): different letters → the saved state references a board that no
        // longer exists → fresh game.
        val saved = midGame().toSaved()
        assertFalse(saved.matchesPuzzle(puzzle().copy(rows = puzzle().rows.map { "AAAAAA" })))
    }

    @Test
    fun `a theme-order change invalidates the saved row`() {
        // The themes order IS the earned-hint order (plan §2.3): a board
        // re-served in a different order is a different game experience.
        val saved = midGame().toSaved()
        val reordered = puzzle().copy(themes = puzzle().themes.reversed())
        assertFalse(saved.matchesPuzzle(reordered))
    }

    @Test
    fun `a number mismatch when both are real invalidates the saved row`() {
        val saved = midGame().toSaved()
        assertFalse(saved.matchesPuzzle(puzzle().copy(number = 42)))
    }

    @Test
    fun `a payload that omits number does not over-invalidate`() {
        // number defaults to 0 ("omitted"); a saved row with a real number must
        // NOT be invalidated merely because the served payload omits it — the
        // structure fingerprint decides (mirrors the Wordle puzzleNumber rule).
        val saved = midGame().toSaved()
        assertTrue(saved.matchesPuzzle(puzzle().copy(number = 0)))
    }

    @Test
    fun `a row without identity is unverifiable — fresh game`() {
        // Exactly the payload shape with no identity fields written: a row that
        // cannot be verified against the served board must never restore.
        val noIdentity = SavedStrandsGameState(found = listOf("STORM"))
        assertNull(noIdentity.boardChecksum)
        assertNull(noIdentity.number)
        assertFalse(noIdentity.matchesPuzzle(puzzle()))
    }

    // ------------------------------------------------------------------
    // The full D30 loop: play → save → reload → validate → restore → keep
    // playing (wired to the engine's restore() — a restored game must be
    // live, not a museum piece).
    // ------------------------------------------------------------------

    @Test
    fun `a saved game restores into a fresh engine through the real loop`() = runBlocking {
        // 1. Play: find two answers through the real engine, then bank three
        //    bonus words (the fixture board's non-theme words — bonus words
        //    have no served cell paths, so they are traced straight off the
        //    board) and spend one earned hint. The saved state therefore
        //    carries a live hint, which the restored game must be able to act
        //    on (plan §2.1: three non-theme words per earned hint).
        val game = StrandsGame(puzzle())
        game.find("STORM")
        game.find("CLOUDS")
        game.trace(listOf(Cell(3, 0), Cell(4, 1), Cell(5, 1), Cell(6, 0), Cell(7, 0))) // ADDER
        game.trace(listOf(Cell(3, 0), Cell(4, 1), Cell(5, 1), Cell(5, 2), Cell(5, 3))) // ADDLE
        game.trace(listOf(Cell(3, 0), Cell(4, 1), Cell(5, 1), Cell(6, 2))) // ADDU
        assertEquals(listOf("ADDER", "ADDLE", "ADDU"), game.state.bonusWords)
        assertEquals(EarnedHintResult.Circled, game.useEarnedHint())
        assertEquals(ActiveHint("PUDDLE", ordered = false), game.state.hint)
        val played = game.state

        // 2. Save through the repository (real Room, real codec).
        repository.saveStrandsGame(date, played, elapsedMs = 60_000)

        // 3. Reopen the app: the puzzle is re-fetched (cache hit here), the
        //    saved row is loaded and validated against the served board.
        val reloadedPuzzle = (repository.loadTodayStrandsPuzzle() as StrandsPuzzleLoad.Found).puzzle
        val saved = repository.loadStrandsGame(date)
        assertNotNull(saved)
        assertTrue(saved!!.matchesPuzzle(reloadedPuzzle))

        // 4. Restore into a fresh engine.
        val restoredGame = StrandsGame(reloadedPuzzle)
        restoredGame.restore(saved.toEngineState(reloadedPuzzle))

        // 5. The engine state equals the played state (minus the transient
        //    path/feedback the engine clears on restore).
        val expected = played.copy(path = emptyList(), lastSubmission = null)
        assertEquals(expected, restoredGame.state)
        assertEquals(GameOutcome.Ongoing, restoredGame.state.outcome)
        assertEquals(listOf("STORM", "CLOUDS"), restoredGame.state.found)

        // 6. The restored engine is live: trace the hinted word through it
        //    (mirrors the Connections restore-loop precedent — the restored
        //    game keeps playing). The found list grows and the active hint
        //    clears with the word it named.
        restoredGame.find("PUDDLE")
        assertEquals(StrandsFeedback.Theme, restoredGame.state.lastSubmission?.feedback)
        assertEquals(listOf("STORM", "CLOUDS", "PUDDLE"), restoredGame.state.found)
        assertNull(restoredGame.state.hint)
        assertEquals(GameOutcome.Ongoing, restoredGame.state.outcome)
    }
}
