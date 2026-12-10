package io.github.jamesgallagher.wordgames.data.remote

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
}
