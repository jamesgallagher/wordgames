package io.github.jamesgallagher.wordgames.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.view.WindowCompat
import io.github.jamesgallagher.wordgames.domain.Appearance

// Palette echoing the Connections difficulty tiles (D5/D23 concept A).
private val LightColors = lightColorScheme(
    primary = Color(0xFF1B4E7E),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3E4F5),
    onPrimaryContainer = Color(0xFF041E33),
    secondary = Color(0xFF4E6550),
    tertiary = Color(0xFF6A5A7E),
    background = Color(0xFFFCFCFF),
    onBackground = Color(0xFF1A1C1E),
    surface = Color(0xFFFCFCFF),
    onSurface = Color(0xFF1A1C1E),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFA3C9ED),
    onPrimary = Color(0xFF062A45),
    primaryContainer = Color(0xFF1B4E7E),
    onPrimaryContainer = Color(0xFFD3E4F5),
    secondary = Color(0xFFB3CBB2),
    tertiary = Color(0xFFD6C2EC),
    background = Color(0xFF1A1C1E),
    onBackground = Color(0xFFE2E2E6),
    surface = Color(0xFF1A1C1E),
    onSurface = Color(0xFFE2E2E6),
)

/**
 * Whether the games are drawn dark: the player's [Appearance] choice (D58)
 * applied to the phone's own setting. Null outside [WordGamesTheme].
 */
private val LocalAppDarkTheme = staticCompositionLocalOf<Boolean?> { null }

/**
 * True when the games should be dark. Use this, never [isSystemInDarkTheme],
 * so the in-app Appearance choice wins over the phone's setting (D58).
 */
@Composable
fun isAppInDarkTheme(): Boolean = LocalAppDarkTheme.current ?: isSystemInDarkTheme()

@Composable
fun WordGamesTheme(
    appearance: Appearance = Appearance.DEFAULT,
    content: @Composable () -> Unit,
) {
    val darkTheme = appearance.isDark(phoneIsDark = isSystemInDarkTheme())
    val colors = if (darkTheme) DarkColors else LightColors
    AppSystemBars(darkTheme, colors.surface)
    CompositionLocalProvider(LocalAppDarkTheme provides darkTheme) {
        MaterialTheme(
            colorScheme = colors,
            content = content,
        )
    }
}

/**
 * Status and navigation bars in the games' surface colour, with icons that
 * stay readable on it. The home screen paints its own bars over these while
 * it is showing and puts these back when it leaves.
 */
@Suppress("DEPRECATION") // Still the way to colour the bars at targetSdk 34.
@Composable
private fun AppSystemBars(darkTheme: Boolean, surface: Color) {
    val window = (LocalContext.current as? Activity)?.window ?: return
    DisposableEffect(window, darkTheme) {
        window.statusBarColor = surface.toArgb()
        window.navigationBarColor = surface.toArgb()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !darkTheme
            isAppearanceLightNavigationBars = !darkTheme
        }
        onDispose { }
    }
}
