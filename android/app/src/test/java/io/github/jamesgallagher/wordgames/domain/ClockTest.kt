package io.github.jamesgallagher.wordgames.domain

import io.github.jamesgallagher.wordgames.testing.FixedAppClock
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Melbourne date semantics with a fake clock (AGENTS.md D26: the clock is an
 * external boundary). Mirrors the server's ``scraper.melbourne_today``:
 * an absolute instant converted to ``Australia/Melbourne``.
 */
class ClockTest {

    @Test
    fun `melbourne date rolls over at local midnight in summer (AEDT, UTC+11)`() {
        // 2026-12-09T13:00:00Z == 2026-12-10T00:00 Melbourne (UTC+11).
        val beforeMidnight = FixedAppClock(Instant.parse("2026-12-09T12:59:59Z"))
        val atMidnight = FixedAppClock(Instant.parse("2026-12-09T13:00:00Z"))
        assertEquals(LocalDate.of(2026, 12, 9), melbourneToday(beforeMidnight))
        assertEquals(LocalDate.of(2026, 12, 10), melbourneToday(atMidnight))
    }

    @Test
    fun `melbourne date rolls over at local midnight in winter (AEST, UTC+10)`() {
        // June is AEST (UTC+10): 2026-06-30T14:00:00Z == 2026-07-01T00:00 local.
        val beforeMidnight = FixedAppClock(Instant.parse("2026-06-30T13:59:59Z"))
        val atMidnight = FixedAppClock(Instant.parse("2026-06-30T14:00:00Z"))
        assertEquals(LocalDate.of(2026, 6, 30), melbourneToday(beforeMidnight))
        assertEquals(LocalDate.of(2026, 7, 1), melbourneToday(atMidnight))
    }

    @Test
    fun `dst ends on the first sunday of april 2026 (AEDT to AEST)`() {
        // Transition: 2026-04-05T03:00 local == 2026-04-04T16:00:00Z.
        val before = melbourneDateTime(FixedAppClock(Instant.parse("2026-04-04T15:59:59Z")))
        val after = melbourneDateTime(FixedAppClock(Instant.parse("2026-04-04T16:00:00Z")))
        assertEquals(ZoneOffset.ofHours(11), before.offset)
        assertEquals(ZoneOffset.ofHours(10), after.offset)
        // The wall clock rolls back one hour; the local date is unchanged.
        assertEquals(LocalDate.of(2026, 4, 5), before.toLocalDate())
        assertEquals(LocalDate.of(2026, 4, 5), after.toLocalDate())
        assertEquals(before.toLocalDate(), after.toLocalDate())
    }

    @Test
    fun `dst starts on the first sunday of october 2026 (AEST to AEDT)`() {
        // Transition: 2026-10-04T03:00 local == 2026-10-03T16:00:00Z.
        val before = melbourneDateTime(FixedAppClock(Instant.parse("2026-10-03T15:59:59Z")))
        val after = melbourneDateTime(FixedAppClock(Instant.parse("2026-10-03T16:00:00Z")))
        assertEquals(ZoneOffset.ofHours(10), before.offset)
        assertEquals(ZoneOffset.ofHours(11), after.offset)
        assertEquals(LocalDate.of(2026, 10, 4), before.toLocalDate())
        assertEquals(LocalDate.of(2026, 10, 4), after.toLocalDate())
    }

    @Test
    fun `utc instants map through the zone like the server's melbourne_today`() {
        // The server reads naive datetimes as UTC; an AppClock hands back an
        // absolute Instant, which is equivalent. Late in the UTC day the
        // Melbourne calendar date is already ahead (23:00Z == 10:00 next day
        // AEDT) — the app's "today" follows Melbourne, not UTC.
        val clock = FixedAppClock(Instant.parse("2026-12-09T23:00:00Z"))
        assertEquals(LocalDate.of(2026, 12, 10), melbourneToday(clock))
    }

    @Test
    fun `the puzzle day starts at the roll hour, not midnight`() {
        // 2026-12-10 02:59 AEDT: still the 9th's puzzle; 03:00 starts the 10th.
        assertEquals(LocalDate.of(2026, 12, 9), puzzleDay(FixedAppClock(Instant.parse("2026-12-09T15:59:00Z"))))
        assertEquals(LocalDate.of(2026, 12, 10), puzzleDay(FixedAppClock(Instant.parse("2026-12-09T16:00:00Z"))))
        // A server that rolls at 06:00, and one at midnight.
        assertEquals(LocalDate.of(2026, 12, 9), puzzleDay(FixedAppClock(Instant.parse("2026-12-09T18:30:00Z")), 6))
        assertEquals(LocalDate.of(2026, 12, 10), puzzleDay(FixedAppClock(Instant.parse("2026-12-09T13:00:00Z")), 0))
    }

    @Test
    fun `the roll stays at three on the wall clock across DST`() {
        // DST starts 2026-10-04: 03:00 AEDT == 16:00Z on the 3rd.
        assertEquals(LocalDate.of(2026, 10, 3), puzzleDay(FixedAppClock(Instant.parse("2026-10-03T15:59:00Z"))))
        assertEquals(LocalDate.of(2026, 10, 4), puzzleDay(FixedAppClock(Instant.parse("2026-10-03T16:00:00Z"))))
        // DST ends 2026-04-05: 03:00 AEST == 17:00Z on the 4th.
        assertEquals(LocalDate.of(2026, 4, 4), puzzleDay(FixedAppClock(Instant.parse("2026-04-04T16:59:00Z"))))
        assertEquals(LocalDate.of(2026, 4, 5), puzzleDay(FixedAppClock(Instant.parse("2026-04-04T17:00:00Z"))))
    }

    @Test
    fun `play time reads as minutes and seconds`() {
        assertEquals("0:00", formatPlayTime(0))
        assertEquals("4:05", formatPlayTime(245))
        assertEquals("59:59", formatPlayTime(3599))
        assertEquals("1:02:03", formatPlayTime(3723))
    }
}
