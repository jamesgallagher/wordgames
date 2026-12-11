package io.github.jamesgallagher.wordgames.ui.game

import android.os.SystemClock
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.jamesgallagher.wordgames.domain.formatPlayTime

/**
 * The play clock under the stars (D35): counts up once a second while
 * [running], from [elapsedMs] as last published by the ViewModel. Shared by
 * the Connections and Wordle boards (W4 lift — one implementation, identical
 * behaviour for both games).
 */
@Composable
fun PlayClock(elapsedMs: Long, running: Boolean, modifier: Modifier = Modifier) {
    var shownMs by remember(elapsedMs, running) { mutableLongStateOf(elapsedMs) }
    LaunchedEffect(elapsedMs, running) {
        if (!running) return@LaunchedEffect
        val start = SystemClock.elapsedRealtime()
        while (true) {
            shownMs = elapsedMs + (SystemClock.elapsedRealtime() - start)
            kotlinx.coroutines.delay(250)
        }
    }
    val text = formatPlayTime(shownMs / 1000)
    Text(
        text = "\u23F1 $text",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .padding(top = 4.dp)
            .semantics { contentDescription = "Time $text" },
    )
}