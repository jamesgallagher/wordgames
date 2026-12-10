package io.github.jamesgallagher.wordgames.ui.update

import io.github.jamesgallagher.wordgames.data.remote.dto.VersionResponse
import io.github.jamesgallagher.wordgames.data.update.UpdateDownloader
import io.github.jamesgallagher.wordgames.domain.update.UpdateChecker
import io.github.jamesgallagher.wordgames.testing.FakeApkInstaller
import io.github.jamesgallagher.wordgames.testing.FakeReleaseServer
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Class test for the rule-6 bug class **"blocking/modal offer composed over
 * active gameplay"** (Stage B4 cycle-1 review finding): the launch version
 * check runs asynchronously while the app stays playable, so a slow
 * newer-version response can arrive while the user is inside Connections /
 * Hint. The offer must then be DEFERRED — the release info retained (never
 * lost) and the dialog only composed once the user is back on a non-gameplay
 * surface (games menu). Real [UpdateViewModel] logic; the HTTP boundary is
 * faked with a gate so the response genuinely arrives DURING gameplay
 * (AGENTS.md D26: fakes only at external boundaries).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateGameplayDeferralTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val payload = "wordgames-b4-test-payload".toByteArray(Charsets.UTF_8)
    private val payloadSha256 =
        "b8ad4f146e93fb54a06189192c8490da0d87ab303bd5973727482c98d3ed37b6"

    private lateinit var api: FakeWordGamesApi
    private lateinit var installer: FakeApkInstaller
    private lateinit var downloadDir: File
    private lateinit var releaseSource: File

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        downloadDir = temp.newFolder("cache")
        releaseSource = temp.newFile("release-source.bin").apply { writeBytes(payload) }
        api = FakeWordGamesApi().apply {
            versionResponse = VersionResponse(
                versionCode = 2,
                versionName = "0.2.0",
                file = "app-release.apk",
                sha256 = payloadSha256,
                sizeBytes = payload.size.toLong(),
            )
        }
        installer = FakeApkInstaller()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(): UpdateViewModel = UpdateViewModel(
        api = api,
        checker = UpdateChecker(),
        downloader = UpdateDownloader(
            client = okhttp3.OkHttpClient.Builder()
                .addInterceptor(FakeReleaseServer(releaseSource))
                .build(),
            baseUrl = "https://wordgames.example.com",
            downloadDir = downloadDir,
        ),
        installer = installer,
        installedVersionCode = 1,
    )

    /** Poll until the transient phases settle (the check runs on the test
     *  dispatcher but the gate may resume it on any thread). */
    private fun UpdateViewModel.awaitSettled(): UpdateUiState {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (
            (state.value.phase == UpdatePhase.CHECKING || state.value.phase == UpdatePhase.DOWNLOADING) &&
            System.nanoTime() < deadline
        ) {
            Thread.sleep(2)
        }
        check(state.value.phase != UpdatePhase.CHECKING) { "check did not settle within 10s" }
        return state.value
    }

    @Test
    fun `bug class — delayed newer-version response during gameplay defers the offer instead of interrupting`() {
        val vm = viewModel()
        // The user is inside Connections (gameplay active) when the slow
        // check starts; the response is gated so it genuinely arrives late.
        vm.setGameplayActive(true)
        val gate = CompletableDeferred<Unit>()
        api.versionGate = gate
        vm.checkForUpdate()

        // Still in flight — nothing offered, gameplay untouched.
        assertEquals(UpdatePhase.CHECKING, vm.state.value.phase)
        assertNull(vm.state.value.available)

        // The newer-version response arrives DURING gameplay.
        gate.complete(Unit)
        val state = vm.awaitSettled()

        // Deferred — never a showable dialog phase while gameplay is active.
        assertEquals(UpdatePhase.AVAILABLE_DEFERRED, state.phase)
        // Deferred, NOT lost: the full release offer is retained.
        assertNotNull(state.available)
        assertEquals("0.2.0", state.available!!.versionName)
        assertEquals("app-release.apk", state.available!!.file)
        assertEquals(payloadSha256, state.available!!.sha256)
        assertEquals(payload.size.toLong(), state.available!!.sizeBytes)
        // Nothing was downloaded or installed behind the player's back.
        assertTrue(installer.installedFiles.isEmpty())
        val downloads = File(downloadDir, "downloads")
        assertTrue(downloads.listFiles().isNullOrEmpty())
    }

    @Test
    fun `bug class — returning to a non-gameplay surface surfaces the deferred offer with its details intact`() {
        val vm = viewModel()
        vm.setGameplayActive(true)
        val gate = CompletableDeferred<Unit>()
        api.versionGate = gate
        vm.checkForUpdate()
        gate.complete(Unit)
        assertEquals(UpdatePhase.AVAILABLE_DEFERRED, vm.awaitSettled().phase)

        // The user leaves Connections back to the games menu.
        vm.setGameplayActive(false)
        val state = vm.state.value
        assertEquals(UpdatePhase.AVAILABLE, state.phase)
        // Same offer, still intact — the deferral lost nothing.
        assertNotNull(state.available)
        assertEquals("0.2.0", state.available!!.versionName)
        assertEquals("app-release.apk", state.available!!.file)
    }

    @Test
    fun `bug class — the gate is symmetric — entering gameplay while the offer shows defers it again`() {
        val vm = viewModel()
        // Offer resolves while on the games menu — showable immediately.
        vm.checkForUpdate()
        assertEquals(UpdatePhase.AVAILABLE, vm.awaitSettled().phase)

        // The user dives into Connections while the dialog state is showable.
        vm.setGameplayActive(true)
        assertEquals(UpdatePhase.AVAILABLE_DEFERRED, vm.state.value.phase)

        // Back to the menu — offered again, details intact.
        vm.setGameplayActive(false)
        assertEquals(UpdatePhase.AVAILABLE, vm.state.value.phase)
        assertEquals("0.2.0", vm.state.value.available!!.versionName)
    }

    @Test
    fun `bug class — a silent outcome during gameplay stays silent — deferral never invents an offer`() {
        // Same-version response arriving during gameplay must NOT become an
        // offer (or a deferred one) — the gate only ever holds back genuine
        // UpdateAvailable outcomes.
        api.versionResponse = api.versionResponse!!.copy(versionCode = 1)
        val vm = viewModel()
        vm.setGameplayActive(true)
        val gate = CompletableDeferred<Unit>()
        api.versionGate = gate
        vm.checkForUpdate()
        gate.complete(Unit)
        val state = vm.awaitSettled()
        assertEquals(UpdatePhase.SILENT, state.phase)
        assertNull(state.available)
    }
}