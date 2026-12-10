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
import io.github.jamesgallagher.wordgames.ui.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.ui.game.ConnectionsScreen
import io.github.jamesgallagher.wordgames.ui.game.ConnectionsViewModel
import io.github.jamesgallagher.wordgames.ui.game.ConnectionsViewModelFactory
import io.github.jamesgallagher.wordgames.ui.hint.HintScreen
import io.github.jamesgallagher.wordgames.ui.hint.HintViewModel
import io.github.jamesgallagher.wordgames.ui.hint.HintViewModelFactory
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuScreen
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuViewModel
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuViewModelFactory
import io.github.jamesgallagher.wordgames.ui.stub.GameStubScreen
import io.github.jamesgallagher.wordgames.ui.theme.WordGamesTheme

/**
 * Single activity hosting Compose. Navigation is state-based (B1 card: no
 * navigation library) — menu ↔ game ↔ hint screens. Connections (Stage B2)
 * opens the real board; every other available registry key opens the stub
 * (D13). The hint screen (Stage B3 / D9) opens from the game's light-bulb
 * button and returns to the game on back.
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
                            // Routing rule (B2 card): the connections key opens
                            // the real game screen; other keys keep the stub.
                            screen = if (game.key == GAME_KEY_CONNECTIONS) {
                                AppScreen.Connections
                            } else {
                                AppScreen.GameStub(game.key, game.name)
                            }
                        },
                        onRefresh = menuViewModel::refresh,
                    )

                    AppScreen.Connections -> {
                        val connectionsViewModel: ConnectionsViewModel = viewModel(
                            factory = ConnectionsViewModelFactory(container.repository),
                        )
                        val connectionsState by connectionsViewModel.state
                            .collectAsStateWithLifecycle()
                        ConnectionsScreen(
                            state = connectionsState,
                            onBack = { screen = AppScreen.Menu },
                            onHint = { screen = AppScreen.Hint },
                            onTileTap = connectionsViewModel::onTileTap,
                            onShuffle = connectionsViewModel::onShuffle,
                            onDeselectAll = connectionsViewModel::onDeselectAll,
                            onSubmit = connectionsViewModel::onSubmit,
                            onRetry = connectionsViewModel::load,
                        )
                    }

                    AppScreen.Hint -> {
                        val hintViewModel: HintViewModel = viewModel(
                            factory = HintViewModelFactory(container.repository),
                        )
                        val hintState by hintViewModel.state.collectAsStateWithLifecycle()
                        HintScreen(
                            state = hintState,
                            onBack = { screen = AppScreen.Connections },
                            onRevealTap = hintViewModel::onRevealTap,
                            onRetry = hintViewModel::load,
                        )
                    }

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
