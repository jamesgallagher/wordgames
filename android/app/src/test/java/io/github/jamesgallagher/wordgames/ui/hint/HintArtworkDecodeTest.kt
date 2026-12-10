package io.github.jamesgallagher.wordgames.ui.hint

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Base64

/**
 * Class coverage for the "loading conflated with terminal failure" class
 * (AGENTS.md rule 6) on the artwork path, Stage B3 card criterion D9:
 * "Missing/undecodable artwork → documented 'Artwork unavailable'
 * placeholder".
 *
 * **Real decode, no mocks** (D26): garbage bytes are written to a real file
 * and handed to the real [decodeArtwork] → `BitmapFactory.decodeFile`. The
 * invalid-data branch returns null from the platform decoder itself; nothing
 * of ours is faked. `@GraphicsMode(NATIVE)` makes Robolectric use the real
 * native Skia decoder rather than the legacy shadow that hands back a
 * placeholder Bitmap for any input (which would make this test unable to
 * observe a decode failure at all).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HintArtworkDecodeTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = File(
            System.getProperty("java.io.tmpdir"),
            "hint-artwork-decode-${System.nanoTime()}",
        ).apply { mkdirs() }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun file(name: String, bytes: ByteArray): String =
        File(dir, name).apply { writeBytes(bytes) }.absolutePath

    /** 1×1 opaque PNG — the smallest genuinely decodable image. */
    private val validPng: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    )

    @Test
    fun `valid image bytes decode to the loaded state`() {
        // Guards the assertion below from being vacuous: the same code path
        // succeeds on real image data, so "Unavailable" really distinguishes.
        val state = decodeArtwork(file("good.png", validPng))
        assertTrue("expected Loaded, got $state", state is ArtworkUiState.Loaded)
        val image = (state as ArtworkUiState.Loaded).image
        assertEquals(1, image.width)
        assertEquals(1, image.height)
    }

    @Test
    fun `corrupt image bytes decode to the documented unavailable state`() {
        // Bytes that are not any image format: BitmapFactory returns null.
        val garbage = ByteArray(512) { (it * 37 + 11).toByte() }
        assertEquals(
            ArtworkUiState.Unavailable,
            decodeArtwork(file("corrupt.jpg", garbage)),
        )
    }

    @Test
    fun `truncated jpeg header decodes to the documented unavailable state`() {
        // The fake API's image payload shape (JPEG SOI marker only) — a file
        // that exists but carries no usable image data.
        assertEquals(
            ArtworkUiState.Unavailable,
            decodeArtwork(file("truncated.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte()))),
        )
    }

    @Test
    fun `a missing artwork file decodes to the documented unavailable state`() {
        // The cache can hand back a path whose file vanished (or never
        // existed) — the decoder throws and the state is still terminal.
        assertEquals(
            ArtworkUiState.Unavailable,
            decodeArtwork(File(dir, "absent.jpg").absolutePath),
        )
    }
}
