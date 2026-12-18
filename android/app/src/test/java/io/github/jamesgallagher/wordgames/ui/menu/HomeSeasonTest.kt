package io.github.jamesgallagher.wordgames.ui.menu

import io.github.jamesgallagher.wordgames.domain.AppClock
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.ZoneId

/** The Christmas look runs until the end of Boxing Day, Melbourne time (D56). */
class HomeSeasonTest {

    private fun at(local: String): AppClock {
        val instant = ZonedDateTime.of(java.time.LocalDateTime.parse(local), ZoneId.of("Australia/Melbourne")).toInstant()
        return AppClock { instant }
    }

    @Test
    fun `Christmas Eve look shows from now through Boxing Day`() {
        listOf("2026-12-01", "2026-12-18", "2026-12-24", "2026-12-25", "2026-12-26").forEach {
            assertEquals(it, HomeSeason.CHRISTMAS_EVE, homeSeasonOn(LocalDate.parse(it)))
        }
    }

    @Test
    fun `everyday look is back on 27 December and outside the season`() {
        listOf("2026-11-30", "2026-12-27", "2026-12-31", "2027-01-01", "2027-12-20").forEach {
            assertEquals(it, HomeSeason.STANDARD, homeSeasonOn(LocalDate.parse(it)))
        }
    }

    @Test
    fun `the switch happens at Melbourne midnight, not at the puzzle roll`() {
        assertEquals(HomeSeason.CHRISTMAS_EVE, homeSeason(at("2026-12-26T23:59:59")))
        assertEquals(HomeSeason.STANDARD, homeSeason(at("2026-12-27T00:00:00")))
        // Before the 3 AM puzzle roll the puzzle day is still the 26th; the look has changed anyway.
        assertEquals(HomeSeason.STANDARD, homeSeason(at("2026-12-27T02:30:00")))
    }
}
