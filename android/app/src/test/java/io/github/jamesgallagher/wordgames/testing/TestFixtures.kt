package io.github.jamesgallagher.wordgames.testing

import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.remote.dto.GamesResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse

/**
 * Recorded API payloads under ``src/test/resources/fixtures``. Shapes mirror
 * ``server/app/api.py`` responses (derived from ``server/tests/fixtures``
 * shapes); tests never hit the live network (AGENTS.md D26).
 */
object TestFixtures {

    fun json(fileName: String): String =
        TestFixtures::class.java.getResourceAsStream("/fixtures/$fileName")
            ?.use { it.reader().readText() }
            ?: error("missing fixture: $fileName")

    /** Registry with an available game, an unavailable game, and an unknown
     *  game key carrying fields the app has never seen (D13 robustness). */
    fun games(): GamesResponse =
        WordGamesJson.json.decodeFromString(json("games.json"))

    /** Registry entry missing every optional field. */
    fun gamesMinimal(): GamesResponse =
        WordGamesJson.json.decodeFromString(json("games-minimal.json"))

    /** Full Connections puzzle payload (16 words, 4 categories). */
    fun puzzle(): PuzzleResponse =
        WordGamesJson.json.decodeFromString(json("puzzle-2026-12-09.json"))

    /** Puzzle payload with nyt_id/editor/categories missing. */
    fun puzzleMinimal(): PuzzleResponse =
        WordGamesJson.json.decodeFromString(json("puzzle-minimal.json"))

    /** Hint payload including a null reveal word. */
    fun hint(): HintResponse =
        WordGamesJson.json.decodeFromString(json("hint-2026-12-09.json"))

    /** Raw hint JSON text, for cache round-trip assertions. */
    fun hintRaw(): String = json("hint-2026-12-09.json")

    /** Raw puzzle JSON text, for cache round-trip assertions. */
    fun puzzleRaw(): String = json("puzzle-2026-12-09.json")
}
