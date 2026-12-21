package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.SudokuGame

/*
 * Sudoku's wording, kept in one pure file so the UI and the ViewModel cannot
 * drift apart (and so the locked menu list is unit-testable, D26).
 */

/**
 * The hints/reveals menu behind the 💡 button: exactly five items (D60).
 * Reset is deliberately NOT here — it is a free tool beside Undo and Erase,
 * apart from the assistance items (Hint and Reveal Cell cost a star each, D64).
 */
enum class SudokuMenuAction(val label: String) {
    Hint("Hint"),
    CheckCell("Check Cell"),
    CheckPuzzle("Check Puzzle"),
    RevealCell("Reveal Cell"),
    RevealPuzzle("Reveal Puzzle"),
    ;

    companion object {
        val items: List<SudokuMenuAction> = entries.toList()
    }
}

/** True for the items that use up a hint (D64): Hint and Reveal Cell. */
val SudokuMenuAction.usesHint: Boolean
    get() = this == SudokuMenuAction.Hint || this == SudokuMenuAction.RevealCell

/**
 * The menu row's text: hint items say how many are left and that each costs a
 * star ("Hint (3 left, −1★)"); the others keep their plain label.
 */
fun sudokuMenuLabel(action: SudokuMenuAction, hintsLeft: Int): String = when {
    !action.usesHint -> action.label
    hintsLeft == 0 -> "${action.label} (none left)"
    else -> "${action.label} ($hintsLeft left, −1★)"
}

/** "Easy" / "Medium" / "Hard" — or the raw key for an unknown server option. */
fun sudokuDifficultyLabel(difficulty: String): String =
    difficulty.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }

const val SUDOKU_GAME_NAME = "Sudoku"

/** The 💡 button's label. */
const val HINTS_MENU_DESCRIPTION = "Hints and reveals"

const val SUDOKU_HINT_MESSAGE = "Revealed the next cell."
const val SUDOKU_HINT_NOTHING = "Nothing left to reveal."
const val SUDOKU_HINTS_USED_UP = "You've used all ${SudokuGame.MAX_HINTS} hints."
const val SUDOKU_CHECK_CELL_CORRECT = "That digit is correct."
const val SUDOKU_CHECK_CELL_WRONG = "That digit is wrong."
const val SUDOKU_CHECK_CELL_NOTHING = "Select a filled cell to check."
const val SUDOKU_REVEAL_CELL_MESSAGE = "Cell revealed."
const val SUDOKU_REVEAL_CELL_NOTHING = "Select a blank cell to reveal."
const val SUDOKU_RESET_TITLE = "Reset puzzle?"
const val SUDOKU_RESET_WARNING = "Your entered digits are cleared. Revealed cells and the clock stay."
const val SUDOKU_RESET_CONFIRM = "Reset"
const val SUDOKU_RESET_CANCEL = "Keep playing"

fun sudokuCheckPuzzleMessage(wrong: Int): String = when (wrong) {
    0 -> "Every filled cell looks right."
    1 -> "1 wrong digit is marked in red."
    else -> "$wrong wrong digits are marked in red."
}

/** "You earned all 5 stars!" and friends — no "no mistakes" claim (D64 stars are time + hints). */
fun sudokuStarsLine(stars: Int): String = when (stars) {
    SudokuGame.MAX_STARS -> "You earned all 5 stars!"
    1 -> "You earned 1 star."
    else -> "You earned $stars stars."
}

const val SUDOKU_NO_PUZZLE_TITLE = "No Sudoku puzzles for today yet"
const val SUDOKU_NO_PUZZLE_DETAIL = "Today's three puzzles haven't arrived yet — check back soon."

/**
 * How many of each digit 1–9 are still to place: index 0 is digit 1. Counts
 * every digit on the board, right or wrong, so it never goes below zero and a
 * digit shows as done once nine copies are down.
 */
fun sudokuDigitsLeft(digits: List<Int>): List<Int> =
    (1..SudokuGame.GRID_SIZE).map { digit ->
        (SudokuGame.GRID_SIZE - digits.count { it == digit }).coerceAtLeast(0)
    }

/** What a screen reader says for one number-pad key. */
fun sudokuKeyDescription(digit: Int, left: Int): String = when (left) {
    0 -> "Digit $digit, all placed"
    1 -> "Digit $digit, 1 left"
    else -> "Digit $digit, $left left"
}

const val SUDOKU_UNDO = "Undo"
const val SUDOKU_ERASE = "Erase"
const val SUDOKU_RESET = "Reset"
