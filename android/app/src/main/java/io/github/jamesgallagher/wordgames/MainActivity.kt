package io.github.jamesgallagher.wordgames

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.jamesgallagher.wordgames.di.AppContainer
import io.github.jamesgallagher.wordgames.ui.AppScreen
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuScreen
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuViewModel
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuViewModelFactory
import io.github.jamesgallagher.wordgames.ui.stub.GameStubScreen
import io.github.jamesgallagher.wordgames.ui.theme.WordGamesTheme

/**
 * Single activity hosting Compose. Navigation is state-based (B1 card: no
 * navigation library) — menu ↔ game stub.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val container: AppContainer = (application as WordGamesApp).container
        // One-time background refresh on launch (WorkManager boundary).
        container.triggerLaunchRefresh()

        setContent {
            WordGamesTheme {
                val menuViewModel: GameMenuViewModel = viewModel(
                    factory = GameMenuViewModelFactory(container.repository),
                )
                var screen by remember { mutableStateOf<AppScreen>(AppScreen.Menu) }
                val menuState by menuViewModel.state.collectAsStateWithLifecycle()

                when (val current = screen) {
                    AppScreen.Menu -> GameMenuScreen(
                        state = menuState,
                        onGameClick = { game ->
                            screen = AppScreen.GameStub(game.key, game.name)
                        },
                        onRefresh = menuViewModel::refresh,
                    )

                    is AppScreen.GameStub -> GameStubScreen(
                        gameKey = current.gameKey,
                        gameName = current.gameName,
                        onBack = { screen = AppScreen.Menu },
                    )
                }
            }
        }
    }
}
