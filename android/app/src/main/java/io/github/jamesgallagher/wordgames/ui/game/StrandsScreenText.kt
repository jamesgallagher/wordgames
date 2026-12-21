package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.EarnedHintResult
import io.github.jamesgallagher.wordgames.domain.game.StrandsFeedback
import io.github.jamesgallagher.wordgames.domain.game.StrandsGame

/*
 * The Strands board's plain text helpers (T4). Pure Kotlin, no Compose host:
 * every submission outcome, the counter, the Free hint meter and the
 * TalkBack labels are verified in the unit suite (AGENTS.md D26).
 *
 * Wording is deliberately short and grounded in the product's language — the
 * "Free hint" button is named to stay distinct from the top-bar lightbulb,
 * which is the star-costing hint (plan §7.2, D34).
 */

const val FREE_HINT_LABEL = "Free hint"
const val FIND_HINTED_WORD_FIRST = "Find the hinted word first"

/** "N of M found", where M includes the crossing word (plan §1.1/§7.2). */
fun strandsCounterText(found: Int, total: Int): String = "$found of $total found"

/**
 * The compact "N/M" the one-line status row shows (D54); TalkBack reads the
 * long [strandsCounterText] form instead.
 */
fun strandsCounterShort(found: Int, total: Int): String = "$found/$total"

/**
 * What the traced-word line says while nothing is traced and there is no
 * message (D54). It replaces the old "· · ·", which read as decoration.
 */
const val STRANDS_TRACE_PLACEHOLDER = "Drag across letters to spell a word"

/** Spoken with the Free hint button; the visible caption was dropped (D54). */
const val FREE_HINT_NEVER_COSTS = "earned with bonus words, never costs a star"

/**
 * The feedback toast for a submission (plan §1.3). Every [StrandsFeedback]
 * outcome has a line; [word] is the submitted word and [crossingDisplay] the
 * crossing word with spaces, used when that answer is found.
 */
fun strandsFeedbackText(
    feedback: StrandsFeedback,
    word: String,
    crossingDisplay: String = word,
): String = when (feedback) {
    StrandsFeedback.TooShort -> "Too short — at least 4 letters"
    StrandsFeedback.TooLong -> "Too long — 24 letters at most"
    StrandsFeedback.NotAWord -> "Not in the word list"
    StrandsFeedback.AlreadyFound -> "Already found"
    StrandsFeedback.NonTheme -> "$word — bonus word, one step closer to a free hint"
    StrandsFeedback.Theme -> "$word found!"
    StrandsFeedback.Crossing -> "$crossingDisplay — the crossing word!"
}

/**
 * What tapping the Free hint button did (plan §2.2). Returns null when
 * nothing needs saying (no hint available).
 */
fun strandsHintNotice(result: EarnedHintResult): String? = when (result) {
    EarnedHintResult.NotAvailable -> null
    EarnedHintResult.Circled -> "A word's letters are circled"
    EarnedHintResult.Ordered -> "Now follow the letter order"
    EarnedHintResult.FindHintedWordFirst -> FIND_HINTED_WORD_FIRST
}

/** Number of lit meter segments: the 0–2 progress, or all three when ready. */
fun strandsMeterFill(meter: Int, hintsAvailable: Int, segments: Int = StrandsGame.WORDS_PER_HINT): Int =
    if (hintsAvailable > 0) segments else meter.coerceIn(0, segments)

/** "×2" badge when more than one hint is banked (plan §7.2). */
fun strandsHintBadge(hintsAvailable: Int): String? =
    if (hintsAvailable > 1) "\u00D7$hintsAvailable" else null

/**
 * TalkBack label for the Free hint button (plan §2.1):
 * "Free hint, 1 out of 3 non-theme words found". The banked hints and the
 * level-2 "find the hinted word first" state are appended when relevant, so
 * the button's spoken label matches what a sighted player sees.
 */
fun strandsHintButtonDescription(
    meter: Int,
    hintsAvailable: Int,
    hintOrdered: Boolean,
    wordsPerHint: Int = StrandsGame.WORDS_PER_HINT,
): String = buildString {
    append("$FREE_HINT_LABEL, $meter out of $wordsPerHint non-theme words found")
    if (hintsAvailable > 0) append(", $hintsAvailable free hints ready")
    if (hintOrdered) append(", $FIND_HINTED_WORD_FIRST")
    append(", $FREE_HINT_NEVER_COSTS")
}

/** The button is tappable when a hint is ready, or at level 2 (third tap, free). */
fun strandsHintButtonEnabled(hintsAvailable: Int, hintOrdered: Boolean): Boolean =
    hintsAvailable > 0 || hintOrdered
