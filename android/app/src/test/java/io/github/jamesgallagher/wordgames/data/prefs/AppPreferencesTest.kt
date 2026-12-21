package io.github.jamesgallagher.wordgames.data.prefs

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import io.github.jamesgallagher.wordgames.domain.Appearance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Real, disk-backed DataStore preferences under Robolectric (AGENTS.md D26:
 * our own persistence is never mocked). Each test writes to its own
 * preferences file under a [TemporaryFolder]; [copyOfPreferencesFile] re-opens
 * the persisted bytes through a brand-new DataStore on a different path, since
 * androidx allows only one DataStore instance per file per JVM.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppPreferencesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var prefsFile: File

    /** DataStore scopes created by this test, released in [tearDown]. */
    private val scopes = mutableListOf<CoroutineScope>()

    @Before
    fun setUp() {
        prefsFile = File(tempFolder.newFolder("data-store"), "wordgames-test.preferences_pb")
    }

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        scopes.clear()
    }

    private fun newDataStore(file: File): DataStore<Preferences> {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scopes += scope
        return PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
    }

    /** The bytes currently on disk, opened as an independent DataStore. */
    private fun copyOfPreferencesFile(): File {
        val copy = File(tempFolder.newFolder("reopened"), "wordgames-test.preferences_pb")
        prefsFile.copyTo(copy, overwrite = true)
        return copy
    }

    @Test
    fun `selected game key is null before anything is written`() = runBlocking {
        val prefs = AppPreferences(newDataStore(prefsFile))

        assertNull(prefs.selectedGameKey.first())
        assertTrue("nothing should be persisted yet", !prefsFile.exists())
    }

    @Test
    fun `setting the selected game key stores it on disk and reads it back`() = runBlocking {
        val prefs = AppPreferences(newDataStore(prefsFile))

        prefs.setSelectedGameKey("connections")

        assertEquals("connections", prefs.selectedGameKey.first())
        assertTrue("write must reach the preferences file", prefsFile.isFile)
        assertTrue("preferences file must not be empty", prefsFile.length() > 0L)
    }

    @Test
    fun `persisted key is readable by a new DataStore over the stored bytes`() = runBlocking {
        AppPreferences(newDataStore(prefsFile)).setSelectedGameKey("strands")

        // Re-open what is actually on disk, not the in-memory DataStore actor.
        val reopened = AppPreferences(newDataStore(copyOfPreferencesFile()))

        assertEquals("strands", reopened.selectedGameKey.first())
    }

    @Test
    fun `setting another key overwrites the stored selection`() = runBlocking {
        val prefs = AppPreferences(newDataStore(prefsFile))

        prefs.setSelectedGameKey("wordle")
        assertEquals("wordle", prefs.selectedGameKey.first())

        prefs.setSelectedGameKey("connections")

        assertEquals("connections", prefs.selectedGameKey.first())
        val reopened = AppPreferences(newDataStore(copyOfPreferencesFile()))
        assertEquals("connections", reopened.selectedGameKey.first())
    }

    @Test
    fun `setting null clears the stored selection, also on disk`() = runBlocking {
        val prefs = AppPreferences(newDataStore(prefsFile))
        prefs.setSelectedGameKey("connections")
        assertEquals("connections", prefs.selectedGameKey.first())

        prefs.setSelectedGameKey(null)

        assertNull(prefs.selectedGameKey.first())
        // The removal is persisted, not just an in-memory default.
        val reopened = AppPreferences(newDataStore(copyOfPreferencesFile()))
        assertNull(reopened.selectedGameKey.first())
    }

    @Test
    fun `player name is unset until saved, then persists`() = runBlocking {
        val prefs = AppPreferences(newDataStore(prefsFile))
        assertNull(prefs.playerName.first())
        assertTrue(prefs.setPlayerName("  Alex   Smith "))
        assertEquals("Alex Smith", prefs.playerName.first())
    }

    @Test
    fun `an unusable player name is not saved`() = runBlocking {
        val prefs = AppPreferences(newDataStore(prefsFile))
        assertEquals(false, prefs.setPlayerName("   "))
        assertNull(prefs.playerName.first())
    }

    @Test
    fun `clean player name trims, collapses spaces and enforces the length`() {
        assertEquals("Sam", cleanPlayerName(" Sam "))
        assertEquals("Jordan Lee", cleanPlayerName("Jordan \t  Lee"))
        assertEquals("Riley", cleanPlayerName("Ri\u0000ley"))
        assertNull(cleanPlayerName(""))
        assertNull(cleanPlayerName("    "))
        assertEquals("a".repeat(20), cleanPlayerName("a".repeat(20)))
        assertNull(cleanPlayerName("a".repeat(21)))
    }

    @Test
    fun `player id is made once and kept`() = runBlocking {
        val prefs = AppPreferences(newDataStore(prefsFile))
        val first = prefs.playerId()
        assertTrue(first.length >= 8)
        assertEquals(first, prefs.playerId())
    }

    @Test
    fun `day roll hour defaults to three and keeps a valid server value`() = runBlocking {
        val prefs = AppPreferences(newDataStore(prefsFile))
        assertEquals(3, prefs.dayRollHour())
        prefs.setDayRollHour(5)
        assertEquals(5, prefs.dayRollHour())
        prefs.setDayRollHour(24) // not an hour: ignored
        assertEquals(5, prefs.dayRollHour())
    }

    @Test
    fun `appearance matches the phone until the player picks one`() = runBlocking {
        val prefs = AppPreferences(newDataStore(prefsFile))
        assertEquals(Appearance.System, prefs.appearance.first())
    }

    @Test
    fun `chosen appearance is stored on disk and survives a reopen`() = runBlocking {
        val prefs = AppPreferences(newDataStore(prefsFile))
        prefs.setAppearance(Appearance.Dark)
        assertEquals(Appearance.Dark, prefs.appearance.first())

        val reopened = AppPreferences(newDataStore(copyOfPreferencesFile()))
        assertEquals(Appearance.Dark, reopened.appearance.first())

        prefs.setAppearance(Appearance.Light)
        assertEquals(Appearance.Light, prefs.appearance.first())
    }
}
