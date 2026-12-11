package io.github.jamesgallagher.wordgames.ui.menu

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.remote.dto.GamesResponse
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Menu ViewModel against the real repository + real Room + fake HTTP boundary
 * (AGENTS.md D26: ViewModels and the repository are never mocked).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class GameMenuViewModelTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = WordGamesDatabase.inMemory(ApplicationProvider.getApplicationContext())
        api = FakeWordGamesApi().apply { gamesResponse = TestFixtures.games() }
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
            FileArtworkCache(ApplicationProvider.getApplicationContext<Application>().filesDir),
            clock,
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        db.close()
    }

    /**
     * Waits until the initial load (or a refresh) settles, whatever thread
     * Room's executor resumes the coroutine on.
     */
    private fun GameMenuViewModel.awaitSettled(): GameMenuUiState {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while ((state.value.loading || state.value.refreshing) && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (state.value.loading || state.value.refreshing) {
                Thread.sleep(2)
            }
        }
        check(!state.value.loading && !state.value.refreshing) {
            "ViewModel did not settle within 10s"
        }
        return state.value
    }

    @Test
    fun `success renders the server list — three games prove the server-driven registry`() {
        val vm = GameMenuViewModel(repository)
        val state = vm.awaitSettled()
        assertFalse(state.loading)
        assertNull(state.errorMessage)
        assertFalse(state.fromCache)
        // Whatever list the server returns is what the menu renders (D13):
        // connections, wordle (unavailable) and the unknown key "strands".
        assertEquals(
            listOf("connections", "wordle", "strands"),
            state.games.map { it.key },
        )
    }

    @Test
    fun `unavailable games are flagged for the disabled row`() {
        val vm = GameMenuViewModel(repository)
        val state = vm.awaitSettled()
        // GameMenuScreen renders available=false rows as disabled "coming soon".
        assertFalse(state.games.first { it.key == "wordle" }.available)
        assertTrue(state.games.first { it.key == "connections" }.available)
        assertTrue(state.games.first { it.key == "strands" }.available)
    }

    @Test
    fun `error state and retry recover`() {
        api.gamesFailure = FakeWordGamesApi.offline()
        val vm = GameMenuViewModel(repository)
        val failed = vm.awaitSettled()
        assertNotNull(failed.errorMessage)
        assertTrue(failed.games.isEmpty())
        assertFalse(failed.fromCache)

        // Retry after the server comes back.
        api.gamesFailure = null
        api.gamesResponse = TestFixtures.games()
        vm.refresh()
        val recovered = vm.awaitSettled()
        assertNull(recovered.errorMessage)
        assertFalse(recovered.refreshing)
        assertEquals(3, recovered.games.size)
    }

    @Test
    fun `offline indicator state when serving the cached registry`() = runBlocking {
        // Warm the cache through the real repository first.
        repository.loadGames()

        // Now the network drops: the menu must serve cache + flag offline.
        api.gamesFailure = FakeWordGamesApi.offline()
        val vm = GameMenuViewModel(repository)
        val state = vm.awaitSettled()

        assertTrue(state.fromCache)
        assertFalse(state.loading)
        assertNull(state.errorMessage)
        assertEquals(3, state.games.size)
    }

    // ------------------------------------------------------------------
    // Rule-6 robustness card (Part 1): unexpected non-cancellation
    // exceptions end in a terminal error state — never stranded Loading.
    // ------------------------------------------------------------------

    /**
     * Class test: a malformed registry payload makes the **real** kotlinx
     * parser throw the genuine SerializationException the production Retrofit
     * converter would raise (AGENTS.md D26 — the parser runs for real; only
     * the HTTP boundary is faked). The menu must publish its terminal error
     * state, never strand at Loading.
     */
    @Test
    fun `malformed registry payload ends in a terminal error state`() {
        api.gamesFailure = TestFixtures.malformedPayloadFailure<GamesResponse>(
            "games-malformed.json",
        )
        val vm = GameMenuViewModel(repository)
        val state = vm.awaitSettled()
        assertFalse(state.loading)
        assertNotNull(state.errorMessage)
        assertTrue(state.games.isEmpty())
    }

    @Test
    fun `refresh also ends in a terminal error on an unexpected exception`() {
        api.gamesFailure = TestFixtures.malformedPayloadFailure<GamesResponse>(
            "games-malformed.json",
        )
        val vm = GameMenuViewModel(repository)
        vm.awaitSettled() // initial load reaches the terminal error state

        vm.refresh()
        val state = vm.awaitSettled()
        assertFalse(state.refreshing)
        assertNotNull(state.errorMessage)
    }

    @Test
    fun `a generic runtime failure at the HTTP boundary also ends in a terminal error`() {
        api.gamesFailure = RuntimeException("boom")
        val vm = GameMenuViewModel(repository)
        val state = vm.awaitSettled()
        assertFalse(state.loading)
        assertEquals("boom", state.errorMessage)
    }

    /**
     * Cancellation must ALWAYS propagate: when the load coroutine is
     * cancelled at its suspension point (here: the HTTP boundary throws the
     * CancellationException a cancelled job produces), no error state is
     * published and nothing crashes — the screen simply stays Loading.
     */
    @Test
    fun `cancellation at the HTTP boundary leaves no error state and does not crash`() {
        api.gamesFailure = CancellationException("scope cancelled")
        val vm = GameMenuViewModel(repository)
        // Let the load coroutine run to completion (as cancelled).
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(50)
        val state = vm.state.value
        assertTrue(state.loading) // still Loading — no terminal error published
        assertNull(state.errorMessage)
        assertTrue(state.games.isEmpty())
    }
}
