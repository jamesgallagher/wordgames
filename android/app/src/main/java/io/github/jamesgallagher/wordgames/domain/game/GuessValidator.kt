package io.github.jamesgallagher.wordgames.domain.game

import java.util.Locale

/**
 * Validates a Wordle guess against the bundled word list plus the day's
 * solution (card criteria 5–7). Pure Kotlin — the word list arrives as a set
 * and the asset loading sits behind a seam ([io.github.jamesgallagher.wordgames.data.wordle.WordleWordList]),
 * so unit tests inject a small list and run the real rules (AGENTS.md D26).
 *
 * **The bundled word list's provenance** (card criterion 8): the asset
 * `assets/wordle/valid-guesses.txt` is derived from the **dwyl/english-words**
 * project's `words_alpha.txt` (master branch, **The Unlicense** — public
 * domain), filtered to entries matching `^[a-z]{5}$`, sorted and de-duplicated
 * (15,920 five-letter lowercase words). It is deliberately **not** derived from the source,
 * so shipping it carries no source ToS risk.
 *
 * **HARD RULE (card criterion 6): the day's solution is ALWAYS accepted, even
 * when it is NOT in the bundled dictionary.** the source's daily solution may be
 * absent from words_alpha.txt; a player who types the solution must never be
 * told it is invalid. [isValid] therefore checks the solution *before* the
 * dictionary.
 *
 * **Case normalisation (criterion 7):** a guess may arrive UPPERCASE (Wordle
 * displays uppercase; the server's solution is UPPERCASE) while the bundled
 * dictionary is lowercase. Guesses are normalised to UPPERCASE for the
 * solution check and to lowercase for the dictionary lookup; dictionary
 * entries are trimmed and lowercased on construction, so a CRLF-normalised
 * asset checkout still validates (the loader trims too — belt and braces).
 */
class GuessValidator(
    validWords: Set<String>,
    solution: String,
) {

    /** Lowercase, trimmed dictionary (the bundled list is already lowercase). */
    private val dictionary: Set<String> =
        validWords.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }

    /** The day's solution, normalised (UPPERCASE — the server contract). */
    private val answer: String = solution.trim().uppercase(Locale.ROOT)

    /**
     * True when [guess] may be submitted: exactly [WordleGame.WORD_LENGTH]
     * letters (after trimming) and either equal to the day's solution (the
     * hard rule — checked first, criterion 6) or present in the dictionary.
     */
    fun isValid(guess: String): Boolean {
        val normalized = guess.trim().uppercase(Locale.ROOT)
        if (normalized.length != WordleGame.WORD_LENGTH) return false
        // HARD RULE: the solution is always accepted, dictionary or not.
        if (normalized == answer) return true
        return normalized.lowercase(Locale.ROOT) in dictionary
    }
}