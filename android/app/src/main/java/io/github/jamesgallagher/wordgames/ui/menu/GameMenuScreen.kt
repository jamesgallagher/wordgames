package io.github.jamesgallagher.wordgames.ui.menu

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import io.github.jamesgallagher.wordgames.domain.Game

private val Ink = Color(HomeColours.INK)
private val OnBackground = Color(HomeColours.ON_BACKGROUND)

/** Keeps buttons from stretching across tablets and landscape phones. */
private val MaxContentWidth = 560.dp

/** From this width the title fits on one line. */
private val OneLineTitleWidth = 480.dp

// The backdrop is vivid in light and dark mode alike, so everything on this
// screen (the footer included) uses one scheme that is readable on it.
private val HomeScheme = darkColorScheme(
    primary = Color(HomeColours.tiles.first()),
    onPrimary = Ink,
    onSurface = OnBackground,
    onSurfaceVariant = OnBackground,
    onBackground = OnBackground,
)

/**
 * Games menu: renders whatever registry the server returns (D13). Unavailable
 * games show as disabled "coming soon" buttons; when the network fails the
 * cached list is served with an offline indicator.
 */
@Composable
fun GameMenuScreen(
    state: GameMenuUiState,
    onGameClick: (Game) -> Unit,
    onRefresh: () -> Unit,
    /** Shown under the list: the version footer (D36). */
    footer: @Composable () -> Unit = {},
) {
    HomeSystemBars()
    MaterialTheme(colorScheme = HomeScheme) {
        Surface(color = Color.Transparent, contentColor = OnBackground) {
            Box(Modifier.fillMaxSize()) {
                HomeBackground(Modifier.matchParentSize())
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .widthIn(max = MaxContentWidth)
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        item(key = "#title") {
                            HomeTitle(refreshing = state.refreshing, onRefresh = onRefresh)
                        }
                        if (state.fromCache) {
                            item(key = "#offline") { OfflineIndicator() }
                        }
                        when {
                            state.loading && state.games.isEmpty() ->
                                item(key = "#loading") { LoadingIndicator() }

                            state.errorMessage != null && state.games.isEmpty() ->
                                item(key = "#error") {
                                    ErrorState(message = state.errorMessage, onRetry = onRefresh)
                                }

                            else -> items(state.games, key = { it.key }) { game ->
                                GameButton(game = game, onClick = { onGameClick(game) })
                            }
                        }
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(Ink.copy(alpha = 0.6f)),
                    ) {
                        footer()
                    }
                }
            }
        }
    }
}

/** Blends the system bars into the backdrop while the menu is on screen. */
@Suppress("DEPRECATION") // Still the way to colour the bars at targetSdk 34.
@Composable
private fun HomeSystemBars() {
    val window = (LocalContext.current as? Activity)?.window ?: return
    DisposableEffect(window) {
        val statusBar = window.statusBarColor
        val navigationBar = window.navigationBarColor
        window.statusBarColor = HomeColours.background.first().toInt()
        window.navigationBarColor = HomeColours.INK.toInt()
        onDispose {
            window.statusBarColor = statusBar
            window.navigationBarColor = navigationBar
        }
    }
}

/** "WORD GAMES" in tumbling letter tiles, with the refresh button. */
@Composable
private fun HomeTitle(refreshing: Boolean, onRefresh: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(
            onClick = onRefresh,
            enabled = !refreshing,
            modifier = Modifier
                .align(Alignment.End)
                .background(Ink.copy(alpha = 0.45f), CircleShape),
        ) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = "Refresh game list",
            )
        }
        BoxWithConstraints(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .clearAndSetSemantics {
                    contentDescription = "Word Games"
                    heading()
                },
        ) {
            if (maxWidth >= OneLineTitleWidth) {
                // Wide (landscape, tablet): one line, so the games stay in view.
                val tile = maxWidth / 11
                Row(horizontalArrangement = Arrangement.spacedBy(tile / 2)) {
                    TitleWord("WORD", tile, firstColour = 0, iconScore = "4", iconTilt = -8f)
                    TitleWord("GAMES", tile, firstColour = 3, iconScore = "2", iconTilt = 7f)
                }
            } else {
                val tile = min(maxWidth / 6, 64.dp)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TitleWord("WORD", tile, firstColour = 0, iconScore = "4", iconTilt = -8f)
                    TitleWord("GAMES", tile, firstColour = 3, iconScore = "2", iconTilt = 7f)
                }
            }
        }
        Text(
            text = "Pick a game and play!",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .padding(top = 16.dp)
                .background(Ink.copy(alpha = 0.45f), CircleShape)
                .padding(horizontal = 18.dp, vertical = 6.dp),
        )
    }
}

/**
 * One word of the title. The first letter is the app icon's tile (D23): cream
 * on a tan edge with a navy letter, its little score, and the icon's
 * [iconTilt]. The rest are bright tiles, tilting alternately from there.
 */
@Composable
private fun TitleWord(word: String, tile: Dp, firstColour: Int, iconScore: String, iconTilt: Float) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        word.forEachIndexed { index, letter ->
            if (index == 0) {
                TitleTile(
                    letter = letter,
                    tile = tile,
                    face = Color(HomeColours.ICON_TILE),
                    edge = Color(HomeColours.ICON_EDGE),
                    ink = Color(HomeColours.ICON_LETTER),
                    tilt = iconTilt,
                    score = iconScore,
                )
            } else {
                val leansLeft = (index % 2 == 0) == (iconTilt < 0)
                TitleTile(
                    letter = letter,
                    tile = tile,
                    face = Color(HomeColours.tiles[(firstColour + index) % HomeColours.tiles.size]),
                    edge = Ink,
                    ink = Ink,
                    tilt = if (leansLeft) -6f else 5f,
                )
            }
        }
    }
}

@Composable
private fun TitleTile(
    letter: Char,
    tile: Dp,
    face: Color,
    edge: Color,
    ink: Color,
    tilt: Float,
    score: String? = null,
) {
    // dp, not sp: the letters must not outgrow their tiles.
    val density = LocalDensity.current
    val letterSize = with(density) { (tile * 0.64f).toSp() }
    val scoreSize = with(density) { (tile * 0.19f).toSp() }
    // The icon's proportions: corner 6/32 and edge 3/32 of the tile.
    val shape = RoundedCornerShape(tile * 0.19f)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .rotate(tilt)
            .background(edge, shape)
            .padding(bottom = tile * 0.094f)
            .size(tile)
            .background(face, shape),
    ) {
        Text(
            text = letter.toString(),
            color = ink,
            fontSize = letterSize,
            lineHeight = letterSize,
            fontWeight = FontWeight.Black,
        )
        if (score != null) {
            Text(
                text = score,
                color = ink,
                fontSize = scoreSize,
                lineHeight = scoreSize,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = tile * 0.08f, bottom = tile * 0.05f),
            )
        }
    }
}

@Composable
private fun OfflineIndicator() {
    Surface(
        color = Ink.copy(alpha = 0.75f),
        contentColor = OnBackground,
        shape = CircleShape,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = "Offline — showing cached games",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun LoadingIndicator() {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(48.dp),
    ) {
        CircularProgressIndicator()
    }
}

@Composable
private fun ErrorState(
    message: String,
    onRetry: () -> Unit,
) {
    Surface(
        color = Ink.copy(alpha = 0.75f),
        contentColor = OnBackground,
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "Couldn't load the game list",
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(16.dp))
            Button(onClick = onRetry) {
                Text("Retry")
            }
        }
    }
}
