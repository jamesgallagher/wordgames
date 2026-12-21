package io.github.jamesgallagher.wordgames.data.repo

import io.github.jamesgallagher.wordgames.data.WordGamesJson
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.domain.Puzzle
import io.github.jamesgallagher.wordgames.domain.game.ConnectionsGameState
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rule-6 robustness card, cycle 2 — the **incomplete-fingerprint class** at
 * the codec boundary. [puzzleStructureChecksum] and
 * [SavedGameState.matchesPuzzle] are pure functions over domain objects, so
 * this class needs no Room/Android; the integration path (real Room, real
 * codec, restore gate) is covered in `ConnectionsViewModelTest`.
 *
 * The matrix proves the fingerprint covers every game-relevant piece of
 * structure (colour assignment, titles, group membership, word content, board
 * positions) and that [SavedGameState.matchesPuzzle] validates it on every
 * restore instead of short-circuiting on id equality.
 */
class GameStateCodecTest {

    private val puzzle: Puzzle = TestFixtures.puzzle().toDomain()

    private fun fingerprint(puzzle: Puzzle): String = puzzleStructureChecksum(puzzle)

    /** The payload's array order is not part of the identity. */
    private fun Puzzle.scrambledOrder(): Puzzle {
        val scrambled = categories.reversed().map { category ->
            category.copy(words = category.words.reversed())
        }
        return copy(categories = scrambled)
    }

    private fun Puzzle.editWord(oldContent: String, newContent: String): Puzzle {
        val edited = categories.map { category ->
            val words = category.words.map { word ->
                if (word.content == oldContent) word.copy(content = newContent) else word
            }
            category.copy(words = words)
        }
        return copy(categories = edited)
    }

    /** Same sixteen words and positions, different category membership. */
    private fun Puzzle.swapWordsBetweenCategories(
        contentA: String,
        contentB: String,
    ): Puzzle {
        val wordA = categories.flatMap { it.words }.first { it.content == contentA }
        val wordB = categories.flatMap { it.words }.first { it.content == contentB }
        val swapped = categories.map { category ->
            val words = category.words.map { word ->
                when (word.content) {
                    contentA -> wordB
                    contentB -> wordA
                    else -> word
                }
            }
            category.copy(words = words)
        }
        return copy(categories = swapped)
    }

    private fun Puzzle.swapBoardPositions(contentA: String, contentB: String): Puzzle {
        val wordA = categories.flatMap { it.words }.first { it.content == contentA }
        val wordB = categories.flatMap { it.words }.first { it.content == contentB }
        val swapped = categories.map { category ->
            val words = category.words.map { word ->
                when (word.content) {
                    contentA -> word.copy(boardPosition = wordB.boardPosition)
                    contentB -> word.copy(boardPosition = wordA.boardPosition)
                    else -> word
                }
            }
            category.copy(words = words)
        }
        return copy(categories = swapped)
    }

    private fun Puzzle.withTitle(colourIndex: Int, title: String): Puzzle {
        val retitled = categories.map { category ->
            if (category.colourIndex == colourIndex) category.copy(title = title) else category
        }
        return copy(categories = retitled)
    }

    /** Swaps the colour assignment of two categories, keeping titles with them. */
    private fun Puzzle.swapColourIndices(indexA: Int, indexB: Int): Puzzle {
        val recoloured = categories.map { category ->
            when (category.colourIndex) {
                indexA -> category.copy(colourIndex = indexB)
                indexB -> category.copy(colourIndex = indexA)
                else -> category
            }
        }.sortedBy { category -> category.colourIndex }
        return copy(categories = recoloured)
    }

    private fun savedStateFor(puzzle: Puzzle, sourceId: Int? = puzzle.sourceId): SavedGameState {
        val state = ConnectionsGameState(
            puzzle = puzzle,
            selected = listOf(0, 10),
            mistakes = 1,
            solved = emptyList(),
            outcome = GameOutcome.Ongoing,
            feedback = null,
        )
        return state.toSaved().copy(sourceId = sourceId)
    }

