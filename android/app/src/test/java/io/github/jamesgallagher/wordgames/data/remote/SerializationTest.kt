package io.github.jamesgallagher.wordgames.data.remote

import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.remote.dto.GamesResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.LeaderboardSubmitRequest
import io.github.jamesgallagher.wordgames.data.remote.dto.PuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.StrandsPuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.SudokuResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.WordlePuzzleResponse
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.game.Cell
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
        assertEquals("/api/strands/{date}", strands.endpoints?.puzzle)
        assertEquals("/api/strands/{date}/hint", strands.endpoints?.hint)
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
        // A key the app has never heard of (the registry has shipped keys the
        // app predates); the mapping must not care - that is what makes the
        // registry server-driven (D13).
        val response = WordGamesJson.json.decodeFromString(
            GamesResponse.serializer(),
            """{"registry_version":1,"games":[{"key":"spellingbee","name":"Spelling Bee","available":true}]}""",
        )
        val game = response.games.single().toDomain()
        assertEquals("spellingbee", game.key)
        assertEquals("Spelling Bee", game.name)
        assertTrue(game.available)
    }

    @Test
    fun `puzzle fixture maps categories in colour order and words by board position`() {
        val puzzle = TestFixtures.puzzle().toDomain()
        assertEquals("2026-12-09", puzzle.date)
        assertEquals(1399, puzzle.sourceId)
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
        assertNull(puzzle.sourceId)
        assertNull(puzzle.editor)
        assertTrue(puzzle.categories.isEmpty())
    }

    /**
     * The renamed wire contract: the puzzle-source identity field is
     * ``source_id`` on every puzzle payload (Connections, Wordle, Sudoku).
     * The app's REAL parser must read it when present and tolerate its
     * absence (null) — and an unknown key (the pre-rename name) never
     * crashes parsing (``ignoreUnknownKeys``, D13).
     */
    @Test
    fun `the source id field parses when present and stays null when absent`() {
        // Present — the recorded fixtures carry the renamed field; assert the
        // raw wire name maps to the domain field for all three payloads.
        val puzzle = WordGamesJson.json.decodeFromString<PuzzleResponse>(
            """{"date":"2026-12-09","source_id":1399}""",
        )
        assertEquals(1399, puzzle.sourceId)
        assertEquals(1399, puzzle.toDomain().sourceId)

        val wordle = WordGamesJson.json.decodeFromString<WordlePuzzleResponse>(
            """{"date":"2026-12-09","solution":"ZILCH","source_id":2383}""",
        )
        assertEquals(2383, wordle.sourceId)
        assertEquals(2383, wordle.toDomain().sourceId)

        val sudoku = WordGamesJson.json.decodeFromString<SudokuResponse>(
            """{"date":"2026-12-09","puzzles":{"easy":{"givens":[],"solution":[],"hints":[],"source_id":2401}}}""",
        )
        assertEquals(2401, sudoku.puzzles.getValue("easy").sourceId)

        // Absent — a payload that omits the field decodes to null (nullable
        // on the wire; the server emits it nullable).
        assertNull(
            WordGamesJson.json.decodeFromString<PuzzleResponse>(
                """{"date":"2026-12-09"}""",
            ).sourceId,
        )
        assertNull(
            WordGamesJson.json.decodeFromString<WordlePuzzleResponse>(
                """{"date":"2026-12-09"}""",
            ).sourceId,
        )
        assertNull(
            WordGamesJson.json.decodeFromString<SudokuResponse>(
                """{"date":"2026-12-09","puzzles":{"easy":{"givens":[],"solution":[],"hints":[]}}}""",
            ).puzzles.getValue("easy").sourceId,
        )
    }

    @Test
    fun `hint fixture keeps null reveal words and maps colour order`() {
        val hint = TestFixtures.hint().toDomain()
        assertEquals("2026-12-09", hint.date)
        assertEquals("/api/hint/2026-12-09/image", hint.imageUrl)
        assertEquals(listOf(0, 1, 2, 3), hint.hints.map { it.colourIndex })
        assertEquals("GLANCE", hint.hints[0].word)
        // the source has not published this reveal word — null must survive mapping.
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
        assertEquals(2383, puzzle.sourceId)
        val domain = puzzle.toDomain()
        assertEquals("2026-12-09", domain.date)
        assertEquals(2001, domain.puzzleNumber)
        assertEquals("Sam", domain.editor)
        assertEquals("ZILCH", domain.solution)
        assertEquals(2383, domain.sourceId)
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

    @Test
    fun `the sudoku submit request carries its difficulty and every other game stays without one`() {
        // Sudoku (S2 server contract, A4): game:"sudoku" + difficulty. Each
        // completed difficulty is its own board entry, so the wire must carry
        // which one was played.
        val sudokuRequest = LeaderboardSubmitRequest(
            playerId = "player-alex-0001",
            name = "Alex",
            stars = 4,
            solved = true,
            seconds = 420,
            game = "sudoku",
            difficulty = "medium",
        )
        val sudokuJson = WordGamesJson.json.encodeToString(
            LeaderboardSubmitRequest.serializer(),
            sudokuRequest,
        )
        assertTrue(sudokuJson.contains("\"game\":\"sudoku\""))
        assertTrue(sudokuJson.contains("\"difficulty\":\"medium\""))

        // Every other game leaves the difficulty absent (null default omitted):
        // the server rejects a difficulty on a non-Sudoku result (422), and the
        // shipped Connections/Wordle/Strands wires stay byte-identical.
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
        assertFalse(wordleJson.contains("difficulty"))

        // Strands (D40 per-game boards) is explicitly covered too: its wire
        // carries game:"strands" and never a difficulty — the byte-identical
        // pre-Sudoku shape must not regress.
        val strandsRequest = LeaderboardSubmitRequest(
            playerId = "player-alex-0001",
            name = "Alex",
            stars = 5,
            solved = true,
            seconds = 300,
            game = "strands",
        )
        val strandsJson = WordGamesJson.json.encodeToString(
            LeaderboardSubmitRequest.serializer(),
            strandsRequest,
        )
        assertTrue(strandsJson.contains("\"game\":\"strands\""))
        assertFalse(strandsJson.contains("difficulty"))
    }

    // ------------------------------------------------------------------
    // Strands DTOs (T1d server shape / T2 app foundation): the real parser
    // runs, snake_case keys map, unknown fields are ignored (AGENTS.md
    // D26). The puzzle maps onto the ENGINE's domain types (StrandsPuzzle).
    // ------------------------------------------------------------------

    @Test
    fun `strands puzzle fixture maps the board onto the engine domain types`() {
        val response = TestFixtures.strands()
        assertEquals("2026-12-09", response.date)
        assertEquals(1, response.number)
        assertEquals("Bring a brolly", response.clue)
        assertEquals(8, response.rows.size)
        assertEquals("WTHSAL", response.rows.first())
        // The crossing word carries its display form ("WET WEATHER") next to
        // the letters-only matching word.
        assertEquals("WETWEATHER", response.crossing?.word)
        assertEquals("WET WEATHER", response.crossing?.display)
        assertEquals(listOf(0, 0), response.crossing?.cells?.first())
        // Themes keep the server's order — shortest first, the hint order.
        assertEquals(
            listOf("STORM", "CLOUDS", "PUDDLE", "SPLASH", "DROPLET", "UMBRELLA"),
            response.themes.map { it.word },
        )
        assertEquals(13, response.validWords.size)
        assertNull(response.author)

        val domain = response.toDomain()
        assertEquals("2026-12-09", domain.date)
        assertEquals(1, domain.number)
        assertEquals("Bring a brolly", domain.clue)
        assertEquals("WETWEATHER", domain.crossing.word)
        assertEquals("WET WEATHER", domain.crossingDisplay)
        assertEquals(Cell(0, 0), domain.crossing.cells.first())
        assertEquals(Cell(7, 0), domain.crossing.cells.last())
        assertEquals(listOf("STORM", "CLOUDS", "PUDDLE", "SPLASH", "DROPLET", "UMBRELLA"), domain.themes.map { it.word })
        // Cell paths map onto engine cells in spelling order.
        assertEquals(Cell(7, 1), domain.themes.first().cells.first())
        assertEquals(5, domain.themes.first().cells.size) // STORM
        assertEquals(8, domain.themes.last().cells.size) // UMBRELLA
        assertTrue("WETWEATHER" in domain.validWords)
        assertTrue("ADDER" in domain.validWords)
        assertNull(domain.author)
        // The engine's answer list: themes (hint order) then the crossing word.
        assertEquals(7, domain.answers.size)
        assertEquals("WETWEATHER", domain.answers.last().word)
    }

    @Test
    fun `a strands payload with missing optional fields falls back to defaults`() {
        // Only `date` is required — the defensive style mirrors the other
        // payloads: a server that stops sending a field never crashes parsing.
        val minimal = WordGamesJson.json.decodeFromString<StrandsPuzzleResponse>(
            """{"date":"2026-12-09"}""",
        )
        assertEquals(0, minimal.number)
        assertEquals("", minimal.clue)
        assertTrue(minimal.rows.isEmpty())
        assertNull(minimal.crossing)
        assertTrue(minimal.themes.isEmpty())
        assertTrue(minimal.validWords.isEmpty())
        assertNull(minimal.author)

        val domain = minimal.toDomain()
        assertEquals("", domain.crossing.word)
        assertEquals("", domain.crossingDisplay)
        assertTrue(domain.crossing.cells.isEmpty())
        assertTrue(domain.themes.isEmpty())
        assertTrue(domain.validWords.isEmpty())
    }

    @Test
    fun `a malformed cell pair is dropped instead of crashing the parse`() {
        // Graceful degradation (mirrors the state codecs): a [row, col] pair
        // with the wrong arity is dropped, the rest of the board survives.
        val payload = WordGamesJson.json.decodeFromString<StrandsPuzzleResponse>(
            """{"date":"2026-12-09","rows":["WTHSAL","EWSDSP","EDELRU","AUTPOM","TDOLCB","HDLEMR","EPURAE","RSTOLL"],"themes":[{"word":"STORM","cells":[[7,1],[7],[7,2],[7,3]]}]}""",
        )
        val domain = payload.toDomain()
        assertEquals(listOf(Cell(7, 1), Cell(7, 2), Cell(7, 3)), domain.themes.single().cells)
    }

    @Test
    fun `a cell outside the served board is dropped instead of crashing the parse`() {
        // An out-of-range [row, col] pair (e.g. [9, 9], or [7, 6] on the 8×6
        // board) would throw at StrandsPuzzle.letter when the board renders
        // it (T4); the mapping drops it instead. Wrong-arity pairs and
        // in-range pairs behave as before, for themes and the crossing word
        // alike (both call sites share toCells).
        val payload = WordGamesJson.json.decodeFromString<StrandsPuzzleResponse>(
            """{"date":"2026-12-09","rows":["WTHSAL","EWSDSP","EDELRU","AUTPOM","TDOLCB","HDLEMR","EPURAE","RSTOLL"],"themes":[{"word":"STORM","cells":[[7,1],[9,9],[7,2],[8,2],[7,6]]}],"crossing":{"word":"WETWEATHER","cells":[[0,0],[9,0]]}}""",
        )
        val domain = payload.toDomain()
        // [9, 9] (both out), [8, 2] (row out), [7, 6] (col out) are dropped.
        assertEquals(listOf(Cell(7, 1), Cell(7, 2)), domain.themes.single().cells)
        // The crossing word's out-of-range cell is dropped the same way.
        assertEquals(listOf(Cell(0, 0)), domain.crossing.cells)
    }

    @Test
    fun `strands hint fixture maps the four rows and the null artwork url`() {
        val response = TestFixtures.strandsHint()
        assertEquals("2026-12-09", response.date)
        // Rows keep the server's document order (gentle → strong).
        assertEquals(
            listOf("The theme", "Crossing word", "Word lengths", "First letters"),
            response.hints.map { it.label },
        )
        assertEquals("Things for wet weather", response.hints[0].answer)
        assertEquals("WET WEATHER", response.hints[1].answer)
        // No artwork yet: the server answers null until S2/S3 (D43).
        assertNull(response.imageUrl)

        val domain = response.toDomain()
        assertEquals("2026-12-09", domain.date)
        assertEquals(listOf("The theme", "Crossing word", "Word lengths", "First letters"), domain.hints.map { it.label })
        assertEquals(listOf("Things for wet weather", "WET WEATHER", "5, 6, 6, 6, 7, 8", "C, D, P, S, S, U"), domain.hints.map { it.answer })
        assertNull(domain.imageUrl)
    }

    @Test
    fun `a strands hint with an artwork url maps it through`() {
        val domain = TestFixtures.strandsHint().copy(imageUrl = "/api/strands/2026-12-09/image").toDomain()
        assertEquals("/api/strands/2026-12-09/image", domain.imageUrl)
    }

    // ------------------------------------------------------------------
    // Sudoku DTOs (S1 server shape / A1 app foundation): the real parser
    // runs, snake_case keys map, unknown fields are ignored (AGENTS.md
    // D26). The day maps onto the ENGINE's domain type (SudokuPuzzle) — the
    // engine is the consumer of the board, so there is no second domain
    // shape to translate into (mirrors the Strands mapping above).
    // ------------------------------------------------------------------

    @Test
    fun `sudoku fixture parses the day payload and maps to the engine domain types`() {
        val response = TestFixtures.sudoku()
        assertEquals("2026-12-09", response.date)
        assertEquals(listOf("easy", "medium", "hard"), response.difficultyOptions)
        assertEquals(setOf("easy", "medium", "hard"), response.puzzles.keys)
        assertEquals(3, response.dayRollHour)

        val easy = response.puzzles.getValue("easy")
        assertEquals(81, easy.givens.size)
        assertEquals(81, easy.solution.size)
        assertEquals(2401, easy.sourceId)
        assertEquals(0, easy.version)
        // Givens match the solution at their cells; blanks are zero (plan §1).
        easy.givens.forEachIndexed { cell, given ->
            if (given != 0) assertEquals(easy.solution[cell], given)
        }
        // Hints are a permutation of the blank indices (the source's reveal order).
        assertEquals(
            easy.givens.indices.filter { easy.givens[it] == 0 }.sorted(),
            easy.hints.sorted(),
        )
        assertEquals(43, easy.hints.size)

        val day = response.toDomain()
        assertEquals("2026-12-09", day.date)
        assertEquals(listOf("easy", "medium", "hard"), day.difficultyOptions)
        assertEquals(setOf("easy", "medium", "hard"), day.puzzles.keys)
        val engineEasy = day.puzzles.getValue("easy")
        assertEquals("2026-12-09", engineEasy.date)
        assertEquals("easy", engineEasy.difficulty)
        assertEquals(easy.givens, engineEasy.givens)
        assertEquals(easy.solution, engineEasy.solution)
        assertEquals(easy.hints, engineEasy.hints)
        // Every difficulty ships together — one fetch covers the day.
        assertEquals(3, day.puzzles.size)
        assertEquals(57, day.puzzles.getValue("medium").givens.count { it == 0 })
        assertEquals(58, day.puzzles.getValue("hard").givens.count { it == 0 })
    }

    @Test
    fun `a sudoku payload with missing optional fields falls back to defaults`() {
        // Only `date` + one puzzle's content is present — the defensive style
        // mirrors the other payloads: a server that stops sending a field
        // never crashes parsing (coerceInputValues + defaults in WordGamesJson).
        val minimal = TestFixtures.sudokuMinimal()
        assertEquals("2026-12-09", minimal.date)
        assertTrue(minimal.difficultyOptions.isEmpty())
        assertNull(minimal.dayRollHour)
        assertEquals(setOf("easy"), minimal.puzzles.keys)
        val easy = minimal.puzzles.getValue("easy")
        assertTrue(easy.hints.isEmpty())
        assertNull(easy.sourceId)
        assertEquals(0, easy.version)
        assertEquals(81, easy.givens.size)

        val day = minimal.toDomain()
        assertTrue(day.difficultyOptions.isEmpty())
        val engineEasy = day.puzzles.getValue("easy")
        assertEquals(81, engineEasy.givens.size)
        assertTrue(engineEasy.hints.isEmpty())
    }
}
