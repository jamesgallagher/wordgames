package io.github.jamesgallagher.wordgames.ui.leaderboard

import io.github.jamesgallagher.wordgames.domain.LeaderboardEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LeaderboardTextTest {

    private fun entry(
        rank: Int,
        solved: Boolean = true,
        stars: Int = 4,
        seconds: Int = 125,
        isYou: Boolean = false,
        difficulty: String? = null,
    ) = LeaderboardEntry(rank, "Alex", stars, solved, seconds, isYou, difficulty)

    @Test
    fun `medals for the top three, numbers after`() {
        assertEquals(listOf("\uD83E\uDD47", "\uD83E\uDD48", "\uD83E\uDD49", "4"), (1..4).map(::rankBadge))
    }

    @Test
    fun `a solved row shows the time, a loss says so`() {
        assertEquals("2:05", resultTime(entry(1)))
        assertEquals(DID_NOT_SOLVE, resultTime(entry(2, solved = false, stars = 0)))
    }

    @Test
    fun `screen reader line`() {
        assertEquals("Rank 1, Alex (you), 4 stars, solved in 2:05", entryDescription(entry(1, isYou = true)))
        assertEquals("Rank 3, Alex, 0 stars, did not solve", entryDescription(entry(3, solved = false, stars = 0)))
    }

    // ------------------------------------------------------------------
    // A4 / S2: the Sudoku board's difficulty tags
    // ------------------------------------------------------------------

    @Test
    fun `the difficulty tag capitalises the wire value and stays absent without one`() {
        assertEquals("Easy", difficultyLabel("easy"))
        assertEquals("Medium", difficultyLabel("medium"))
        assertEquals("Hard", difficultyLabel("hard"))
        // Every non-Sudoku row carries no difficulty → no tag.
        assertNull(difficultyLabel(null))
        assertNull(difficultyLabel(""))
    }

    @Test
    fun `only the sudoku chip leaves a gap before the time`() {
        // A4 polish: the chip and the time are two labels, not "Medium5:05".
        assertEquals(8f, entryTimeGap("easy").value)
        assertEquals(8f, entryTimeGap("medium").value)
        assertEquals(8f, entryTimeGap("hard").value)
        // Every non-Sudoku row (and a blank difficulty) keeps the old layout —
        // no spacer at all, so those boards render exactly as before.
        assertEquals(0f, entryTimeGap(null).value)
        assertEquals(0f, entryTimeGap("").value)
        assertEquals(0f, entryTimeGap("  ").value)
    }

    @Test
    fun `a sudoku row's screen reader line says which difficulty it was played on`() {
        assertEquals(
            "Rank 1, Alex (you), 4 stars, solved in 2:05, on hard",
            entryDescription(entry(1, isYou = true, difficulty = "hard")),
        )
        assertEquals(
            "Rank 2, Alex, 0 stars, did not solve",
            entryDescription(entry(2, solved = false, stars = 0)),
        )
    }
}
