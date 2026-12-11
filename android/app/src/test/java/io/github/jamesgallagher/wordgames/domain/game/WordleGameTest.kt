package io.github.jamesgallagher.wordgames.domain.game

import io.github.jamesgallagher.wordgames.domain.WordlePuzzle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Engine tests — pure JUnit, zero mocks (AGENTS.md D26): the engine is pure
 * Kotlin, so these tests construct the day's puzzle and a small injected word
 * list directly (the [GuessValidator] seam — card criterion 5). Mirrors
 * [ConnectionsGameTest]'s structure.
 */
class WordleGameTest {

    /** Mirrors `fixtures/wordle-2026-12-09.json` (solution ZILCH, editor "Sam"). */
    private fun puzzle(solution: String = "ZILCH") = WordlePuzzle(
        date = "2026-12-09",
        puzzleNumber = 2001,
        editor = "Sam",
        solution = solution,
        nytId = 2383,
    )

    /** A small injected dictionary (D26): the words the tests guess with. */
    private val dictionary = setOf(
        "crimp", "chase", "slate", "audio", "round", "mount", "storm",
        "glare", "place", "stone", "mouse", "house", "eerie", "zilch",
    )

    private fun game(solution: String = "ZILCH", words: Set<String> = dictionary) =
        WordleGame(puzzle(solution), GuessValidator(words, solution))

    private fun typeWord(game: WordleGame, word: String) {
        word.forEach { game.typeLetter(it) }
    }

    /** Types and submits [word]; asserts the guess was accepted as wrong. */
    private fun submitWrong(game: WordleGame, word: String) {
        typeWord(game, word)
        assertEquals(WordleSubmitResult.Wrong(wordleFeedback(word, "ZILCH")), game.submit())
    }

    // ------------------------------------------------------------------
    // Feedback algorithm — NYT standard with duplicate-letter handling
    // ------------------------------------------------------------------

    @Test
    fun `exact matches are green and consume the solution letter`() {
        // The card's pinned case: solution ERROR, guess ERASE.
        assertEquals(
            listOf(
                WordleTile.Correct, WordleTile.Correct, WordleTile.Absent,
                WordleTile.Absent, WordleTile.Absent,
            ),
            wordleFeedback("ERASE", "ERROR"),
        )
    }

    @Test
    fun `the second E of ERASE is gray because the only E was consumed`() {
        // Explicit duplicate test (card criterion 2): ERROR holds one E, at
        // position 0; ERASE's position-4 E must be gray, not yellow.
        val tiles = wordleFeedback("ERASE", "ERROR")
        assertEquals(WordleTile.Absent, tiles[4])
        // ...while ERASE's position-0 E is the green that consumed it.
        assertEquals(WordleTile.Correct, tiles[0])
    }

    @Test
    fun `a repeated solution letter guessed in several positions matches each occurrence once`() {
        // Solution LEVEL holds two Ls; guess LLAMA has an L at 0 (exact) and
        // an L at 1 — the second L matches the solution's *other* L (yellow),
        // and each solution-letter instance is matched at most once.
        assertEquals(
            listOf(
                WordleTile.Correct, WordleTile.Present, WordleTile.Absent,
                WordleTile.Absent, WordleTile.Absent,
            ),
            wordleFeedback("LLAMA", "LEVEL"),
        )
    }

    @Test
    fun `a guess letter beyond the solution's remaining occurrences is gray`() {
        // Solution SPEED holds two Es; guess EERIE has three Es (positions
        // 0, 1, 4) and no exact match. The first two Es consume the two
        // available occurrences (yellow each); the third E is gray — each
        // solution-letter instance is matched at most once.
        assertEquals(
            listOf(
                WordleTile.Present, WordleTile.Present, WordleTile.Absent,
                WordleTile.Absent, WordleTile.Absent,
            ),
            wordleFeedback("EERIE", "SPEED"),
        )
    }

    @Test
    fun `five of one letter against two still matches only two`() {
        assertEquals(
            listOf(
                WordleTile.Absent, WordleTile.Absent, WordleTile.Correct,
                WordleTile.Correct, WordleTile.Absent,
            ),
            wordleFeedback("EEEEE", "SPEED"),
        )
    }

    @Test
    fun `the solution guessed exactly is all green`() {
        assertEquals(
            List(5) { WordleTile.Correct },
            wordleFeedback("ZILCH", "ZILCH"),
        )
    }

    @Test
    fun `a guess sharing no letters is all gray`() {
        assertEquals(
            List(5) { WordleTile.Absent },
            wordleFeedback("BRAVO", "ZILCH"),
        )
    }

