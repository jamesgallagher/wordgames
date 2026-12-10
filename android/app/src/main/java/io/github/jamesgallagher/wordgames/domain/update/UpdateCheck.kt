package io.github.jamesgallagher.wordgames.domain.update

import io.github.jamesgallagher.wordgames.domain.ReleaseInfo

/**
 * Result of the launch version check (Stage B4 / decision D17). Pure domain
 * state — no Android dependencies — so [UpdateChecker] is fully unit-testable.
 */
sealed interface UpdateCheck {

    /** The server's release is newer than the installed app: offer it. */
    data class UpdateAvailable(
        val versionName: String,
        val file: String,
        val sha256: String,
        val sizeBytes: Long,
    ) : UpdateCheck

    /** Installed versionCode >= the server's: nothing to do. */
    data object UpToDate : UpdateCheck

    /**
     * No release published yet (server 404) — or the check was rate-limited
     * (429). Both mean "skip silently": no dialog, no error (D17).
     */
    data object NoRelease : UpdateCheck

    /** The check itself failed (network, malformed payload, ...). */
    data class Error(val message: String) : UpdateCheck
}

/**
 * Pure comparison of the server release against the installed versionCode.
 * The updater only ever offers strictly newer builds — the same-key rule
 * (D17) means versionCode continuity is what keeps installs monotonic.
 */
class UpdateChecker {

    /** Newer server release → [UpdateCheck.UpdateAvailable]; else up to date. */
    fun check(release: ReleaseInfo, installedVersionCode: Int): UpdateCheck =
        if (release.versionCode > installedVersionCode) {
            UpdateCheck.UpdateAvailable(
                versionName = release.versionName,
                file = release.file,
                sha256 = release.sha256,
                sizeBytes = release.sizeBytes,
            )
        } else {
            UpdateCheck.UpToDate
        }

    /**
     * Maps a failure of the version-check HTTP call to an [UpdateCheck]:
     * 404 ("no release yet") and 429 (rate-limited) both skip silently as
     * [UpdateCheck.NoRelease]; anything else is an [UpdateCheck.Error]. The
     * launch flow treats NoRelease and Error alike as "stay silent" — an
     * update check must never interrupt gameplay — but the distinction is
     * kept for logging/test clarity.
     */
    fun classifyCheckFailure(error: Throwable): UpdateCheck = when {
        error is retrofit2.HttpException &&
            (error.code() == HTTP_NOT_FOUND || error.code() == HTTP_TOO_MANY_REQUESTS) ->
            UpdateCheck.NoRelease

        else -> UpdateCheck.Error(error.message ?: "update check failed")
    }

    companion object {
        const val HTTP_NOT_FOUND = 404
        const val HTTP_TOO_MANY_REQUESTS = 429
    }
}