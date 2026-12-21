package io.github.jamesgallagher.wordgames.ui.update

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.jamesgallagher.wordgames.ui.game.rememberReducedMotion
import kotlinx.coroutines.delay

/** The banner sits this far down, just under the top app bar. */
private val BANNER_TOP = 72.dp

/** How long the in-game update banner stays up (D59). */
internal const val UPDATE_BANNER_MS = 6_000L

/**
 * What the in-game banner says when a newer release turns up mid-game (D59).
 * On a Screen Time phone it installs by itself on the home screen; elsewhere
 * the player updates from there.
 */
fun updateBannerText(versionName: String, autoInstall: Boolean): String =
    if (autoInstall) {
        "Update ready! It installs when you go back to the home screen."
    } else {
        "Version $versionName is ready. Update from the home screen."
    }

/**
 * A short, non-blocking banner shown once per release when an update is found
 * while a game is on screen (the update offer itself waits for the menu, so
 * play is never interrupted). It slides in under the top bar, hides itself
 * after [UPDATE_BANNER_MS] (longer if accessibility services ask) and goes on
 * a tap. Touches outside it reach the game.
 */
@Composable
fun UpdateBanner(state: UpdateUiState, gameplay: Boolean) {
    val release = state.available
    val waiting = gameplay && state.phase == UpdatePhase.AVAILABLE_DEFERRED && release != null
    // One banner per release, even across rotation.
    var shownFor by rememberSaveable { mutableStateOf<String?>(null) }
    var visible by remember { mutableStateOf(false) }
    val accessibility = LocalAccessibilityManager.current
    val reduceMotion = rememberReducedMotion()

    LaunchedEffect(waiting, release?.file) {
        if (!waiting || release == null) {
            visible = false
            return@LaunchedEffect
        }
        if (shownFor == release.file) return@LaunchedEffect
        shownFor = release.file
        visible = true
        delay(
            accessibility?.calculateRecommendedTimeoutMillis(
                originalTimeoutMillis = UPDATE_BANNER_MS,
                containsIcons = true,
                containsText = true,
            ) ?: UPDATE_BANNER_MS,
        )
        visible = false
    }

    val text = release?.let { updateBannerText(it.versionName, state.autoInstall) } ?: return
    // Popup: floats over whichever screen is showing, without taking focus.
    // Placed by offset, not padding, so it blocks no touches below itself.
    val below = with(LocalDensity.current) { BANNER_TOP.roundToPx() }
    Popup(
        alignment = Alignment.TopCenter,
        offset = IntOffset(0, below),
        properties = PopupProperties(focusable = false),
    ) {
        AnimatedVisibility(
            visible = visible,
            enter = if (reduceMotion) fadeIn(tween(150)) else slideInVertically { -it } + fadeIn(),
            exit = if (reduceMotion) fadeOut(tween(150)) else slideOutVertically { -it } + fadeOut(),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.inverseSurface,
                contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                shadowElevation = 8.dp,
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .widthIn(max = 480.dp)
                    .clickable { visible = false }
                    .semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.inversePrimary,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.size(12.dp))
                    Text(text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
