package io.github.jamesgallagher.wordgames.ui.update

import io.github.jamesgallagher.wordgames.data.remote.dto.VersionResponse
import io.github.jamesgallagher.wordgames.data.update.UpdateDownloader
import io.github.jamesgallagher.wordgames.domain.update.UpdateCheck
import io.github.jamesgallagher.wordgames.domain.update.UpdateChecker
import io.github.jamesgallagher.wordgames.testing.FakeApkInstaller
import io.github.jamesgallagher.wordgames.testing.FakeReleaseServer
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Class test: [UpdateViewModel] — the launch update flow (Stage B4 / D17).
 * Fakes sit ONLY at external boundaries (AGENTS.md D26): the version-check
 * HTTP call ([FakeWordGamesApi]), the release-download stream
 * ([FakeReleaseServer]) and the package manager ([FakeApkInstaller]). The
 * checker, the downloader (real chunked reads + REAL SHA-256 over real temp
 * files) and the state machine all run for real. No live network.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateViewModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val payload = "wordgames-b4-test-payload".toByteArray(Charsets.UTF_8)
    private val payloadSha256 =
        "b8ad4f146e93fb54a06189192c8490da0d87ab303bd5973727482c98d3ed37b6"

    private lateinit var api: FakeWordGamesApi
    private lateinit var server: FakeReleaseServer
    private lateinit var installer: FakeApkInstaller
    private lateinit var downloadDir: File

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        downloadDir = temp.newFolder("cache")
        val source = temp.newFile("release-source.bin").apply { writeBytes(payload) }
        server = FakeReleaseServer(source)
        api = FakeWordGamesApi()
        installer = FakeApkInstaller()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** Manifest the fake version endpoint serves: a newer release pointing at
     *  the real payload bytes with their REAL sha256. */
    private fun newerReleaseManifest(versionCode: Int = 2) = VersionResponse(
        versionCode = versionCode,
        versionName = "0.$versionCode.0",
        file = "app-release.apk",
        sha256 = payloadSha256,
        sizeBytes = payload.size.toLong(),
    )

    private var nowMs = 0L

    private fun viewModel(installedVersionCode: Int = 1): UpdateViewModel = UpdateViewModel(
        api = api,
        checker = UpdateChecker(),
        downloader = UpdateDownloader(
            client = okhttp3.OkHttpClient.Builder().addInterceptor(server).build(),
            baseUrl = "https://wordgames.example.com",
            downloadDir = downloadDir,
        ),
        installer = installer,
        installedVersionCode = installedVersionCode,
        nowMs = { nowMs },
    )

    /** The download runs on Dispatchers.IO: poll until the transient phases
     *  (CHECKING/DOWNLOADING) settle, whatever thread resumes the coroutine. */
    private fun UpdateViewModel.awaitSettled(): UpdateUiState {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (
            (state.value.phase == UpdatePhase.CHECKING || state.value.phase == UpdatePhase.DOWNLOADING) &&
            System.nanoTime() < deadline
        ) {
            Thread.sleep(2)
        }
        check(
            state.value.phase != UpdatePhase.CHECKING && state.value.phase != UpdatePhase.DOWNLOADING,
        ) { "ViewModel did not settle within 10s" }
        return state.value
    }

    // ------------------------------------------------------------------
    // Launch flow: the dialog state appears ONLY for UpdateAvailable.
    // ------------------------------------------------------------------

    @Test
    fun `404 no-release-yet leaves the launch flow silent`() {
        api.versionFailure = FakeWordGamesApi.httpError(404)
        val vm = viewModel()
        vm.checkForUpdate()
        val state = vm.awaitSettled()
        assertEquals(UpdatePhase.SILENT, state.phase)
        assertNull(state.available)
        assertEquals(1, api.versionCalls)
    }

    @Test
    fun `429 rate-limit skips gracefully — silent, no dialog`() {
        api.versionFailure = FakeWordGamesApi.httpError(429)
        val vm = viewModel()
        vm.checkForUpdate()
        assertEquals(UpdatePhase.SILENT, vm.awaitSettled().phase)
    }

    @Test
    fun `a failed check (offline) also stays silent — never blocks the game`() {
        api.versionFailure = FakeWordGamesApi.offline()
        val vm = viewModel()
        vm.checkForUpdate()
        assertEquals(UpdatePhase.SILENT, vm.awaitSettled().phase)
    }

    @Test
    fun `same version code stays silent`() {
        api.versionResponse = newerReleaseManifest(versionCode = 1)
        val vm = viewModel(installedVersionCode = 1)
        vm.checkForUpdate()
        assertEquals(UpdatePhase.SILENT, vm.awaitSettled().phase)
    }

    @Test
    fun `older server release stays silent — no downgrade offer`() {
        api.versionResponse = newerReleaseManifest(versionCode = 5)
        val vm = viewModel(installedVersionCode = 7)
        vm.checkForUpdate()
        assertEquals(UpdatePhase.SILENT, vm.awaitSettled().phase)
    }

    @Test
    fun `newer version offers the update dialog state with manifest details`() {
        api.versionResponse = newerReleaseManifest(versionCode = 2)
        val vm = viewModel()
        vm.checkForUpdate()
        val state = vm.awaitSettled()
        assertEquals(UpdatePhase.AVAILABLE, state.phase)
        assertNotNull(state.available)
        assertEquals("0.2.0", state.available!!.versionName)
        assertEquals("app-release.apk", state.available!!.file)
        assertEquals(payloadSha256, state.available!!.sha256)
        assertEquals(payload.size.toLong(), state.available!!.sizeBytes)
    }

    // ------------------------------------------------------------------
    // Download → verify → install.
    // ------------------------------------------------------------------

    @Test
    fun `verified download reaches ready-to-install and the fake installer receives the file`() {
        api.versionResponse = newerReleaseManifest()
        val vm = viewModel()
        vm.checkForUpdate()
        vm.awaitSettled()

        vm.startDownload()
        val state = vm.awaitSettled()
        assertEquals(UpdatePhase.READY_TO_INSTALL, state.phase)
        assertNotNull(state.downloadedFile)
        assertTrue(state.downloadedFile!!.exists())
        assertArrayEquals(payload, state.downloadedFile!!.readBytes())
        // The download hit the documented releases endpoint.
        assertEquals(
            "https://wordgames.example.com/releases/app-release.apk",
            server.lastRequestUrl,
        )

        vm.install()
        assertEquals(listOf(state.downloadedFile), installer.installedFiles)
        assertEquals(UpdatePhase.SILENT, vm.state.value.phase)
    }

    @Test
    fun `sha256 mismatch during download errors out and deletes the file`() {
        // The manifest claims a digest that does NOT match the served bytes.
        api.versionResponse = newerReleaseManifest().copy(sha256 = "f".repeat(64))
        val vm = viewModel()
        vm.checkForUpdate()
        vm.awaitSettled()

        vm.startDownload()
        val state = vm.awaitSettled()
        assertEquals(UpdatePhase.ERROR, state.phase)
        assertNotNull(state.errorMessage)
        assertTrue(state.errorMessage!!.contains("sha256 mismatch"))
        assertNull(state.downloadedFile)
        val downloads = File(downloadDir, "downloads")
        assertTrue(
            "a rejected download must leave no file behind",
            downloads.listFiles().isNullOrEmpty(),
        )
    }

    @Test
    fun `network failure during download errors and a retry recovers`() {
        api.versionResponse = newerReleaseManifest()
        val vm = viewModel()
        vm.checkForUpdate()
        vm.awaitSettled()

        server.networkFailure = IOException("device offline")
        vm.startDownload()
        val failed = vm.awaitSettled()
        assertEquals(UpdatePhase.ERROR, failed.phase)
        assertEquals("device offline", failed.errorMessage)

        // Documented retry behaviour: user-initiated retry, no auto-retry.
        server.networkFailure = null
        vm.startDownload()
        val recovered = vm.awaitSettled()
        assertEquals(UpdatePhase.READY_TO_INSTALL, recovered.phase)
    }

    // ------------------------------------------------------------------
    // Install permission + guidance.
    // ------------------------------------------------------------------

    @Test
    fun `missing install permission routes to guidance, then rechecks to ready`() {
        installer.canInstall = false
        api.versionResponse = newerReleaseManifest()
        val vm = viewModel()
        vm.checkForUpdate()
        vm.awaitSettled()

        vm.startDownload()
        val state = vm.awaitSettled()
        assertEquals(UpdatePhase.NEEDS_PERMISSION, state.phase)
        assertNotNull(state.downloadedFile) // verified file is kept

        // Install without permission flips back to guidance (no launch).
        vm.install()
        assertEquals(UpdatePhase.NEEDS_PERMISSION, vm.state.value.phase)
        assertTrue(installer.installedFiles.isEmpty())

        vm.openInstallSettings()
        assertEquals(1, installer.settingsOpened)

        // User allowed it in settings → recheck promotes to ready-to-install.
        installer.canInstall = true
        vm.recheckInstallPermission()
        assertEquals(UpdatePhase.READY_TO_INSTALL, vm.state.value.phase)

        vm.install()
        assertEquals(1, installer.installedFiles.size)
        assertEquals(UpdatePhase.SILENT, vm.state.value.phase)
    }

    @Test
    fun `dismiss quiets the flow`() {
        api.versionResponse = newerReleaseManifest()
        val vm = viewModel()
        vm.checkForUpdate()
        vm.awaitSettled()
        vm.dismiss()
        val state = vm.state.value
        assertEquals(UpdatePhase.SILENT, state.phase)
        assertNull(state.available)
    }

    // ------------------------------------------------------------------
    // D36: the menu's version footer and re-checks
    // ------------------------------------------------------------------

    @Test
    fun `footer says up to date when the server has nothing newer`() {
        api.versionResponse = newerReleaseManifest(versionCode = 1)
        val vm = viewModel()
        assertEquals(VersionStatus.CHECKING, vm.state.value.versionStatus)
        vm.checkIfStale()
        assertEquals(VersionStatus.UP_TO_DATE, vm.state.value.versionStatus)
        assertEquals(UpdatePhase.SILENT, vm.state.value.phase)
    }

    @Test
    fun `a dismissed offer stays on the footer and Update reopens it`() {
        api.versionResponse = newerReleaseManifest()
        val vm = viewModel()
        vm.checkIfStale()
        assertEquals(UpdatePhase.AVAILABLE, vm.state.value.phase)
        vm.dismiss()
        assertEquals(UpdatePhase.SILENT, vm.state.value.phase)
        assertEquals(VersionStatus.UPDATE_AVAILABLE, vm.state.value.versionStatus)
        assertEquals("0.2.0", vm.state.value.latest?.versionName)

        vm.offerUpdate()
        assertEquals(UpdatePhase.AVAILABLE, vm.state.value.phase)
        assertEquals("0.2.0", vm.state.value.available?.versionName)
    }

    @Test
    fun `re-checks wait 30 minutes between tries`() {
        api.versionResponse = newerReleaseManifest(versionCode = 1)
        val vm = viewModel()
        vm.checkIfStale() // on open
        nowMs += RECHECK_INTERVAL_MS - 1
        vm.checkIfStale() // back to the front soon after: no new check
        assertEquals(1, api.versionCalls)
        nowMs += 1
        vm.checkIfStale()
        assertEquals(2, api.versionCalls)
    }

    @Test
    fun `a release published while the app is open is found on a re-check`() {
        api.versionResponse = newerReleaseManifest(versionCode = 1)
        val vm = viewModel()
        vm.checkIfStale()
        assertEquals(VersionStatus.UP_TO_DATE, vm.state.value.versionStatus)

        api.versionResponse = newerReleaseManifest(versionCode = 2)
        nowMs += RECHECK_INTERVAL_MS
        vm.checkIfStale()
        assertEquals(VersionStatus.UPDATE_AVAILABLE, vm.state.value.versionStatus)
        assertEquals(UpdatePhase.AVAILABLE, vm.state.value.phase)
    }

    @Test
    fun `a re-check does not pop up an offer the player already closed`() {
        api.versionResponse = newerReleaseManifest()
        val vm = viewModel()
        vm.checkIfStale()
        vm.dismiss()
        nowMs += RECHECK_INTERVAL_MS
        vm.checkIfStale()
        assertEquals(UpdatePhase.SILENT, vm.state.value.phase)
        assertEquals(VersionStatus.UPDATE_AVAILABLE, vm.state.value.versionStatus)
    }

    @Test
    fun `offline says it could not check, and check again recovers`() {
        api.versionFailure = FakeWordGamesApi.offline()
        val vm = viewModel()
        vm.checkIfStale()
        assertEquals(VersionStatus.UNKNOWN, vm.state.value.versionStatus)

        api.versionFailure = null
        api.versionResponse = newerReleaseManifest(versionCode = 1)
        vm.checkNow()
        assertEquals(VersionStatus.UP_TO_DATE, vm.state.value.versionStatus)
    }

    @Test
    fun `a failed re-check keeps what the last check found`() {
        assertEquals(VersionStatus.UP_TO_DATE, statusAfter(UpdateCheck.Error("offline"), VersionStatus.UP_TO_DATE))
        assertEquals(VersionStatus.UPDATE_AVAILABLE, statusAfter(UpdateCheck.NoRelease, VersionStatus.UPDATE_AVAILABLE))
        assertEquals(VersionStatus.UP_TO_DATE, statusAfter(UpdateCheck.NoRelease, VersionStatus.CHECKING))
        assertEquals(VersionStatus.UNKNOWN, statusAfter(UpdateCheck.Error("offline"), VersionStatus.CHECKING))
    }

    @Test
    fun `footer text`() {
        assertEquals("Version 0.1.0 (build 1)", installedLine("0.1.0", 1))
        assertEquals("Version 0.2.0 is available", availableLine("0.2.0"))
    }
}
