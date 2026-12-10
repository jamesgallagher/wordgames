package io.github.jamesgallagher.wordgames.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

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

@Composable
fun WordGamesTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
