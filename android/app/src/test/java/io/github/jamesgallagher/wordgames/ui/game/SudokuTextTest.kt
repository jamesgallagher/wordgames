package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.ui.hint.GIVE_UP_CONFIRM
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_DETAIL
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_TITLE
import io.github.jamesgallagher.wordgames.ui.hint.giveUpTitle
import io.github.jamesgallagher.wordgames.ui.hint.giveUpWarning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The locked five-item menu and Sudoku's end-screen wording (§0, §5.3). */
class SudokuTextTest {

    @Test
    fun `the hints menu has exactly five items in source order and no reset`() {
        assertEquals(
            listOf("Hint", "Check Cell", "Check Puzzle", "Reveal Cell", "Reveal Puzzle"),
            SudokuMenuAction.items.map { it.label },
        )
        assertFalse(SudokuMenuAction.items.any { it.label.contains("Reset", ignoreCase = true) })
        assertFalse(SudokuMenuAction.items.any { it.label.contains("Candidate", ignoreCase = true) })
    }

    @Test
    fun `hint menu items show how many are left and the star cost`() {
        assertEquals("Hint (4 left, −1★)", sudokuMenuLabel(SudokuMenuAction.Hint, 4))
        assertEquals("Reveal Cell (1 left, −1★)", sudokuMenuLabel(SudokuMenuAction.RevealCell, 1))
        assertEquals("Hint (none left)", sudokuMenuLabel(SudokuMenuAction.Hint, 0))
        // The free items keep their plain labels.
        assertEquals("Check Cell", sudokuMenuLabel(SudokuMenuAction.CheckCell, 0))
        assertEquals("Check Puzzle", sudokuMenuLabel(SudokuMenuAction.CheckPuzzle, 2))
        assertEquals("Reveal Puzzle", sudokuMenuLabel(SudokuMenuAction.RevealPuzzle, 4))
        assertEquals("You've used all 4 hints.", SUDOKU_HINTS_USED_UP)
    }

    @Test
    fun `difficulty labels are titled but never invented`() {
        assertEquals("Easy", sudokuDifficultyLabel("easy"))
        assertEquals("Medium", sudokuDifficultyLabel("medium"))
        assertEquals("Hard", sudokuDifficultyLabel("hard"))
        assertEquals("Expert", sudokuDifficultyLabel("expert"))
    }

    @Test
    fun `check puzzle messages scale with the wrong count`() {
        assertEquals("Every filled cell looks right.", sudokuCheckPuzzleMessage(0))
        assertEquals("1 wrong digit is marked in red.", sudokuCheckPuzzleMessage(1))
        assertEquals("3 wrong digits are marked in red.", sudokuCheckPuzzleMessage(3))
    }

    @Test
    fun `the star line never claims a no-mistakes bonus`() {
        assertEquals("You earned all 5 stars!", sudokuStarsLine(5))
        assertEquals("You earned 3 stars.", sudokuStarsLine(3))
        assertEquals("You earned 1 star.", sudokuStarsLine(1))
        assertTrue(sudokuStarsLine(5).contains("5"))
    }

    @Test
    fun `the result copy reuses the sibling give-up wording`() {
        assertEquals("You gave up", GAVE_UP_TITLE)
        assertEquals("You're not on today's leaderboard.", GAVE_UP_DETAIL)
        assertEquals("Give up", GIVE_UP_CONFIRM)
        assertEquals("Give up and see the answers?", giveUpTitle("answers"))
        assertTrue(giveUpWarning("Sudoku").contains("Gave up"))
    }
}
