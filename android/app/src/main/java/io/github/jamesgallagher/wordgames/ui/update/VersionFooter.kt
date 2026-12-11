package io.github.jamesgallagher.wordgames.ui.update

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/**
 * Bottom of the games menu (D36): the installed version, whether it is the
 * latest, and an Update button when the server has a newer release.
 */
@Composable
fun VersionFooter(
    installedVersionName: String,
    installedVersionCode: Int,
    state: UpdateUiState,
    onUpdate: () -> Unit,
    onCheckAgain: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = installedLine(installedVersionName, installedVersionCode),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        val latest = state.latest
        when (state.versionStatus) {
            VersionStatus.CHECKING -> StatusText(CHECKING_TEXT)

            VersionStatus.UP_TO_DATE -> StatusText(UP_TO_DATE_TEXT)

            VersionStatus.UNKNOWN -> TextButton(onClick = onCheckAgain) { Text(CHECK_FAILED_TEXT) }

            VersionStatus.UPDATE_AVAILABLE -> if (latest != null) {
                StatusText(availableLine(latest.versionName), MaterialTheme.colorScheme.primary)
                Spacer(Modifier.size(6.dp))
                Button(
                    onClick = onUpdate,
                    enabled = state.phase == UpdatePhase.SILENT ||
                        state.phase == UpdatePhase.AVAILABLE_DEFERRED,
                ) {
                    Text(if (state.phase == UpdatePhase.DOWNLOADING) "Downloading…" else UPDATE_BUTTON_TEXT)
                }
            }
        }
    }
}

@Composable
private fun StatusText(text: String, colour: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text = text, style = MaterialTheme.typography.bodySmall, color = colour, textAlign = TextAlign.Center)
}

/** "Version 0.1.0 (build 1)". */
fun installedLine(versionName: String, versionCode: Int): String = "Version $versionName (build $versionCode)"

/** "Version 0.2.0 is available". */
fun availableLine(versionName: String): String = "Version $versionName is available"

const val CHECKING_TEXT = "Checking for updates…"
const val UP_TO_DATE_TEXT = "You have the latest version"
const val CHECK_FAILED_TEXT = "Couldn't check for updates — tap to try again"
const val UPDATE_BUTTON_TEXT = "Update now"