    // ------------------------------------------------------------------
    // Fingerprint coverage
    // ------------------------------------------------------------------

    @Test
    fun `fingerprint ignores the payload's array order`() {
        assertEquals(fingerprint(puzzle), fingerprint(puzzle.scrambledOrder()))
    }

    @Test
    fun `fingerprint covers word content`() {
        assertNotEquals(fingerprint(puzzle), fingerprint(puzzle.editWord("FINS", "FLIPPERS")))
    }

    @Test
    fun `fingerprint covers category membership`() {
        val regrouped = puzzle.swapWordsBetweenCategories("GLANCE", "REGULATOR")
        // The word set and every board position are unchanged …
        assertEquals(
            puzzle.categories.flatMap { it.words }.map { it.content }.sorted(),
            regrouped.categories.flatMap { it.words }.map { it.content }.sorted(),
        )
        assertEquals(
            puzzle.categories.flatMap { it.words }.map { it.boardPosition }.sorted(),
            regrouped.categories.flatMap { it.words }.map { it.boardPosition }.sorted(),
        )
        // … but the grouping is not, so the fingerprint must differ.
        assertNotEquals(fingerprint(puzzle), fingerprint(regrouped))
    }

    @Test
    fun `fingerprint covers board positions`() {
        assertNotEquals(
            fingerprint(puzzle),
            fingerprint(puzzle.swapBoardPositions("GANDER", "STRING")),
        )
    }

    @Test
    fun `fingerprint covers category titles`() {
        assertNotEquals(
            fingerprint(puzzle),
            fingerprint(puzzle.withTitle(2, "ZODIAC SIGNS")),
        )
    }

    @Test
    fun `fingerprint covers the colour assignment`() {
        assertNotEquals(fingerprint(puzzle), fingerprint(puzzle.swapColourIndices(0, 3)))
    }

    @Test
    fun `fingerprint deliberately excludes the date — the room row key scopes it`() {
        // Documented exclusion: a saved row is only ever loaded by its own
        // Melbourne date (`loadSavedGame(puzzle.date)`), so the identity check
        // can never compare two dates; folding the date in would add nothing.
        assertEquals(fingerprint(puzzle), fingerprint(puzzle.copy(date = "2026-12-10")))
    }

    // ------------------------------------------------------------------
    // matchesPuzzle rule order
    // ------------------------------------------------------------------

    @Test
    fun `a row written for this puzzle matches it`() {
        val saved = savedStateFor(puzzle)
        assertEquals(1399, saved.sourceId)
        assertEquals(fingerprint(puzzle), saved.contentChecksum)
        assertTrue(saved.matchesPuzzle(puzzle))
    }

    @Test
    fun `a same-sourceId content edit does not match — the id is never a shortcut`() {
        val saved = savedStateFor(puzzle)
        val edited = puzzle.editWord("FINS", "FLIPPERS")
        assertEquals(saved.sourceId, edited.sourceId) // genuinely the same source_id
        assertFalse(saved.matchesPuzzle(edited))
    }

    @Test
    fun `a row without a fingerprint never matches — even with equal ids`() {
        val preChangeRow = SavedGameState(mistakes = 1, sourceId = 1399, contentChecksum = null)
        assertFalse(preChangeRow.matchesPuzzle(puzzle))
        assertFalse(SavedGameState().matchesPuzzle(puzzle)) // both fields null
    }

    @Test
    fun `equal structure with different ids does not match`() {
        assertFalse(savedStateFor(puzzle).matchesPuzzle(puzzle.copy(sourceId = 4242)))
    }

    @Test
    fun `the fingerprint decides when the served puzzle carries no id`() {
        val saved = savedStateFor(puzzle)
        val noId = puzzle.copy(sourceId = null)
        assertTrue(saved.matchesPuzzle(noId))
        assertFalse(saved.matchesPuzzle(noId.editWord("FINS", "FLIPPERS")))
    }

