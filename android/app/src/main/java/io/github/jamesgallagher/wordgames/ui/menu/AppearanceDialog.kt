package io.github.jamesgallagher.wordgames.ui.menu

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.jamesgallagher.wordgames.domain.Appearance

const val APPEARANCE_TITLE = "Appearance"
const val APPEARANCE_NOTE = "Applies to every game. The home screen keeps its own look."

/** What a screen reader says for the home screen's Appearance button. */
fun appearanceButtonDescription(appearance: Appearance): String =
    "Appearance: ${appearance.label}"

/**
 * Choose light, dark or match the phone for every game (D58). A choice takes
 * effect at once (this dialog is drawn in the games' theme, so it changes with
 * it, showing the choice took); Done closes it.
 */
@Composable
internal fun AppearanceDialog(
    current: Appearance,
    onChoose: (Appearance) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(APPEARANCE_TITLE) },
        text = {
            Column(Modifier.selectableGroup()) {
                Appearance.entries.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .selectable(
                                selected = option == current,
                                onClick = { onChoose(option) },
                                role = Role.RadioButton,
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // The row handles the tap and announces the choice.
                        RadioButton(selected = option == current, onClick = null)
                        Spacer(Modifier.size(16.dp))
                        Column {
                            Text(option.label, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                option.description,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(Modifier.size(12.dp))
                Text(
                    APPEARANCE_NOTE,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}
