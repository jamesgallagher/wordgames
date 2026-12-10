package io.github.jamesgallagher.wordgames.ui.game

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.db.PuzzleEntity
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.domain.game.GameFeedback
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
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
 * Connections ViewModel against the real repository + real in-memory Room +
 * fake HTTP boundary + fixed clock (AGENTS.md D26: the repository, engine and
 * parsers are never mocked — only the HTTP seam and the clock are fakes).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConnectionsViewModelTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" =
    // 2026-12-09, while the UTC date is still 2026-12-08. The cache-seeding
    // tests below therefore prove the Melbourne roll-over drives the lookup.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val melbourneToday = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = WordGamesDatabase.inMemory(ApplicationProvider.getApplicationContext())
        api = FakeWordGamesApi().apply { puzzleResponse = TestFixtures.puzzle() }
        repository = WordGamesRepository(api, db.gameDao(), db.puzzleDao(), clock)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        db.close()
    }

    /**
     * Waits until the initial load (or a retry) settles, whatever thread
     * Room's executor resumes the coroutine on (B1 pattern).
     */
    private fun ConnectionsViewModel.awaitSettled(): ConnectionsUiState {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (state.value is ConnectionsUiState.Loading && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (state.value is ConnectionsUiState.Loading) {
                Thread.sleep(2)
            }
        }
        check(state.value !is ConnectionsUiState.Loading) {
            "ViewModel did not settle within 10s"
        }
        return state.value
    }

    private fun gameOf(state: ConnectionsUiState): GameUiState = when (state) {
        is ConnectionsUiState.Playing -> state.game
        is ConnectionsUiState.Ended -> state.game
        else -> error("expected a game state, got $state")
    }

    // ------------------------------------------------------------------
    // Loading: Melbourne date, offline, not-found, error
    // ------------------------------------------------------------------

    @Test
    fun `today's puzzle loads through the melbourne-date clock`() {
        val vm = ConnectionsViewModel(repository)
        val game = gameOf(vm.awaitSettled())

        assertEquals(melbourneToday, game.puzzleDate)
        assertEquals(16, game.tiles.size)
        // Initial display order: board_position order (research §2).
        assertEquals((0..15).toList(), game.tiles.map { it.position })
        assertEquals(0, game.mistakes)
        assertTrue(game.solvedBanners.isEmpty())
        assertNull(game.feedback)
        assertEquals(1, api.puzzleCalls)
    }

    @Test
    fun `offline with a cache seeded for the melbourne date is still playable`() = runBlocking {
        // Warm the cache through the real repository (keyed 2026-12-09), then
        // drop the network: the game must load and play from cache.
        repository.loadTodayPuzzle()
        api.puzzleFailure = FakeWordGamesApi.offline()

        val vm = ConnectionsViewModel(repository)
        val game = gameOf(vm.awaitSettled())
        assertEquals(melbourneToday, game.puzzleDate)
        assertEquals(16, game.tiles.size)

        // Play offline: solve the yellow category end-to-end.
        listOf(0, 10, 12, 15).forEach(vm::onTileTap)
        vm.onSubmit()
        val solved = gameOf(vm.state.value)
        assertEquals(1, solved.solvedBanners.size)
        assertEquals("GLIMPSE", solved.solvedBanners.first().title)
        assertEquals(12, solved.tiles.size) // solved tiles left the board
        assertEquals(0, solved.mistakes)
    }

    @Test
    fun `a cache seeded for the utc date is not used — the melbourne date rules`() = runBlocking {
        // 2026-12-08 is the *UTC* date at the pinned instant; the Melbourne
        // date is 2026-12-09. A lookup keyed on the wrong date must miss.
        db.puzzleDao().upsert(
            PuzzleEntity(date = "2026-12-08", rawJson = TestFixtures.puzzleRaw(), fetchedAt = 0L),
        )
        api.puzzleFailure = FakeWordGamesApi.offline()

        val vm = ConnectionsViewModel(repository)
        val state = vm.awaitSettled()
        check(state is ConnectionsUiState.Error) {
            "expected Error (cache miss for the Melbourne date), got $state"
        }
    }

    @Test
    fun `no puzzle yet is a friendly not-found state, not an error`() {
        api.puzzleFailure = FakeWordGamesApi.httpError(404)
        val vm = ConnectionsViewModel(repository)
        assertEquals(ConnectionsUiState.NoPuzzle, vm.awaitSettled())
    }

    @Test
    fun `error state and retry recover`() {
        api.puzzleFailure = FakeWordGamesApi.offline() // cold cache
        val vm = ConnectionsViewModel(repository)
        val failed = vm.awaitSettled()
        check(failed is ConnectionsUiState.Error) { "expected Error, got $failed" }

        // Retry after the server comes back.
        api.puzzleFailure = null
        vm.load()
        val recovered = vm.awaitSettled()
        assertEquals(16, gameOf(recovered).tiles.size)
    }

    // ------------------------------------------------------------------
    // Submit flows end-to-end through the ViewModel
    // ------------------------------------------------------------------

    @Test
    fun `submit flows end to end — solved banner, one away, plain miss, mistake count`() {
        val vm = ConnectionsViewModel(repository)
        vm.awaitSettled()

        // Correct submit → banner + tiles leave the board + selection clears.
        listOf(0, 10, 12, 15).forEach(vm::onTileTap)
        vm.onSubmit()
        var game = gameOf(vm.state.value)
        assertEquals(
            listOf(SolvedBanner(0, "GLIMPSE", listOf("GANDER", "LOOK", "PEEP", "GLANCE"))),
            game.solvedBanners,
        )
        assertTrue(game.selected.isEmpty())
        assertEquals(12, game.tiles.size)

        // One away: three SCUBA GEAR + one ZODIAC SYMBOLS.
        listOf(3, 6, 9, 2).forEach(vm::onTileTap)
        vm.onSubmit()
        game = gameOf(vm.state.value)
        assertEquals(GameFeedback.OneAway, game.feedback)
        assertEquals(1, game.mistakes)
        assertEquals(listOf(3, 6, 9, 2), game.selected) // kept for tweaking

        // Plain miss: tap-to-remove one SCUBA word, add a ZODIAC word → 2+2.
        vm.onTileTap(9)
        vm.onTileTap(4)
        vm.onSubmit()
        game = gameOf(vm.state.value)
        assertEquals(GameFeedback.Miss, game.feedback)
        assertEquals(2, game.mistakes)

        // Solve SCUBA GEAR → banners stack newest-first (documented order).
        vm.onDeselectAll()
        listOf(3, 6, 9, 14).forEach(vm::onTileTap)
        vm.onSubmit()
        game = gameOf(vm.state.value)
        assertEquals(listOf("SCUBA GEAR", "GLIMPSE"), game.solvedBanners.map { it.title })
        assertEquals(8, game.tiles.size)
        assertNull(game.feedback) // a correct submission clears the flash
    }

    @Test
    fun `selection is capped at four words through the view model`() {
        val vm = ConnectionsViewModel(repository)
        vm.awaitSettled()
        listOf(0, 3, 2, 1).forEach(vm::onTileTap)
        vm.onTileTap(5) // fifth word rejected by the engine
        assertEquals(4, gameOf(vm.state.value).selected.size)
    }

    @Test
    fun `shuffle permutes the display only and never affects submissions`() {
        val vm = ConnectionsViewModel(repository)
        vm.awaitSettled()
        val before = gameOf(vm.state.value).tiles.map { it.position }.toSet()

        vm.onShuffle()
        val after = gameOf(vm.state.value).tiles.map { it.position }
        // Same tiles, possibly reordered — a permutation, nothing solved/lost.
        assertEquals(before, after.toSet())
        assertEquals(after.size, after.toSet().size)

        // Logic invariance: a correct submission still solves whatever the
        // display order is.
        listOf(0, 10, 12, 15).forEach(vm::onTileTap)
        vm.onSubmit()
        val game = gameOf(vm.state.value)
        assertEquals("GLIMPSE", game.solvedBanners.first().title)
        assertEquals(12, game.tiles.size)
    }

    /**
     * Card requirement 9: the "One away…" flash clears on the next player
     * action. Shuffle is a player action and now lives in the engine, which
     * retires the flash before permuting the display order (AGENTS.md rule 6).
     */
    @Test
    fun `shuffle clears the one away feedback without changing game logic`() {
        val vm = ConnectionsViewModel(repository)
        vm.awaitSettled()

        // Three SCUBA GEAR + one ZODIAC SYMBOLS → "One away…".
        listOf(3, 6, 9, 2).forEach(vm::onTileTap)
        vm.onSubmit()
        var game = gameOf(vm.state.value)
        assertEquals(GameFeedback.OneAway, game.feedback)
        assertEquals(1, game.mistakes)
        val tilesBefore = game.tiles.map { it.position }.toSet()

        vm.onShuffle()
        game = gameOf(vm.state.value)
        // The flash is gone, and shuffling changes the display only.
        assertNull(game.feedback)
        assertEquals(tilesBefore, game.tiles.map { it.position }.toSet())
        assertEquals(tilesBefore.size, game.tiles.map { it.position }.toSet().size)
        // Shuffle is not a guess: mistakes, outcome and selection are untouched.
        assertEquals(1, game.mistakes)
        assertEquals(listOf(3, 6, 9, 2), game.selected)
        assertTrue(game.solvedBanners.isEmpty())

        // Suppression is not sticky: the next wrong submission flashes again.
        vm.onSubmit()
        game = gameOf(vm.state.value)
        assertEquals(GameFeedback.OneAway, game.feedback)
        assertEquals(2, game.mistakes)
    }

    /**
     * Cycle-2 regression (stale-feedback class, AGENTS.md rule 6): a rejected
     * fifth-tile tap used to reset the ViewModel's suppression flag and
     * republish the stale "One away…" that the shuffle had just cleared.
     */
    @Test
    fun `a rejected fifth tap after a shuffle cannot resurrect the one away flash`() {
        val vm = ConnectionsViewModel(repository)
        vm.awaitSettled()

        listOf(3, 6, 9, 2).forEach(vm::onTileTap)
        vm.onSubmit()
        assertEquals(GameFeedback.OneAway, gameOf(vm.state.value).feedback)

        vm.onShuffle()
        assertNull(gameOf(vm.state.value).feedback)

        vm.onTileTap(4) // fifth word — rejected by the engine, still an action
        val game = gameOf(vm.state.value)
        assertNull(game.feedback)
        assertEquals(listOf(3, 6, 9, 2), game.selected)

        // Not sticky: the next submission's own result flashes again.
        vm.onSubmit()
        assertEquals(GameFeedback.OneAway, gameOf(vm.state.value).feedback)
    }

    /**
     * Same class, without the shuffle step: any rejected tap must retire the
     * flash, not revive it (the engine clears feedback before every action).
     */
    @Test
    fun `a rejected fifth tap clears the flash without a shuffle`() {
        val vm = ConnectionsViewModel(repository)
        vm.awaitSettled()

        listOf(3, 6, 9, 2).forEach(vm::onTileTap)
        vm.onSubmit()
        assertEquals(GameFeedback.OneAway, gameOf(vm.state.value).feedback)

        vm.onTileTap(4) // fifth word — rejected
        val game = gameOf(vm.state.value)
        assertNull(game.feedback)
        assertEquals(listOf(3, 6, 9, 2), game.selected)
    }

    // ------------------------------------------------------------------
    // End of game → results state
    // ------------------------------------------------------------------

    @Test
    fun `solving all four wins and reveals every category in difficulty order`() {
        val vm = ConnectionsViewModel(repository)
        vm.awaitSettled()

        // Purple → blue → green → yellow: order must not matter.
        val groups = listOf(
            listOf(1, 5, 7, 11), // SILLY ___
            listOf(2, 4, 8, 13), // ZODIAC SYMBOLS
            listOf(3, 6, 9, 14), // SCUBA GEAR
            listOf(0, 10, 12, 15), // GLIMPSE
        )
        groups.forEach { positions ->
            positions.forEach(vm::onTileTap)
            vm.onSubmit()
        }

        val state = vm.state.value
        check(state is ConnectionsUiState.Ended) { "expected Ended, got $state" }
        assertEquals(GameOutcome.Won, state.outcome)
        assertEquals(4, state.reveal.size)
        assertTrue(state.reveal.all { it.solved })
        assertEquals(listOf(0, 1, 2, 3), state.reveal.map { it.colourIndex })
        assertEquals(0, state.game.mistakes)
        assertTrue(state.game.tiles.isEmpty()) // board cleared
    }

    @Test
    fun `four mistakes lose and reveal the unsolved categories`() {
        val vm = ConnectionsViewModel(repository)
        vm.awaitSettled()

        listOf(3, 6, 9, 2).forEach(vm::onTileTap) // three SCUBA + one ZODIAC
        repeat(4) { vm.onSubmit() } // selection kept → same wrong guess four times

        val state = vm.state.value
        check(state is ConnectionsUiState.Ended) { "expected Ended, got $state" }
        assertEquals(GameOutcome.Lost, state.outcome)
        assertEquals(4, state.game.mistakes)
        assertEquals(4, state.reveal.size)
        val unsolved = state.reveal.filterNot { it.solved }
        assertEquals(4, unsolved.size) // nothing was solved — all four revealed
        assertEquals(listOf(0, 1, 2, 3), unsolved.map { it.colourIndex })
    }
}
