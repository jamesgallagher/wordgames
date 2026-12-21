package io.github.jamesgallagher.wordgames.ui.update

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import io.github.jamesgallagher.wordgames.data.remote.dto.VersionResponse
import io.github.jamesgallagher.wordgames.data.update.UpdateDownloader
import io.github.jamesgallagher.wordgames.domain.update.UpdateCheck
import io.github.jamesgallagher.wordgames.domain.update.UpdateChecker
import io.github.jamesgallagher.wordgames.testing.FakeApkInstaller
import io.github.jamesgallagher.wordgames.testing.FakeReleaseServer
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import io.github.jamesgallagher.wordgames.testing.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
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

/**
 * Class test: [UpdateViewModel] — the launch update flow (Stage B4 / D17).
 * Fakes sit ONLY at external boundaries (AGENTS.md D26): the version-check
 * HTTP call ([FakeWordGamesApi]), the release-download stream
 * ([FakeReleaseServer]) and the package manager ([FakeApkInstaller]). The
 * checker, the downloader (real chunked reads + REAL SHA-256 over real temp
 * files) and the state machine all run for real. No live network.
 *
 * Test determinism (Step 2b): runs under [MainDispatcherRule] — one
 * [kotlinx.coroutines.test.StandardTestDispatcher] for the whole test, every
 * body is a `runTest(rule.testDispatcher)` drained with `advanceUntilIdle()`
 * (no `Thread.sleep`, no deadline polling), ViewModels are created through the
 * rule's ViewModelStore and the downloader's IO runs on the test dispatcher —
 * so no background thread can race the teardown.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateViewModelTest {

    @get:Rule
    val temp = TemporaryFolder()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val payload = "wordgames-b4-test-payload".toByteArray(Charsets.UTF_8)
    private val payloadSha256 =
        "b8ad4f146e93fb54a06189192c8490da0d87ab303bd5973727482c98d3ed37b6"

    private lateinit var api: FakeWordGamesApi
    private lateinit var server: FakeReleaseServer
    private lateinit var installer: FakeApkInstaller
    private lateinit var downloadDir: File

    @Before
    fun setUp() {
        downloadDir = temp.newFolder("cache")
        val source = temp.newFile("release-source.bin").apply { writeBytes(payload) }
        server = FakeReleaseServer(source)
        api = FakeWordGamesApi()
        installer = FakeApkInstaller()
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

    /** Unique store key per retrieval, so every call is a genuinely fresh ViewModel. */
    private var viewModelCount = 0

    /**
     * Creates an [UpdateViewModel] through the rule's ViewModelStore so the
     * rule can clear (cancel) it on finish. Each retrieval uses a unique key.
     * The downloader's IO runs on the rule's test dispatcher (not
     * `Dispatchers.IO`), so the download work is drained by
     * `advanceUntilIdle()` deterministically instead of on a real IO thread.
     */
    private fun viewModel(installedVersionCode: Int = 1): UpdateViewModel {
        val key = "update-view-model-${viewModelCount++}"
        return ViewModelProvider(
            mainDispatcherRule.store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    UpdateViewModel(
                        api = api,
                        checker = UpdateChecker(),
                        downloader = UpdateDownloader(
                            client = okhttp3.OkHttpClient.Builder().addInterceptor(server).build(),
                            baseUrl = "https://wordgames.example.com",
                            downloadDir = downloadDir,
                            ioDispatcher = mainDispatcherRule.testDispatcher,
                        ),
                        installer = installer,
                        installedVersionCode = installedVersionCode,
                        nowMs = { nowMs },
                    ) as T
            },
        )[key, UpdateViewModel::class.java]
    }

    /** Drains the test scheduler, then returns the settled state (replaces the
     *  old deadline-polling wait — the check and the download both run on the
     *  test dispatcher, so one drain settles them). */
    private suspend fun UpdateViewModel.awaitSettled(): UpdateUiState {
        mainDispatcherRule.advanceUntilIdle()
        check(
            state.value.phase != UpdatePhase.CHECKING && state.value.phase != UpdatePhase.DOWNLOADING,
        ) { "ViewModel did not settle" }
        return state.value
    }

    // ------------------------------------------------------------------
    // Launch flow: the dialog state appears ONLY for UpdateAvailable.
    // ------------------------------------------------------------------

    @Test
    fun `404 no-release-yet leaves the launch flow silent`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionFailure = FakeWordGamesApi.httpError(404)
            val vm = viewModel()
            vm.checkForUpdate()
            val state = vm.awaitSettled()
            assertEquals(UpdatePhase.SILENT, state.phase)
            assertNull(state.available)
            assertEquals(1, api.versionCalls)
        }

    @Test
    fun `429 rate-limit skips gracefully — silent, no dialog`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionFailure = FakeWordGamesApi.httpError(429)
            val vm = viewModel()
            vm.checkForUpdate()
            assertEquals(UpdatePhase.SILENT, vm.awaitSettled().phase)
        }

    @Test
    fun `a failed check (offline) also stays silent — never blocks the game`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionFailure = FakeWordGamesApi.offline()
            val vm = viewModel()
            vm.checkForUpdate()
            assertEquals(UpdatePhase.SILENT, vm.awaitSettled().phase)
        }

    @Test
    fun `same version code stays silent`() = runTest(mainDispatcherRule.testDispatcher) {
        api.versionResponse = newerReleaseManifest(versionCode = 1)
        val vm = viewModel(installedVersionCode = 1)
        vm.checkForUpdate()
        assertEquals(UpdatePhase.SILENT, vm.awaitSettled().phase)
    }

    @Test
    fun `older server release stays silent — no downgrade offer`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest(versionCode = 5)
            val vm = viewModel(installedVersionCode = 7)
            vm.checkForUpdate()
            assertEquals(UpdatePhase.SILENT, vm.awaitSettled().phase)
        }

    @Test
    fun `newer version offers the update dialog state with manifest details`() =
        runTest(mainDispatcherRule.testDispatcher) {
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
    fun `with Screen Time it installs without the system installer or its permission`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest()
            installer.screenTime = true
            installer.canInstall = false
            val vm = viewModel()
            vm.checkForUpdate()
            // D59: no tap needed — the check itself downloads and installs.
            val state = vm.awaitSettled()
            assertTrue(state.oneTap)
            assertEquals(UpdatePhase.SILENT, state.phase)
            assertEquals(1, installer.screenTimeFiles.size)
            assertArrayEquals(payload, installer.screenTimeFiles.single().readBytes())
            assertTrue(installer.installedFiles.isEmpty())
        }

    @Test
    fun `when Screen Time says no the system installer is offered`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest()
            installer.screenTime = true
            installer.screenTimeAnswer = false
            val vm = viewModel()
            vm.checkForUpdate()
            assertEquals(UpdatePhase.READY_TO_INSTALL, vm.awaitSettled().phase)
            vm.install()
            assertEquals(1, installer.installedFiles.size)
        }

    @Test
    fun `without Screen Time it is never asked and the flow is as before`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest()
            val vm = viewModel()
            vm.checkForUpdate()
            assertEquals(false, vm.awaitSettled().oneTap)
            vm.startDownload()
            assertEquals(UpdatePhase.READY_TO_INSTALL, vm.awaitSettled().phase)
            assertTrue(installer.screenTimeFiles.isEmpty())
        }

    @Test
    fun `a download that fails its check never reaches Screen Time`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest().copy(sha256 = "0".repeat(64))
            installer.screenTime = true
            val vm = viewModel()
            vm.checkForUpdate()
            // D59: the automatic download fails quietly (no error dialog for the kids).
            assertEquals(UpdatePhase.SILENT, vm.awaitSettled().phase)
            assertTrue(installer.screenTimeFiles.isEmpty())
        }

    @Test
    fun `verified download reaches ready-to-install and the fake installer receives the file`() =
        runTest(mainDispatcherRule.testDispatcher) {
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
    fun `sha256 mismatch during download errors out and deletes the file`() =
        runTest(mainDispatcherRule.testDispatcher) {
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
    fun `network failure during download errors and a retry recovers`() =
        runTest(mainDispatcherRule.testDispatcher) {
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
    fun `missing install permission routes to guidance, then rechecks to ready`() =
        runTest(mainDispatcherRule.testDispatcher) {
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
    fun `dismiss quiets the flow`() = runTest(mainDispatcherRule.testDispatcher) {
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
    fun `footer says up to date when the server has nothing newer`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest(versionCode = 1)
            val vm = viewModel()
            assertEquals(VersionStatus.CHECKING, vm.state.value.versionStatus)
            vm.checkIfStale()
            mainDispatcherRule.advanceUntilIdle()
            assertEquals(VersionStatus.UP_TO_DATE, vm.state.value.versionStatus)
            assertEquals(UpdatePhase.SILENT, vm.state.value.phase)
        }

    @Test
    fun `a dismissed offer stays on the footer and Update reopens it`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest()
            val vm = viewModel()
            vm.checkIfStale()
            mainDispatcherRule.advanceUntilIdle()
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
    fun `re-checks wait the re-check interval between tries`() = runTest(mainDispatcherRule.testDispatcher) {
        api.versionResponse = newerReleaseManifest(versionCode = 1)
        val vm = viewModel()
        vm.checkIfStale() // on open
        mainDispatcherRule.advanceUntilIdle()
        nowMs += RECHECK_INTERVAL_MS - 1
        vm.checkIfStale() // back to the front soon after: no new check
        assertEquals(1, api.versionCalls)
        nowMs += 1
        vm.checkIfStale()
        mainDispatcherRule.advanceUntilIdle()
        assertEquals(2, api.versionCalls)
    }

    @Test
    fun `a release published while the app is open is found on a re-check`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest(versionCode = 1)
            val vm = viewModel()
            vm.checkIfStale()
            mainDispatcherRule.advanceUntilIdle()
            assertEquals(VersionStatus.UP_TO_DATE, vm.state.value.versionStatus)

            api.versionResponse = newerReleaseManifest(versionCode = 2)
            nowMs += RECHECK_INTERVAL_MS
            vm.checkIfStale()
            mainDispatcherRule.advanceUntilIdle()
            assertEquals(VersionStatus.UPDATE_AVAILABLE, vm.state.value.versionStatus)
            assertEquals(UpdatePhase.AVAILABLE, vm.state.value.phase)
        }

    @Test
    fun `a re-check does not pop up an offer the player already closed`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest()
            val vm = viewModel()
            vm.checkIfStale()
            mainDispatcherRule.advanceUntilIdle()
            vm.dismiss()
            nowMs += RECHECK_INTERVAL_MS
            vm.checkIfStale()
            mainDispatcherRule.advanceUntilIdle()
            assertEquals(UpdatePhase.SILENT, vm.state.value.phase)
            assertEquals(VersionStatus.UPDATE_AVAILABLE, vm.state.value.versionStatus)
        }

    // ------------------------------------------------------------------
    // D59: checks while the app stays open, and automatic Screen Time updates.
    // ------------------------------------------------------------------

    @Test
    fun `re-checks come within minutes, not half an hour`() {
        assertTrue(RECHECK_INTERVAL_MS <= 5 * 60 * 1000L)
        assertTrue(POLL_INTERVAL_MS <= 15 * 60 * 1000L)
    }

    @Test
    fun `an app left open polls for new releases and stops when it leaves the front`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest(versionCode = 1)
            val vm = viewModel()
            val scheduler = mainDispatcherRule.testDispatcher.scheduler
            vm.setForeground(true)
            scheduler.runCurrent()
            assertEquals(1, api.versionCalls)

            // A release is published while the app stays on screen.
            api.versionResponse = newerReleaseManifest(versionCode = 2)
            nowMs += POLL_INTERVAL_MS
            scheduler.advanceTimeBy(POLL_INTERVAL_MS)
            scheduler.runCurrent()
            assertEquals(2, api.versionCalls)
            assertEquals(VersionStatus.UPDATE_AVAILABLE, vm.state.value.versionStatus)

            // In the background nothing polls.
            vm.setForeground(false)
            nowMs += 3 * POLL_INTERVAL_MS
            scheduler.advanceTimeBy(3 * POLL_INTERVAL_MS)
            scheduler.runCurrent()
            assertEquals(2, api.versionCalls)
        }

    @Test
    fun `with Screen Time a new release installs by itself, no question asked`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest()
            installer.screenTime = true
            val vm = viewModel()
            vm.checkForUpdate()
            val state = vm.awaitSettled()
            assertEquals(UpdatePhase.SILENT, state.phase)
            assertEquals(1, installer.screenTimeFiles.size)
            assertArrayEquals(payload, installer.screenTimeFiles.single().readBytes())
        }

    @Test
    fun `with Screen Time an update found mid-game waits for the menu, then installs`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest()
            installer.screenTime = true
            val vm = viewModel()
            vm.setGameplayActive(true)
            vm.checkForUpdate()
            mainDispatcherRule.advanceUntilIdle()
            assertEquals(UpdatePhase.AVAILABLE_DEFERRED, vm.state.value.phase)
            assertTrue(vm.state.value.autoInstall)
            assertTrue(installer.screenTimeFiles.isEmpty())

            vm.setGameplayActive(false)
            vm.awaitSettled()
            assertEquals(1, installer.screenTimeFiles.size)
        }

    @Test
    fun `an automatic download that fails stays quiet and is tried again on the next check`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest().copy(sha256 = "f".repeat(64))
            installer.screenTime = true
            val vm = viewModel()
            vm.checkForUpdate()
            assertEquals(UpdatePhase.SILENT, vm.awaitSettled().phase)
            assertNull(vm.state.value.errorMessage)

            api.versionResponse = newerReleaseManifest()
            nowMs += RECHECK_INTERVAL_MS
            vm.checkIfStale()
            vm.awaitSettled()
            assertEquals(1, installer.screenTimeFiles.size)
        }

    @Test
    fun `a release Screen Time refused is not tried automatically again`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionResponse = newerReleaseManifest()
            installer.screenTime = true
            installer.screenTimeAnswer = false
            val vm = viewModel()
            vm.checkForUpdate()
            assertEquals(UpdatePhase.READY_TO_INSTALL, vm.awaitSettled().phase)
            vm.dismiss()

            nowMs += RECHECK_INTERVAL_MS
            vm.checkIfStale()
            val state = vm.awaitSettled()
            assertEquals(UpdatePhase.SILENT, state.phase)
            assertEquals(false, state.autoInstall)
            assertEquals(1, installer.screenTimeFiles.size)
        }

    @Test
    fun `in-game banner text`() {
        assertEquals(
            "Update ready! It installs when you go back to the home screen.",
            updateBannerText("0.4.9", autoInstall = true),
        )
        assertEquals(
            "Version 0.4.9 is ready. Update from the home screen.",
            updateBannerText("0.4.9", autoInstall = false),
        )
    }

    @Test
    fun `offline says it could not check, and check again recovers`() =
        runTest(mainDispatcherRule.testDispatcher) {
            api.versionFailure = FakeWordGamesApi.offline()
            val vm = viewModel()
            vm.checkIfStale()
            mainDispatcherRule.advanceUntilIdle()
            assertEquals(VersionStatus.UNKNOWN, vm.state.value.versionStatus)

            api.versionFailure = null
            api.versionResponse = newerReleaseManifest(versionCode = 1)
            vm.checkNow()
            mainDispatcherRule.advanceUntilIdle()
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