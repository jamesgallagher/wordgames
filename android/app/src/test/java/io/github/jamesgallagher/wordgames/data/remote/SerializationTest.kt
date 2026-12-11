package io.github.jamesgallagher.wordgames.data.remote

import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardSubmitRequest
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real kotlinx.serialization models against recorded fixtures (AGENTS.md
 * D26: parsers are never mocked). Covers unknown game keys/fields, missing
 * optional fields and null hint words.
 */
class SerializationTest {

    @Test
    fun `games fixture parses with unknown fields ignored`() {
        val response = TestFixtures.games()
        assertEquals(1, response.registryVersion)
        // Server order is preserved — the menu renders the registry order.
        assertEquals(
            listOf("connections", "wordle", "strands"),
            response.games.map { it.key },
        )
        // Unknown top-level field (generated_at) and unknown per-game fields
        // (release_date, extra_field) do not crash parsing (D13).
        val strands = response.games[2]
        assertEquals("strands", strands.key)
        assertTrue(strands.available)
        assertEquals("/api/puzzle/{date}", strands.endpoints?.puzzle)
        assertEquals("/api/hint/{date}", strands.endpoints?.hint)
    }

    @Test
    fun `unavailable game maps available=false for the disabled row`() {
        val wordle = TestFixtures.games().games.first { it.key == "wordle" }
        assertFalse(wordle.available)
        assertEquals("Guess the word in six tries", wordle.description)
        assertFalse(wordle.toDomain().available)
    }

    @Test
    fun `missing optional fields fall back to defaults`() {
        val game = TestFixtures.gamesMinimal().games.single()
        assertEquals("", game.description)
        assertTrue(game.available)
        assertNull(game.endpoints)
        val domain = game.toDomain()
        assertEquals("", domain.description)
        assertTrue(domain.available)
        assertNull(domain.puzzleEndpoint)
        assertNull(domain.hintEndpoint)
    }

    @Test
    fun `unknown game key still maps to a domain game without crashing`() {
        // "strands" is a key the app has never heard of; the mapping must
        // not care — that is what makes the registry server-driven (D13).
        val strands = TestFixtures.games().games
            .first { it.key == "strands" }
            .toDomain()
        assertEquals("strands", strands.key)
        assertEquals("Strands", strands.name)
        assertEquals("Find the hidden theme words", strands.description)
        assertTrue(strands.available)
    }

    @Test
    fun `puzzle fixture maps categories in colour order and words by board position`() {
        val puzzle = TestFixtures.puzzle().toDomain()
        assertEquals("2026-12-09", puzzle.date)
        assertEquals(1399, puzzle.nytId)
        assertEquals("Alex", puzzle.editor)
        assertEquals(listOf(0, 1, 2, 3), puzzle.categories.map { it.colourIndex })
        assertEquals(
            listOf("GLIMPSE", "SCUBA GEAR", "ZODIAC SYMBOLS", "SILLY ___"),
            puzzle.categories.map { it.title },
        )
        assertEquals(16, puzzle.categories.sumOf { it.words.size })
        // Words sorted by board position within each category.
        assertEquals(
            listOf(0, 10, 12, 15),
            puzzle.categories[0].words.map { it.boardPosition },
        )
        assertEquals(
            listOf("GANDER", "LOOK", "PEEP", "GLANCE"),
            puzzle.categories[0].words.map { it.content },
        )
        assertEquals(
            listOf("STRING", "GOOSE", "BILLY", "PUTTY"),
            puzzle.categories[3].words.map { it.content },
        )
    }

    @Test
    fun `puzzle with missing optional fields maps to nulls and empty categories`() {
        val puzzle = TestFixtures.puzzleMinimal().toDomain()
        assertEquals("2026-12-10", puzzle.date)
        assertNull(puzzle.nytId)
        assertNull(puzzle.editor)
        assertTrue(puzzle.categories.isEmpty())
    }

    @Test
    fun `hint fixture keeps null reveal words and maps colour order`() {
        val hint = TestFixtures.hint().toDomain()
        assertEquals("2026-12-09", hint.date)
        assertEquals("/api/hint/2026-12-09/image", hint.imageUrl)
        assertEquals(listOf(0, 1, 2, 3), hint.hints.map { it.colourIndex })
        assertEquals("GLANCE", hint.hints[0].word)
        // NYT has not published this reveal word — null must survive mapping.
        assertNull(hint.hints[1].word)
        assertEquals("SCALES", hint.hints[2].word)
        assertEquals("STRING", hint.hints[3].word)
    }

