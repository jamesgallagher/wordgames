package io.github.jamesgallagher.wordgames.ui.game

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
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
import io.github.jamesgallagher.wordgames.domain.game.WordleGame
import io.github.jamesgallagher.wordgames.domain.game.WordleTile
import io.github.jamesgallagher.wordgames.ui.OneLineText
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_DETAIL
import io.github.jamesgallagher.wordgames.ui.hint.GAVE_UP_TITLE
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.PI

// ---------------------------------------------------------------------------
// Documented UI choices (confirmed design checkpoint, W4)
// ---------------------------------------------------------------------------
// - **Fixed, non-scrolling portrait layout**: board top (centred), keyboard
//   pinned bottom — source parity. Tile size is derived from the available width
//   AND height so the whole board + keyboard always fits without scrolling.
// - **Reveal**: per-tile flip (scaleY squash-and-swap), staggered left-to-right
//   — the one well-timed animation moment. Reduced motion → instant reveal.
// - **Invalid word**: the active row shakes (damped horizontal oscillation) +
//   "Not in word list" in a reserved slot above the keyboard. No row consumed;
//   the typed guess is kept (engine rule). AlreadyGuessed → message only.
// - **No guesses-left dots**: the 6-row grid is self-evident and the star row
//   already encodes mistakes (D34) — dots would be redundant.
// - **End screen**: the frozen, fully-revealed board stays ABOVE the result
//   (decision #3). A fresh finish plays the final row's reveal first, then the
//   result fades in, then the D35 3-second auto-open timer starts (never
//   mid-flip). A reopened finished game shows everything settled, with no
//   auto-open.
// - **Colour-only feedback** + TalkBack semantics (decision: no tile patterns).

/** How long one tile's flip takes, and the gap between tiles' flips. */
private const val FLIP_MS = 250
private const val STAGGER_MS = 200

/** How long the invalid-word shake runs. */
private const val SHAKE_MS = 450

/** Reserved height of the transient message slot above the keyboard. */
private val MESSAGE_SLOT_HEIGHT = 28.dp

/** The shake amplitude (peak displacement of the row). */
private val SHAKE_AMPLITUDE = 8.dp

/** Keyboard letter rows (the source's QWERTY layout). */
private val KEYBOARD_ROWS = listOf("QWERTYUIOP", "ASDFGHJKL")
private val KEYBOARD_BOTTOM_LETTERS = "ZXCVBNM"

/** source-parity transient messages (functional strings, verbatim). */
const val NOT_IN_WORD_LIST = "Not in word list"
const val ALREADY_GUESSED = "Already guessed"

/** The message text for a [WordleMessage]. */
fun wordleMessageText(message: WordleMessage): String = when (message) {
    WordleMessage.NotInWordList -> NOT_IN_WORD_LIST
    WordleMessage.AlreadyGuessed -> ALREADY_GUESSED
}

/**
 * The damped oscillation of the invalid-word shake: progress 0→1 maps to a
 * decaying sine wave (two full cycles). 0 at both ends, peaking near ±0.87
 * early. Pure function — unit-tested without a Compose host (AGENTS.md D26).
 */
fun shakeWave(progress: Float): Float =
    (1f - progress) * sin(progress * PI.toFloat() * 4f)

/** What a screen reader says for one board tile (colour-only feedback + words). */
fun tileA11yDescription(letter: String, feedback: WordleTile?, typed: Boolean): String = when {
    letter.isEmpty() -> "Empty tile"
    feedback != null -> {
        val state = when (feedback) {
            WordleTile.Correct -> "in the word at this position"
            WordleTile.Present -> "in the word elsewhere"
            WordleTile.Absent -> "not in the word"
        }
        "$letter, $state"
    }
    typed -> "$letter, typed"
    else -> letter
}

