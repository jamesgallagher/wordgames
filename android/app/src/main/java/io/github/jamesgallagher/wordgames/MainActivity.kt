package io.github.jamesgallagher.wordgames

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.jamesgallagher.wordgames.BuildConfig
import io.github.jamesgallagher.wordgames.di.AppContainer
import io.github.jamesgallagher.wordgames.domain.Appearance
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_STRANDS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import io.github.jamesgallagher.wordgames.domain.update.UpdateChecker
import io.github.jamesgallagher.wordgames.ui.AppScreen
import io.github.jamesgallagher.wordgames.ui.AppScreenSaver
import io.github.jamesgallagher.wordgames.ui.backTarget
import io.github.jamesgallagher.wordgames.ui.boardFor
import io.github.jamesgallagher.wordgames.ui.isGameplay
import io.github.jamesgallagher.wordgames.ui.game.ConnectionsScreen
import io.github.jamesgallagher.wordgames.ui.game.ConnectionsViewModel
import io.github.jamesgallagher.wordgames.ui.game.ConnectionsViewModelFactory
import io.github.jamesgallagher.wordgames.ui.game.SudokuScreen
import io.github.jamesgallagher.wordgames.ui.game.SudokuViewModel
import io.github.jamesgallagher.wordgames.ui.game.SudokuViewModelFactory
import io.github.jamesgallagher.wordgames.ui.game.StrandsScreen
import io.github.jamesgallagher.wordgames.ui.game.StrandsViewModel
import io.github.jamesgallagher.wordgames.ui.game.StrandsViewModelFactory
import io.github.jamesgallagher.wordgames.ui.game.WordleScreen
import io.github.jamesgallagher.wordgames.ui.game.WordleViewModel
import io.github.jamesgallagher.wordgames.ui.game.WordleViewModelFactory
import io.github.jamesgallagher.wordgames.ui.hint.HintScreen
import io.github.jamesgallagher.wordgames.ui.hint.StrandsHintScreen
import io.github.jamesgallagher.wordgames.ui.hint.StrandsHintViewModel
import io.github.jamesgallagher.wordgames.ui.hint.StrandsHintViewModelFactory
import io.github.jamesgallagher.wordgames.ui.hint.WordleHintScreen
import io.github.jamesgallagher.wordgames.ui.hint.WordleHintViewModel
import io.github.jamesgallagher.wordgames.ui.hint.WordleHintViewModelFactory
import io.github.jamesgallagher.wordgames.ui.leaderboard.LeaderboardScreen
import io.github.jamesgallagher.wordgames.ui.leaderboard.LeaderboardViewModel
import io.github.jamesgallagher.wordgames.ui.leaderboard.LeaderboardViewModelFactory
import io.github.jamesgallagher.wordgames.ui.leaderboard.leaderboardViewModelKey
import io.github.jamesgallagher.wordgames.ui.hint.HintViewModel
import io.github.jamesgallagher.wordgames.ui.hint.HintViewModelFactory
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuScreen
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuViewModel
import io.github.jamesgallagher.wordgames.ui.menu.GameMenuViewModelFactory
import io.github.jamesgallagher.wordgames.ui.menu.rememberHomeSeason
import io.github.jamesgallagher.wordgames.ui.name.NameScreen
import io.github.jamesgallagher.wordgames.ui.stub.GameStubScreen
import io.github.jamesgallagher.wordgames.ui.theme.WordGamesTheme
import io.github.jamesgallagher.wordgames.ui.update.UpdateBanner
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
 * navigation library) — menu ↔ game ↔ hint screens. Connections (Stage B2),
 * Wordle (W4), Strands (T4) and Sudoku (A3) open real boards; every other
 * available registry key opens the stub (D13). The hint screen (Stage B3 /
 * D9) opens from the game's light-bulb button and returns to the game on back.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val container: AppContainer = (application as WordGamesApp).container
        // One-time background refresh on launch (WorkManager boundary).
        container.triggerLaunchRefresh()

        setContent {
            // D58: the player's light/dark choice for every game. Nothing is
            // drawn until it is read, so a dark choice never flashes light.
            val appearance by container.preferences.appearance
                .collectAsStateWithLifecycle(initialValue = null)
            WordGamesTheme(appearance = appearance ?: return@setContent) {
                val menuViewModel: GameMenuViewModel = viewModel(
                    factory = GameMenuViewModelFactory(container.repository),
                )
                var screen by rememberSaveable(stateSaver = AppScreenSaver) { mutableStateOf<AppScreen>(AppScreen.Menu) }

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
                // D36/D59: check on open, whenever the app comes back to the
                // front (at most every RECHECK_INTERVAL_MS), and every
                // POLL_INTERVAL_MS while it stays in front.
                LifecycleResumeEffect(Unit) {
                    updateViewModel.setForeground(true)
                    onPauseOrDispose { updateViewModel.setForeground(false) }
                }
                // Rule-6 gate (bug class: blocking/modal offer composed over
                // active gameplay): report whether a gameplay surface is on
                // screen so a late-arriving update offer is DEFERRED (retained,
                // never lost) until the user is back on a non-gameplay surface.
                // W4: gameplay is game-aware — either game's board or hint
                // defers the offer (a Wordle surface never trips the Connections
                // gate and vice versa, but either counts as gameplay).
                val connectionsGameplay = screen.isGameplay(GAME_KEY_CONNECTIONS)
                val wordleGameplay = screen.isGameplay(GAME_KEY_WORDLE)
                val strandsGameplay = screen.isGameplay(GAME_KEY_STRANDS)
                val sudokuGameplay = screen.isGameplay(GAME_KEY_SUDOKU)
                val anyGameplay = connectionsGameplay || wordleGameplay || strandsGameplay || sudokuGameplay
                LaunchedEffect(screen) {
                    updateViewModel.setGameplayActive(anyGameplay)
                    // D59: every return to the home screen re-checks when stale.
                    if (screen == AppScreen.Menu) updateViewModel.checkIfStale()
                }
                // D59: an update found mid-game says so in a short banner;
                // the offer (or the automatic install) waits for the menu.
                UpdateBanner(state = updateState, gameplay = anyGameplay)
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

                // One game ViewModel per board (and its hint), so each play
                // clock (D35) keeps running on that game's hint screen. Both
                // are created up front (the Connections one already loads on
                // launch); each clock runs only while ITS game is on screen.
                val connectionsViewModel: ConnectionsViewModel = viewModel(
                    factory = ConnectionsViewModelFactory(container.repository, container::player),
                )
                val wordleViewModel: WordleViewModel = viewModel(
                    factory = WordleViewModelFactory(
                        container.repository,
                        container::player,
                        container.wordleWordList,
                    ),
                )
                val strandsViewModel: StrandsViewModel = viewModel(
                    factory = StrandsViewModelFactory(container.repository, container::player),
                )
                // A3: the Sudoku board owns three engines (one per difficulty)
                // but one play clock per on-screen game, like the siblings.
                // A4: the player seam feeds the per-difficulty leaderboard
                // submit (D35).
                val sudokuViewModel: SudokuViewModel = viewModel(
                    factory = SudokuViewModelFactory(container.repository, container::player),
                )
                // The clock runs only while the game is on screen with the app
                // in front: leaving the game, minimising or locking stops it.
                // W4: keyed on each game's gameplay surfaces (board or its
                // hint), so a Wordle hint never runs the Connections clock and
                // vice versa (isGameplay is game-aware).
                LifecycleResumeEffect(connectionsGameplay) {
                    connectionsViewModel.onGameVisible(connectionsGameplay)
                    onPauseOrDispose { connectionsViewModel.onGameVisible(false) }
                }
                LifecycleResumeEffect(wordleGameplay) {
                    wordleViewModel.onGameVisible(wordleGameplay)
                    onPauseOrDispose { wordleViewModel.onGameVisible(false) }
                }
                // T4: the Strands board (and its future hint screen) is a
                // gameplay surface for the strands clock — game-aware, so no
                // other game's clock runs here.
                LifecycleResumeEffect(strandsGameplay) {
                    strandsViewModel.onGameVisible(strandsGameplay)
                    onPauseOrDispose { strandsViewModel.onGameVisible(false) }
                }
                // A3: the Sudoku board (and its future hint surface) is a
                // gameplay surface for the Sudoku clock — game-aware, so no
                // other game's clock runs here.
                LifecycleResumeEffect(sudokuGameplay) {
                    sudokuViewModel.onGameVisible(sudokuGameplay)
                    onPauseOrDispose { sudokuViewModel.onGameVisible(false) }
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
                            // Routing rule (W2/W4/T4/A3): the game key selects
                            // the board — connections, wordle, strands and
                            // sudoku open their real screens, every other key
                            // opens the stub. boardFor() is the single mapping
                            // point.
                            screen = boardFor(game.key, game.name)
                        },
                        onRefresh = menuViewModel::refresh,
                        season = rememberHomeSeason(container.clock),
                        appearance = appearance ?: Appearance.DEFAULT,
                        onAppearanceChange = { choice ->
                            scope.launch { container.preferences.setAppearance(choice) }
                        },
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
                                // The hint carries the game key so back returns
                                // to the right board; the hint screen is
                                // dispatched by key (Connections → HintScreen).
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

                    is AppScreen.Wordle -> {
                        val wordleState by wordleViewModel.state
                            .collectAsStateWithLifecycle()
                        WordleScreen(
                            state = wordleState,
                            gameName = current.gameName,
                            onBack = { screen = AppScreen.Menu },
                            onHint = {
                                // The first hint during play cracks a star.
                                wordleViewModel.onHintOpened()
                                // The hint carries the game key so back returns
                                // to the Wordle board and the hint screen is
                                // dispatched to the Wordle hint (W5).
                                screen = AppScreen.Hint(GAME_KEY_WORDLE)
                            },
                            onTypeLetter = wordleViewModel::onTypeLetter,
                            onDeleteLetter = wordleViewModel::onDeleteLetter,
                            onSubmit = wordleViewModel::onSubmit,
                            onRetry = wordleViewModel::load,
                            playerName = playerName,
                            onStarsShown = wordleViewModel::onStarsShown,
                            onShowLeaderboard = {
                                screen = AppScreen.Leaderboard(GAME_KEY_WORDLE)
                            },
                            onLeaderboardAutoShown = wordleViewModel::onLeaderboardAutoShown,
                        )
                    }

                    is AppScreen.Strands -> {
                        val strandsState by strandsViewModel.state
                            .collectAsStateWithLifecycle()
                        StrandsScreen(
                            state = strandsState,
                            gameName = current.gameName,
                            onBack = { screen = AppScreen.Menu },
                            onHint = {
                                // The first hint during play cracks a star
                                // (the engine owns the D34 star rule).
                                strandsViewModel.onHintOpened()
                                // The key carries the game, so back returns to
                                // the Strands board and the hint screen is
                                // dispatched to the Strands lightbulb (T5).
                                screen = AppScreen.Hint(GAME_KEY_STRANDS)
                            },
                            onTap = strandsViewModel::onTap,
                            onDragStart = strandsViewModel::onDragStart,
                            onDragTo = strandsViewModel::onDragTo,
                            onRelease = strandsViewModel::onRelease,
                            onUseEarnedHint = { strandsViewModel.onUseEarnedHint() },
                            onRetry = strandsViewModel::load,
                            playerName = playerName,
                            onStarsShown = strandsViewModel::onStarsShown,
                            onShowLeaderboard = {
                                screen = AppScreen.Leaderboard(GAME_KEY_STRANDS)
                            },
                            onLeaderboardAutoShown = strandsViewModel::onLeaderboardAutoShown,
                        )
                    }

                    is AppScreen.Sudoku -> {
                        val sudokuState by sudokuViewModel.state
                            .collectAsStateWithLifecycle()
                        SudokuScreen(
                            state = sudokuState,
                            gameName = current.gameName,
                            onBack = { screen = AppScreen.Menu },
                            onSelectCell = sudokuViewModel::onSelectCell,
                            onEnterDigit = sudokuViewModel::onEnterDigit,
                            onErase = sudokuViewModel::onErase,
                            onUndo = sudokuViewModel::onUndo,
                            onResetPuzzle = sudokuViewModel::onResetPuzzle,
                            onOpenMenu = { sudokuViewModel.onOpenHintsMenu() },
                            onTick = sudokuViewModel::onTick,
                            onMenuAction = { sudokuViewModel.onMenuAction(it) },
                            onGiveUp = sudokuViewModel::onGiveUp,
                            onDifficulty = sudokuViewModel::onDifficulty,
                            onRetry = sudokuViewModel::load,
                            playerName = playerName,
                            onStarsShown = sudokuViewModel::onStarsShown,
                            onShowLeaderboard = {
                                screen = AppScreen.Leaderboard(GAME_KEY_SUDOKU)
                            },
                            onLeaderboardAutoShown = sudokuViewModel::onLeaderboardAutoShown,
                        )
                    }

                    is AppScreen.Leaderboard -> {
                        val leaderboardViewModel: LeaderboardViewModel = viewModel(
                            // B1 review fix (bug class: a shared ViewModel
                            // retrieved via the Activity's viewModel() without
                            // a per-game store key): one ComponentActivity hosts
                            // every screen, so a null key fixes the store slot to
                            // the VM's class name and the factory runs only on
                            // FIRST creation — whichever leaderboard opened first
                            // would fix gameKey process-wide. The per-game key
                            // gives each game its own VM with its own factory.
                            key = leaderboardViewModelKey(current.gameKey),
                            // W4: game-aware — the key selects which board loads
                            // and which saved result is sent.
                            factory = LeaderboardViewModelFactory(
                                container.repository,
                                container::player,
                                current.gameKey,
                            ),
                        )
                        LaunchedEffect(Unit) { leaderboardViewModel.load() }
                        val leaderboardState by leaderboardViewModel.state
                            .collectAsStateWithLifecycle()
                        LeaderboardScreen(
                            state = leaderboardState,
                            // Back returns to the board the key belongs to
                            // (Connections or the Wordle board from W4).
                            onBack = { screen = boardFor(current.gameKey) },
                            onRefresh = leaderboardViewModel::load,
                        )
                    }

                    is AppScreen.Hint -> {
                        // W4/T5: dispatch the hint screen BY GAME KEY —
                        // Connections keeps its four-colour-row screen; Wordle
                        // gets its variable clue/answer + gated-spoiler screen;
                        // Strands gets its four derived rows + Sidekick artwork.
                        // Any other key keeps the Connections hint (unchanged).
                        when (current.gameKey) {
                            GAME_KEY_STRANDS -> {
                                val strandsHintViewModel: StrandsHintViewModel = viewModel(
                                    factory = StrandsHintViewModelFactory(container.repository),
                                )
                                val strandsHintState by strandsHintViewModel.state
                                    .collectAsStateWithLifecycle()
                                val strandsState by strandsViewModel.state
                                    .collectAsStateWithLifecycle()
                                StrandsHintScreen(
                                    state = strandsHintState,
                                    game = strandsState,
                                    onBack = { screen = boardFor(current.gameKey) },
                                    onRowRevealTap = strandsHintViewModel::onRowRevealTap,
                                    onGiveUp = strandsViewModel::onGiveUp,
                                    onRetry = strandsHintViewModel::load,
                                )
                            }

                            GAME_KEY_WORDLE -> {
                                val wordleHintViewModel: WordleHintViewModel = viewModel(
                                    factory = WordleHintViewModelFactory(container.repository),
                                )
                                val wordleHintState by wordleHintViewModel.state
                                    .collectAsStateWithLifecycle()
                                val wordleState by wordleViewModel.state
                                    .collectAsStateWithLifecycle()
                                WordleHintScreen(
                                    state = wordleHintState,
                                    game = wordleState,
                                    onBack = { screen = boardFor(current.gameKey) },
                                    onEntryRevealTap = wordleHintViewModel::onEntryRevealTap,
                                    onSpoilerRevealTap = wordleHintViewModel::onSpoilerRevealTap,
                                    onGiveUp = {
                                        // The answer shows only once the give-up counts.
                                        if (wordleViewModel.onGiveUp()) {
                                            wordleHintViewModel.onSpoilerRevealTap()
                                        }
                                    },
                                    onRetry = wordleHintViewModel::load,
                                )
                            }

                            else -> {
                                val hintViewModel: HintViewModel = viewModel(
                                    factory = HintViewModelFactory(container.repository),
                                )
                                val hintState by hintViewModel.state.collectAsStateWithLifecycle()
                                HintScreen(
                                    state = hintState,
                                    onBack = { screen = boardFor(current.gameKey) },
                                    onRevealTap = hintViewModel::onRevealTap,
                                    onRetry = hintViewModel::load,
                                )
                            }
                        }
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
