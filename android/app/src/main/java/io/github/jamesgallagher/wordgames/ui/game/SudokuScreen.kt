package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.filled.Refresh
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.jamesgallagher.wordgames.R
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.SudokuGame
import io.github.jamesgallagher.wordgames.ui.OneLineText
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_DETAIL
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_TITLE
import io.github.jamesgallagher.wordgames.ui.hint.GiveUpDialog
import kotlinx.coroutines.delay

/*
 * Sudoku game screen (D60, layout chosen 2026-12-21).
 *
 * Portrait, top to bottom: one status line (stars, play clock, difficulty
 * dropdown), the board at the top, a feedback line, then the controls pinned
 * to the bottom within thumb reach — a tool row (Undo, Erase, Reset) and one
 * row of nine number keys, each showing how many of that digit are left (a
 * finished digit fades out). Landscape puts the board on the left and the
 * controls, with a 3×3 number pad, on the right.
 *
 * The 💡 button in the top bar opens the five-item hints/reveals menu, the
 * same place every other game keeps its hint; each hint or revealed cell costs a star.
 * The ended screen scrolls and keeps the completed board above the result.
 */

/** Reserved height of the feedback line, so nothing jumps when it appears. */
private val MESSAGE_SLOT_HEIGHT = 28.dp

/** Number-key height: one row in portrait, three rows in landscape. */
private val KEY_HEIGHT_ROW = 56.dp
private val KEY_HEIGHT_GRID = 48.dp

/** Tool-row button height (icon over label). */
private val TOOL_HEIGHT = 56.dp

/** Width of the controls column beside the board in landscape. */
private val LANDSCAPE_CONTROLS_WIDTH = 280.dp