    @Test
    fun `mixed letters map to present and absent`() {
        // CHASE vs ZILCH: C and H are in the solution elsewhere (yellow);
        // A, S, E are not (gray).
        assertEquals(
            listOf(
                WordleTile.Present, WordleTile.Present, WordleTile.Absent,
                WordleTile.Absent, WordleTile.Absent,
            ),
            wordleFeedback("CHASE", "ZILCH"),
        )
    }

    // ------------------------------------------------------------------
    // Win / loss / rejected guesses (card criterion 3)
    // ------------------------------------------------------------------

    @Test
    fun `winning on the first guess wins with five stars`() {
        val game = game()
        typeWord(game, "ZILCH")
        val result = game.submit()

        assertEquals(WordleSubmitResult.Won(List(5) { WordleTile.Correct }), result)
        assertEquals(listOf("ZILCH"), game.state.guesses)
        assertEquals(1, game.state.guessesUsed)
        assertTrue(game.state.solved)
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(5, game.state.stars)
        assertEquals(5, game.state.guessesLeft)
        assertEquals("", game.state.currentGuess)
    }

    @Test
    fun `the solution is accepted even when absent from the dictionary`() {
        // HARD RULE at engine level (card criterion 6): an empty dictionary,
        // yet the solution guess is accepted and wins.
        val game = game(words = emptySet())
        typeWord(game, "ZILCH")
        assertEquals(WordleSubmitResult.Won(List(5) { WordleTile.Correct }), game.submit())
        assertEquals(GameOutcome.Won, game.state.outcome)
    }

    @Test
    fun `six wrong guesses lose and break all stars`() {
        val game = game()
        game.useHint() // 5 - 1 hint = 4 stars
        listOf("CRIMP", "CHASE", "SLATE").forEach { submitWrong(game, it) }
        assertEquals(1, game.state.stars) // 4 - 3 wrong guesses
        assertEquals(GameOutcome.Ongoing, game.state.outcome)

        listOf("AUDIO", "ROUND").forEach { submitWrong(game, it) }
        // The sixth row: wrong, and the game is lost.
        typeWord(game, "MOUNT")
        assertEquals(WordleSubmitResult.Wrong(wordleFeedback("MOUNT", "ZILCH")), game.submit())
        assertEquals(GameOutcome.Lost, game.state.outcome)
        assertFalse(game.state.solved)
        assertEquals(6, game.state.guessesUsed)
        assertEquals(0, game.state.guessesLeft)
        assertEquals(0, game.state.stars) // a loss breaks all (D34)
        // The solution is revealed: the engine keeps the puzzle for the screen.
        assertEquals("ZILCH", game.state.puzzle.solution)
    }

    @Test
    fun `winning on the sixth guess keeps one star`() {
        // A win keeps whatever is left, floored at one (D34): five wrong
        // guesses crack five stars, but a solved game never scores zero — the
        // leaderboard server requires 1–5 stars for a solved game, so the win
        // branch of the star rule is floored at 1.
        val game = game()
        listOf("CRIMP", "CHASE", "SLATE", "AUDIO", "ROUND").forEach { submitWrong(game, it) }
        typeWord(game, "ZILCH")
        assertEquals(WordleSubmitResult.Won(List(5) { WordleTile.Correct }), game.submit())
        assertEquals(GameOutcome.Won, game.state.outcome)
        assertEquals(1, game.state.stars)
    }

    @Test
    fun `a rejected guess consumes no row and is kept for fixing`() {
        val game = game()
        // Wrong length: four letters (the typing cap means an over-length
        // guess cannot be typed — the validator covers that case directly).
        typeWord(game, "CRIM")
        assertEquals(WordleSubmitResult.Rejected, game.submit())
        assertEquals(0, game.state.guessesUsed)
        assertEquals("CRIM", game.state.currentGuess) // kept, NYT parity

        // Fix it into a valid word and submit: accepted as wrong.
        typeWord(game, "P")
        assertEquals(WordleSubmitResult.Wrong(wordleFeedback("CRIMP", "ZILCH")), game.submit())
        assertEquals(1, game.state.guessesUsed)
        assertEquals(listOf("CRIMP"), game.state.guesses)
    }

    @Test
    fun `a five-letter non-word is rejected without consuming a row`() {
        val game = game()
        typeWord(game, "XYZAB") // not a word, not the solution
        assertEquals(WordleSubmitResult.Rejected, game.submit())
        assertEquals(0, game.state.guessesUsed)
        assertEquals("XYZAB", game.state.currentGuess) // kept for fixing
        assertTrue(game.state.guesses.isEmpty())
    }

