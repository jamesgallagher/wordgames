package io.github.jamesgallagher.wordgames.data.wordle

import android.content.Context

/**
 * The bundled Wordle guess dictionary (W3, card criteria 5 + 8).
 *
 * **Provenance:** `assets/wordle/valid-guesses.txt` is derived from the
 * **dwyl/english-words** project's `words_alpha.txt` (master branch,
 * **The Unlicense** — public domain), filtered to entries matching
 * `^[a-z]{5}$` (five lowercase letters), sorted and de-duplicated:
 * **15,920 words**, LF line endings, no BOM. One entry was removed before the
 * first push because it matched a private term in the privacy gate (the term is
 * not recorded here). It is deliberately **not** derived from the source,
 * so bundling it carries no source ToS risk (the D1 scraping rules cover
 * source content only; a public-domain word list is safe to ship).
 *
 * **Defensive loading (criterion 5):** git may normalise the asset to CRLF on
 * a Windows checkout, and a `\r` left on a word would make every guess of
 * that word invalid. [parse] therefore splits on newlines — [String.lineSequence]
 * handles LF, CRLF and lone CR — and **trims every entry** (stripping `\r` and
 * stray whitespace) before dropping blanks. The result is a set, so duplicate
 * lines collapse.
 *
 * **Testability (D26):** parsing is a pure function of the text ([parse]), so
 * unit tests inject small lists and CRLF/LF variants without touching the
 * asset; [load] is the single Android seam (Context.assets) and is exercised
 * against the real bundled file under Robolectric.
 */
object WordleWordList {

    /** The asset path inside the APK. */
    const val ASSET_PATH: String = "wordle/valid-guesses.txt"

    /**
     * Defensive parse of the word-list text: split on newlines (LF, CRLF or
     * CR), trim every entry and drop blanks. Case is **not** changed here —
     * [io.github.jamesgallagher.wordgames.domain.game.GuessValidator] owns
     * case normalisation for lookups.
     */
    fun parse(text: String): Set<String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    /** The bundled list, loaded from the APK's assets (the Android seam). */
    fun load(context: Context): Set<String> =
        context.assets.open(ASSET_PATH).bufferedReader().use { reader ->
            parse(reader.readText())
        }
}