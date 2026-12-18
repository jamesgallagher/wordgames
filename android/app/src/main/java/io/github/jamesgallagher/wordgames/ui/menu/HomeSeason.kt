package io.github.jamesgallagher.wordgames.ui.menu

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.jamesgallagher.wordgames.domain.AppClock
import io.github.jamesgallagher.wordgames.domain.melbourneToday
import java.time.LocalDate

/** Which look the home screen wears (D56). */
enum class HomeSeason {
    /** The everyday vivid look (D44). */
    STANDARD,

    /** Moonlit Christmas Eve: Santa's sleigh over a snowy village. */
    CHRISTMAS_EVE,
}

/** First day of the Christmas look. Earlier than any install of it, so it shows at once. */
val CHRISTMAS_FIRST_DAY: LocalDate = LocalDate.of(2026, 12, 1)

/** The everyday look is back from this day. */
val CHRISTMAS_RETURN_DAY: LocalDate = LocalDate.of(2026, 12, 27)

/** The look for a Melbourne calendar date; the switch happens at midnight, not at the puzzle roll. */
fun homeSeasonOn(date: LocalDate): HomeSeason =
    if (!date.isBefore(CHRISTMAS_FIRST_DAY) && date.isBefore(CHRISTMAS_RETURN_DAY)) {
        HomeSeason.CHRISTMAS_EVE
    } else {
        HomeSeason.STANDARD
    }

fun homeSeason(clock: AppClock): HomeSeason = homeSeasonOn(melbourneToday(clock))

/**
 * The current look, checked again whenever the app comes back to the front,
 * so a phone left on the menu over midnight on the 26th changes back the next
 * time it is opened.
 */
@Composable
fun rememberHomeSeason(clock: AppClock): HomeSeason {
    var season by remember(clock) { mutableStateOf(homeSeason(clock)) }
    LifecycleResumeEffect(clock) {
        season = homeSeason(clock)
        onPauseOrDispose { }
    }
    return season
}
