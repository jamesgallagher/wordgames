package io.github.jamesgallagher.wordgames.ui.update

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.jamesgallagher.wordgames.data.remote.WordGamesApi
import io.github.jamesgallagher.wordgames.data.remote.dto.VersionResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.data.update.ApkInstaller
import io.github.jamesgallagher.wordgames.data.update.UpdateDownloader
import io.github.jamesgallagher.wordgames.domain.update.UpdateCheck
import io.github.jamesgallagher.wordgames.domain.update.UpdateChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

/** Lifecycle phases of the launch update flow (Stage B4 / D17). */
enum class UpdatePhase {
    /** Version check in flight — nothing shown yet. */
    CHECKING,

    /** Up to date, no release yet, or the check failed: stay silent. */
    SILENT,

    /** A newer release is available — show the "download?" dialog. */
    AVAILABLE,

    /**
     * A newer release is available but gameplay is active: the offer is
     * DEFERRED (release info retained in [UpdateUiState.available], never
     * lost) until the user is back on a non-gameplay surface. This is the
     * rule-6 gate for the bug class "blocking/modal offer composed over
     * active gameplay" (Stage B4 cycle-1 review finding).
     */
    AVAILABLE_DEFERRED,

    /** Downloading with progress. */
    DOWNLOADING,

    /** Downloaded + sha256-verified — offer the system installer. */
    READY_TO_INSTALL,

    /** Screen Time is installing the verified file; Android then restarts the app (D49). */
    INSTALLING,

    /** Verified, but the app lacks REQUEST_INSTALL_PACKAGES permission. */
    NEEDS_PERMISSION,

    /** Download/verify failed — show the error with a retry. */
    ERROR,
}

/** What the menu's version footer says about the installed app (D36). */
enum class VersionStatus {
    /** The first check has not answered yet. */
    CHECKING,

    /** The server has nothing newer (or no release yet). */
    UP_TO_DATE,

    /** A newer release is on the server: the footer offers it. */
    UPDATE_AVAILABLE,

    /** Offline, rate-limited or a server error: we could not tell. */
    UNKNOWN,
}

/** UI state of the update flow. */
data class UpdateUiState(
    val phase: UpdatePhase = UpdatePhase.CHECKING,
    /** Set while [UpdatePhase.AVAILABLE]. */
    val available: UpdateCheck.UpdateAvailable? = null,
    /** Set while [UpdatePhase.READY_TO_INSTALL] / [UpdatePhase.NEEDS_PERMISSION]. */
    val downloadedFile: File? = null,
    val bytesRead: Long = 0,
    val totalBytes: Long = 0,
    val errorMessage: String? = null,
    /** Screen Time installs on this device, so one tap on Update does it all (D49). */
    val oneTap: Boolean = false,
    /** The footer's view of the installed version (D36). */
    val versionStatus: VersionStatus = VersionStatus.CHECKING,
    /** The newer release from the last check; kept when the dialog is dismissed. */
    val latest: UpdateCheck.UpdateAvailable? = null,
)

/**
 * Launch update flow (Stage B4 / decision D17): check ``GET /api/app/version``
 * against [BuildConfig.VERSION_CODE]; offer newer releases; download with
 * progress; the downloader verifies the real SHA-256 before this state ever
 * reaches READY_TO_INSTALL; then hand the verified file to the [ApkInstaller]
 * boundary. Everything except the HTTP boundary, the download stream and the
 * package manager is real (AGENTS.md D26).
 *
 * Silent-by-design: NoRelease (404), 429 rate limits and check failures never
 * interrupt gameplay — they all settle at [UpdatePhase.SILENT].
 *
 * Gameplay-safe (rule-6 bug class "blocking/modal offer composed over active
 * gameplay"): the UI reports whether a gameplay surface is on screen via
 * [setGameplayActive]; an offer that resolves during gameplay settles at
 * [UpdatePhase.AVAILABLE_DEFERRED] — retained, never lost — and is only
 * promoted to the showable [UpdatePhase.AVAILABLE] once the user is back on
 * a non-gameplay surface. The check itself always runs on launch and never
 * blocks gameplay.
 */
