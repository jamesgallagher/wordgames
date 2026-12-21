package io.github.jamesgallagher.wordgames.ui.hint

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/*
 * Giving up, shared by Wordle (D47) and Strands (D48): one warning and one
 * result wording, so the two games cannot drift apart.
 */

const val GIVE_UP_CONFIRM = "Give up"
const val GIVE_UP_CANCEL = "Keep playing"

/** The end screen after giving up. */
const val GAVE_UP_TITLE = "You gave up"
const val GAVE_UP_DETAIL = "You're not on today's leaderboard."

/** [answer] is "answer" for Wordle's one word, "answers" for Strands. */
fun giveUpTitle(answer: String): String = "Give up and see the $answer?"

fun giveUpPrompt(answer: String): String = "Tap to give up and see the $answer"

fun giveUpWarning(gameName: String): String =
    "Today's $gameName will end as \u201CGave up\u201D, not solved. You'll lose all your stars " +
        "and won't be on today's leaderboard.\n\nYou can't undo this."

/** Warns that seeing the answer ends the game as "Gave up". */
@Composable
fun GiveUpDialog(
    gameName: String,
    answer: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(giveUpTitle(answer)) },
        text = { Text(giveUpWarning(gameName)) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) { Text(GIVE_UP_CONFIRM) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(GIVE_UP_CANCEL) }
        },
    )
}
