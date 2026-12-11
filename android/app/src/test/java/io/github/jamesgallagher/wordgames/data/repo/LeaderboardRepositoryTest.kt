package io.github.jamesgallagher.wordgames.data.repo

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardEntryResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardResponse
import io.github.jamesgallagher.wordgames.domain.AppClock
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import io.github.jamesgallagher.wordgames.domain.PlayerIdentity
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
    fun `a wordle result has nothing to send until W3 lands the state codec`() = runBlocking {
        // W2: the Wordle engine-state codec belongs to W3 (it depends on the
        // engine's state shape; this card provides only the wordle_game_states
        // table + DAO). submitResultIfNeeded is game-keyed, but its Wordle
        // branch is dormant — no saved Wordle result exists to derive yet — so
        // it returns null and sends nothing. W3 wires the saved-state read into
        // that branch; the `game` key already flows into the request, so a
        // Wordle finish will carry game:"wordle" the moment the codec lands.
        val result = repo(FixedAppClock(Instant.parse("2026-12-08T23:00:00Z")))
            .submitResultIfNeeded(
                "2026-12-09",
                PlayerIdentity("player-alex-0001", "Alex"),
                GAME_KEY_WORDLE,
            )
        assertNull(result)
        assertTrue(api.submissions.isEmpty())
    }
}