    /**
     * Stage B4: the release manifest wire shape (server/app/api.py
     * ``GET /api/app/version``) parses with snake_case keys and unknown
     * fields ignored — the real parser runs (AGENTS.md D26).
     */
    @Test
    fun `version fixture parses snake_case keys and ignores unknown fields`() {
        val version = TestFixtures.appVersion()
        assertEquals(2, version.versionCode)
        assertEquals("0.2.0", version.versionName)
        assertEquals("app-release.apk", version.file)
        assertEquals(
            "b8ad4f146e93fb54a06189192c8490da0d87ab303bd5973727482c98d3ed37b6",
            version.sha256,
        )
        assertEquals(1234567L, version.sizeBytes)
        val domain = version.toDomain()
        assertEquals(2, domain.versionCode)
        assertEquals("app-release.apk", domain.file)
        assertEquals(1234567L, domain.sizeBytes)
    }

    // ------------------------------------------------------------------
    // Wordle DTOs (W1b server shape / W2 app foundation): real parser runs,
    // snake_case keys map, unknown fields are ignored (AGENTS.md D26).
    // ------------------------------------------------------------------

    @Test
    fun `wordle puzzle fixture parses snake_case keys and maps to domain`() {
        val puzzle = TestFixtures.wordle()
        assertEquals("2026-12-09", puzzle.date)
        assertEquals(2001, puzzle.puzzleNumber)
        assertEquals("Sam", puzzle.editor)
        assertEquals("ZILCH", puzzle.solution)
        assertEquals(2383, puzzle.nytId)
        val domain = puzzle.toDomain()
        assertEquals("2026-12-09", domain.date)
        assertEquals(2001, domain.puzzleNumber)
        assertEquals("Sam", domain.editor)
        assertEquals("ZILCH", domain.solution)
        assertEquals(2383, domain.nytId)
    }

    @Test
    fun `wordle hint fixture maps clues, spoiler and artwork url to domain`() {
        val hint = TestFixtures.wordleHint()
        assertEquals("2026-12-09", hint.date)
        assertEquals("/api/wordle/2026-12-09/image", hint.imageUrl)
        val domain = hint.toDomain()
        assertEquals("2026-12-09", domain.date)
        // Clues keep the server's document order.
        assertEquals(listOf("C", "I"), domain.hints.map { it.answer })
        assertEquals(listOf("Give me a consonant", "Give me a vowel"), domain.hints.map { it.clue })
        assertEquals("ZILCH", domain.spoiler.word)
        assertEquals("Today's word is ZILCH, nothing or zero.", domain.spoiler.text)
        assertEquals("/api/wordle/2026-12-09/image", domain.imageUrl)
    }

    @Test
    fun `a wordle hint with no artwork maps a null image url`() {
        val domain = TestFixtures.wordleHint().copy(imageUrl = null).toDomain()
        assertNull(domain.imageUrl)
    }

    @Test
    fun `the leaderboard submit request carries the game key for wordle and stays connections-default otherwise`() {
        // Wordle sends game:"wordle" (W1b server contract).
        val wordleRequest = LeaderboardSubmitRequest(
            playerId = "player-alex-0001",
            name = "Alex",
            stars = 3,
            solved = true,
            seconds = 120,
            game = "wordle",
        )
        val wordleJson = WordGamesJson.json.encodeToString(
            LeaderboardSubmitRequest.serializer(),
            wordleRequest,
        )
        assertTrue(wordleJson.contains("\"game\":\"wordle\""))

        // Connections leaves the game absent (null) → the server defaults to
        // connections; the deployed 0.2.0 behaviour is preserved.
        val connectionsRequest = LeaderboardSubmitRequest(
            playerId = "player-alex-0001",
            name = "Alex",
            stars = 5,
            solved = true,
            seconds = 300,
        )
        val connectionsJson = WordGamesJson.json.encodeToString(
            LeaderboardSubmitRequest.serializer(),
            connectionsRequest,
        )
        // Connections leaves the game absent: kotlinx omits a property whose
        // value equals its default (encodeDefaults=false), so the wire is
        // byte-identical to the deployed 0.2.0 request (no `game` field) and
        // the server defaults to connections — the shipped behaviour is kept.
        assertFalse(connectionsJson.contains("\"game\""))
        assertFalse(connectionsJson.contains("wordle"))
    }
}