class UpdateViewModel(
    private val api: WordGamesApi,
    private val checker: UpdateChecker,
    private val downloader: UpdateDownloader,
    private val installer: ApkInstaller,
    private val installedVersionCode: Int,
    /** Monotonic milliseconds, for spacing out re-checks. */
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : ViewModel() {

    private var lastCheckAtMs: Long? = null
    private var checking = false

    /** The release whose dialog the player closed: re-checks do not pop it up again. */
    private var dismissedFile: String? = null

    private val _state = MutableStateFlow(UpdateUiState())
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    /** True while a gameplay surface (Connections/Hint) is on screen — set
     *  by the UI from the current screen; default false (launch = menu). */
    private var gameplayActive: Boolean = false

    /**
     * UI hook (rule-6 gate): reports whether gameplay is active. Symmetric —
     * an offer showing while gameplay starts is deferred again, and a deferred
     * offer is promoted to showable when gameplay ends.
     */
    fun setGameplayActive(active: Boolean) {
        gameplayActive = active
        _state.update { state ->
            when {
                active && state.phase == UpdatePhase.AVAILABLE ->
                    state.copy(phase = UpdatePhase.AVAILABLE_DEFERRED)

                !active && state.phase == UpdatePhase.AVAILABLE_DEFERRED ->
                    state.copy(phase = UpdatePhase.AVAILABLE)

                else -> state
            }
        }
    }

    /**
     * Called each time the app comes to the front (D36): checks on open, and
     * again when it was last checked [RECHECK_INTERVAL_MS] or more ago — so a
     * phone that keeps the app open in the background still hears about a new
     * release, without polling while nobody is looking.
     */
    fun checkIfStale() {
        val last = lastCheckAtMs
        if (last == null || nowMs() - last >= RECHECK_INTERVAL_MS) checkForUpdate()
    }

    /** The footer's "Check again" after a failed check. */
    fun checkNow() = checkForUpdate()

    /**
     * The footer's Update button: opens the download offer for the newer
     * release, even after its dialog was dismissed.
     */
    fun offerUpdate() {
        val release = _state.value.latest ?: return
        _state.update { state ->
            if (state.phase in OFFERABLE_PHASES) {
                state.copy(phase = UpdatePhase.AVAILABLE, available = release)
            } else {
                state
            }
        }
    }

    /** Version check against the server; runs on open and on [checkIfStale]. */
    fun checkForUpdate() {
        if (checking) return
        checking = true
        lastCheckAtMs = nowMs()
        viewModelScope.launch {
            _state.update { state ->
                // Only the first check shows "Checking…"; later ones keep the last answer.
                if (state.versionStatus == VersionStatus.UNKNOWN) {
                    state.copy(versionStatus = VersionStatus.CHECKING)
                } else {
                    state
                }
            }
            val check = try {
                val release: VersionResponse = api.appVersion()
                checker.check(release.toDomain(), installedVersionCode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 404/429 → NoRelease; anything else → Error. Both are silent
                // at launch: an update check must never block the game (D17).
                checker.classifyCheckFailure(e)
            } finally {
                checking = false
            }
            _state.update { state ->
                // A download, install or error dialog in progress is never interrupted.
                val idle = state.phase in OFFERABLE_PHASES || state.phase == UpdatePhase.CHECKING
                when (check) {
                    is UpdateCheck.UpdateAvailable -> {
                        val popUp = idle && check.file != dismissedFile
                        state.copy(
                            // Defer while gameplay is active (rule-6 gate): the
                            // offer is retained, not lost, and surfaces when the
                            // user returns to a non-gameplay surface.
                            phase = when {
                                !popUp -> if (state.phase == UpdatePhase.CHECKING) UpdatePhase.SILENT else state.phase
                                gameplayActive -> UpdatePhase.AVAILABLE_DEFERRED
                                else -> UpdatePhase.AVAILABLE
                            },
                            available = if (popUp) check else state.available,
                            oneTap = installer.screenTimeInstalls(),
                            versionStatus = VersionStatus.UPDATE_AVAILABLE,
                            latest = check,
                        )
                    }

                    else -> state.copy(
                        phase = if (idle) UpdatePhase.SILENT else state.phase,
                        available = if (idle) null else state.available,
                        versionStatus = statusAfter(check, state.versionStatus),
                        latest = if (check is UpdateCheck.UpToDate) null else state.latest,
                    )
                }
            }
        }
    }

    /** User confirmed the "download?" dialog (or retried a failed download). */
    fun startDownload() {
        val release = _state.value.available ?: return
        if (_state.value.phase == UpdatePhase.DOWNLOADING) return
        viewModelScope.launch {
            _state.update {
                it.copy(
                    phase = UpdatePhase.DOWNLOADING,
                    bytesRead = 0,
                    totalBytes = release.sizeBytes,
                    errorMessage = null,
                )
            }
            when (val result = downloader.download(
                fileName = release.file,
                expectedSha256 = release.sha256,
                expectedSizeBytes = release.sizeBytes,
                onProgress = { bytesRead, totalBytes ->
                    _state.update { it.copy(bytesRead = bytesRead, totalBytes = totalBytes) }
                },
            )) {
                is UpdateDownloader.Result.Success -> {
                    if (installer.screenTimeInstalls()) {
                        _state.update { it.copy(phase = UpdatePhase.INSTALLING, bytesRead = result.sizeBytes) }
                        if (installer.installWithScreenTime(result.file)) {
                            _state.update { it.copy(phase = UpdatePhase.SILENT) }
                            return@launch
                        }
                    }
                    // No Screen Time here, or it said no: the system installer.
                    _state.update {
                        it.copy(
                            downloadedFile = result.file,
                            bytesRead = result.sizeBytes,
                            phase = if (installer.canRequestPackageInstalls()) {
                                UpdatePhase.READY_TO_INSTALL
                            } else {
                                UpdatePhase.NEEDS_PERMISSION
                            },
                        )
                    }
                }

                is UpdateDownloader.Result.Failure -> {
                    // The downloader already deleted any partial file.
                    _state.update {
                        it.copy(
                            phase = UpdatePhase.ERROR,
                            errorMessage = result.message,
                            downloadedFile = null,
                        )
                    }
                }
            }
        }
    }

    /** User tapped Install on the READY_TO_INSTALL dialog. */
    fun install() {
        val file = _state.value.downloadedFile ?: return
        if (!installer.canRequestPackageInstalls()) {
            _state.update { it.copy(phase = UpdatePhase.NEEDS_PERMISSION) }
            return
        }
        installer.installApk(file)
        _state.update { it.copy(phase = UpdatePhase.SILENT) }
    }

    /** Re-check the unknown-sources permission after the user returned. */
    fun recheckInstallPermission() {
        if (_state.value.phase != UpdatePhase.NEEDS_PERMISSION) return
        if (installer.canRequestPackageInstalls()) {
            _state.update { it.copy(phase = UpdatePhase.READY_TO_INSTALL) }
        }
    }

    /** Open the system "install unknown apps" settings page (plain guidance). */
    fun openInstallSettings() {
        installer.openUnknownSourcesSettings()
    }

    /** Dismiss any update dialog — the flow goes quiet until next launch. */
    fun dismiss() {
        _state.value.available?.let { dismissedFile = it.file }
        _state.update {
            it.copy(
                phase = UpdatePhase.SILENT,
                available = null,
                downloadedFile = null,
                errorMessage = null,
            )
        }
    }
}

/**
 * The footer status after a check that found nothing newer: up to date says
 * so; "no release" (404, or a 429 rate limit) and failures keep what an
 * earlier check learned, and only on the first answer become up to date /
 * unknown.
 */
internal fun statusAfter(check: UpdateCheck, previous: VersionStatus): VersionStatus = when {
    check is UpdateCheck.UpToDate -> VersionStatus.UP_TO_DATE
    previous != VersionStatus.CHECKING -> previous
    check is UpdateCheck.NoRelease -> VersionStatus.UP_TO_DATE
    else -> VersionStatus.UNKNOWN
}

/** Re-check at most this often when the app comes back to the front (D36). */
const val RECHECK_INTERVAL_MS: Long = 30 * 60 * 1000L

/** Phases where nothing is in progress, so an update offer may open. */
private val OFFERABLE_PHASES = setOf(UpdatePhase.SILENT, UpdatePhase.AVAILABLE, UpdatePhase.AVAILABLE_DEFERRED)

/** Simple ViewModel factory — manual DI, no Hilt (D29). */
class UpdateViewModelFactory(
    private val api: WordGamesApi,
    private val checker: UpdateChecker,
    private val downloader: UpdateDownloader,
    private val installer: ApkInstaller,
    private val installedVersionCode: Int,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(UpdateViewModel::class.java)) {
            "Unknown model class: ${modelClass.name}"
        }
        return UpdateViewModel(api, checker, downloader, installer, installedVersionCode) as T
    }
}