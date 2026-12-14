package io.github.jamesgallagher.wordgames.ui.game

import android.app.Application
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real text measurement (native graphics), so the widths are a device's widths. */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TileTextTest {

    private inner class Tile(screenDp: Int, fontScale: Float = 1f) {
        val density = Density(2.625f, fontScale)

        // Screen minus 8 dp margins and three 8 dp gaps, over 4 square tiles.
        val tileWidth = ((screenDp - 16 - 24) / 4f * density.density).toInt()
        val room = (tileWidth * (1 - 2 * TILE_PADDING_SHARE)).toInt()
        val standard = standardTileStyle(Typography().labelLarge, tileWidth, density)
        val measurer = TextMeasurer(
            createFontFamilyResolver(ApplicationProvider.getApplicationContext<Application>()),
            density,
            LayoutDirection.Ltr,
        )

        fun fit(content: String) = fitTileText(content, standard, room, room, measurer, density)

        fun draw(fitted: FittedTileText): TextLayoutResult = measurer.measure(
            fitted.text,
            fitted.style,
            softWrap = false,
            constraints = Constraints(maxWidth = room, maxHeight = room),
        )
    }

    @Test
    fun `the old wrapping split a long word`() {
        val tile = Tile(screenDp = 360)
        val wrapped = tile.measurer.measure(
            "FRANKINCENSE",
            tile.standard,
            constraints = Constraints(maxWidth = tile.room),
        )
        assertTrue(wrapped.lineCount > 1)
    }

    @Test
    fun `single words stay on one line and inside the tile at every size`() {
        val words = listOf(
            "BAH", "DIRECTORY", "SANDALWOOD", "FRANKINCENSE", "MERRY-GO-ROUND",
            "WWWWWWWWWWWWWW", "ANTIDISESTABLISHMENTARIANISM",
        )
        for (screen in listOf(320, 360, 412)) for (scale in listOf(1f, 1.3f, 2f)) {
            val tile = Tile(screen, scale)
            for (word in words) {
                val drawn = tile.draw(tile.fit(word))
                assertEquals("$word at $screen dp x$scale", 1, drawn.lineCount)
                assertTrue("$word at $screen dp x$scale", !drawn.hasVisualOverflow)
            }
        }
    }

    @Test
    fun `phrases break only at a space and use at most two lines`() {
        for (screen in listOf(320, 360, 412)) for (scale in listOf(1f, 1.3f, 2f)) {
            val tile = Tile(screen, scale)
            for (phrase in listOf("PALO SANTO", "BACK TO THE FUTURE", "FRANKINCENSE OIL")) {
                val fitted = tile.fit(phrase)
                val drawn = tile.draw(fitted)
                assertEquals(phrase, fitted.text.replace('\n', ' '))
                assertTrue("$phrase at $screen dp x$scale", drawn.lineCount <= 2)
                assertTrue("$phrase at $screen dp x$scale", !drawn.hasVisualOverflow)
            }
        }
    }

    @Test
    fun `a two-word clue takes two lines at full size rather than shrinking`() {
        val tile = Tile(screenDp = 360)
        assertEquals(FittedTileText("PALO\nSANTO", tile.standard), tile.fit("PALO SANTO"))
    }

    @Test
    fun `text that already fits is left alone`() {
        for (screen in listOf(320, 360, 412)) {
            val tile = Tile(screen)
            for (word in listOf("BAH", "PSHAW", "UP TO", "CANDIDE", "PLAINTIFF", "DIRECTORY")) {
                assertEquals("at $screen dp", FittedTileText(word, tile.standard), tile.fit(word))
            }
        }
    }

    @Test
    fun `the system text size does not change the board`() {
        for (word in listOf("BAH", "DIRECTORY", "FRANKINCENSE", "PALO SANTO")) {
            val normal = Tile(screenDp = 360, fontScale = 1f)
            val large = Tile(screenDp = 360, fontScale = 1.5f)
            assertEquals(normal.fit(word).text, large.fit(word).text)
            assertEquals(
                with(normal.density) { normal.fit(word).style.fontSize.toPx() },
                with(large.density) { large.fit(word).style.fontSize.toPx() },
                0.1f,
            )
        }
    }

    @Test
    fun `a long word shrinks no more than it needs to`() {
        val tile = Tile(screenDp = 360)
        val drawn = tile.draw(tile.fit("FRANKINCENSE"))
        assertTrue(drawn.size.width > tile.room * 0.93f)
    }

    @Test
    fun `layouts never split a word`() {
        assertEquals(listOf("MERRY-GO-ROUND"), tileTextLayouts("MERRY-GO-ROUND"))
        assertEquals(listOf("A B C", "A\nB C", "A B\nC"), tileTextLayouts(" A  B C "))
    }
}
