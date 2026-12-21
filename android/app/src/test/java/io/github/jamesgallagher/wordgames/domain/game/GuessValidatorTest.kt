package io.github.jamesgallagher.wordgames.domain.game

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GuessValidator tests — pure JUnit, zero mocks (AGENTS.md D26): the word list
 * arrives as an injected set (the [WordleWordList] seam keeps the asset load
 * out of the rules), so a small list exercises the real validation logic
 * (card criterion 5).
 */
class GuessValidatorTest {

    private val solution = "ZILCH"

    // ------------------------------------------------------------------
    // Valid / invalid guesses (card criteria 5, 7)
    // ------------------------------------------------------------------

    @Test
    fun `a dictionary word is valid in any case`() {
        val validator = GuessValidator(setOf("crimp", "slate"), solution)
        assertTrue(validator.isValid("crimp"))
        assertTrue(validator.isValid("CRIMP")) // Wordle displays uppercase
        assertTrue(validator.isValid("CrImP")) // mixed case
    }

    @Test
    fun `surrounding whitespace on a guess is trimmed`() {
        val validator = GuessValidator(setOf("crimp"), solution)
        assertTrue(validator.isValid("  crimp  "))
        assertTrue(validator.isValid("\tcrimp\r"))
    }

    @Test
    fun `a word outside the dictionary is invalid`() {
        val validator = GuessValidator(setOf("crimp", "slate"), solution)
        assertFalse(validator.isValid("xyzab"))
        assertFalse(validator.isValid("house"))
    }

    @Test
    fun `wrong length is invalid even for a dictionary-shaped word`() {
        val validator = GuessValidator(setOf("crimp"), solution)
        assertFalse(validator.isValid("CRIM")) // four letters
        assertFalse(validator.isValid("CRIMPS")) // six letters
        assertFalse(validator.isValid(""))
        assertFalse(validator.isValid("   "))
    }

    @Test
    fun `dictionary entries are trimmed and lowercased on construction`() {
        // A CRLF-normalised checkout leaves \r on entries; the validator trims
        // them so the word still validates (card criterion 5, belt-and-braces
        // alongside the loader's own trim).
        val validator = GuessValidator(setOf(" crimp\r ", "SLATE\t"), solution)
        assertTrue(validator.isValid("crimp"))
        assertTrue(validator.isValid("CRIMP"))
        assertTrue(validator.isValid("slate"))
        assertTrue(validator.isValid("SLATE"))
    }

    // ------------------------------------------------------------------
    // HARD RULE — the day's solution is ALWAYS accepted (card criterion 6)
    // ------------------------------------------------------------------

    @Test
    fun `the solution is accepted when it is absent from the dictionary`() {
        // The specific test this card exists for: the source's daily solution may be
        // missing from words_alpha.txt — a guess equal to the solution must
        // still be accepted.
        val validator = GuessValidator(emptySet(), solution)
        assertTrue(validator.isValid("ZILCH"))
        assertTrue(validator.isValid("zilch")) // case-normalised too
        assertTrue(validator.isValid(" zilch ")) // trimmed too
    }

    @Test
    fun `the solution is accepted alongside a dictionary that lacks it`() {
        val validator = GuessValidator(setOf("crimp", "slate"), solution)
        assertTrue(validator.isValid("ZILCH")) // hard rule
        assertTrue(validator.isValid("crimp")) // dictionary still works
        assertFalse(validator.isValid("house")) // everything else is still checked
    }

    @Test
    fun `the solution normalises case when given lowercase`() {
        // The server contract is UPPERCASE, but a lowercase solution input is
        // normalised the same way (defensive).
        val validator = GuessValidator(emptySet(), "zilch")
        assertTrue(validator.isValid("ZILCH"))
        assertTrue(validator.isValid("zilch"))
    }

    @Test
    fun `an empty dictionary accepts only the solution`() {
        val validator = GuessValidator(emptySet(), solution)
        assertTrue(validator.isValid("ZILCH"))
        assertFalse(validator.isValid("CRIMP"))
        assertFalse(validator.isValid("slate"))
    }
}