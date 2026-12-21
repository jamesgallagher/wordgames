package io.github.jamesgallagher.wordgames.domain

/**
 * The player's light/dark choice for every game (D58). One app-wide setting,
 * chosen on the home screen; the home screen itself keeps its own look.
 */
enum class Appearance(
    /** Stored value in preferences; never change an existing one. */
    val storageValue: String,
    /** What the Appearance dialog calls it. */
    val label: String,
    /** The line under the label in the Appearance dialog. */
    val description: String,
) {
    System("system", "Match phone", "Follows your phone\u2019s dark mode setting"),
    Light("light", "Light", "Always light"),
    Dark("dark", "Dark", "Always dark"),
    ;

    /** Whether the games are dark, given the phone's own setting. */
    fun isDark(phoneIsDark: Boolean): Boolean = when (this) {
        System -> phoneIsDark
        Light -> false
        Dark -> true
    }

    companion object {
        /** Everyone starts on [System], so nothing changes until the player picks. */
        val DEFAULT = System

        /** The stored value back to a choice; anything unknown or missing is [DEFAULT]. */
        fun fromStorage(value: String?): Appearance =
            entries.firstOrNull { it.storageValue == value } ?: DEFAULT
    }
}