/** The completed board on the ended screen: small enough that the result shows without scrolling. */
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
    val hintsLeft = (state as? SudokuUiState.Playing)?.game?.hintsLeft ?: 0

    // Display-only republish: the engine's clock stays the single time source,
    // but a time-band star should crack when it passes, not on the next tap.
    LaunchedEffect(timerRunning) {
        if (!timerRunning) return@LaunchedEffect
        while (true) {
            delay(1_000)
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
                    // The same light bulb as the other games. Opening the menu
                    // is free; Hint and Reveal Cell cost 1★ each, the checks are
                    // free, and Reveal Puzzle warns first (D64).
                    Box {
                        IconButton(
                            onClick = { onOpenMenu(); menuOpen = true },
                            enabled = playing,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_hint),
                                contentDescription = HINTS_MENU_DESCRIPTION,
                                tint = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        DropdownMenu(
                            expanded = menuOpen && playing,
                            onDismissRequest = { menuOpen = false },
                        ) {
                            SudokuMenuAction.items.forEach { action ->
                                DropdownMenuItem(
                                    text = { Text(sudokuMenuLabel(action, hintsLeft)) },
                                    // D64 cap: hint items grey out once all are used.
                                    enabled = !action.usesHint || hintsLeft > 0,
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
                    // D35: a fresh win shows its result for a moment, then the
                    // Family Leaderboard opens by itself. A give-up submits
                    // nothing and a reopened finished game never auto-opens.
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
    // Reset is free, but confirm before clearing progress.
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
                TextButton(onClick = { resetPrompt = false }) { Text(SUDOKU_RESET_CANCEL) }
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

/** One compact line: stars (D34), the play clock (D35) and the difficulty dropdown. */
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
                // width or large system text the label never wraps.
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
    val digitsLeft = sudokuDigitsLeft(game.digits)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp),
    ) {
        // D54: everything fits one screen. The board takes the space the
        // controls leave and shrinks rather than hiding rows.
        val landscape = maxWidth > maxHeight * 1.2f
        if (landscape) {
            Row(
                modifier = Modifier.fillMaxSize().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SudokuBoard(
                    game = game,
                    onSelectCell = onSelectCell,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                Spacer(Modifier.width(16.dp))
                Column(Modifier.width(LANDSCAPE_CONTROLS_WIDTH)) {
                    SudokuStatusRow(game, onStarsShown, onDifficulty)
                    MessageSlot(game.message)
                    SudokuTools(onUndo = onUndo, onErase = onErase, onReset = onResetPuzzle)
                    Spacer(Modifier.size(8.dp))
                    SudokuNumberPad(digitsLeft = digitsLeft, onDigit = onEnterDigit, columns = 3)
                }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                SudokuStatusRow(game, onStarsShown, onDifficulty)
                Spacer(Modifier.size(4.dp))
                // The board sits at the top; the spare height falls between
                // its feedback line and the controls, which stay at the bottom.
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    SudokuBoard(
                        game = game,
                        onSelectCell = onSelectCell,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    MessageSlot(game.message)
                }
                SudokuTools(onUndo = onUndo, onErase = onErase, onReset = onResetPuzzle)
                Spacer(Modifier.size(6.dp))
                SudokuNumberPad(digitsLeft = digitsLeft, onDigit = onEnterDigit, columns = SudokuGame.GRID_SIZE)
                Spacer(Modifier.size(12.dp))
            }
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

/** Free board tools: Undo, Erase and Reset (Reset is NOT in the hints menu). */
@Composable
internal fun SudokuTools(
    onUndo: () -> Unit,
    onErase: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier.fillMaxWidth()) {
        SudokuTool(SUDOKU_UNDO, painterResource(R.drawable.ic_undo), onUndo, Modifier.weight(1f))
        SudokuTool(SUDOKU_ERASE, painterResource(R.drawable.ic_erase), onErase, Modifier.weight(1f))
        SudokuTool(SUDOKU_RESET, rememberVectorPainter(Icons.Default.Refresh), onReset, Modifier.weight(1f))
    }
}

@Composable
private fun SudokuTool(label: String, icon: Painter, onClick: () -> Unit, modifier: Modifier) {
    Column(
        modifier = modifier
            .heightIn(min = TOOL_HEIGHT)
            .clip(KeyShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(24.dp),
        )
        OneLineText(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The number pad: digits 1–9 in [columns] columns (9 = one row). Each key
 * shows how many of its digit are left; a finished digit fades but still
 * works, because a wrong copy elsewhere may need replacing.
 */
@Composable
internal fun SudokuNumberPad(
    digitsLeft: List<Int>,
    onDigit: (Int) -> Unit,
    modifier: Modifier = Modifier,
    columns: Int = SudokuGame.GRID_SIZE,
) {
    val gap = if (columns == SudokuGame.GRID_SIZE) 4.dp else 6.dp
    val keyHeight = if (columns == SudokuGame.GRID_SIZE) KEY_HEIGHT_ROW else KEY_HEIGHT_GRID
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(gap),
    ) {
        (1..SudokuGame.GRID_SIZE).chunked(columns).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                row.forEach { digit ->
                    SudokuPadKey(
                        digit = digit,
                        left = digitsLeft.getOrElse(digit - 1) { SudokuGame.GRID_SIZE },
                        height = keyHeight,
                        onClick = { onDigit(digit) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun SudokuPadKey(
    digit: Int,
    left: Int,
    height: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = rememberSudokuPalette()
    val glyph = Color(palette.keyGlyph)
    Column(
        modifier = modifier
            .height(height)
            .clip(KeyShape)
            .background(Color(palette.key))
            .semantics { contentDescription = sudokuKeyDescription(digit, left) }
            .clickable(role = Role.Button, onClick = onClick)
            .alpha(if (left == 0) 0.4f else 1f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        OneLineText(
            text = digit.toString(),
            color = glyph,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, fontSize = 22.sp),
        )
        OneLineText(
            text = if (left == 0) "\u2713" else left.toString(),
            color = glyph.copy(alpha = 0.7f),
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

/**
 * End of game: the completed board stays above the result. The board is
 * smaller and the gaps tighter than in play, so the leaderboard button shows
 * without scrolling on a ~360×800 dp phone; the screen still scrolls for
 * large system text.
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
