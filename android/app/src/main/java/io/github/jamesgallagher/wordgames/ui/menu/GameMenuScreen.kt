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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.core.view.WindowCompat
import io.github.jamesgallagher.wordgames.R
import io.github.jamesgallagher.wordgames.domain.Appearance
import io.github.jamesgallagher.wordgames.domain.Game
import io.github.jamesgallagher.wordgames.ui.theme.isAppInDarkTheme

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
    /** The Christmas look while it is in season (D56). */
    season: HomeSeason = HomeSeason.STANDARD,
    /** The games' light/dark choice (D58); the home screen itself never changes. */
    appearance: Appearance = Appearance.DEFAULT,
    onAppearanceChange: (Appearance) -> Unit = {},
) {
    val christmas = season == HomeSeason.CHRISTMAS_EVE
    var showAppearance by rememberSaveable { mutableStateOf(false) }
    HomeSystemBars(christmas)
    MaterialTheme(colorScheme = HomeScheme) {
        Surface(color = Color.Transparent, contentColor = OnBackground) {
            Box(Modifier.fillMaxSize()) {
                if (christmas) {
                    ChristmasBackground(Modifier.matchParentSize())
                } else {
                    HomeBackground(Modifier.matchParentSize())
                }
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .widthIn(max = MaxContentWidth)
                            .fillMaxWidth()
                            .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        item(key = "#title") {
                            HomeTitle(
                                refreshing = state.refreshing,
                                onRefresh = onRefresh,
                                christmas = christmas,
                                appearance = appearance,
                                onAppearance = { showAppearance = true },
                            )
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
                            .background(
                                if (christmas) Color(ChristmasColours.FOOTER) else Ink.copy(alpha = 0.6f),
                            ),
                    ) {
                        footer()
                    }
                }
                if (christmas) {
                    ChristmasSnowFront(Modifier.matchParentSize())
                }
            }
        }
    }
    // Outside the home look on purpose: drawn in the games' theme, so it turns
    // light or dark as soon as a choice is made.
    if (showAppearance) {
        AppearanceDialog(
            current = appearance,
            onChoose = onAppearanceChange,
            onDismiss = { showAppearance = false },
        )
    }
}

/** Blends the system bars into the backdrop while the menu is on screen. */
@Suppress("DEPRECATION") // Still the way to colour the bars at targetSdk 34.
@Composable
private fun HomeSystemBars(christmas: Boolean) {
    val window = (LocalContext.current as? Activity)?.window ?: return
    // Keyed on the games' theme too: changing Appearance here re-paints the
    // app bars underneath (D58), so these must go back on top afterwards.
    val gamesDark = isAppInDarkTheme()
    DisposableEffect(window, christmas, gamesDark) {
        val statusBar = window.statusBarColor
        val navigationBar = window.navigationBarColor
        val insets = WindowCompat.getInsetsController(window, window.decorView)
        val lightStatusIcons = insets.isAppearanceLightStatusBars
        val lightNavigationIcons = insets.isAppearanceLightNavigationBars
        // The backdrop is dark in every season: light icons on it.
        insets.isAppearanceLightStatusBars = false
        insets.isAppearanceLightNavigationBars = false
        if (christmas) {
            window.statusBarColor = ChristmasColours.background.first().toInt()
            window.navigationBarColor = ChristmasColours.background.first().toInt()
        } else {
            window.statusBarColor = HomeColours.background.first().toInt()
            window.navigationBarColor = HomeColours.INK.toInt()
        }
        onDispose {
            window.statusBarColor = statusBar
            window.navigationBarColor = navigationBar
            insets.isAppearanceLightStatusBars = lightStatusIcons
            insets.isAppearanceLightNavigationBars = lightNavigationIcons
        }
    }
}

