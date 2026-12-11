package io.github.jamesgallagher.wordgames.data.wordle

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Word-list loader tests (W3 card criterion 5). The parse is a pure function
 * of the text, so the line-ending defences (LF / CRLF / lone CR, trimming,
 * blank lines) are tested without touching the asset; [WordleWordList.load] —
 * the single Android seam — is exercised against the **real bundled file**
 * under Robolectric (AGENTS.md D26: no mocks, the real asset runs).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WordleWordListTest {

    // ------------------------------------------------------------------
    // Defensive parse (criterion 5): CRLF-safe, trimmed, blank-free
    // ------------------------------------------------------------------

    @Test
    fun `lf line endings parse to the word set`() {
        assertEquals(
            setOf("alpha", "bravo", "charlie"),
            WordleWordList.parse("alpha\nbravo\ncharlie\n"),
        )
    }

    @Test
    fun `crlf line endings parse without stray carriage returns`() {
        // Git may normalise the asset to CRLF on a Windows checkout; a \r left
        // on a word would make every guess of that word invalid.
        assertEquals(
            setOf("alpha", "bravo", "charlie"),
            WordleWordList.parse("alpha\r\nbravo\r\ncharlie\r\n"),
        )
    }

    @Test
    fun `lone cr line endings parse`() {
        assertEquals(
            setOf("alpha", "bravo"),
            WordleWordList.parse("alpha\rbravo\r"),
        )
    }

    @Test
    fun `entries are trimmed of stray whitespace`() {
        assertEquals(
            setOf("alpha", "bravo"),
            WordleWordList.parse("  alpha\t \n\tbravo  \r\n"),
        )
    }

    @Test
    fun `blank lines are dropped`() {
        assertEquals(
            setOf("alpha"),
            WordleWordList.parse("\n\nalpha\n\n   \n\r\n"),
        )
    }

    @Test
    fun `duplicate lines collapse`() {
        assertEquals(
            setOf("alpha"),
            WordleWordList.parse("alpha\nalpha\r\nalpha\n"),
        )
    }

    @Test
    fun `empty text parses to an empty set`() {
        assertEquals(emptySet<String>(), WordleWordList.parse(""))
        assertEquals(emptySet<String>(), WordleWordList.parse("\n\r\n"))
    }

    // ------------------------------------------------------------------
    // The real bundled asset (committed as-is — card: do not regenerate)
    // ------------------------------------------------------------------

    @Test
    fun `the bundled asset loads intact — 15920 five-letter lowercase words`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val words = WordleWordList.load(context)
        // The committed asset is dwyl/english-words words_alpha.txt filtered to
        // ^[a-z]{5}$: 15,920 words (criterion 8 provenance; one entry matching a
        // private term was removed before the first push — see the asset commit).
        assertEquals(15920, words.size)
        assertTrue(words.contains("aahed")) // the asset's first line
        assertTrue(words.contains("about"))
        assertTrue(words.contains("zilch"))
        words.forEach { word ->
            assertEquals(5, word.length)
            assertTrue("entry not lowercase a-z: $word", word.all { it in 'a'..'z' })
        }
    }
}