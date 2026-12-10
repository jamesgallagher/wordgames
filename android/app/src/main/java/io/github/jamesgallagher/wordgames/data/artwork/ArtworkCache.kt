package io.github.jamesgallagher.wordgames.data.artwork

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Boundary for the daily hint artwork file cache (D7: "the app caches current
 * puzzle + hint image locally, playable offline"). The repository fetches the
 * bytes over HTTP (the only mocked boundary) and stores them here; the UI then
 * loads the local file offline. Injected so tests can point at a real,
 * isolated directory — the production implementation is real file IO under
 * Robolectric (AGENTS.md D26: no mock of our own storage).
 */
interface ArtworkCache {

    /** Path of the cached artwork for [date], or null when nothing is cached. */
    suspend fun path(date: String): String?

    /** Store [bytes] for [date]; returns the local path the UI loads. */
    suspend fun save(date: String, bytes: ByteArray): String
}

/**
 * Production [ArtworkCache]: one JPEG per Melbourne date under the app's
 * private files dir (``files/hint-artwork/hint-{date}.jpg``). Per-date files
 * are kept — the card asks for no aggressive cleanup, and a day's artwork is
 * a few hundred kilobytes.
 */
class FileArtworkCache(
    private val filesDir: File,
) : ArtworkCache {

    private val directory: File
        get() = File(filesDir, "hint-artwork").apply { if (!exists()) mkdirs() }

    private fun fileFor(date: String): File = File(directory, "hint-$date.jpg")

    override suspend fun path(date: String): String? = withContext(Dispatchers.IO) {
        fileFor(date).takeIf { it.isFile }?.absolutePath
    }

    override suspend fun save(date: String, bytes: ByteArray): String =
        withContext(Dispatchers.IO) {
            val file = fileFor(date)
            file.writeBytes(bytes)
            file.absolutePath
        }
}