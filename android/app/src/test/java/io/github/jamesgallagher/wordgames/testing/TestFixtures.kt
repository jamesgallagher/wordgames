package io.github.jamesgallagher.wordgames.testing

import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.remote.dto.GamesResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.HintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.SudokuResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.StrandsHintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.StrandsPuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.VersionResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.WordleHintResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.WordlePuzzleResponse
import kotlinx.serialization.SerializationException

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

    /** Puzzle payload with source_id/editor/categories missing. */
    fun puzzleMinimal(): PuzzleResponse =
        WordGamesJson.json.decodeFromString(json("puzzle-minimal.json"))

    /** Hint payload including a null reveal word. */
    fun hint(): HintResponse =
        WordGamesJson.json.decodeFromString(json("hint-2026-12-09.json"))

    /** Raw hint JSON text, for cache round-trip assertions. */
    fun hintRaw(): String = json("hint-2026-12-09.json")

    /** Wordle puzzle payload (W1b server shape: date, puzzle_number, editor,
     *  solution, source_id). */
    fun wordle(): WordlePuzzleResponse =
        WordGamesJson.json.decodeFromString(json("wordle-2026-12-09.json"))

    /** Raw Wordle puzzle JSON text, for cache round-trip assertions. */
    fun wordleRaw(): String = json("wordle-2026-12-09.json")

    /** Wordle hint payload: clues + spoiler + artwork URL (W1b server shape). */
    fun wordleHint(): WordleHintResponse =
        WordGamesJson.json.decodeFromString(json("wordle-hint-2026-12-09.json"))

    /** Raw Wordle hint JSON text, for cache round-trip assertions. */
    fun wordleHintRaw(): String = json("wordle-hint-2026-12-09.json")

    /** Strands puzzle payload (T1d server shape: date, number, clue, rows,
     *  crossing/themes with cell paths, valid_words, author). */
    fun strands(): StrandsPuzzleResponse =
        WordGamesJson.json.decodeFromString(json("strands-2026-12-09.json"))

    /** Raw Strands puzzle JSON text, for cache round-trip assertions. */
    fun strandsRaw(): String = json("strands-2026-12-09.json")

    /**
     * Strands hint payload for a **scraped source day** (T5 / D43): the four
     * derived rows gentle → strong (word count, word lengths, first letters,
     * crossing word) and a non-null `image_url` advertising the Sidekick
     * artwork. Compare [strandsHint] — a generated fallback day with a "The
     * theme" row and no artwork.
     */
    fun strandsHintScraped(): StrandsHintResponse =
        WordGamesJson.json.decodeFromString(json("strands-hint-scraped-2026-12-09.json"))

    /** Strands hint payload: the four lightbulb rows + (null) artwork URL. */
    fun strandsHint(): StrandsHintResponse =
        WordGamesJson.json.decodeFromString(json("strands-hint-2026-12-09.json"))

    /** Raw Strands hint JSON text, for cache round-trip assertions. */
    fun strandsHintRaw(): String = json("strands-hint-2026-12-09.json")

    /**
     * Sudoku day payload (S1 server shape, plan §4.3: date,
     * difficulty_options, one puzzle per difficulty with givens/solution/
     * hints/source_id/version, day_roll_hour). The puzzle data is a deterministic
     * valid Sudoku generated for the fixtures — public content only.
     */
    fun sudoku(): SudokuResponse =
        WordGamesJson.json.decodeFromString(json("sudoku-2026-12-09.json"))

    /** Raw Sudoku day JSON text, for cache round-trip assertions. */
    fun sudokuRaw(): String = json("sudoku-2026-12-09.json")

    /** Sudoku day payload with the optional fields missing (defensive defaults). */
    fun sudokuMinimal(): SudokuResponse =
        WordGamesJson.json.decodeFromString(json("sudoku-minimal.json"))

    /** Latest release manifest (``GET /api/app/version``; Stage B4). */
    fun appVersion(): VersionResponse =
        WordGamesJson.json.decodeFromString(json("app-version.json"))

    /** Raw puzzle JSON text, for cache round-trip assertions. */
    fun puzzleRaw(): String = json("puzzle-2026-12-09.json")

    /** Malformed puzzle payload — the real parser rejects it (Part 1 class tests). */
    fun puzzleMalformedRaw(): String = json("puzzle-malformed.json")

    /** Malformed registry payload — the real parser rejects it. */
    fun gamesMalformedRaw(): String = json("games-malformed.json")

    /** Malformed hint payload — the real parser rejects it. */
    fun hintMalformedRaw(): String = json("hint-malformed.json")

    /**
     * The genuine [SerializationException] the app's **real** parser
     * ([WordGamesJson.json]) throws for the malformed fixture [fileName] —
     * exactly the exception the production Retrofit converter raises on a
     * malformed payload (AGENTS.md D26: the parser runs for real; only the
     * HTTP boundary is faked). Fails loudly if the fixture parses cleanly.
     */
    inline fun <reified T> malformedPayloadFailure(fileName: String): SerializationException {
        val raw = json(fileName)
        try {
            WordGamesJson.json.decodeFromString<T>(raw)
        } catch (e: SerializationException) {
            return e
        }
        error("fixture $fileName parsed cleanly — expected a SerializationException")
    }
}
