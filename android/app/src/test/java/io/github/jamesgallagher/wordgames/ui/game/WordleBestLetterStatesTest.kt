package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.WordleTile
import io.github.jamesgallagher.wordgames.domain.game.wordleFeedback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The keyboard's best-feedback derivation (W4) — a pure function (source key
 * colours reflect the best feedback seen so far per letter). Hierarchy:
 * Correct > Present > Absent; a letter can upgrade across rows and never
 * downgrades.
 */
class WordleBestLetterStatesTest {

    private val C = WordleTile.Correct
    private val P = WordleTile.Present
    private val A = WordleTile.Absent

    @Test
    fun `no submitted rows means no known letters`() {
        assertEquals(emptyMap<Char, WordleTile>(), bestLetterStates(emptyList()))
    }

    @Test
    fun `a single row maps each letter to its feedback`() {
        // CRATE → C green, R yellow, A/T gray, E yellow.
        val states = bestLetterStates(listOf("CRATE" to listOf(C, P, A, A, P)))
        assertEquals(
            mapOf('C' to C, 'R' to P, 'A' to A, 'T' to A, 'E' to P),
            states,
        )
    }

    @Test
    fun `the best feedback wins across rows — a letter upgrades gray then yellow then green`() {
        val states = bestLetterStates(
            listOf(
                "SLATE" to listOf(A, A, A, A, A), // S gray
                "RAISE" to listOf(A, A, A, P, A), // S (index 3) yellow
                "SMART" to listOf(C, A, A, A, A), // S (index 0) green
            ),
        )
        // S saw gray → yellow → green: the best (green) wins.
        assertEquals(C, states['S'])
        // L only ever saw gray: it stays gray.
        assertEquals(A, states['L'])
    }

    @Test
    fun `a letter never downgrades once it has seen a better feedback`() {
        val states = bestLetterStates(
            listOf(
                "STARE" to listOf(C, A, A, A, A), // S green
                "DISCO" to listOf(A, A, A, A, A), // S (index 2) gray
            ),
        )
        // S saw green then gray: the best (green) stands — no downgrade.
        assertEquals(C, states['S'])
    }

    @Test
    fun `present beats absent for the same letter`() {
        val states = bestLetterStates(
            listOf(
                "STONE" to listOf(A, A, A, A, A), // no shared letter below
                "RAISE" to listOf(A, A, A, P, A), // S yellow
                "DISCO" to listOf(A, A, A, A, A), // S gray
            ),
        )
        // S saw yellow and gray: yellow (present) beats gray (absent).
        assertEquals(P, states['S'])
    }

    @Test
    fun `a feedback shorter than the guess is ignored for the missing positions`() {
        // Defensive: a short feedback list contributes only the positions it
        // covers (graceful, no crash).
        val states = bestLetterStates(listOf("CRATE" to listOf(C, P)))
        assertEquals(C, states['C'])
        assertEquals(P, states['R'])
        assertEquals(2, states.size) // A/T/E contribute nothing
    }

    @Test
    fun `repeated letters within one guess all take that position's feedback`() {
        // LLAMA with feedback [P, C, A, A, A]: L at index 0 yellow, L at index 1
        // green → the key 'L' takes the best (green). A at indices 2 and 4 both
        // gray → 'A' gray. M gray.
        val states = bestLetterStates(listOf("LLAMA" to listOf(P, C, A, A, A)))
        assertEquals(C, states['L']) // green beats the yellow for the same letter
        assertEquals(A, states['A'])
        assertEquals(A, states['M'])
    }

    /**
     * The reference board (two guesses on VISTA): ADIEU → A/I yellow,
     * D/E/U gray; BAITS → T green, A/I/S yellow, B gray. The keyboard in that
     * board colours E/T/U/A/S/D/I/B exactly so — the behaviour our keyboard
     * must match. Runs the real [wordleFeedback] for both rows, so the board
     * tiles and the keys are derived from the same rules the game uses.
     */
    @Test
    fun `the reference board colours the keyboard exactly as the source does`() {
        val solution = "VISTA"
        val rows = listOf("ADIEU", "BAITS").map { guess -> guess to wordleFeedback(guess, solution) }

        // The board rows first: what the player sees in the grid.
        assertEquals(listOf(P, A, P, A, A), rows[0].second)
        assertEquals(listOf(A, P, P, C, P), rows[1].second)

        // Then the keyboard: one colour per letter, best feedback wins.
        val states = bestLetterStates(rows)
        assertEquals(
            mapOf(
                'E' to A, 'T' to C, 'U' to A, 'A' to P,
                'S' to P, 'D' to A, 'I' to P, 'B' to A,
            ),
            states,
        )
        // Untried letters carry no feedback — they stay neutral keys. Checked
        // over the whole alphabet rather than a hand-typed key list, so a
        // missing letter in the test can never hide a wrong key colour.
        val tried = setOf('A', 'B', 'D', 'E', 'I', 'S', 'T', 'U')
        ('A'..'Z').filter { it !in tried }.forEach { letter ->
            assertNull("$letter was never guessed and must stay an untried key", states[letter])
        }
    }
}