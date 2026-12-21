package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardEntryResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardResponse
import io.github.jamesgallagher.wordgames.domain.AppClock
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.domain.WordlePuzzle
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.GuessValidator
import io.github.jamesgallagher.wordgames.domain.game.WordleGame
import io.github.jamesgallagher.wordgames.domain.game.WordleSubmitResult
import io.github.jamesgallagher.wordgames.domain.game.wordleFeedback
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** D35: the day roll and the leaderboard calls, over real Room and the fake HTTP seam. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LeaderboardRepositoryTest {

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private var savedRollHour: Int? = null

    @Before
    fun setUp() {
        db = WordGamesDatabase.inMemory(ApplicationProvider.getApplicationContext())
        api = FakeWordGamesApi()
    }

    @After
    fun tearDown() = db.close()

    private fun repo(clock: AppClock, rollHour: Int = 3) = WordGamesRepository(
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
        dayRollHour = { rollHour },
        saveDayRollHour = { savedRollHour = it },
    )

    @Test
    fun `between midnight and the scrape hour today is still yesterday`() = runBlocking {
        // 2026-12-10 01:30 AEDT.
        val clock = FixedAppClock(Instant.parse("2026-12-09T14:30:00Z"))
        assertEquals("2026-12-09", repo(clock).today())
        assertEquals("2026-12-10", repo(clock, rollHour = 0).today())
    }

    @Test
    fun `the registry's roll hour is remembered`() = runBlocking {
        api.gamesResponse = TestFixtures.games().copy(dayRollHour = 5)
        repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))).loadGames()
        assertEquals(5, savedRollHour)
    }

    @Test
    fun `leaderboard maps entries and asks about this player`() = runBlocking {
        api.leaderboardResponse = LeaderboardResponse(
            date = "2026-12-09",
            entries = listOf(
                LeaderboardEntryResponse(rank = 1, name = "Alex", stars = 5, solved = true, seconds = 300, isYou = true),
                LeaderboardEntryResponse(rank = 2, name = "Sam", stars = 0, solved = false, seconds = 90),
            ),
        )
        val result = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))).loadLeaderboard("player-alex-0001")
        val board = (result as LeaderboardLoad.Loaded).board
        assertEquals(listOf("Alex", "Sam"), board.entries.map { it.name })
        assertTrue(board.entries[0].isYou)
        assertEquals(listOf<String?>("player-alex-0001"), api.leaderboardPlayers)
    }

    @Test
    fun `the sudoku board entries carry their difficulty and other boards do not`() = runBlocking {
        // S2 server: the Sudoku board tags each entry with the difficulty it
        // was played on; every other game's rows carry no difficulty (A4).
        api.leaderboardResponse = LeaderboardResponse(
            date = "2026-12-09",
            entries = listOf(
                LeaderboardEntryResponse(
                    rank = 1, name = "Alex", stars = 4, solved = true, seconds = 300,
                    difficulty = "hard", isYou = true,
                ),
                LeaderboardEntryResponse(rank = 2, name = "Sam", stars = 5, solved = true, seconds = 200),
            ),
        )
        val result = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
            .loadLeaderboard("player-alex-0001", GAME_KEY_SUDOKU)
        val board = (result as LeaderboardLoad.Loaded).board
        assertEquals("hard", board.entries[0].difficulty)
        assertNull(board.entries[1].difficulty)
        // The read itself is game-keyed (D40): the sudoku board is asked for.
        assertEquals(listOf<String?>("sudoku"), api.leaderboardGames)
    }

    @Test
    fun `leaderboard offline is a failure, not a crash`() = runBlocking {
        api.leaderboardFailure = FakeWordGamesApi.offline()
        val result = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))).loadLeaderboard(null)
        assertTrue(result is LeaderboardLoad.Failed)
    }

    // ------------------------------------------------------------------
    // W2: the game-keyed leaderboard (D35 board per game)
    // ------------------------------------------------------------------

    @Test
    fun `the wordle board read passes the game key`() = runBlocking {
        api.leaderboardResponse = LeaderboardResponse(date = "2026-12-09")
        repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
            .loadLeaderboard("player-alex-0001", GAME_KEY_WORDLE)
        // The player is still asked about, and now so is the game key.
        assertEquals(listOf<String?>("player-alex-0001"), api.leaderboardPlayers)
        assertEquals(listOf<String?>("wordle"), api.leaderboardGames)
    }

    @Test
    fun `the connections board read leaves the game absent so the server defaults`() = runBlocking {
        api.leaderboardResponse = LeaderboardResponse(date = "2026-12-09")
        // No game argument → the default (null) → the server's connections board.
        repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
            .loadLeaderboard("player-alex-0001")
        assertEquals(listOf<String?>(null), api.leaderboardGames)
    }

    @Test
    fun `a wordle result with no saved game sends nothing`() = runBlocking {
        // W3 filled the dormant seam: submitResultIfNeeded now derives the
        // Wordle result from the saved row in wordle_game_states. With no
        // saved game for the date there is still nothing to send — the
        // no-row case is unchanged.
        val result = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
            .submitResultIfNeeded(
                "2026-12-09",
                PlayerIdentity("player-alex-0001", "Alex"),
                GAME_KEY_WORDLE,
            )
        assertNull(result)
        assertTrue(api.submissions.isEmpty())
    }

    // ------------------------------------------------------------------
    // W3: the Wordle leaderboard submit seam — end-to-end over real Room,
    // the real codec and the fake HTTP boundary (card criterion 12).
    // ------------------------------------------------------------------

    /** The day's puzzle, mirroring `fixtures/wordle-2026-12-09.json`. */
    private fun wordlePuzzle() = WordlePuzzle(
        date = "2026-12-09",
        puzzleNumber = 2001,
        editor = "Sam",
        solution = "ZILCH",
        sourceId = 2383,
    )

    private fun wordleGame(words: Set<String> = setOf("crimp", "chase", "slate", "audio", "round", "mount", "zilch")) =
        WordleGame(wordlePuzzle(), GuessValidator(words, "ZILCH"))

    private fun typeWord(game: WordleGame, word: String) {
        word.forEach { game.typeLetter(it) }
    }

    @Test
    fun `a finished wordle win is submitted with the wordle game key`() = runBlocking {
        // Play a real finished game through the real engine, save it through
        // the real repository, then submit: the request must carry
        // game:"wordle" and the derived stars/solved/seconds.
        val game = wordleGame()
        typeWord(game, "CRIMP")
        assertEquals(WordleSubmitResult.Wrong(wordleFeedback("CRIMP", "ZILCH")), game.submit())
        typeWord(game, "ZILCH")
        game.submit()
        assertEquals(GameOutcome.Won, game.state.outcome)

        val repo = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
        repo.saveWordleGame("2026-12-09", game.state, elapsedMs = 90_000)

        val player = PlayerIdentity("player-alex-0001", "Alex")
        val result = repo.submitResultIfNeeded("2026-12-09", player, GAME_KEY_WORDLE)
        assertTrue(result is LeaderboardLoad.Loaded)

        val (sentDate, request) = api.submissions.single()
        assertEquals("2026-12-09", sentDate)
        assertEquals("wordle", request.game) // the W2 plumbing, now live
        assertEquals("player-alex-0001", request.playerId)
        assertEquals("Alex", request.name)
        assertEquals(5, request.stars) // solved on row 2 (D50)
        assertTrue(request.solved)
        assertEquals(90, request.seconds) // elapsedMs 90_000 → 90 s

        // markSubmitted semantics: the row is flagged and a second call sends
        // nothing more.
        assertTrue(repo.loadWordleGame("2026-12-09")!!.resultSubmitted)
        assertNull(repo.submitResultIfNeeded("2026-12-09", player, GAME_KEY_WORDLE))
        assertEquals(1, api.submissions.size)
    }

    @Test
    fun `a wordle win on the sixth guess submits one star`() = runBlocking {
        // The defect case: five wrong guesses, then the solution on the sixth.
        // Before the fix the star rule floored this to 0, which the leaderboard
        // server rejects for a solved game (it requires 1–5 stars, answering
        // 422), so the win was marked submitted and silently vanished from the
        // board. It must submit stars = 1, solved = true.
        val game = wordleGame()
        listOf("CRIMP", "CHASE", "SLATE", "AUDIO", "ROUND").forEach {
            typeWord(game, it)
            game.submit()
        }
        typeWord(game, "ZILCH")
        game.submit()
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(5, game.state.wrongGuesses) // the winning guess is not wrong

        val repo = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
        repo.saveWordleGame("2026-12-09", game.state, elapsedMs = 60_000)
        val result = repo.submitResultIfNeeded(
            "2026-12-09",
            PlayerIdentity("player-alex-0001", "Alex"),
            GAME_KEY_WORDLE,
        )
        assertTrue(result is LeaderboardLoad.Loaded)
        val request = api.submissions.single().second
        assertEquals("wordle", request.game)
        assertEquals(1, request.stars) // a late win keeps at least one star (D34)
        assertTrue(request.solved)
        assertEquals(60, request.seconds)
    }

    @Test
    fun `a wordle loss is sent with no stars`() = runBlocking {
        val game = wordleGame()
        listOf("CRIMP", "CHASE", "SLATE", "AUDIO", "ROUND", "MOUNT").forEach {
            typeWord(game, it)
            game.submit()
        }
        assertEquals(GameOutcome.Lost, game.state.outcome)

        val repo = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
        repo.saveWordleGame("2026-12-09", game.state, elapsedMs = 45_600)
        val result = repo.submitResultIfNeeded(
            "2026-12-09",
            PlayerIdentity("player-alex-0001", "Alex"),
            GAME_KEY_WORDLE,
        )
        assertTrue(result is LeaderboardLoad.Loaded)
        val request = api.submissions.single().second
        assertEquals("wordle", request.game)
        assertEquals(0, request.stars) // a loss breaks all (D34)
        assertFalse(request.solved)
        assertEquals(45, request.seconds)
    }

    @Test
    fun `an in-progress wordle game sends nothing`() = runBlocking {
        val game = wordleGame()
        typeWord(game, "CRIMP")
        game.submit()
        assertEquals(GameOutcome.Ongoing, game.state.outcome)

        val repo = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
        repo.saveWordleGame("2026-12-09", game.state, elapsedMs = 10_000)
        val result = repo.submitResultIfNeeded(
            "2026-12-09",
            PlayerIdentity("player-alex-0001", "Alex"),
            GAME_KEY_WORDLE,
        )
        assertNull(result)
        assertTrue(api.submissions.isEmpty())
    }

    @Test
    fun `a wordle result that could not be sent is retried`() = runBlocking {
        val game = wordleGame()
        typeWord(game, "ZILCH")
        game.submit()
        val repo = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
        repo.saveWordleGame("2026-12-09", game.state, elapsedMs = 30_000)

        val player = PlayerIdentity("player-alex-0001", "Alex")
        api.submitFailure = FakeWordGamesApi.offline()
        val failed = repo.submitResultIfNeeded("2026-12-09", player, GAME_KEY_WORDLE)
        assertTrue(failed is LeaderboardLoad.Failed)
        assertTrue(api.submissions.isEmpty())
        // Offline is retried next time: the row is NOT marked submitted.
        assertFalse(repo.loadWordleGame("2026-12-09")!!.resultSubmitted)

        api.submitFailure = null
        val retried = repo.submitResultIfNeeded("2026-12-09", player, GAME_KEY_WORDLE)
        assertTrue(retried is LeaderboardLoad.Loaded)
        val request = api.submissions.single().second
        assertEquals("wordle", request.game)
        assertEquals(5, request.stars) // won on the first guess, no hint
        assertTrue(repo.loadWordleGame("2026-12-09")!!.resultSubmitted)
    }

    @Test
    fun `a closed wordle day is not retried`() = runBlocking {
        val game = wordleGame()
        typeWord(game, "ZILCH")
        game.submit()
        val repo = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
        repo.saveWordleGame("2026-12-09", game.state, elapsedMs = 30_000)

        // 409 (the day rolled over) can never succeed: marked sent, not retried.
        api.submitFailure = FakeWordGamesApi.httpError(409)
        val result = repo.submitResultIfNeeded(
            "2026-12-09",
            PlayerIdentity("player-alex-0001", "Alex"),
            GAME_KEY_WORDLE,
        )
        assertTrue(result is LeaderboardLoad.Failed)
        assertTrue(repo.loadWordleGame("2026-12-09")!!.resultSubmitted)
        assertNull(repo.submitResultIfNeeded("2026-12-09", PlayerIdentity("player-alex-0001", "Alex"), GAME_KEY_WORDLE))
        assertTrue(api.submissions.isEmpty())
    }
}
