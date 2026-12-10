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

    /** Verified, but the app lacks REQUEST_INSTALL_PACKAGES permission. */
    NEEDS_PERMISSION,

    /** Download/verify failed — show the error with a retry. */
    ERROR,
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
) : ViewModel() {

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

    /** Launch-time version check. Call once (e.g. from a LaunchedEffect). */
    fun checkForUpdate() {
        viewModelScope.launch {
            _state.update { it.copy(phase = UpdatePhase.CHECKING) }
            val check = try {
                val release: VersionResponse = api.appVersion()
                checker.check(release.toDomain(), installedVersionCode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 404/429 → NoRelease; anything else → Error. Both are silent
                // at launch: an update check must never block the game (D17).
                checker.classifyCheckFailure(e)
            }
            _state.update { state ->
                when (check) {
                    is UpdateCheck.UpdateAvailable -> state.copy(
                        // Defer while gameplay is active (rule-6 gate): the
                        // offer is retained, not lost, and surfaces when the
                        // user returns to a non-gameplay surface.
                        phase = if (gameplayActive) {
                            UpdatePhase.AVAILABLE_DEFERRED
                        } else {
                            UpdatePhase.AVAILABLE
                        },
                        available = check,
                    )

                    else -> state.copy(
                        phase = UpdatePhase.SILENT,
                        available = null,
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