/** "WORD GAMES" in tumbling letter tiles, with the refresh button. */
@Composable
private fun HomeTitle(
    refreshing: Boolean,
    onRefresh: () -> Unit,
    christmas: Boolean,
    appearance: Appearance,
    onAppearance: () -> Unit,
) {
    val look = if (christmas) ChristmasTitle else StandardTitle
    val pill = if (christmas) Color(ChristmasColours.PILL) else Ink.copy(alpha = 0.45f)
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            modifier = Modifier.align(Alignment.End),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(
                onClick = onAppearance,
                modifier = Modifier.background(pill, CircleShape),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_appearance),
                    contentDescription = appearanceButtonDescription(appearance),
                )
            }
            IconButton(
                onClick = onRefresh,
                enabled = !refreshing,
                modifier = Modifier.background(pill, CircleShape),
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "Refresh game list",
                )
            }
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
                    TitleWord("WORD", tile, look.word, look, iconScore = "4", iconTilt = -8f, hat = christmas)
                    TitleWord("GAMES", tile, look.games, look, iconScore = "2", iconTilt = 7f)
                }
            } else {
                val tile = min(maxWidth / 6, 64.dp)
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TitleWord("WORD", tile, look.word, look, iconScore = "4", iconTilt = -8f, hat = christmas)
                    TitleWord("GAMES", tile, look.games, look, iconScore = "2", iconTilt = 7f)
                }
            }
        }
        Text(
            text = if (christmas) "Santa\u2019s on his way! Pick a game" else "Pick a game and play!",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            color = if (christmas) Color(ChristmasColours.PILL_TEXT) else OnBackground,
            modifier = Modifier
                .padding(top = 16.dp)
                .background(if (christmas) Color(ChristmasColours.PILL) else Ink.copy(alpha = 0.45f), CircleShape)
                .padding(horizontal = 18.dp, vertical = 6.dp),
        )
    }
}

/** How the title's tiles look: faces for the letters after W and G, their edge, and an optional glow. */
private class TitleLook(val word: List<Color>, val games: List<Color>, val edge: Color, val glow: Color?)

private val StandardTitle = TitleLook(
    word = (1..3).map { Color(HomeColours.tiles[it % HomeColours.tiles.size]) },
    games = (1..4).map { Color(HomeColours.tiles[(3 + it) % HomeColours.tiles.size]) },
    edge = Ink,
    glow = null,
)

/** Warm lamplit tiles glowing in the moonlight (D56). */
private val ChristmasTitle = TitleLook(
    word = ChristmasColours.tiles.take(3).map { Color(it) },
    games = ChristmasColours.tiles.drop(3).map { Color(it) },
    edge = Color(ChristmasColours.TILE_EDGE),
    glow = Color(ChristmasColours.TILE_GLOW),
)

/**
 * One word of the title. The first letter is the app icon's tile (D23): cream
 * on a tan edge with a navy letter, its little score, and the icon's
 * [iconTilt]; at Christmas the W wears a Santa [hat]. The rest use [faces],
 * tilting alternately from there.
 */
@Composable
private fun TitleWord(
    word: String,
    tile: Dp,
    faces: List<Color>,
    look: TitleLook,
    iconScore: String,
    iconTilt: Float,
    hat: Boolean = false,
) {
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
                    glow = look.glow,
                    hat = hat,
                )
            } else {
                val leansLeft = (index % 2 == 0) == (iconTilt < 0)
                TitleTile(
                    letter = letter,
                    tile = tile,
                    face = faces[index - 1],
                    edge = look.edge,
                    ink = Ink,
                    tilt = if (leansLeft) -6f else 5f,
                    glow = look.glow,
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
    glow: Color? = null,
    hat: Boolean = false,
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
            .then(
                if (glow == null) {
                    Modifier
                } else {
                    Modifier.drawBehind {
                        val radius = size.maxDimension * 0.9f
                        drawCircle(Brush.radialGradient(listOf(glow, Color.Transparent), center, radius), radius)
                    }
                },
            )
            .rotate(tilt)
            .background(edge, shape)
            .padding(bottom = tile * 0.094f)
            .size(tile)
            .then(
                if (hat) {
                    Modifier.drawWithContent {
                        drawContent()
                        drawSantaHat(size.width)
                    }
                } else {
                    Modifier
                },
            )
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
