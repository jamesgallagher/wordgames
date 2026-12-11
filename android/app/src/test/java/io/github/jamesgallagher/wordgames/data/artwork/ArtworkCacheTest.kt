package io.github.jamesgallagher.wordgames.data.artwork

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * W2: the artwork cache is game-keyed so Connections and Wordle artwork for the
 * same Melbourne date never collide, and Connections keeps its legacy filename
 * (already-cached files are not orphaned by the upgrade). Real file IO under
 * Robolectric (AGENTS.md D26: the cache is our own storage — never mocked).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ArtworkCacheTest {

    private lateinit var filesDir: File
    private lateinit var cache: FileArtworkCache
    private val date = "2026-12-09"

    @Before
    fun setUp() {
        filesDir = File(
            ApplicationProvider.getApplicationContext<Application>().filesDir,
            "artwork-test",
        )
        filesDir.deleteRecursively()
        cache = FileArtworkCache(filesDir)
    }

    @After
    fun tearDown() {
        filesDir.deleteRecursively()
    }

    @Test
    fun `connections artwork keeps the legacy unprefixed filename`() = runBlocking {
        // No game argument → the default (connections) → the historical name.
        val path = cache.save(date, byteArrayOf(1, 2, 3))
        assertEquals(File(filesDir, "hint-artwork/hint-$date.jpg").absolutePath, path)
        assertEquals(path, cache.path(date)) // default game = connections
        assertEquals(path, cache.path(date, GAME_KEY_CONNECTIONS))
    }

    @Test
    fun `wordle artwork is game-prefixed`() = runBlocking {
        val path = cache.save(date, byteArrayOf(4, 5, 6), GAME_KEY_WORDLE)
        assertEquals(File(filesDir, "hint-artwork/hint-wordle-$date.jpg").absolutePath, path)
        assertEquals(path, cache.path(date, GAME_KEY_WORDLE))
    }

    @Test
    fun `same date, two games — no collision`() = runBlocking {
        val connectionsPath = cache.save(date, byteArrayOf(1), GAME_KEY_CONNECTIONS)
        val wordlePath = cache.save(date, byteArrayOf(2), GAME_KEY_WORDLE)
        // Distinct files for the same date.
        assertTrue(connectionsPath != wordlePath)
        assertEquals(connectionsPath, cache.path(date, GAME_KEY_CONNECTIONS))
        assertEquals(wordlePath, cache.path(date, GAME_KEY_WORDLE))
        // Each game's bytes are its own (neither overwrote the other).
        assertTrue(File(connectionsPath).readBytes().contentEquals(byteArrayOf(1)))
        assertTrue(File(wordlePath).readBytes().contentEquals(byteArrayOf(2)))
    }

    @Test
    fun `a legacy cached connections file is not orphaned by the upgrade`() = runBlocking {
        // Simulate a file an existing install cached BEFORE the W2 upgrade: the
        // unprefixed hint-{date}.jpg. The connections path (default game) must
        // still find it — already-cached artwork is not orphaned.
        val dir = File(filesDir, "hint-artwork").apply { mkdirs() }
        val legacy = File(dir, "hint-$date.jpg")
        legacy.writeBytes(byteArrayOf(9, 9, 9))

        assertEquals(legacy.absolutePath, cache.path(date)) // default = connections
        assertNull(cache.path(date, GAME_KEY_WORDLE)) // wordle has no file yet
    }

    @Test
    fun `path returns null when nothing is cached for the game`() = runBlocking {
        assertNull(cache.path(date, GAME_KEY_WORDLE))
        assertNull(cache.path(date))
    }
}