package io.github.jamesgallagher.wordgames.testing

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Fake at the **release-download HTTP boundary** (AGENTS.md D26): an OkHttp
 * [Interceptor] that serves a REAL temp file instead of hitting the network.
 * The download stream, chunked progress reads and SHA-256 verification in
 * [io.github.jamesgallagher.wordgames.data.update.UpdateDownloader] all run
 * for real on top of it. Fields are mutable so a test can flip the boundary
 * (e.g. fail once, then recover) mid-scenario.
 */
class FakeReleaseServer(
    var contentFile: File,
    var contentLengthHeader: String? = contentFile.length().toString(),
    var chunkCap: Int = Int.MAX_VALUE,
    var networkFailure: IOException? = null,
    var responseCode: Int = 200,
) : Interceptor {

    /** The URL the downloader asked for — proves endpoint construction. */
    var lastRequestUrl: String? = null

    override fun intercept(chain: Interceptor.Chain): Response {
        networkFailure?.let { throw it }
        val request: Request = chain.request()
        lastRequestUrl = request.url.toString()
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(responseCode)
            .message(if (responseCode == 200) "OK" else "Internal Server Error")
        if (responseCode != 200) {
            return builder.body("".toResponseBody()).build()
        }
        contentLengthHeader?.let { builder.header("Content-Length", it) }
        return builder.body(ChunkedFileBody(contentFile, chunkCap)).build()
    }

    /** A ResponseBody whose stream hands out at most [chunkCap] bytes per
     *  read — the real chunked reader must cope with partial reads.
     *  (OkHttp 4.12: [ResponseBody.byteStream] is final and derives from
     *  [source], so the chunking lives in the BufferedSource.) */
    private class ChunkedFileBody(
        private val file: File,
        private val chunkCap: Int,
    ) : ResponseBody() {

        override fun contentType() = "application/vnd.android.package-archive".toMediaTypeOrNull()

        override fun contentLength(): Long = file.length()

        override fun source(): BufferedSource = ChunkedStream(file, chunkCap).source().buffer()
    }

    private class ChunkedStream(
        private val file: File,
        private val chunkCap: Int,
    ) : InputStream() {
        private val input = FileInputStream(file)
        private val single = byteArrayOf(0)

        override fun read(): Int = read(single, 0, 1)

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val capped = minOf(len, chunkCap)
            if (capped <= 0) return 0
            val scratch = ByteArray(capped)
            val read = input.read(scratch, 0, capped)
            if (read > 0) System.arraycopy(scratch, 0, b, off, read)
            return read
        }

        override fun close() = input.close()
    }
}