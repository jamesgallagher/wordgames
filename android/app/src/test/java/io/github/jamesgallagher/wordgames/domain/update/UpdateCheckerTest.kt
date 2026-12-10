package io.github.jamesgallagher.wordgames.domain.update

import io.github.jamesgallagher.wordgames.domain.ReleaseInfo
import io.github.jamesgallagher.wordgames.testing.FakeWordGamesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import java.io.IOException

/**
 * Class test: [UpdateChecker] — the pure launch version-check logic (Stage
 * B4 / D17). No Android, no network: the newer/same/older matrix plus the
 * 404/429 "skip silently" classification of check failures.
 */
class UpdateCheckerTest {

    private val checker = UpdateChecker()

    private fun release(versionCode: Int) = ReleaseInfo(
        versionCode = versionCode,
        versionName = "0.$versionCode.0",
        file = "app-release.apk",
        sha256 = "a".repeat(64),
        sizeBytes = 4096L,
    )

    @Test
    fun `newer server release offers the update with manifest details`() {
        val check = checker.check(release(versionCode = 2), installedVersionCode = 1)
        assertTrue(check is UpdateCheck.UpdateAvailable)
        check as UpdateCheck.UpdateAvailable
        assertEquals("0.2.0", check.versionName)
        assertEquals("app-release.apk", check.file)
        assertEquals("a".repeat(64), check.sha256)
        assertEquals(4096L, check.sizeBytes)
    }

    @Test
    fun `same version code stays up to date`() {
        assertEquals(UpdateCheck.UpToDate, checker.check(release(1), installedVersionCode = 1))
    }

    @Test
    fun `older server release stays up to date — never offers a downgrade`() {
        // The same-key rule (D17) keeps versionCode monotonic: an older
        // server row must never trigger an "update".
        assertEquals(UpdateCheck.UpToDate, checker.check(release(1), installedVersionCode = 7))
    }

    @Test
    fun `404 no-release-yet classifies as silent NoRelease`() {
        val check = checker.classifyCheckFailure(FakeWordGamesApi.httpError(404))
        assertEquals(UpdateCheck.NoRelease, check)
    }

    @Test
    fun `429 rate-limit classifies as silent NoRelease — skip gracefully`() {
        val check = checker.classifyCheckFailure(FakeWordGamesApi.httpError(429))
        assertEquals(UpdateCheck.NoRelease, check)
    }

    @Test
    fun `other HTTP failures classify as Error`() {
        val check = checker.classifyCheckFailure(FakeWordGamesApi.httpError(500))
        assertTrue(check is UpdateCheck.Error)
    }

    @Test
    fun `transport failures classify as Error`() {
        val check = checker.classifyCheckFailure(FakeWordGamesApi.offline())
        assertTrue(check is UpdateCheck.Error)
        assertEquals("unable to resolve host", (check as UpdateCheck.Error).message)
    }

    @Test
    fun `a genuine HttpException for 404 is what Retrofit raises — sanity`() {
        // Guards the classification against a fake that stopped matching the
        // real retrofit2.HttpException shape (AGENTS.md D26).
        val error = FakeWordGamesApi.httpError(404)
        assertTrue(error is HttpException)
        assertEquals(404, error.code())
        assertEquals(UpdateCheck.NoRelease, checker.classifyCheckFailure(error))
    }
}