package io.github.jamesgallagher.wordgames.ui.menu

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_CONNECTIONS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_SUDOKU
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_STRANDS
import io.github.jamesgallagher.wordgames.domain.GAME_KEY_WORDLE
import io.github.jamesgallagher.wordgames.domain.Game
import io.github.jamesgallagher.wordgames.domain.game.GameColours
import io.github.jamesgallagher.wordgames.ui.OneLineText
import io.github.jamesgallagher.wordgames.ui.WholeWordsText

private val ButtonShape = RoundedCornerShape(20.dp)
private val EdgeDepth = 6.dp

/** Compact enough that five or six games fit a phone screen without scrolling. */
private val ButtonMinHeight = 72.dp

/**
 * A chunky game button that sinks onto its darker edge while pressed.
 * Unavailable games are visible but not tappable ("Coming soon").
 */
@Composable
fun GameButton(
    game: Game,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colours = HomeColours.button(game.key, game.available)
    val ink = Color(colours.text)
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val sink = animateDpAsState(if (pressed) EdgeDepth - 2.dp else 0.dp, label = "button press")

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(ButtonShape)
            .clickable(
                interactionSource = interactions,
                indication = LocalIndication.current,
                enabled = game.available,
                role = Role.Button,
                onClick = onClick,
            ),
    ) {
        // The darker edge, inset at the top so it only shows below the face.
        Box(
            Modifier
                .matchParentSize()
                .padding(top = EdgeDepth)
                .background(Color(colours.edge), ButtonShape),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .padding(bottom = EdgeDepth)
                .offset { IntOffset(0, sink.value.roundToPx()) }
                .fillMaxWidth()
                .clip(ButtonShape)
                .background(Brush.verticalGradient(listOf(Color(colours.top), Color(colours.bottom))))
                .heightIn(min = ButtonMinHeight)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            GameBadge(game)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                OneLineText(
                    text = game.name,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black),
                    color = ink,
                )
                if (game.description.isNotBlank()) {
                    WholeWordsText(
                        text = game.description,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = ink,
                    )
                }
                if (!game.available) {
                    Text(
                        text = "Coming soon",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = ink,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            if (game.available) {
                Spacer(Modifier.width(12.dp))
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(36.dp)
                        .background(ink, CircleShape),
                ) {
                    // Decorative: the whole button is the tap target.
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = Color(colours.top),
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
    }
}

/** A small picture of the game; unknown games show their first letter. */
@Composable
private fun GameBadge(game: Game) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(48.dp)
            .background(Color.White, RoundedCornerShape(12.dp))
            .clearAndSetSemantics { },
    ) {
        val art: (DrawScope.() -> Unit)? = when (game.key) {
            GAME_KEY_CONNECTIONS -> { { drawConnectionsArt() } }
            GAME_KEY_WORDLE -> { { drawWordleArt() } }
            GAME_KEY_STRANDS -> { { drawStrandsArt() } }
            GAME_KEY_SUDOKU -> { { drawSudokuArt() } }
            else -> null
        }
        if (art != null) {
            Canvas(Modifier.size(34.dp), onDraw = art)
        } else {
            Text(
                text = game.name.take(1).uppercase(),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Black,
                color = Color(HomeColours.INK),
            )
        }
    }
}

/** A grid of rounded squares filling the canvas. */
private fun DrawScope.drawSquares(perSide: Int, colourAt: (row: Int, column: Int) -> Color) {
    val gap = size.width * 0.07f
    val side = (size.width - gap * (perSide - 1)) / perSide
    repeat(perSide) { row ->
        repeat(perSide) { column ->
            drawRoundRect(
                color = colourAt(row, column),
                topLeft = Offset(column * (side + gap), row * (side + gap)),
                size = Size(side, side),
                cornerRadius = CornerRadius(side * 0.25f),
            )
        }
    }
}

/** The four category colours. */
private fun DrawScope.drawConnectionsArt() =
    drawSquares(2) { row, column -> Color(GameColours.swatch(row * 2 + column).argb) }

/** Guesses closing in on an all-green row. */
private fun DrawScope.drawWordleArt() {
    val miss = Color(0xFFB9B4C7)
    val near = Color(0xFFF5B92E)
    val hit = Color(0xFF22A45D)
    val rows = listOf(listOf(miss, near, miss), listOf(hit, miss, near), listOf(hit, hit, hit))
    drawSquares(3) { row, column -> rows[row][column] }
}

/** A little 3×3 Sudoku box: cream peer cells, one orange selection (A3). */
private fun DrawScope.drawSudokuArt() {
    val step = size.width / 3
    val gap = step * 0.06f
    val side = step - gap * 2
    val cream = Color(0xFFF8E8C0)
    val white = Color(0xFFF8F8F8)
    val orange = Color(0xFFFB9F00)
    repeat(3) { row ->
        repeat(3) { column ->
            val face = when {
                row == 1 && column == 1 -> orange
                row == 1 || column == 1 -> cream
                else -> white
            }
            drawRoundRect(
                color = face,
                topLeft = Offset(column * step + gap, row * step + gap),
                size = Size(side, side),
                cornerRadius = CornerRadius(step * 0.08f),
            )
        }
    }
    // The box's mid-grey border, echoing the real 9×9 board.
    val ink = Color(0xFF989898)
    val width = step * 0.07f
    drawLine(ink, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = width)
    drawLine(ink, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = width)
    drawLine(ink, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = width)
    drawLine(ink, Offset(size.width, 0f), Offset(size.width, size.height), strokeWidth = width)
}

/** A word traced through a letter grid. */
private fun DrawScope.drawStrandsArt() {
    val step = size.width / 3
    fun cell(row: Int, column: Int) = Offset((column + 0.5f) * step, (row + 0.5f) * step)
    val trail = listOf(cell(0, 0), cell(1, 1), cell(0, 2), cell(1, 2), cell(2, 1))
    val blue = Color(0xFF0B7FA6)
    repeat(3) { row ->
        repeat(3) { column -> drawCircle(Color(0xFFCBD5E8), step * 0.28f, cell(row, column)) }
    }
    trail.zipWithNext { from, to ->
        drawLine(blue, from, to, strokeWidth = step * 0.28f, cap = StrokeCap.Round)
    }
    trail.forEach { drawCircle(blue, step * 0.36f, it) }
}