    @Test
    fun `the fingerprint decides when the saved row carries no id`() {
        val noIdRow = savedStateFor(puzzle, sourceId = null)
        assertTrue(noIdRow.matchesPuzzle(puzzle))
        assertFalse(noIdRow.matchesPuzzle(puzzle.editWord("FINS", "FLIPPERS")))
    }

    @Test
    fun `a row saved with the pre-rename id key still restores — the tolerant codec ignores it`() {
        // A saved row written by the OLD app carried the puzzle id under the
        // pre-rename wire key. The payload field is renamed, and the tolerant
        // Json config (ignoreUnknownKeys) is the mechanism — no legacy alias
        // is kept: the old key is an unknown key on decode, so it is ignored
        // and the id field stays null. The structure fingerprint (always
        // written by toSaved) then decides the restore.
        val current = savedStateFor(puzzle) // carries sourceId + fingerprint
        val encoded = WordGamesJson.json.encodeToString(SavedGameState.serializer(), current)
        // Simulate the old writer: the id rides under the pre-rename key.
        val oldRowJson = encoded.replace("\"sourceId\"", "\"nytId\"")
        assertTrue(oldRowJson.contains("\"nytId\""))
        val oldRow = WordGamesJson.json.decodeFromString(SavedGameState.serializer(), oldRowJson)
        assertNull(oldRow.sourceId) // the old key was ignored, not mapped
        assertEquals(current.contentChecksum, oldRow.contentChecksum)
        // Fingerprint fallback: the served puzzle is the same board → restore.
        assertTrue(oldRow.matchesPuzzle(puzzle))
        // A content edit → fresh game (the fingerprint is the structure).
        assertFalse(oldRow.matchesPuzzle(puzzle.editWord("FINS", "FLIPPERS")))
    }

    @Test
    fun `wrong guesses survive the save and restore round trip`() {
        val game = io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame(puzzle)
        val miss = puzzle.categories.map { it.words.first().boardPosition }
        miss.forEach { game.toggle(it) }
        game.submit()

        val saved = game.state.toSaved()
        assertEquals(listOf(miss.sorted()), saved.wrongGuesses)
        val restored = saved.toEngineState(puzzle)!!
        assertEquals(listOf(miss.toSet()), restored.wrongGuesses)

        val again = io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame(puzzle)
        again.restore(restored)
        assertEquals(
            io.github.jamesgallagher.wordgames.domain.game.SubmitResult.AlreadyGuessed,
            again.submit(),
        )
        assertEquals(1, again.state.mistakes)
    }

    @Test
    fun `malformed saved guesses are dropped and old rows restore with none`() {
        val positions = puzzle.categories.flatMap { it.words }.map { it.boardPosition }
        val good = positions.take(4)
        val saved = SavedGameState(
            selected = good,
            mistakes = 1,
            contentChecksum = puzzleStructureChecksum(puzzle),
            wrongGuesses = listOf(good, positions.take(3), listOf(0, 0, 0, 0), listOf(99, 1, 2, 3), good),
        )
        assertEquals(listOf(good.toSet()), saved.toEngineState(puzzle)!!.wrongGuesses)
        assertTrue(SavedGameState(contentChecksum = "x").toEngineState(puzzle)!!.wrongGuesses.isEmpty())
    }

    @Test
    fun `the hint star survives the save and restore round trip`() {
        val game = io.github.jamesgallagher.wordgames.domain.game.ConnectionsGame(puzzle)
        game.useHint()
        val saved = game.state.toSaved()
        assertTrue(saved.hintUsed)
        val restored = saved.toEngineState(puzzle)!!
        assertTrue(restored.hintUsed)
        assertEquals(4, restored.stars)
        assertFalse(SavedGameState(contentChecksum = "x").toEngineState(puzzle)!!.hintUsed)
    }
}
