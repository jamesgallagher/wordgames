package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import io.github.jamesgallagher.wordgames.ui.OneLineText
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_DETAIL
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_TITLE
import io.github.jamesgallagher.wordgames.ui.hint.GiveUpDialog
import io.github.jamesgallagher.wordgames.ui.hint.GIVE_UP_CANCEL
import kotlinx.coroutines.delay

/*
 * Sudoku game screen (A3; research/sudoku-plan.md §5.3 + §0's locked UI
 * decisions). A paper-bright 9×9 board with the NYT visual states, a 5×2
 * keypad and Undo / Reset as free board controls; the `…` menu in the top bar
 * holds exactly five hints/reveals items. No candidate notes / Normal-Candidate
 * toggle / Auto Candidate Mode (the user chose to keep v1 lean).
 *
 * Our own chrome — the star row, the elapsed play clock and the difficulty
 * picker — sits in one compact status line under the top bar, leaving the
 * board the height that is left (the D54 one-screen discipline). The ended
 * screen scrolls, keeps the completed board above the result and reuses the
 * sibling games' stars, celebrations, give-up wording and leaderboard button.
 */

/** Reserved height of the transient feedback slot (no jumping when it appears). */
private val MESSAGE_SLOT_HEIGHT = 28.dp

/** Light-grey rounded key height (the NYT reference's keypad). */
private val KEY_HEIGHT = 48.dp

/**
 * A4 polish: on the ended screen the completed board is a centred reveal
 * rather than a full-width play board, so the result and the leaderboard
 * button fit above the fold on a ~360×800 dp phone (the screen still scrolls).
 */
private val ENDED_BOARD_MAX_SIDE = 300.dp

private val KeyShape = RoundedCornerShape(8.dp)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SudokuScreen(
    state: SudokuUiState,
    onBack: () -> Unit,
    onSelectCell: (Int) -> Unit,
    onEnterDigit: (Int) -> Unit,
    onErase: () -> Unit,
    onUndo: () -> Unit,
    onResetPuzzle: () -> Unit,
    onOpenMenu: () -> Unit,
    onTick: () -> Unit,
    onMenuAction: (SudokuMenuAction) -> Unit,
    onGiveUp: () -> Boolean,
    onDifficulty: (String) -> Unit,
    onRetry: () -> Unit,
    gameName: String = SUDOKU_GAME_NAME,
    playerName: String = "",
    onStarsShown: (Int) -> Unit = {},
    onShowLeaderboard: () -> Unit = {},
    onLeaderboardAutoShown: () -> Unit = {},
) {
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    var giveUpPrompt by rememberSaveable { mutableStateOf(false) }
    var resetPrompt by rememberSaveable { mutableStateOf(false) }
    val playing = state is SudokuUiState.Playing
    val timerRunning = (state as? SudokuUiState.Playing)?.game?.timerRunning == true

    // Display-only republish: the engine's clock stays the single time source,
    // but a time-band star should crack when it passes, not on the next tap.
    LaunchedEffect(timerRunning) {
        if (!timerRunning) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(1_000)
            onTick()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(gameName) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to games menu",
                        )
                    }
                },
                actions = {
                    // NYT's `…` overflow. Opening it costs 1★ once (the
                    // ViewModel calls the engine's openHintsMenu); the five
                    // items after that are free, and Reveal Puzzle warns first.
                    IconButton(
                        onClick = { onOpenMenu(); menuOpen = true },
                        enabled = playing,
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = HINTS_MENU_DESCRIPTION,
                        )
                    }
                    DropdownMenu(
                        expanded = menuOpen && playing,
                        onDismissRequest = { menuOpen = false },
                    ) {
                        SudokuMenuAction.items.forEach { action ->
                            DropdownMenuItem(
                                text = { Text(action.label) },
                                onClick = {
                                    menuOpen = false
                                    if (action == SudokuMenuAction.RevealPuzzle) {
                                        giveUpPrompt = true
                                    } else {
                                        onMenuAction(action)
                                    }
                                },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when (state) {
                SudokuUiState.Loading -> LoadingContent()
                SudokuUiState.NoPuzzle -> NoPuzzleContent()
                is SudokuUiState.Error -> ErrorContent(state.message, onRetry)
                is SudokuUiState.Playing -> PlayingContent(
                    game = state.game,
                    onSelectCell = onSelectCell,
                    onEnterDigit = onEnterDigit,
                    onErase = onErase,
                    onUndo = onUndo,
                    onResetPuzzle = { resetPrompt = true },
                    onStarsShown = onStarsShown,
                    onDifficulty = onDifficulty,
                )
                is SudokuUiState.Ended -> {
                    EndedContent(
                        state = state,
                        playerName = playerName,
                        onSelectCell = onSelectCell,
                        onStarsShown = onStarsShown,
                        onDifficulty = onDifficulty,
                        onShowLeaderboard = onShowLeaderboard,
                    )
                    // D35: a FRESH win shows its result for 3 s, then the
                    // Family Leaderboard opens by itself. A give-up submits
                    // nothing, so the board never opens by itself after one
                    // (the sibling games' behaviour); a reopened finished
                    // game (showLeaderboardSoon == false) never auto-opens.
                    if (state.showLeaderboardSoon) {
                        val show by rememberUpdatedState(onShowLeaderboard)
                        val shown by rememberUpdatedState(onLeaderboardAutoShown)
                        LaunchedEffect(Unit) {
                            delay(LEADERBOARD_AUTO_SHOW_DELAY_MS)
                            shown()
                            show()
                        }
                    }
                }
            }
        }
    }

    // Shared D47/D48 give-up wording. Confirming ends the game as "Gave up"
    // (0★, nothing submitted); the answers are then free to look at.
    if (giveUpPrompt) {
        GiveUpDialog(
            gameName = SUDOKU_GAME_NAME,
            answer = "answers",
            onConfirm = { giveUpPrompt = false; onGiveUp() },
            onDismiss = { giveUpPrompt = false },
        )
    }
    // Reset is a free board control, but confirm before clearing progress.
    if (resetPrompt) {
        AlertDialog(
            onDismissRequest = { resetPrompt = false },
            title = { Text(SUDOKU_RESET_TITLE) },
            text = { Text(SUDOKU_RESET_WARNING) },
            confirmButton = {
                TextButton(onClick = { resetPrompt = false; onResetPuzzle() }) {
                    Text(SUDOKU_RESET_CONFIRM)
                }
            },
            dismissButton = {
                TextButton(onClick = { resetPrompt = false }) { Text(GIVE_UP_CANCEL) }
            },
        )
    }
}