/** What a screen reader says for one keyboard key. */
fun keyboardKeyDescription(letter: Char, state: WordleTile?): String {
    val base = "Letter $letter"
    if (state == null) return "$base, not yet tried"
    val feedback = when (state) {
        WordleTile.Correct -> "correct in a previous guess"
        WordleTile.Present -> "in the word elsewhere in a previous guess"
        WordleTile.Absent -> "not in the word"
    }
    return "$base, $feedback"
}

const val ENTER_KEY_DESCRIPTION = "Enter, submit guess"
const val BACKSPACE_KEY_DESCRIPTION = "Backspace, delete last letter"

/**
 * Best-effort reduced-motion signal: the system animation-scale developer /
 * accessibility setting. Compose has no first-class reduced-motion API on
 * Android, so the screens read the scale (0 == animations off) and degrade to
 * instant reveals / no shake. Read-only, no permission required; a failure to
 * read defaults to "motion allowed".
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
        }.getOrDefault(false)
    }
}

/**
 * Wordle game screen (W4), per the confirmed design: a fixed source-style 6×5
 * board with a pinned QWERTY keyboard, the shared star row (D34) and play
 * clock (D35), the light-bulb hint button, and an end screen that keeps the
 * revealed board above the result. Mirrors [ConnectionsScreen]'s structure and
 * reuses its end-screen text helpers, [StarRow] and [Celebrations].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WordleScreen(
    state: WordleUiState,
    gameName: String = "Wordle",
    onBack: () -> Unit,
    onHint: () -> Unit,
    onTypeLetter: (Char) -> Unit,
    onDeleteLetter: () -> Unit,
    onSubmit: () -> Unit,
    onRetry: () -> Unit,
    playerName: String = "",
    onStarsShown: (Int) -> Unit = {},
    onShowLeaderboard: () -> Unit = {},
    onLeaderboardAutoShown: () -> Unit = {},
) {
    val reduceMotion = rememberReducedMotion()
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
                    // Light-bulb hint button (same glyph as Connections); the
                    // first tap during play cracks a star (the ViewModel does
                    // it before navigating).
                    IconButton(onClick = onHint) {
                        Icon(
                            painter = painterResource(R.drawable.ic_hint),
                            contentDescription = "Hint",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            when (state) {
                WordleUiState.Loading -> LoadingContent()

                WordleUiState.NoPuzzle -> NoPuzzleContent()

                is WordleUiState.Error -> ErrorContent(state.message, onRetry)

                is WordleUiState.Playing -> PlayingContent(
                    game = state.game,
                    reduceMotion = reduceMotion,
                    onTypeLetter = onTypeLetter,
                    onDeleteLetter = onDeleteLetter,
                    onSubmit = onSubmit,
                    onStarsShown = onStarsShown,
                )

                is WordleUiState.Ended -> {
                    WordleEndedContent(
                        state = state,
                        playerName = playerName,
                        reduceMotion = reduceMotion,
                        onStarsShown = onStarsShown,
                        onShowLeaderboard = onShowLeaderboard,
                        onLeaderboardAutoShown = onLeaderboardAutoShown,
                    )
                }
            }
        }
    }
}

@Composable
private fun LoadingContent() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
    }
}

@Composable
private fun NoPuzzleContent() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "No Wordle puzzle for today yet",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text = "Today's Wordle puzzle hasn't arrived yet — check back soon.",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ErrorContent(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "Couldn't load today's puzzle",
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
        TextButton(onClick = onRetry) {
            Text("Retry")
        }
    }
}

@Composable
private fun PlayingContent(
    game: WordleGameUiState,
    reduceMotion: Boolean,
    onTypeLetter: (Char) -> Unit,
    onDeleteLetter: () -> Unit,
    onSubmit: () -> Unit,
    onStarsShown: (Int) -> Unit,
) {
    val palette = rememberWordlePalette()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Stars: the hint and every wrong guess after the first crack one (D50; shared StarRow).
        StarRow(
            stars = game.stars,
            startStars = game.starsShown,
            onShown = onStarsShown,
            totalStars = WordleGame.MAX_STARS,
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
        )

        // Play clock (D35): counts up only while the game is on screen.
        PlayClock(elapsedMs = game.elapsedMs, running = game.timerRunning)

        // The board fills the remaining space, centred (fixed layout — no scroll).
        WordleBoard(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            rows = game.rows,
            currentGuess = game.currentGuess,
            animateRow = game.lastSubmitRow,
            shakeToken = game.shakeToken,
            onRowRevealed = null,
            reduceMotion = reduceMotion,
            palette = palette,
        )

        // Transient message slot (reserved height — nothing jumps when it
        // appears/disappears): "Not in word list" / "Already guessed".
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(MESSAGE_SLOT_HEIGHT),
            contentAlignment = Alignment.Center,
        ) {
            game.message?.let {
                Text(
                    text = wordleMessageText(it),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }

        WordleKeyboard(
            letterStates = game.letterStates,
            canSubmit = game.currentGuess.length == WordleGame.WORD_LENGTH,
            palette = palette,
            onTypeLetter = onTypeLetter,
            onDeleteLetter = onDeleteLetter,
            onSubmit = onSubmit,
        )
    }
}

/**
 * The 6×5 board. Tile size is derived from the available width AND height so
 * the board always fits (fixed layout); rows render top-to-bottom as guesses
 * are made. [animateRow] is the row index the screen should play the flip
 * reveal on (null = none); [onRowRevealed] fires when that row's animation
 * completes (the end screen uses it to sequence the result + D35 timer).
 * [shakeToken] drives the invalid-word shake on the active row.
 */
