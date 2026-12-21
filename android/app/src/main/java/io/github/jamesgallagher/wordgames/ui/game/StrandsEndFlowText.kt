package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.formatPlayTime
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_TITLE

/*
 * Plain text helpers for the T5 Strands end strip (no Compose host — the
 * D34/D35 wording is verified in the unit suite, AGENTS.md D26).
 *
 * T4-N2: the loss strip now carries D34's **daily quote**, in the same
 * quoted/italic presentation as the Connections loss screen.
 */

/** How long a fresh result stays on screen before the leaderboard opens (D35). */
const val STRANDS_AUTO_SHOW_DELAY_MS = LEADERBOARD_AUTO_SHOW_DELAY_MS

/** The D34 daily loss quote, stable for a puzzle date (T4-N2). */
fun strandsLossQuoteLine(puzzleDate: String): String = "\u201C${lossQuoteFor(puzzleDate)}\u201D"

/** "Well done, <name>!" on a win; giving up is the only way to lose (D48). */
fun strandsResultTitle(outcome: GameOutcome, playerName: String): String =
    if (outcome == GameOutcome.Won) wellDoneLine(playerName) else GAVE_UP_TITLE

/** "Solved in 4:05" on a win; a give-up has no solve time to brag about. */
fun strandsResultTimeLine(outcome: GameOutcome, elapsedMs: Long): String? =
    if (outcome == GameOutcome.Won) "Solved in ${formatPlayTime(elapsedMs / 1000)}" else null

/** The D35 button that reopens a finished game's board. */
fun strandsViewLeaderboardLabel(): String = VIEW_LEADERBOARD

/** Label above a revealed answer on the give-up end strip (plan §8.2). */
fun strandsRevealLabel(crossing: Boolean): String =
    if (crossing) "Crossing word" else "Theme word"

/**
 * The revealed answer as the player reads it: the crossing word uses its
 * spaced display form, theme words their letters-only word.
 */
fun strandsRevealWord(answer: StrandsFoundWord, crossingDisplay: String): String =
    if (answer.crossing) crossingDisplay else answer.word