@Composable
private fun LoadingContent() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator()
    }
}

@Composable
private fun NoPuzzleContent() {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = SUDOKU_NO_PUZZLE_TITLE,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text = SUDOKU_NO_PUZZLE_DETAIL,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ErrorContent(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "Couldn't load today's puzzles",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(16.dp))
        TextButton(onClick = onRetry) { Text("Retry") }
    }
}

/** One compact line: stars (D34), the play clock (D35) and the difficulty picker. */
@Composable
private fun SudokuStatusRow(
    game: SudokuGameUiState,
    onStarsShown: (Int) -> Unit,
    onDifficulty: (String) -> Unit,
    compact: Boolean = false,
) {
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StarRow(
            stars = game.stars,
            startStars = game.starsShown,
            onShown = onStarsShown,
            starSize = 22.dp,
            totalStars = SudokuGame.MAX_STARS,
        )
        Spacer(Modifier.width(6.dp))
        PlayClock(elapsedMs = game.elapsedMs, running = game.timerRunning)
        Spacer(Modifier.weight(1f))
        Box {
            TextButton(
                onClick = { pickerOpen = true },
                enabled = game.difficultyOptions.size > 1,
                // A reserved minimum plus one-line shrinking text: at a narrow
                // width / large system text the chip never wraps into a column
                // of letters (the D54 one-line discipline).
                modifier = Modifier.heightIn(min = if (compact) 32.dp else 40.dp).widthIn(min = 76.dp),
            ) {
                OneLineText(
                    text = "${sudokuDifficultyLabel(game.difficulty)} \u25BE",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            DropdownMenu(
                expanded = pickerOpen,
                onDismissRequest = { pickerOpen = false },
            ) {
                game.difficultyOptions.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(sudokuDifficultyLabel(option)) },
                        onClick = { pickerOpen = false; onDifficulty(option) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PlayingContent(
    game: SudokuGameUiState,
    onSelectCell: (Int) -> Unit,
    onEnterDigit: (Int) -> Unit,
    onErase: () -> Unit,
    onUndo: () -> Unit,
    onResetPuzzle: () -> Unit,
    onStarsShown: (Int) -> Unit,
    onDifficulty: (String) -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp),
    ) {
        // Portrait stacks board over keypad; landscape puts them side by side
        // so the square board can use the screen's height (D54: the board
        // takes the space that is left and never hides rows).
        val landscape = maxWidth > maxHeight * 1.2f
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            SudokuStatusRow(game, onStarsShown, onDifficulty)
            Spacer(Modifier.size(8.dp))
            if (landscape) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SudokuBoard(
                        game = game,
                        onSelectCell = onSelectCell,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.width(260.dp)) {
                        MessageSlot(game.message)
                        BoardControls(onUndo = onUndo, onResetPuzzle = onResetPuzzle)
                        SudokuKeypad(onDigit = onEnterDigit, onErase = onErase)
                    }
                }
            } else {
                SudokuBoard(
                    game = game,
                    onSelectCell = onSelectCell,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.size(6.dp))
                MessageSlot(game.message)
                BoardControls(onUndo = onUndo, onResetPuzzle = onResetPuzzle)
                SudokuKeypad(onDigit = onEnterDigit, onErase = onErase)
            }
            Spacer(Modifier.size(8.dp))
        }
    }
}

