package io.github.jamesgallagher.wordgames.data

import kotlinx.serialization.json.Json

/**
 * The one JSON configuration used for parsing server payloads and for
 * cache round-trips.
 *
 * - [Json.ignoreUnknownKeys] — the registry is server-driven (D13): new games
 *   and new fields must not crash the app.
 * - [Json.coerceInputValues] — a JSON null where the model declares a default
 *   falls back to the default instead of throwing.
 */
object WordGamesJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }
}
