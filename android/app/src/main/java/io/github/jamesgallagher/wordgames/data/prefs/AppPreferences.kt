package io.github.jamesgallagher.wordgames.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.jamesgallagher.wordgames.domain.Appearance
import io.github.jamesgallagher.wordgames.domain.DEFAULT_DAY_ROLL_HOUR
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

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

    /**
     * The player's name, asked once on first open (no sign-in — it is not
     * authenticated). Used for "Well done, Alex" and later the leaderboard.
     * Null until the player has entered one.
     */
    val playerName: Flow<String?> = store.data.map { it[Keys.PLAYER_NAME] }

    /** Saves [raw] after [cleanPlayerName]; returns false (nothing saved) when it is not usable. */
    suspend fun setPlayerName(raw: String): Boolean {
        val name = cleanPlayerName(raw) ?: return false
        store.edit { prefs -> prefs[Keys.PLAYER_NAME] = name }
        return true
    }

    /**
     * A random id for this install, made the first time it is needed and kept
     * (D35). It tells the leaderboard which row is "you" and stops a retry
     * from adding a second row; it is never shown and is not a sign-in.
     */
    suspend fun playerId(): String {
        store.data.first()[Keys.PLAYER_ID]?.let { return it }
        var id = ""
        store.edit { prefs ->
            id = prefs[Keys.PLAYER_ID] ?: UUID.randomUUID().toString().also { prefs[Keys.PLAYER_ID] = it }
        }
        return id
    }

    /** The hour the puzzle day starts, as the server last reported it (D35). */
    suspend fun dayRollHour(): Int = store.data.first()[Keys.DAY_ROLL_HOUR] ?: DEFAULT_DAY_ROLL_HOUR

    suspend fun setDayRollHour(hour: Int) {
        if (hour !in 0..23) return
        store.edit { prefs -> prefs[Keys.DAY_ROLL_HOUR] = hour }
    }

    /** Light, dark or match the phone, for every game (D58). Defaults to matching the phone. */
    val appearance: Flow<Appearance> = store.data.map { Appearance.fromStorage(it[Keys.APPEARANCE]) }

    suspend fun setAppearance(appearance: Appearance) {
        store.edit { prefs -> prefs[Keys.APPEARANCE] = appearance.storageValue }
    }

    private object Keys {
        val SELECTED_GAME_KEY = stringPreferencesKey("selected_game_key")
        val PLAYER_NAME = stringPreferencesKey("player_name")
        val PLAYER_ID = stringPreferencesKey("player_id")
        val DAY_ROLL_HOUR = intPreferencesKey("day_roll_hour")
        val APPEARANCE = stringPreferencesKey("appearance")
    }
}

/** Longest name we keep (fits "Well done, …!" and a leaderboard row). */
const val PLAYER_NAME_MAX_LENGTH = 20

/**
 * A usable player name from what was typed: surrounding spaces trimmed, runs
 * of whitespace collapsed to one space, control characters dropped; null when
 * nothing is left or it is longer than [PLAYER_NAME_MAX_LENGTH].
 */
fun cleanPlayerName(raw: String): String? {
    val cleaned = raw
        .filterNot { it.isISOControl() }
        .trim()
        .replace(Regex("\\s+"), " ")
    if (cleaned.isEmpty() || cleaned.length > PLAYER_NAME_MAX_LENGTH) return null
    return cleaned
}