    @Test
    fun `an already-guessed repeat costs nothing`() {
        val game = game()
        submitWrong(game, "CRIMP")
        assertEquals(4, game.state.stars)

        // Same word again: no row, no star (D34), guess kept.
        typeWord(game, "CRIMP")
        assertEquals(WordleSubmitResult.AlreadyGuessed, game.submit())
        assertEquals(1, game.state.guessesUsed)
        assertEquals(4, game.state.stars)
        assertEquals(listOf("CRIMP"), game.state.guesses)
    }

    @Test
    fun `a finished game rejects further submissions and typing`() {
        val game = game()
        typeWord(game, "ZILCH")
        game.submit()
        assertEquals(WordleSubmitResult.Rejected, game.submit())
        assertFalse(game.typeLetter('A'))
        assertFalse(game.deleteLetter())
        assertFalse(game.useHint())
    }

    // ------------------------------------------------------------------
    // Typing (the in-progress guess, card criterion 1)
    // ------------------------------------------------------------------

    @Test
    fun `typing fills the row to five letters and backspace empties it`() {
        val game = game()
        typeWord(game, "CRIMP")
        assertFalse(game.typeLetter('S')) // row full — rejected
        assertEquals("CRIMP", game.state.currentGuess)

        assertTrue(game.deleteLetter())
        assertEquals("CRIM", game.state.currentGuess)
        assertTrue(game.deleteLetter())
        assertTrue(game.deleteLetter())
        assertTrue(game.deleteLetter())
        assertTrue(game.deleteLetter())
        assertFalse(game.deleteLetter()) // nothing left
        assertEquals("", game.state.currentGuess)
    }

    @Test
    fun `typed letters are stored uppercase`() {
        val game = game()
        game.typeLetter('c')
        game.typeLetter('R')
        assertEquals("CR", game.state.currentGuess)
    }

    // ------------------------------------------------------------------
    // Stars and the hint (D34, card criterion 11)
    // ------------------------------------------------------------------

    @Test
    fun `the first hint tap cracks a star and later taps are free`() {
        val game = game()
        assertTrue(game.useHint())
        assertEquals(4, game.state.stars)
        assertTrue(game.state.hintUsed)

        assertFalse(game.useHint()) // second tap: free
        assertEquals(4, game.state.stars)
    }

    @Test
    fun `hint and wrong guesses each crack a star`() {
        val game = game()
        game.useHint()
        submitWrong(game, "CRIMP")
        submitWrong(game, "CHASE")
        assertEquals(2, game.state.stars) // 5 - 1 hint - 2 wrong
    }

    @Test
    fun `a solved game keeps at least one star and a loss scores zero`() {
        // A loss breaks all stars (D34).
        assertEquals(0, WordleGame.starsFor(lost = true, wrongGuesses = 0, hintUsed = false))
        assertEquals(0, WordleGame.starsFor(lost = true, wrongGuesses = 6, hintUsed = true))
        // A win keeps whatever is left, floored at one by the win branch of the
        // star rule. A clean win on the first guess keeps all five.
        assertEquals(5, WordleGame.starsFor(lost = false, wrongGuesses = 0, hintUsed = false))
        assertEquals(3, WordleGame.starsFor(lost = false, wrongGuesses = 2, hintUsed = false))
        assertEquals(2, WordleGame.starsFor(lost = false, wrongGuesses = 2, hintUsed = true))
        // The defect cases: a late win, or a hinted mid-game win, used to floor
        // to 0 — which the leaderboard server rejects for a solved game (it
        // requires 1–5 stars), silently dropping the win from the board. They
        // must each keep exactly 1 star.
        assertEquals(1, WordleGame.starsFor(lost = false, wrongGuesses = 5, hintUsed = false)) // win on guess 6, no hint
        assertEquals(1, WordleGame.starsFor(lost = false, wrongGuesses = 5, hintUsed = true))  // win on guess 6, hint
        assertEquals(1, WordleGame.starsFor(lost = false, wrongGuesses = 4, hintUsed = true))  // win on guess 5, hint
    }

    // ------------------------------------------------------------------
    // Restore (D30 persistence seam, mirrors ConnectionsGame.restore)
    // ------------------------------------------------------------------

    @Test
    fun `restore replaces the state wholesale and re-derives stars`() {
        val game = game()
        val restored = game.state.copy(
            guesses = listOf("CRIMP", "CHASE"),
            currentGuess = "SL",
            guessesUsed = 2,
            hintUsed = true,
        )
        game.restore(restored)
        assertEquals(restored, game.state)
        // Stars come from the rule, not a stored field: 5 - 1 hint - 2 wrong.
        assertEquals(2, game.state.stars)
    }
}