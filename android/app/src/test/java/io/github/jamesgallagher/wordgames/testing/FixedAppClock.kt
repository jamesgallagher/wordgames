package io.github.jamesgallagher.wordgames.testing

import io.github.jamesgallagher.wordgames.domain.AppClock
import java.time.Instant

/** Clock boundary fake: pins "now" to a fixed instant (AGENTS.md D26). */
class FixedAppClock(private val instant: Instant) : AppClock {
    override fun now(): Instant = instant
}
