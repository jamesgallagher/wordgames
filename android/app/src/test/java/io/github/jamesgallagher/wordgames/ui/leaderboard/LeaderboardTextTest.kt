package io.github.jamesgallagher.wordgames.ui.leaderboard

import io.github.jamesgallagher.wordgames.domain.LeaderboardEntry
import org.junit.Assert.assertEquals
import org.junit.Test

class LeaderboardTextTest {

    private fun entry(rank: Int, solved: Boolean = true, stars: Int = 4, seconds: Int = 125, isYou: Boolean = false) =
        LeaderboardEntry(rank, "Alex", stars, solved, seconds, isYou)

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
}
