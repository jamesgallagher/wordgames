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

    private val base = Typography().labelLarge

    private inner class Tile(screenDp: Int, fontScale: Float = 1f) {
        val density = Density(2.625f, fontScale)

        // Screen minus 12 dp margins and three 6 dp gaps, over 4 tiles, minus 4 dp padding.
        val width = with(density) { ((screenDp - 24 - 18) / 4f - 8f).dpToPx() }
        val height = with(density) { 56f.dpToPx() }
        val measurer = TextMeasurer(
            createFontFamilyResolver(ApplicationProvider.getApplicationContext<Application>()),
            density,
            LayoutDirection.Ltr,
        )

        private fun Float.dpToPx() = (this * density.density).toInt()

        fun fit(content: String) = fitTileText(content, base, width, height, measurer, density)

        fun draw(fitted: FittedTileText): TextLayoutResult = measurer.measure(
            fitted.text,
            fitted.style,
            softWrap = false,
            constraints = Constraints(maxWidth = width, maxHeight = height),
        )
    }

    @Test
    fun `the old wrapping split a long word`() {
        val tile = Tile(screenDp = 360)
        val wrapped = tile.measurer.measure(
            "FRANKINCENSE",
            base,
            constraints = Constraints(maxWidth = tile.width),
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
        val fitted = Tile(screenDp = 360).fit("PALO SANTO")
        assertEquals("PALO\nSANTO", fitted.text)
        assertEquals(base, fitted.style)
    }

    @Test
    fun `text that already fits is left alone`() {
        val tile = Tile(screenDp = 360)
        assertEquals(FittedTileText("PARER", base), tile.fit("PARER"))
        assertEquals(FittedTileText("UP TO", base), tile.fit("UP TO"))
    }

    @Test
    fun `a long word shrinks no more than it needs to`() {
        val tile = Tile(screenDp = 360)
        val drawn = tile.draw(tile.fit("FRANKINCENSE"))
        assertTrue(drawn.size.width > tile.width * 0.93f)
    }

    @Test
    fun `layouts never split a word`() {
        assertEquals(listOf("MERRY-GO-ROUND"), tileTextLayouts("MERRY-GO-ROUND"))
        assertEquals(listOf("A B C", "A\nB C", "A B\nC"), tileTextLayouts(" A  B C "))
    }
}
