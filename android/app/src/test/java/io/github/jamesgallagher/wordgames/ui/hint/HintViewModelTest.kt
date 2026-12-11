package io.github.jamesgallagher.wordgames.ui.hint

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.data.artwork.FileArtworkCache
import io.github.jamesgallagher.wordgames.data.db.WordGamesDatabase
import io.github.jamesgallagher.wordgames.data.repo.WordGamesRepository
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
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
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Hint ViewModel against the real repository + real in-memory Room + real
 * file artwork cache + fake HTTP boundary + fixed clock (AGENTS.md D26:
 * repository, Room, codecs and the file cache are never mocked — only the
 * HTTP seam and the clock are fakes).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HintViewModelTest {

    // 2026-12-08T23:00:00Z == 2026-12-09T10:00 Melbourne → "today" =
    // 2026-12-09, matching the recorded hint fixture.
    private val clock = FixedAppClock(Instant.parse("2026-12-08T23:00:00Z"))
    private val melbourneToday = "2026-12-09"

    private lateinit var db: WordGamesDatabase
    private lateinit var api: FakeWordGamesApi
    private lateinit var repository: WordGamesRepository
    private lateinit var artworkDir: File

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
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
            FileArtworkCache(context.filesDir),
            clock,
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        db.close()
        artworkDir.deleteRecursively()
    }

    /** Waits until the load (or a retry) settles, whatever thread Room's
     *  executor resumes the coroutine on (B1/B2 pattern). */
    private fun HintViewModel.awaitSettled(): HintUiState {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (state.value is HintUiState.Loading && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (state.value is HintUiState.Loading) {
                Thread.sleep(2)
            }
        }
        check(state.value !is HintUiState.Loading) {
            "ViewModel did not settle within 10s"
        }
        return state.value
    }

    private fun HintViewModel.ready(): HintContentUi {
        val state = awaitSettled()
        check(state is HintUiState.Ready) { "expected Ready, got $state" }
        return state.content
    }

    /** Waits for an async persist() launched by the ViewModel to land. */
    private fun awaitRevealsSaved(date: String, expected: Set<Int>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        var saved = runBlocking { repository.loadHintReveals(date) }
        while (saved != expected && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
            saved = runBlocking { repository.loadHintReveals(date) }
        }
        assertEquals(expected, saved)
    }

    // ------------------------------------------------------------------
    // Loading: Melbourne date, artwork, cached indicator
    // ------------------------------------------------------------------

    @Test
    fun `today's hints load through the melbourne-date clock with artwork`() {
        val vm = HintViewModel(repository)
        val content = vm.ready()

        assertEquals(melbourneToday, content.date)
        // Exactly four rows in difficulty order (D5), words only (D9 — no
        // category titles anywhere in the hint UI state).
        assertEquals(listOf(0, 1, 2, 3), content.rows.map { it.colourIndex })
        assertEquals(listOf("GLANCE", null, "SCALES", "STRING"), content.rows.map { it.word })
        assertTrue(content.rows.all { !it.revealed && !it.notPublished })
        assertFalse(content.fromCache)
        // Artwork: bytes fetched and cached to a real file the UI can load.
        assertNotNull(content.artworkPath)
        assertTrue(File(content.artworkPath!!).isFile)
        assertEquals(1, api.hintCalls)
        assertEquals(1, api.imageCalls)
    }

    @Test
    fun `no hints yet (404) is a friendly not-found state, not an error`() {
        api.hintFailure = FakeWordGamesApi.httpError(404)
        val vm = HintViewModel(repository)
        assertEquals(HintUiState.NoHint, vm.awaitSettled())
        // No artwork request when there are no hints at all.
        assertEquals(0, api.imageCalls)
    }

    @Test
    fun `error state and retry recover`() {
        api.hintFailure = FakeWordGamesApi.offline() // cold cache
        val vm = HintViewModel(repository)
        val failed = vm.awaitSettled()
        check(failed is HintUiState.Error) { "expected Error, got $failed" }

        // Retry after the server comes back.
        api.hintFailure = null
        vm.load()
        val recovered = vm.ready()
        assertEquals(melbourneToday, recovered.date)
        assertEquals(4, recovered.rows.size)
    }

    @Test
    fun `offline with a warm hint cache is ready and shows the cached indicator`() {
        runBlocking {
            repository.loadTodayHint() // warm the cache
            repository.loadTodayArtwork()
        }
        api.hintFailure = FakeWordGamesApi.offline()
        api.imageFailure = FakeWordGamesApi.offline()

        val vm = HintViewModel(repository)
        val content = vm.ready()
        assertEquals(melbourneToday, content.date)
        assertTrue(content.fromCache) // offline-cached indicator
        assertNotNull(content.artworkPath) // artwork served from the file cache
        assertTrue(File(content.artworkPath!!).isFile)
    }

    @Test
    fun `missing artwork is a documented state — rows still load`() {
        api.imageFailure = FakeWordGamesApi.httpError(404)
        val vm = HintViewModel(repository)
        val content = vm.ready()
        assertNull(content.artworkPath) // UI shows the "Artwork unavailable" placeholder
        assertEquals(4, content.rows.size)
        // Hints themselves are not affected by the missing artwork.
        assertFalse(content.fromCache)
    }

    // ------------------------------------------------------------------
    // Reveal behaviour (D9 / §5b)
    // ------------------------------------------------------------------

    @Test
    fun `tapping a colour row reveals that colour's word — no penalty, no gating`() {
        val vm = HintViewModel(repository)
        vm.ready()

        // Every row is revealable, in any order, repeatedly (all 4, no gating).
        vm.onRevealTap(2) // blue
        var rows = vm.ready().rows
        assertTrue(rows[2].revealed)
        assertEquals("SCALES", rows[2].word)
        assertFalse(rows[0].revealed) // other rows unchanged
        assertFalse(rows[1].revealed)
        assertFalse(rows[3].revealed)

        vm.onRevealTap(0)
        vm.onRevealTap(3)
        rows = vm.ready().rows
        assertTrue(rows[0].revealed)
        assertTrue(rows[3].revealed)
        // Re-tapping a revealed row keeps it revealed (one-way reveal).
        vm.onRevealTap(0)
        assertTrue(vm.ready().rows[0].revealed)
    }

    @Test
    fun `a null word row shows the not-published-yet state and persists nothing`() {
        val vm = HintViewModel(repository)
        vm.ready()

        // Colour 1 (green) has word == null in the fixture.
        vm.onRevealTap(1)
        val rows = vm.ready().rows
        assertTrue(rows[1].notPublished)
        assertFalse(rows[1].revealed) // nothing was revealed — nothing persisted
        // Other rows are unaffected.
        assertFalse(rows[0].notPublished)

        // The transient flag is not persisted: a fresh ViewModel starts clean.
        awaitRevealsSaved(melbourneToday, emptySet())
        val fresh = HintViewModel(repository).ready()
        assertFalse(fresh.rows[1].notPublished)
        assertFalse(fresh.rows[1].revealed)
    }

    /**
     * Process-death equivalent for reveals (D30 mechanism): reveal through
     * one ViewModel, tear it down, construct a NEW ViewModel from the same
     * container/repository — previously revealed words must be restored.
     * Real Room, no mocks.
     */
    @Test
    fun `reveals persist across ViewModel recreation on the same date`() {
        val vm1 = HintViewModel(repository)
        vm1.ready()
        // Reveal one at a time and let each persist() land, so the stored
        // set is deterministic regardless of Room executor ordering.
        vm1.onRevealTap(0) // GLANCE
        awaitRevealsSaved(melbourneToday, setOf(0))
        vm1.onRevealTap(2) // SCALES
        awaitRevealsSaved(melbourneToday, setOf(0, 2))

        // Tear the first ViewModel down (process death) and rebuild from the
        // same repository/Room — the reveals must come back.
        val vm2 = HintViewModel(repository)
        val rows = vm2.ready().rows
        assertTrue(rows[0].revealed)
        assertTrue(rows[2].revealed)
        assertFalse(rows[1].revealed)
        assertFalse(rows[3].revealed)
    }

    // ------------------------------------------------------------------
    // Rule-6 robustness card (Part 1): unexpected non-cancellation
    // exceptions end in a terminal Error state — never stranded Loading.
    // ------------------------------------------------------------------

    /**
     * Class test: a malformed hint payload makes the **real** kotlinx parser
     * throw the genuine SerializationException the production Retrofit
     * converter would raise (AGENTS.md D26 — the parser runs for real; only
     * the HTTP boundary is faked). The screen must publish its terminal
     * Error state, never strand at Loading.
     */
    @Test
    fun `malformed hint payload ends in a terminal error state`() {
        api.hintFailure = TestFixtures.malformedPayloadFailure<HintResponse>(
            "hint-malformed.json",
        )
        val vm = HintViewModel(repository)
        val state = vm.awaitSettled()
        check(state is HintUiState.Error) {
            "expected Error (malformed payload), got $state"
        }
    }

    @Test
    fun `a generic runtime failure at the HTTP boundary also ends in a terminal error`() {
        api.hintFailure = RuntimeException("boom")
        val vm = HintViewModel(repository)
        val state = vm.awaitSettled()
        check(state is HintUiState.Error) { "expected Error, got $state" }
        assertEquals("boom", (state as HintUiState.Error).message)
    }

    /**
     * Cancellation must ALWAYS propagate: when the load coroutine is
     * cancelled at its suspension point (here: the HTTP boundary throws the
     * CancellationException a cancelled job produces), no Error state is
     * published and nothing crashes — the screen simply stays Loading.
     */
    @Test
    fun `cancellation at the HTTP boundary leaves no error state and does not crash`() {
        api.hintFailure = CancellationException("scope cancelled")
        val vm = HintViewModel(repository)
        // Let the load coroutine run to completion (as cancelled).
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(50)
        check(vm.state.value is HintUiState.Loading) {
            "expected Loading (cancelled load, no error), got ${vm.state.value}"
        }
    }
}