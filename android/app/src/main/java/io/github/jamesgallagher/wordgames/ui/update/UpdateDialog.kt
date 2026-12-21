package io.github.jamesgallagher.wordgames.ui.update

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * The launch update dialog (Stage B4 / decision D17): "Word Games {version}
 * is available — download?" → progress → verified → install, with error +
 * retry and unknown-sources guidance. Every other phase renders nothing —
 * no release, up to date, a failed check, or an offer DEFERRED because
 * gameplay is active (rule-6 gate: this dialog must never compose over a
 * game screen — [UpdatePhase.AVAILABLE_DEFERRED] waits for a non-gameplay
 * surface).
 */
@Composable
fun UpdateDialog(
    state: UpdateUiState,
    onDownload: () -> Unit,
    onRetry: () -> Unit,
    onInstall: () -> Unit,
    onDismiss: () -> Unit,
    onOpenInstallSettings: () -> Unit,
    onRecheckPermission: () -> Unit,
) {
    when (state.phase) {
        UpdatePhase.AVAILABLE -> {
            val release = state.available
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text("Update available") },
                text = {
                    Text(
                        "Word Games ${release?.versionName} is available" +
                            if (state.oneTap) ". The app closes for a moment to update." else " — download?",
                    )
                },
                confirmButton = {
                    TextButton(onClick = onDownload) { Text(if (state.oneTap) "Update" else "Download") }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text("Not now") }
                },
            )
        }

        UpdatePhase.DOWNLOADING -> {
            val fraction = if (state.totalBytes > 0) {
                (state.bytesRead.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            AlertDialog(
                // Downloading: no dismissal mid-flight (the download cannot be
                // cancelled yet — documented behaviour, Stage B4 card).
                onDismissRequest = {},
                title = { Text(if (state.autoInstall) AUTO_UPDATE_TITLE else "Downloading update") },
                text = {
                    Column {
                        if (state.autoInstall) {
                            Text(AUTO_UPDATE_DETAIL, style = MaterialTheme.typography.bodyMedium)
                        }
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "${state.bytesRead} / ${state.totalBytes} bytes",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                confirmButton = { /* progress only */ },
            )
        }

        UpdatePhase.INSTALLING -> {
            AlertDialog(
                // No dismissal: Android replaces the app any moment now.
                onDismissRequest = {},
                title = { Text(if (state.autoInstall) AUTO_UPDATE_TITLE else "Installing update") },
                text = {
                    Column {
                        if (state.autoInstall) {
                            Text(AUTO_UPDATE_DETAIL, style = MaterialTheme.typography.bodyMedium)
                        }
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                },
                confirmButton = { /* progress only */ },
            )
        }

        UpdatePhase.READY_TO_INSTALL -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text("Update ready") },
                text = { Text("Download verified. Install Word Games ${state.available?.versionName}?") },
                confirmButton = {
                    TextButton(onClick = onInstall) { Text("Install") }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text("Later") }
                },
            )
        }

        UpdatePhase.NEEDS_PERMISSION -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text("Permission needed") },
                text = {
                    Text(
                        "Word Games needs the “install unknown apps” permission " +
                            "to install updates outside the store. Open the settings " +
                            "page, allow it for Word Games, then check again.",
                    )
                },
                confirmButton = {
                    TextButton(onClick = onRecheckPermission) { Text("Check again") }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = onOpenInstallSettings) { Text("Open settings") }
                        TextButton(onClick = onDismiss) { Text("Not now") }
                    }
                },
            )
        }

        UpdatePhase.ERROR -> {
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text("Update failed") },
                text = { Text(state.errorMessage ?: "The update could not be downloaded.") },
                confirmButton = {
                    TextButton(onClick = onRetry) { Text("Retry") }
                },
                dismissButton = {
                    TextButton(onClick = onDismiss) { Text("Dismiss") }
                },
            )
        }

        UpdatePhase.CHECKING, UpdatePhase.SILENT, UpdatePhase.AVAILABLE_DEFERRED -> Unit
    }
}

/** Dialog title while Screen Time updates the app by itself (D59). */
const val AUTO_UPDATE_TITLE = "Updating Word Games"

/** What the automatic update tells the player while it runs (D59). */
const val AUTO_UPDATE_DETAIL = "Getting the new version. The app restarts by itself in a moment."
