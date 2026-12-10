package io.github.jamesgallagher.wordgames.domain

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Injected clock boundary (AGENTS.md D26/D29): every date decision in the app
 * goes through this so the Melbourne roll-over and DST transitions are
 * unit-testable with a fixed instant.
 */
fun interface AppClock {
    /** The current instant. Implementations must return an absolute instant. */
    fun now(): Instant
}

/** Production clock. */
class SystemAppClock : AppClock {
    override fun now(): Instant = Instant.now()
}

/**
 * The app's puzzle timezone — mirrors the server's ``scraper.melbourne_today``
 * (``ZoneInfo("Australia/Melbourne")``). Puzzle "today" is a Melbourne
 * calendar date, never the device's local date.
 */
const val MELBOURNE_ZONE_ID: String = "Australia/Melbourne"

fun melbourneZone(): ZoneId = ZoneId.of(MELBOURNE_ZONE_ID)

/** Melbourne calendar date for the clock's current instant. */
fun melbourneToday(clock: AppClock): LocalDate =
    melbourneDateTime(clock).toLocalDate()

/**
 * Melbourne wall-clock time for the clock's current instant.
 *
 * The server reads naive datetimes as UTC; [AppClock] hands back an
 * [Instant] (an absolute point on the timeline), which is equivalent and
 * avoids the naive/aware ambiguity entirely.
 */
fun melbourneDateTime(clock: AppClock): ZonedDateTime =
    clock.now().atZone(melbourneZone())