@Composable
private fun MessageSlot(message: String?) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(MESSAGE_SLOT_HEIGHT),
        contentAlignment = Alignment.Center,
    ) {
        message?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Free board controls: Undo and Reset Puzzle (Reset is NOT in the `…` menu). */
@Composable
private fun BoardControls(onUndo: () -> Unit, onResetPuzzle: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedButton(onClick = onUndo, modifier = Modifier.weight(1f)) {
            OneLineText(text = "Undo")
        }
        OutlinedButton(onClick = onResetPuzzle, modifier = Modifier.weight(1f)) {
            OneLineText(text = "Reset Puzzle")
        }
    }
}

/** The locked 5×2 keypad: `1 2 3 4 5` / `6 7 8 9 ✕` (✕ = erase). */
@Composable
internal fun SudokuKeypad(
    onDigit: (Int) -> Unit,
    onErase: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            (1..5).forEach { digit ->
                SudokuKey(
                    label = digit.toString(),
                    description = "Digit $digit",
                    enabled = enabled,
                    onClick = { onDigit(digit) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            (6..9).forEach { digit ->
                SudokuKey(
                    label = digit.toString(),
                    description = "Digit $digit",
                    enabled = enabled,
                    onClick = { onDigit(digit) },
                    modifier = Modifier.weight(1f),
                )
            }
            SudokuKey(
                label = "\u2715", // ✕
                description = "Erase",
                enabled = enabled,
                onClick = onErase,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SudokuKey(
    label: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .height(KEY_HEIGHT)
            .background(Color(SudokuColours.KEY), KeyShape)
            .semantics {
                contentDescription = description
                role = Role.Button
            }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        OneLineText(
            text = label,
            color = Color(SudokuColours.KEY_GLYPH),
            style = MaterialTheme.typography.titleMedium.copy(
                fontWeight = FontWeight.Bold,
                fontSize = 20.sp,
            ),
        )
    }
}

/**
 * End of game: the completed board stays above the result (sibling pattern).
 * A4 polish: the vertical rhythm is deliberately tighter than the play screen
 * — a smaller centred board, a compact status line and shorter gaps — so the
 * "View Family Leaderboard" button is on screen without scrolling after a
 * give-up on a ~360×800 dp phone. The scroll stays for large system text.
 */
@Composable
private fun EndedContent(
    state: SudokuUiState.Ended,
    playerName: String,
    onSelectCell: (Int) -> Unit,
    onStarsShown: (Int) -> Unit,
    onDifficulty: (String) -> Unit,
    onShowLeaderboard: () -> Unit,
) {
    val won = state.outcome == GameOutcome.Won
    val celebration = remember { WinCelebration.entries.random() }
    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            SudokuStatusRow(state.game, onStarsShown, onDifficulty, compact = true)
            Spacer(Modifier.size(4.dp))
            // After the game the solution is free to look at (spoiler gate, D47).
            SudokuBoard(
                game = state.game,
                onSelectCell = onSelectCell,
                modifier = Modifier.widthIn(max = ENDED_BOARD_MAX_SIDE),
            )
            Spacer(Modifier.size(8.dp))
            if (won) {
                if (celebration == WinCelebration.PulsingSolved) {
                    SolvedTitle(Modifier.padding(vertical = 4.dp))
                }
                Text(
                    text = wellDoneLine(playerName),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.size(8.dp))
                StarRow(
                    stars = state.game.stars,
                    startStars = state.game.starsShown,
                    onShown = onStarsShown,
                    starSize = 40.dp,
                    totalStars = SudokuGame.MAX_STARS,
                )
                Spacer(Modifier.size(6.dp))
                Text(
                    text = sudokuStarsLine(state.game.stars),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = solvedInLine(state.game.elapsedMs),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            } else {
                StarRow(
                    stars = state.game.stars,
                    startStars = state.game.starsShown,
                    onShown = onStarsShown,
                    starSize = 40.dp,
                    totalStars = SudokuGame.MAX_STARS,
                )
                Spacer(Modifier.size(8.dp))
                LossAnimation()
                Spacer(Modifier.size(4.dp))
                Text(
                    text = if (state.game.gaveUp) GAVE_UP_TITLE else niceTryLine(playerName),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                if (state.game.gaveUp) {
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = GAVE_UP_DETAIL,
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(Modifier.size(4.dp))
                Text(
                    text = "\u201C${lossQuoteFor(state.game.date)}\u201D",
                    style = MaterialTheme.typography.bodyLarge,
                    fontStyle = FontStyle.Italic,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.size(4.dp))
                Text(
                    text = COME_BACK_TOMORROW,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.size(10.dp))
            OutlinedButton(onClick = onShowLeaderboard, modifier = Modifier.fillMaxWidth()) {
                Text(VIEW_LEADERBOARD)
            }
            Spacer(Modifier.size(4.dp))
        }
        if (won) WinCelebrationOverlay(celebration)
    }
}
