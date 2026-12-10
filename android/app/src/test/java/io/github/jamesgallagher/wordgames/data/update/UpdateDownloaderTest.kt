package io.github.jamesgallagher.wordgames.data.update

import io.github.jamesgallagher.wordgames.testing.FakeReleaseServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Class test: [UpdateDownloader] (Stage B4 / D17). The HTTP boundary is faked
 * with an OkHttp [Interceptor] that serves a REAL temp file (AGENTS.md D26 —
 * only the network is faked); the download writes, chunked progress reads and
 * the SHA-256 verification all run for real over real bytes in a real temp
 * directory. No live network.
 */
class UpdateDownloaderTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** SHA-256 of the UTF-8 bytes "wordgames-b4-test-payload" — computed
     *  independently of the code under test (openssl/PowerShell), so the
     *  match test proves the REAL digest, not a self-referential one. */
    private val payloadSha256 =
        "b8ad4f146e93fb54a06189192c8490da0d87ab303bd5973727482c98d3ed37b6"
    private val payload = "wordgames-b4-test-payload".toByteArray(Charsets.UTF_8)

    private lateinit var downloadDir: File

    private fun clientServing(server: FakeReleaseServer): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(server).build()

    private fun writeSourceFile(bytes: ByteArray): File =
        temp.newFile("source-${bytes.hashCode()}.bin").apply { writeBytes(bytes) }

    // ------------------------------------------------------------------
    // SHA-256 verification — the reviewer's explicit checklist item.
    // ------------------------------------------------------------------

    @Test
    fun `matching sha256 accepts the download and lands the verified file`() = runBlocking {
        downloadDir = temp.newFolder("cache")
        val source = writeSourceFile(payload)
        val downloader = UpdateDownloader(
            client = clientServing(FakeReleaseServer(source)),
            baseUrl = "https://wordgames.example.com",
            downloadDir = downloadDir,
        )

        val result = downloader.download(
            fileName = "app-release.apk",
            expectedSha256 = payloadSha256,
            expectedSizeBytes = payload.size.toLong(),
            onProgress = { _, _ -> },
        )

        assertTrue("expected Success but got $result", result is UpdateDownloader.Result.Success)
        result as UpdateDownloader.Result.Success
        assertTrue(result.file.exists())
        assertEquals("app-release.apk", result.file.name)
        assertArrayEquals(payload, result.file.readBytes())
        assertEquals(payload.size.toLong(), result.sizeBytes)
        // No .part leftover after a successful download.
        assertEquals(1, result.file.parentFile!!.list()!!.size)
    }

    @Test
    fun `sha256 mismatch rejects the download, deletes the file and errors`() = runBlocking {
        downloadDir = temp.newFolder("cache")
        val source = writeSourceFile(payload)
        val downloader = UpdateDownloader(
            client = clientServing(FakeReleaseServer(source)),
            baseUrl = "https://wordgames.example.com",
            downloadDir = downloadDir,
        )

        val result = downloader.download(
            fileName = "app-release.apk",
            // A digest of DIFFERENT bytes — the real digest over the real
            // downloaded bytes must not match it.
            expectedSha256 = "0".repeat(64),
            expectedSizeBytes = payload.size.toLong(),
            onProgress = { _, _ -> },
        )

        assertTrue("expected Failure but got $result", result is UpdateDownloader.Result.Failure)
        val message = (result as UpdateDownloader.Result.Failure).message
        assertTrue("failure must name the sha256 mismatch: $message", message.contains("sha256 mismatch"))
        // The rejected file is deleted — nothing unverified is left behind.
        val downloads = File(downloadDir, "downloads")
        assertTrue(
            "no file may survive a sha256 mismatch",
            downloads.listFiles().isNullOrEmpty(),
        )
    }

    // ------------------------------------------------------------------
    // Progress + failure behaviour.
    // ------------------------------------------------------------------

    @Test
    fun `progress events report bytes read against the content length`() = runBlocking {
        downloadDir = temp.newFolder("cache")
        // 10400 bytes repeating the payload pattern; the fake stream caps
        // reads at 4096, so the real chunked reader must emit ≥3 events.
        val content = ByteArray(10_400) { payload[it % payload.size] }
        val source = writeSourceFile(content)
        val events = mutableListOf<Pair<Long, Long>>()
        val downloader = UpdateDownloader(
            client = clientServing(FakeReleaseServer(source, chunkCap = 4096)),
            baseUrl = "https://wordgames.example.com",
            downloadDir = downloadDir,
        )

        val result = downloader.download(
            fileName = "app-release.apk",
            expectedSha256 = MessageDigest.getInstance("SHA-256")
                .digest(content).joinToString("") { "%02x".format(it) },
            expectedSizeBytes = content.size.toLong(),
            onProgress = { read, total -> events += read to total },
        )

        assertTrue(result is UpdateDownloader.Result.Success)
        assertTrue("expected chunked progress events, got $events", events.size >= 3)
        events.forEach { (_, total) -> assertEquals(content.size.toLong(), total) }
        assertEquals(content.size.toLong(), events.last().first)
    }

    @Test
    fun `missing Content-Length falls back to the manifest size_bytes for progress`() = runBlocking {
        downloadDir = temp.newFolder("cache")
        val source = writeSourceFile(payload)
        val events = mutableListOf<Pair<Long, Long>>()
        val downloader = UpdateDownloader(
            client = clientServing(FakeReleaseServer(source, contentLengthHeader = null)),
            baseUrl = "https://wordgames.example.com",
            downloadDir = downloadDir,
        )

        downloader.download(
            fileName = "app-release.apk",
            expectedSha256 = payloadSha256,
            expectedSizeBytes = payload.size.toLong(),
            onProgress = { read, total -> events += read to total },
        )

        assertTrue(events.isNotEmpty())
        events.forEach { (_, total) -> assertEquals(payload.size.toLong(), total) }
    }

    @Test
    fun `network failure yields an error state and leaves no partial file`() = runBlocking {
        downloadDir = temp.newFolder("cache")
        val source = writeSourceFile(payload)
        val downloader = UpdateDownloader(
            client = clientServing(FakeReleaseServer(source, networkFailure = IOException("device offline"))),
            baseUrl = "https://wordgames.example.com",
            downloadDir = downloadDir,
        )

        val result = downloader.download(
            fileName = "app-release.apk",
            expectedSha256 = payloadSha256,
            expectedSizeBytes = payload.size.toLong(),
            onProgress = { _, _ -> },
        )

        assertTrue("expected Failure but got $result", result is UpdateDownloader.Result.Failure)
        assertEquals("device offline", (result as UpdateDownloader.Result.Failure).message)
        val downloads = File(downloadDir, "downloads")
        assertTrue("no partial file may survive a network failure", downloads.listFiles().isNullOrEmpty())
    }

    @Test
    fun `non-200 response fails without writing anything`() = runBlocking {
        downloadDir = temp.newFolder("cache")
        val source = writeSourceFile(payload)
        val downloader = UpdateDownloader(
            client = clientServing(FakeReleaseServer(source, responseCode = 500)),
            baseUrl = "https://wordgames.example.com",
            downloadDir = downloadDir,
        )

        val result = downloader.download(
            fileName = "app-release.apk",
            expectedSha256 = payloadSha256,
            expectedSizeBytes = payload.size.toLong(),
            onProgress = { _, _ -> },
        )

        assertTrue("expected Failure but got $result", result is UpdateDownloader.Result.Failure)
        assertEquals("server returned HTTP 500", (result as UpdateDownloader.Result.Failure).message)
        val downloads = File(downloadDir, "downloads")
        assertTrue(downloads.listFiles().isNullOrEmpty())
    }

    @Test
    fun `a traversal-style file name is refused outright`() = runBlocking {
        downloadDir = temp.newFolder("cache")
        val downloader = UpdateDownloader(
            client = OkHttpClient(),
            baseUrl = "https://wordgames.example.com",
            downloadDir = downloadDir,
        )
        val thrown = runCatching {
            downloader.download("../evil.apk", payloadSha256, 1L) { _, _ -> }
        }
        assertTrue(thrown.exceptionOrNull() is IllegalArgumentException)
    }
}