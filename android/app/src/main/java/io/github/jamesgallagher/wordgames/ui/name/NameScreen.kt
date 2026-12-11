package io.github.jamesgallagher.wordgames.ui.name

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.jamesgallagher.wordgames.data.prefs.PLAYER_NAME_MAX_LENGTH
import io.github.jamesgallagher.wordgames.data.prefs.cleanPlayerName

/**
 * Asked once, the first time the app opens: the player's name for
 * "Well done, Alex!" and, later, the leaderboard. No sign-in — it is just a
 * name kept on the phone.
 */
@Composable
fun NameScreen(onSave: (String) -> Unit) {
    var typed by rememberSaveable { mutableStateOf("") }
    val cleaned = cleanPlayerName(typed)
    val save = { cleaned?.let(onSave) }
    Surface(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "Welcome to Word Games",
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = "What's your name?",
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(16.dp))
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it.take(PLAYER_NAME_MAX_LENGTH + 5) },
                label = { Text("Your name") },
                singleLine = true,
                isError = typed.isNotBlank() && cleaned == null,
                supportingText = {
                    Text("Shown when you finish a puzzle (up to $PLAYER_NAME_MAX_LENGTH letters).")
                },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Words,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { save() }),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.size(16.dp))
            Button(onClick = { save() }, enabled = cleaned != null) {
                Text("Let's play")
            }
        }
    }
}
