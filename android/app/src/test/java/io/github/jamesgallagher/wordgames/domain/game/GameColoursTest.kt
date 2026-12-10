package io.github.jamesgallagher.wordgames.domain.game

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Colour-mapping test (decision D5 + research §5b): colourIndex 0–3 must map
 * to Yellow/Green/Blue/Purple with the documented swatch hex values. This is
 * the single source of truth shared by the B2 banners and the B3 hint screen.
 */
class GameColoursTest {

    @Test
    fun `swatches match the documented section 5b values`() {
        assertEquals("Yellow", GameColours.swatch(0).name)
        assertEquals(0xFFF0A81EL, GameColours.swatch(0).argb)
        assertEquals("Green", GameColours.swatch(1).name)
        assertEquals(0xFF4CAA5AL, GameColours.swatch(1).argb)
        assertEquals("Blue", GameColours.swatch(2).name)
        assertEquals(0xFF3D6FD4L, GameColours.swatch(2).argb)
        assertEquals("Purple", GameColours.swatch(3).name)
        assertEquals(0xFF9B7BD4L, GameColours.swatch(3).argb)
    }

    @Test
    fun `names are in difficulty order easiest to hardest`() {
        assertEquals(listOf("Yellow", "Green", "Blue", "Purple"), GameColours.names)
    }

    @Test
    fun `out-of-range indices clamp instead of crashing`() {
        assertEquals(GameColours.swatch(0), GameColours.swatch(-1))
        assertEquals(GameColours.swatch(3), GameColours.swatch(7))
    }
}
