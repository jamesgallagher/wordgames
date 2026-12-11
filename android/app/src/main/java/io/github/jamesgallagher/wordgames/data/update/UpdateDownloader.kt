package io.github.jamesgallagher.wordgames.data.update

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Downloads a published release APK from ``{SERVER_BASE_URL}/releases/{file}``
 * (Stage B4 / decision D17) and verifies it with a REAL SHA-256 digest over
 * the downloaded bytes before anything is offered for install.
 *
 * Contract:
 * - Progress: [onProgress] fires per read chunk with (bytesRead, totalBytes).
 *   The total comes from the response ``Content-Length`` header, falling back
 *   to the manifest's ``size_bytes`` when the server omits it.
 * - Storage: the APK lands in the app's cache directory (``downloads/``
 *   subfolder — cache, not files: an update artifact is re-downloadable and
 *   the system may clear it). A ``.part`` temp file is written first and only
 *   renamed into place after verification succeeds.
 * - SHA-256 mismatch → the download is REJECTED, the file is deleted and a
 *   [Result.Failure] is returned (never install unverified bytes).
 * - Network failure (or a non-200 response) → [Result.Failure]; the partial
 *   file is deleted. The UI offers a user-initiated retry — there is no
 *   automatic retry loop (documented behaviour, Stage B4 card).
 */
class UpdateDownloader(
    private val client: OkHttpClient,
    private val baseUrl: String,
    private val downloadDir: File,
    /**
     * Dispatcher for the download — [Dispatchers.IO] in production (unchanged);
     * tests inject a deterministic test dispatcher so the download work runs on
     * the test scheduler.
     */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    sealed interface Result {
        data class Success(val file: File, val sizeBytes: Long) : Result
        data class Failure(val message: String) : Result
    }

    suspend fun download(
        fileName: String,
        expectedSha256: String,
        expectedSizeBytes: Long,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
    ): Result = withContext(ioDispatcher) {
        // Defence in depth: the server serves bare filenames only, but refuse
        // traversal-ish names outright.
        require(fileName.isNotBlank() && fileName.none { it == '/' || it == '\\' }) {
            "unsafe release file name: $fileName"
        }

        val targetDir = File(downloadDir, "downloads").apply { mkdirs() }
        val partFile = File(targetDir, "$fileName.part")
        val finalFile = File(targetDir, fileName)

        try {
            val request = Request.Builder()
                .url(baseUrl.trimEnd('/') + "/releases/" + fileName)
                .build()
            val response = client.newCall(request).execute()
            response.use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.Failure("server returned HTTP ${resp.code}")
                }
                val body = resp.body ?: return@withContext Result.Failure("empty response body")
                val totalBytes = resp.headers["Content-Length"]?.toLongOrNull()
                    ?: expectedSizeBytes

                val digest = MessageDigest.getInstance("SHA-256")
                var bytesRead = 0L
                partFile.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(CHUNK_BYTES)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            out.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            bytesRead += read
                            onProgress(bytesRead, totalBytes)
                        }
                    }
                }

                val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha256.equals(expectedSha256.trim(), ignoreCase = true)) {
                    partFile.delete()
                    return@withContext Result.Failure(
                        "sha256 mismatch: expected $expectedSha256 but downloaded $actualSha256",
                    )
                }

                // Verified: atomically replace any previous copy and publish.
                finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.delete()
                    return@withContext Result.Failure("could not finalise the downloaded file")
                }
                Result.Success(finalFile, bytesRead)
            }
        } catch (e: IOException) {
            partFile.delete()
            Result.Failure(e.message ?: "download failed")
        }
    }

    private companion object {
        const val CHUNK_BYTES = 8192
    }
}