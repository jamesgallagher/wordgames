package io.github.jamesgallagher.wordgames.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.appDataStore: DataStore<Preferences> by preferencesDataStore(name = "wordgames")

/**
 * App state that outlives a process (DataStore preferences). B1 stores the
 * selected game key; later stages (B2–B4) build on the same store.
 *
 * Note: androidx allows only one DataStore instance per preferences file per
 * JVM, so production code creates it once through the [Context] delegate.
 *
 * The [DataStore] is injectable so tests can point at a real, isolated
 * preferences file instead of the app's own (AGENTS.md D26: DataStore is
 * never mocked).
 */
class AppPreferences internal constructor(
    private val store: DataStore<Preferences>,
) {

    constructor(context: Context) : this(context.appDataStore)

    /** Key of the game the player last opened, if any. */
    val selectedGameKey: Flow<String?> = store.data.map { it[Keys.SELECTED_GAME_KEY] }

    suspend fun setSelectedGameKey(key: String?) {
        store.edit { prefs ->
            if (key == null) {
                prefs.remove(Keys.SELECTED_GAME_KEY)
            } else {
                prefs[Keys.SELECTED_GAME_KEY] = key
            }
        }
    }

    private object Keys {
        val SELECTED_GAME_KEY = stringPreferencesKey("selected_game_key")
    }
}
