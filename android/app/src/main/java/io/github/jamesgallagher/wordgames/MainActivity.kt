package io.github.jamesgallagher.wordgames

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.jamesgallagher.wordgames.BuildConfig
import io.github.jamesgallagher.wordgames.di.AppContainer
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.update.UpdateChecker
import io.github.jamesgallagher.wordgames.ui.AppScreen
import io.github.jamesgallagher.wordgames.ui.backTarget
import io.github.jamesgallagher.wordgames.ui.boardFor
import io.github.jamesgallagher.wordgames.ui.isConnectionsGameplay
import io.github.jamesgallagher.wordgames.ui.game.ConnectionsScreen
import io.github.jamesgallagher.wordgames.ui.game.ConnectionsViewModel
import io.github.jamesgallagher.wordgames.ui.game.ConnectionsViewModelFactory
import io.github.jamesgallagher.wordgames.ui.hint.HintScreen
import io.github.jamesgallagher.wordgames.ui.leaderboard.LeaderboardScreen
import io.github.jamesgallagher.wordgames.ui.leaderboard.LeaderboardViewModel
import io.github.jamesgallagher.wordgames.ui.leaderboard.LeaderboardViewModelFactory
import io.github.jamesgallagher.wordgames.ui.hint.HintViewModel
import io.github.jamesgallagher.wordgames.ui.hint.HintViewModelFactory
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuScreen
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuViewModel
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuViewModelFactory
import io.github.jamesgallagher.wordgames.ui.name.NameScreen
import io.github.jamesgallagher.wordgames.ui.stub.GameStubScreen
import io.github.jamesgallagher.wordgames.ui.theme.WordGamesTheme
import io.github.jamesgallagher.wordgames.ui.update.UpdateDialog
import io.github.jamesgallagher.wordgames.ui.update.VersionFooter
import io.github.jamesgallagher.wordgames.ui.update.UpdateViewModel
import io.github.jamesgallagher.wordgames.ui.update.UpdateViewModelFactory
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Whether the player's name is known yet (asked once on first open). */
private sealed interface NameGate {
    data object Loading : NameGate
    data object Missing : NameGate
    data class Ready(val name: String) : NameGate
}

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

                // Launch update check (Stage B4 / D17): silent unless a newer
                // release exists — 404/429/failures never interrupt the game.
                val updateViewModel: UpdateViewModel = viewModel(
                    factory = UpdateViewModelFactory(
                        api = container.api,
                        checker = UpdateChecker(),
                        downloader = container.updateDownloader,
                        installer = container.apkInstaller,
                        installedVersionCode = BuildConfig.VERSION_CODE,
                    ),
                )
                val updateState by updateViewModel.state.collectAsStateWithLifecycle()
                // D36: check on open and whenever the app comes back to the
                // front, at most every 30 minutes (RECHECK_INTERVAL_MS).
                LifecycleResumeEffect(Unit) {
                    updateViewModel.checkIfStale()
                    onPauseOrDispose { }
                }
                // Rule-6 gate (bug class: blocking/modal offer composed over
                // active gameplay): report whether a gameplay surface is on
                // screen so a late-arriving update offer is DEFERRED (retained,
                // never lost) until the user is back on a non-gameplay surface.
                LaunchedEffect(screen) {
                    updateViewModel.setGameplayActive(screen.isConnectionsGameplay())
                }
                UpdateDialog(
                    state = updateState,
                    onDownload = updateViewModel::startDownload,
                    onRetry = updateViewModel::startDownload,
                    onInstall = updateViewModel::install,
                    onDismiss = updateViewModel::dismiss,
                    onOpenInstallSettings = updateViewModel::openInstallSettings,
                    onRecheckPermission = updateViewModel::recheckInstallPermission,
                )

                val menuState by menuViewModel.state.collectAsStateWithLifecycle()

                // First open: ask the player's name (no sign-in) before the menu.
                val nameGate by remember {
                    container.preferences.playerName.map { name ->
                        if (name == null) NameGate.Missing else NameGate.Ready(name)
                    }
                }.collectAsStateWithLifecycle(initialValue = NameGate.Loading)
                val scope = rememberCoroutineScope()
                val playerName = when (val gate = nameGate) {
                    NameGate.Loading -> return@WordGamesTheme
                    NameGate.Missing -> {
                        NameScreen(
                            onSave = { name ->
                                scope.launch { container.preferences.setPlayerName(name) }
                            },
                        )
                        return@WordGamesTheme
                    }
                    is NameGate.Ready -> gate.name
                }

                // One game ViewModel for the board and its hint, so the play
                // clock (D35) keeps running on the hint screen.
                val connectionsViewModel: ConnectionsViewModel = viewModel(
                    factory = ConnectionsViewModelFactory(container.repository, container::player),
                )
                // The clock runs only while the game is on screen with the app
                // in front: leaving the game, minimising or locking stops it.
                // W2: keyed on the Connections gameplay surfaces (board or its
                // hint), so a future Wordle hint never runs the Connections clock.
                val gameOnScreen = screen.isConnectionsGameplay()
                LifecycleResumeEffect(gameOnScreen) {
                    connectionsViewModel.onGameVisible(gameOnScreen)
                    onPauseOrDispose { connectionsViewModel.onGameVisible(false) }
                }

                // System Back steps back through the app like the on-screen
                // arrows; on the menu it is not handled, so Back leaves the app.
                val backTarget = screen.backTarget()
                BackHandler(enabled = backTarget != null) {
                    backTarget?.let { screen = it }
                }

                when (val current = screen) {
                    AppScreen.Menu -> GameMenuScreen(
                        state = menuState,
                        onGameClick = { game ->
                            // Routing rule (W2): the game key selects the board —
                            // connections opens the real screen, every other key
                            // (wordle until W4, strands, …) opens the stub. The
                            // single boardFor() mapping is where W4 plugs in the
                            // real Wordle screen.
                            screen = boardFor(game.key, game.name)
                        },
                        onRefresh = menuViewModel::refresh,
                        footer = {
                            VersionFooter(
                                installedVersionName = BuildConfig.VERSION_NAME,
                                installedVersionCode = BuildConfig.VERSION_CODE,
                                state = updateState,
                                onUpdate = updateViewModel::offerUpdate,
                                onCheckAgain = updateViewModel::checkNow,
                            )
                        },
                    )

                    AppScreen.Connections -> {
                        val connectionsState by connectionsViewModel.state
                            .collectAsStateWithLifecycle()
                        ConnectionsScreen(
                            state = connectionsState,
                            onBack = { screen = AppScreen.Menu },
                            onHint = {
                                // The first hint during play cracks a star.
                                connectionsViewModel.onHintOpened()
                                // W2: the hint carries the game key so back
                                // returns to the right board (Connections now,
                                // Wordle once W4 lands its screen).
                                screen = AppScreen.Hint(GAME_KEY_CONNECTIONS)
                            },
                            onTileTap = connectionsViewModel::onTileTap,
                            onShuffle = connectionsViewModel::onShuffle,
                            onDeselectAll = connectionsViewModel::onDeselectAll,
                            onSubmit = connectionsViewModel::onSubmit,
                            onRetry = connectionsViewModel::load,
                            playerName = playerName,
                            onStarsShown = connectionsViewModel::onStarsShown,
                            onShowLeaderboard = {
                                screen = AppScreen.Leaderboard(GAME_KEY_CONNECTIONS)
                            },
                            onLeaderboardAutoShown = connectionsViewModel::onLeaderboardAutoShown,
                        )
                    }

                    is AppScreen.Leaderboard -> {
                        val leaderboardViewModel: LeaderboardViewModel = viewModel(
                            factory = LeaderboardViewModelFactory(container.repository, container::player),
                        )
                        LaunchedEffect(Unit) { leaderboardViewModel.load() }
                        val leaderboardState by leaderboardViewModel.state
                            .collectAsStateWithLifecycle()
                        LeaderboardScreen(
                            state = leaderboardState,
                            // W2: back returns to the board the key belongs to
                            // (Connections now; W4's Wordle board later). The
                            // board itself is game-aware from W4 — this screen
                            // still loads the connections board until then.
                            onBack = { screen = boardFor(current.gameKey) },
                            onRefresh = leaderboardViewModel::load,
                        )
                    }

                    is AppScreen.Hint -> {
                        val hintViewModel: HintViewModel = viewModel(
                            factory = HintViewModelFactory(container.repository),
                        )
                        val hintState by hintViewModel.state.collectAsStateWithLifecycle()
                        HintScreen(
                            state = hintState,
                            // W2: back returns to the board the key belongs to.
                            onBack = { screen = boardFor(current.gameKey) },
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
