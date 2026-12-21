package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.GameFeedback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Words and timings of the Connections feedback pill and previous-guesses sheet. */
class ConnectionsGuessFeedbackTextTest {

    @Test
    fun `pill text per feedback, nothing for a plain miss`() {
        assertEquals(ALREADY_TRIED_TITLE, feedbackToastTitle(GameFeedback.AlreadyGuessed))
        assertEquals(ONE_AWAY_MESSAGE, feedbackToastTitle(GameFeedback.OneAway))
        assertNull(feedbackToastTitle(GameFeedback.Miss))
        assertNull(feedbackToastTitle(null))
    }

    @Test
    fun `already tried stays up longer than one away`() {
        assertTrue(
            feedbackToastMillis(GameFeedback.AlreadyGuessed) >
                feedbackToastMillis(GameFeedback.OneAway),
        )
        assertTrue(feedbackToastMillis(GameFeedback.AlreadyGuessed) >= 3_000L)
    }

    @Test
    fun `button description counts wrong guesses`() {
        assertEquals("Previous guesses, none yet", previousGuessesButtonDescription(0))
        assertEquals("Previous guesses, 1 wrong guess", previousGuessesButtonDescription(1))
        assertEquals("Previous guesses, 3 wrong guesses", previousGuessesButtonDescription(3))
    }

    @Test
    fun `sheet subtitle and card description`() {
        assertEquals("This puzzle only. 2 of 4 guesses used.", previousGuessesSubtitle(2))
        val guess = PreviousGuess(
            words = listOf(GuessWord("FIN"), GuessWord("MASK"), GuessWord("TANK"), GuessWord("RAM")),
            oneAway = true,
        )
        assertEquals(
            "Guess 1: FIN, MASK, TANK, RAM. One away. You just tried this again",
            previousGuessDescription(1, guess, repeated = true),
        )
        assertEquals(
            "Guess 2: FIN, MASK, TANK, RAM",
            previousGuessDescription(2, guess.copy(oneAway = false), repeated = false),
        )
    }
}