@Composable
private fun WordleBoard(
    modifier: Modifier,
    rows: List<WordleRowUi>,
    currentGuess: String,
    animateRow: Int?,
    shakeToken: Long,
    onRowRevealed: ((Int) -> Unit)?,
    reduceMotion: Boolean,
    palette: WordleColours.Palette,
) {
    val gap = 5.dp
    BoxWithConstraints(modifier) {
        val horizontalPadding = 32.dp // 16dp each side
        val widthTile = (maxWidth - horizontalPadding - gap * 4) / 5
        val heightTile = (maxHeight - gap * 5) / 6
        val tileSize = minOf(widthTile, heightTile, 62.dp)
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            repeat(WordleGame.MAX_GUESSES) { rowIndex ->
                when {
                    rowIndex < rows.size -> {
                        val row = rows[rowIndex]
                        SubmittedRow(
                            rowIndex = rowIndex,
                            guess = row.guess,
                            feedback = row.feedback,
                            tileSize = tileSize,
                            animate = rowIndex == animateRow && !reduceMotion,
                            palette = palette,
                            onRevealed = { onRowRevealed?.invoke(rowIndex) },
                        )
                    }

                    rowIndex == rows.size -> ActiveRow(
                        currentGuess = currentGuess,
                        tileSize = tileSize,
                        shakeToken = shakeToken,
                        reduceMotion = reduceMotion,
                    )

                    else -> EmptyRow(tileSize)
                }
            }
        }
    }
}

