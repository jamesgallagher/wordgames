package io.github.jamesgallagher.wordgames.domain

import io.github.jamesgallagher.wordgames.ui.menu.appearanceButtonDescription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The light/dark choice (D58): plain rules, no UI. */
class AppearanceTest {

    @Test
    fun `match phone follows the phone, light and dark ignore it`() {
        assertTrue(Appearance.System.isDark(phoneIsDark = true))
        assertFalse(Appearance.System.isDark(phoneIsDark = false))
        assertFalse(Appearance.Light.isDark(phoneIsDark = true))
        assertTrue(Appearance.Dark.isDark(phoneIsDark = false))
    }

    @Test
    fun `default is match phone`() {
        assertEquals(Appearance.System, Appearance.DEFAULT)
    }

    @Test
    fun `stored values round trip and anything unknown is the default`() {
        Appearance.entries.forEach { assertEquals(it, Appearance.fromStorage(it.storageValue)) }
        assertEquals(Appearance.System, Appearance.fromStorage(null))
        assertEquals(Appearance.System, Appearance.fromStorage("sepia"))
    }

    @Test
    fun `stored values never change`() {
        // Renaming one would silently reset every player's choice.
        assertEquals(listOf("system", "light", "dark"), Appearance.entries.map { it.storageValue })
    }

    @Test
    fun `labels and button description`() {
        assertEquals(listOf("Match phone", "Light", "Dark"), Appearance.entries.map { it.label })
        assertEquals("Appearance: Dark", appearanceButtonDescription(Appearance.Dark))
    }
}
