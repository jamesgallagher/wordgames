package io.github.jamesgallagher.wordgames.data.artwork

import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import kotlinx.coroutines.CoroutineDispatcher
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
 *
 * W2: the cache is **game-keyed** so Connections and Wordle artwork for the
 * same Melbourne date never collide. [game] defaults to
 * [GAME_KEY_CONNECTIONS], which keeps every existing Connections call site
 * (and the on-disk filename) unchanged — see [FileArtworkCache].
 */
interface ArtworkCache {

    /** Path of the cached artwork for [date] of [game], or null when nothing is cached. */
    suspend fun path(date: String, game: String = GAME_KEY_CONNECTIONS): String?

    /** Store [bytes] for [date] of [game]; returns the local path the UI loads. */
    suspend fun save(date: String, bytes: ByteArray, game: String = GAME_KEY_CONNECTIONS): String
}

/**
 * Production [ArtworkCache]: one JPEG per Melbourne date **per game** under the
 * app's private files dir. Per-date files are kept — the card asks for no
 * aggressive cleanup, and a day's artwork is a few hundred kilobytes.
 *
 * **Filename scheme + backward compatibility (W2).** Connections keeps its
 * historical filename ``hint-{date}.jpg`` so already-cached Connections files
 * are *not* orphaned by the upgrade — an existing install's cached artwork is
 * still found on first launch after the update. Every other game is prefixed
 * with its registry key: ``hint-{game}-{date}.jpg`` (e.g. Wordle →
 * ``hint-wordle-{date}.jpg``). The key prefix makes same-date artwork for two
 * games impossible to collide, and a game the app has never seen still gets a
 * distinct, deterministic file.
 */
class FileArtworkCache(
    private val filesDir: File,
    /**
     * Dispatcher for the file operations — [Dispatchers.IO] in production
     * (unchanged); tests inject a deterministic test dispatcher so the cache
     * work runs on the test scheduler.
     */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ArtworkCache {

    private val directory: File
        get() = File(filesDir, "hint-artwork").apply { if (!exists()) mkdirs() }

    private fun fileFor(date: String, game: String): File {
        // Connections keeps the legacy unprefixed name (backward compat);
        // every other game is namespaced by its registry key.
        val name = if (game == GAME_KEY_CONNECTIONS) "hint-$date.jpg" else "hint-$game-$date.jpg"
        return File(directory, name)
    }

    override suspend fun path(date: String, game: String): String? = withContext(ioDispatcher) {
        fileFor(date, game).takeIf { it.isFile }?.absolutePath
    }

    override suspend fun save(date: String, bytes: ByteArray, game: String): String =
        withContext(ioDispatcher) {
            val file = fileFor(date, game)
            file.writeBytes(bytes)
            file.absolutePath
        }
}