/** One submitted row: tiles flip left-to-right revealing their feedback. */
@Composable
private fun SubmittedRow(
    rowIndex: Int,
    guess: String,
    feedback: List<WordleTile>,
    tileSize: Dp,
    animate: Boolean,
    palette: WordleColours.Palette,
    onRevealed: () -> Unit,
) {
    // 0 = pre-flip (typed face), 1 = post-flip (feedback face). The face swaps
    // at the midpoint (0.5) where the tile is squashed to a line.
    val flips = remember {
        List(WordleGame.WORD_LENGTH) { Animatable(if (animate) 0f else 1f) }
    }
    LaunchedEffect(animate) {
        if (!animate) {
            // Settled (restore / not the latest row): show the feedback face.
            flips.forEach { it.snapTo(1f) }
        } else {
            coroutineScope {
                flips.forEachIndexed { index, anim ->
                    launch {
                        delay(index * STAGGER_MS.toLong())
                        anim.animateTo(1f, tween(FLIP_MS))
                    }
                }
            }
            onRevealed()
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(WordleGame.WORD_LENGTH) { index ->
            val letter = guess.getOrNull(index)?.toString() ?: ""
            val tile = feedback.getOrNull(index)
            val progress = flips[index].value
            val revealed = progress >= 0.5f
            val background = if (revealed && tile != null) {
                Color(WordleColours.tileColor(tile, palette))
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
            val letterColor = if (revealed && tile != null) Color.White else MaterialTheme.colorScheme.onSurface
            Box(
                modifier = Modifier
                    .size(tileSize)
                    .graphicsLayer { scaleY = abs(1f - 2f * progress) }
                    .background(background, RoundedCornerShape(4.dp))
                    .semantics {
                        contentDescription = tileA11yDescription(letter, tile, typed = false)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = letter,
                    fontWeight = FontWeight.Bold,
                    fontSize = (tileSize.value * 0.52f).sp,
                    color = letterColor,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * The active (typing) row: typed tiles get a navy border + the letter; a
 * small pop animates the newest letter in. The whole row shakes horizontally
 * on a rejected submit ([shakeToken] bumps). Empty tiles look like the other
 * empty tiles (source parity — only typed tiles are marked).
 */
@Composable
private fun ActiveRow(
    currentGuess: String,
    tileSize: Dp,
    shakeToken: Long,
    reduceMotion: Boolean,
) {
    val typed = currentGuess.length
    val density = LocalDensity.current
    val amplitudePx = with(density) { SHAKE_AMPLITUDE.toPx() }

    // Typing pop on the newest letter.
    var prevTyped by remember { mutableIntStateOf(typed) }
    val pop = remember { Animatable(1f) }
    LaunchedEffect(typed) {
        if (typed > prevTyped && typed > 0 && !reduceMotion) {
            pop.snapTo(0.6f)
            pop.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium))
        }
        prevTyped = typed
    }

    // Invalid-word shake: a damped horizontal oscillation, re-triggered on
    // every rejection (the token is monotonic).
    val shake = remember { Animatable(0f) }
    LaunchedEffect(shakeToken) {
        if (shakeToken > 0 && !reduceMotion) {
            shake.snapTo(0f)
            shake.animateTo(1f, tween(SHAKE_MS))
        }
    }
    val shakeOffset = amplitudePx * shakeWave(shake.value)

    Row(
        modifier = Modifier.graphicsLayer { translationX = shakeOffset },
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        repeat(WordleGame.WORD_LENGTH) { index ->
            val letter = currentGuess.getOrNull(index)?.toString() ?: ""
            val isTyped = index < typed
            Box(
                modifier = Modifier
                    .size(tileSize)
                    .graphicsLayer {
                        if (index == typed - 1) {
                            scaleX = pop.value
                            scaleY = pop.value
                        }
                    }
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp))
                    .border(
                        width = 2.dp,
                        color = if (isTyped) MaterialTheme.colorScheme.primary else Color.Transparent,
                        shape = RoundedCornerShape(4.dp),
                    )
                    .semantics {
                        contentDescription = tileA11yDescription(letter, null, typed = isTyped)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = letter,
                    fontWeight = FontWeight.Bold,
                    fontSize = (tileSize.value * 0.52f).sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** An untouched row below the active one (all empty tiles). */
@Composable
private fun EmptyRow(tileSize: Dp) {
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(WordleGame.WORD_LENGTH) {
            Box(
                modifier = Modifier
                    .size(tileSize)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp))
                    .border(2.dp, Color.Transparent, RoundedCornerShape(4.dp))
                    .semantics { contentDescription = "Empty tile" },
            )
        }
    }
}

/** The on-screen QWERTY keyboard; keys coloured by best feedback seen (source). */
@Composable
internal fun WordleKeyboard(
    letterStates: Map<Char, WordleTile>,
    canSubmit: Boolean,
    palette: WordleColours.Palette,
    onTypeLetter: (Char) -> Unit,
    onDeleteLetter: () -> Unit,
    onSubmit: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 8.dp),
    ) {
        KEYBOARD_ROWS.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                row.forEach { letter ->
                    KeyboardKey(
                        label = letter.toString(),
                        state = letterStates[letter],
                        palette = palette,
                        onClick = { onTypeLetter(letter) },
                        keyDescription = keyboardKeyDescription(letter, letterStates[letter]),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
        }
        // Bottom row: Enter + ZXCVBNM + Backspace (Enter/Backspace wider).
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KeyboardKey(
                label = "Enter",
                state = null,
                palette = palette,
                onClick = onSubmit,
                keyDescription = ENTER_KEY_DESCRIPTION,
                modifier = Modifier.weight(1.6f),
                enabled = canSubmit,
                isWide = true,
            )
            KEYBOARD_BOTTOM_LETTERS.forEach { letter ->
                KeyboardKey(
                    label = letter.toString(),
                    state = letterStates[letter],
                    palette = palette,
                    onClick = { onTypeLetter(letter) },
                    keyDescription = keyboardKeyDescription(letter, letterStates[letter]),
                    modifier = Modifier.weight(1f),
                )
            }
            KeyboardKey(
                label = "\u232B", // ⌫
                state = null,
                palette = palette,
                onClick = onDeleteLetter,
                keyDescription = BACKSPACE_KEY_DESCRIPTION,
                modifier = Modifier.weight(1.6f),
                isWide = true,
            )
        }
    }
}

@Composable
private fun KeyboardKey(
    label: String,
    state: WordleTile?,
    palette: WordleColours.Palette,
    onClick: () -> Unit,
    keyDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isWide: Boolean = false,
) {
    val background = if (state != null) {
        Color(WordleColours.tileColor(state, palette))
    } else {
        Color(palette.keyNeutral)
    }
    // D51: the untried-key glyph comes from the palette, not onSurface — the
    // untried key is light in dark theme, where onSurface would be unreadable.
    val glyphColor = if (state != null) Color.White else Color(palette.keyNeutralGlyph)
    Box(
        modifier = modifier
            .height(52.dp)
            .alphaDim(enabled)
            .background(background, RoundedCornerShape(6.dp))
            .semantics { contentDescription = keyDescription }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        OneLineText(
            text = label,
            color = glyphColor,
            style = LocalTextStyle.current.copy(
                fontWeight = if (isWide) FontWeight.Normal else FontWeight.Bold,
                fontSize = if (isWide) 14.sp else 16.sp,
            ),
        )
    }
}

/** Dims a disabled key (Enter before five letters are typed). */
private fun Modifier.alphaDim(enabled: Boolean): Modifier =
    if (enabled) this else this.alpha(0.45f)

/**
 * End of game (decision #3): the frozen, fully-revealed board stays ABOVE the
 * result. A win plays a random celebration and says "Well done, <name>!"; a
 * loss cracks the remaining stars, plays the "whomp whomp", the Wordle quote
 * and "Come back tomorrow". Both reveal the solution word. D35: a FRESH
 * finish plays the final row's reveal first, then the result fades in, then
 * the leaderboard opens by itself after 3 s; a REOPENED finished game shows
 * everything settled with no auto-open.
 */
@Composable
private fun WordleEndedContent(
    state: WordleUiState.Ended,
    playerName: String,
    reduceMotion: Boolean,
    onStarsShown: (Int) -> Unit,
    onShowLeaderboard: () -> Unit,
    onLeaderboardAutoShown: () -> Unit,
) {
    val won = state.outcome == GameOutcome.Won
    // A different celebration each time, so it stays fresh.
    val celebration = remember { WinCelebration.entries.random() }
    val palette = rememberWordlePalette()
    // Captured once: a fresh finish animates the final row; a reopened game
    // shows everything settled.
    val freshFinish = remember { state.showLeaderboardSoon }
    val revealDone = remember { mutableStateOf(!freshFinish || reduceMotion) }

    // D35: after a fresh finish AND the reveal completes, stay for a moment,
    // then show the Family Leaderboard by itself (never mid-flip).
    if (state.showLeaderboardSoon && revealDone.value) {
        LaunchedEffect(Unit) {
            delay(LEADERBOARD_AUTO_SHOW_DELAY_MS)
            onLeaderboardAutoShown()
            onShowLeaderboard()
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // (a) The frozen, fully-revealed board.
            WordleBoard(
                modifier = Modifier.fillMaxWidth(),
                rows = state.game.rows,
                currentGuess = "",
                animateRow = if (freshFinish && !reduceMotion) state.game.guessesUsed - 1 else null,
                shakeToken = 0,
                onRowRevealed = { revealDone.value = true },
                reduceMotion = reduceMotion,
                palette = palette,
            )

            // (b) The result section — gated behind the reveal on a fresh finish.
            if (revealDone.value) {
                Spacer(Modifier.size(12.dp))
                SolutionPanel(state.game.solution, palette)
                Spacer(Modifier.size(12.dp))
                if (won) {
                    if (celebration == WinCelebration.PulsingSolved) {
                        SolvedTitle(Modifier.padding(vertical = 4.dp))
                    }
                    Text(
                        text = wellDoneLine(playerName),
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.size(10.dp))
                    StarRow(
                        stars = state.game.stars,
                        startStars = state.game.starsShown,
                        onShown = onStarsShown,
                        starSize = 40.dp,
                        totalStars = WordleGame.MAX_STARS,
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = wordleStarsLine(state.game.stars),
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
                        totalStars = WordleGame.MAX_STARS,
                    )
                    Spacer(Modifier.size(12.dp))
                    LossAnimation()
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = if (state.game.gaveUp) GAVE_UP_TITLE else niceTryLine(playerName),
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                    )
                    if (state.game.gaveUp) {
                        Spacer(Modifier.size(6.dp))
                        Text(
                            text = GAVE_UP_DETAIL,
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Spacer(Modifier.size(6.dp))
                    Text(
                        text = "\u201C${wordleLossQuoteFor(state.game.puzzleDate)}\u201D",
                        style = MaterialTheme.typography.bodyLarge,
                        fontStyle = FontStyle.Italic,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.size(6.dp))
                    Text(
                        text = COME_BACK_TOMORROW,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(Modifier.size(16.dp))
                OutlinedButton(onClick = onShowLeaderboard, modifier = Modifier.fillMaxWidth()) {
                    Text(VIEW_LEADERBOARD)
                }
                Spacer(Modifier.size(8.dp))
            }
        }
        // The win celebration plays once the board reveal completes, matching
        // SolvedTitle (which sits inside the gated result section) — a clean
        // "reveal → celebrate" sequence rather than overlapping the flips.
        if (won && revealDone.value) WinCelebrationOverlay(celebration)
    }
}

/** Like [starsLine], but five stars can include one wrong guess (D50). */
fun wordleStarsLine(stars: Int): String =
    if (stars == WordleGame.MAX_STARS) "You earned all 5 stars!" else starsLine(stars)

/** The solution reveal: "The word was" + the word as five green mini-tiles. */
@Composable
private fun SolutionPanel(solution: String, palette: WordleColours.Palette) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "The word was",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            solution.forEach { letter ->
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(Color(palette.correct), RoundedCornerShape(4.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = letter.toString(),
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp,
                        color = Color.White,
                    )
                }
            }
        }
    }
}