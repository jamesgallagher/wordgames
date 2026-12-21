package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import io.github.jamesgallagher.wordgames.domain.game.Cell
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.StrandsGame

/*
 * The Canvas board (T4 designer card; research/strands-plan.md §7.2).
 *
 * - An 8×6 letter grid drawn on a navy gradient with a faint tan grid; the
 *   letters are Compose Text overlays with TalkBack labels AND a custom
 *   "select letter" action, so tap mode works with a screen reader too.
 * - Selection is a thick cream connector line + cream circles. Found answers
 *   keep their theme/clay fill and their own connector line; found cells stay
 *   selectable for bonus words (a selection ring sits on top, never replaces
 *   the answer's colour).
 * - Hint level 1 = dashed amber ring on the hinted word's letters; level 2
 *   adds a faint ordered connector through them.
 * - One gesture detector distinguishes tap from drag: a move past touch slop
 *   begins a drag (path reset, cell registered only within the 35% hit
 *   radius, backtracking handled by the engine); a press/release with no
 *   movement is a tap. All geometry/visual decisions come from the pure
 *   helpers in StrandsBoardGeometry.kt / StrandsColours.kt.
 */

/** The circle radius as a fraction of a cell's width. */
private const val CELL_RADIUS_FRACTION = 0.38f

/** The connector's width as a fraction of a cell's width. */
private const val CONNECTOR_FRACTION = 0.24f

/**
 * The board. [onGestureActive] lets the parent pause its vertical scroll while
 * a trace is in progress, so dragging letters never scrolls the screen.
 */
@Composable
fun StrandsBoard(
    game: StrandsGameUiState,
    palette: StrandsColours.Palette,
    onTap: (Cell) -> Unit,
    onDragStart: (Cell?) -> Unit,
    onDragTo: (Cell) -> Unit,
    onRelease: () -> Unit,
    onGestureActive: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    BoxWithConstraints(
        // No fillMaxWidth: aspectRatio takes the full width when the height
        // allows it, and otherwise the full height (narrower board, centred by
        // the parent), so the whole board always fits the space it is given.
        modifier = modifier
            .aspectRatio(STRANDS_COLS.toFloat() / STRANDS_ROWS.toFloat()),
    ) {
        // aspectRatio fixes the height to width × rows/cols, so derive the
        // pixel geometry from that identity rather than the incoming (possibly
        // unbounded) height constraint of a scrolling parent.
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = widthPx * STRANDS_ROWS / STRANDS_COLS
        val geometry = strandsBoardGeometry(widthPx, heightPx)
        val playing = game.outcome == GameOutcome.Ongoing
        val cellDp = with(density) { geometry.cellWidth.toDp() }
        val originXDp = with(density) { geometry.originX.toDp() }
        val originYDp = with(density) { geometry.originY.toDp() }

        Box(
            modifier = Modifier
                .matchParentSize()
                .pointerInput(geometry, playing) {
                    // A finished board takes no input, so a drag on it scrolls.
                    if (!playing) return@pointerInput
                    strandsGestures(
                        geometry = geometry,
                        onGestureActive = onGestureActive,
                        onTap = onTap,
                        onDragStart = onDragStart,
                        onDragTo = onDragTo,
                        onRelease = onRelease,
                    )
                },
        ) {
            Canvas(Modifier.matchParentSize()) {
                drawBoard(
                    geometry = geometry,
                    game = game,
                    palette = palette,
                )
            }

            // Letters live above the Canvas: real Text (crisp at any density)
            // with a TalkBack label and a select action per cell.
            game.rows.forEachIndexed { row, letters ->
                letters.forEachIndexed { col, letter ->
                    val cell = Cell(row, col)
                    val drawing = strandsCellDrawing(cell, game.path, game.boardAnswers, game.hintCells)
                    Box(
                        modifier = Modifier
                            .offset(
                                x = originXDp + cellDp * col.toFloat(),
                                y = originYDp + cellDp * row.toFloat(),
                            )
                            .size(cellDp)
                            // One semantics node per cell: the child Text's
                            // letter must not be announced a second time (N3).
                            .semantics(mergeDescendants = true) {
                                contentDescription = strandsCellDescription(
                                    letter, row, col, drawing.visual, drawing.hintRing,
                                )
                                onClick(label = "Select letter") {
                                    onTap(cell)
                                    true
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = letter.toString(),
                            color = Color(StrandsColours.letterColor(drawing.visual, palette)),
                            fontFamily = FontFamily.Serif,
                            fontWeight = FontWeight.Bold,
                            // px → sp through the current density, so a large
                            // system font scale cannot overflow the cell (N4).
                            fontSize = with(density) { (geometry.cellWidth * 0.44f).toSp() },
                        )
                    }
                }
            }
        }
    }
}

/** The whole board picture, back to front. */
private fun DrawScope.drawBoard(
    geometry: StrandsBoardGeometry,
    game: StrandsGameUiState,
    palette: StrandsColours.Palette,
) {
    val cw = geometry.cellWidth
    val radius = cw * CELL_RADIUS_FRACTION

    // Atmosphere: a navy gradient field with faint tan grid separators.
    drawRoundRect(
        brush = Brush.verticalGradient(
            listOf(Color(palette.boardTop), Color(palette.boardBottom)),
        ),
        cornerRadius = CornerRadius(cw * 0.34f),
    )
    val grid = Color(palette.gridLine)
    for (col in 1 until geometry.cols) {
        val x = geometry.originX + col * cw
        drawLine(
            grid,
            Offset(x, geometry.originY + cw * 0.12f),
            Offset(x, geometry.originY + geometry.rows * cw - cw * 0.12f),
            strokeWidth = 1f,
        )
    }
    for (row in 1 until geometry.rows) {
        val y = geometry.originY + row * cw
        drawLine(
            grid,
            Offset(geometry.originX + cw * 0.12f, y),
            Offset(geometry.originX + geometry.cols * cw - cw * 0.12f, y),
            strokeWidth = 1f,
        )
    }

    // Found answers keep their connector line under their coloured circles.
    game.boardAnswers.forEach { answer ->
        drawConnector(
            geometry,
            answer.cells,
            Color(StrandsColours.connectorColor(answer.crossing, palette)).copy(alpha = 0.75f),
            cw * CONNECTOR_FRACTION,
        )
    }

    // Hint level 2: a faint ordered connector through the hinted word's cells.
    if (game.hintOrdered) {
        drawConnector(
            geometry,
            game.hintCells,
            Color(palette.hintLine).copy(alpha = 0.30f),
            cw * 0.10f,
        )
    }

    // The current trace: one thick cream line through the path's centres.
    if (game.path.size > 1) {
        drawConnector(
            geometry,
            game.path,
            Color(palette.pathLine).copy(alpha = 0.85f),
            cw * CONNECTOR_FRACTION,
        )
    }

    // Circles, hint rings, selection rings and the submit ring, per cell.
    for (row in 0 until geometry.rows) {
        for (col in 0 until geometry.cols) {
            val cell = Cell(row, col)
            val centre = geometry.centre(cell).toOffset()
            val drawing = strandsCellDrawing(cell, game.path, game.boardAnswers, game.hintCells)
            drawCircle(Color(StrandsColours.cellFill(drawing.visual, palette)), radius, centre)

            // Membership, not fill: a found answer's letters reused by a
            // bonus word keep their answer colour AND get the ring (§7.2, B2).
            if (drawing.selectionRing) {
                drawCircle(
                    Color(palette.tan),
                    radius * 1.12f,
                    centre,
                    style = Stroke(width = cw * 0.045f),
                )
            }
            if (drawing.hintRing) {
                // Level 1: a dashed ring, no order shown.
                drawCircle(
                    Color(palette.hintRing),
                    radius * 1.24f,
                    centre,
                    style = Stroke(
                        width = cw * 0.05f,
                        pathEffect = PathEffect.dashPathEffect(
                            floatArrayOf(cw * 0.10f, cw * 0.07f),
                        ),
                    ),
                )
            }
            // Once a path is long enough, its last letter wears the submit ring.
            if (cell == game.path.lastOrNull() && game.path.size >= StrandsGame.MIN_WORD) {
                drawCircle(
                    Color(palette.submitRing),
                    radius * 1.34f,
                    centre,
                    style = Stroke(width = cw * 0.055f),
                )
            }
        }
    }
}

/** A rounded polyline joining the centres of [cells] (a connector line). */
private fun DrawScope.drawConnector(
    geometry: StrandsBoardGeometry,
    cells: List<Cell>,
    colour: Color,
    width: Float,
) {
    if (cells.size < 2) return
    val path = Path().apply {
        val first = geometry.centre(cells.first())
        moveTo(first.x, first.y)
        cells.drop(1).forEach { cell ->
            val point = geometry.centre(cell)
            lineTo(point.x, point.y)
        }
    }
    drawPath(path, colour, style = Stroke(width = width, cap = StrokeCap.Round))
}

private fun StrandsPoint.toOffset(): Offset = Offset(x, y)

/**
 * One gesture detector for both input modes. A press with no movement after
 * the touch slop threshold is a **tap**; a move past the slop starts a
 * **drag**, whose first cell is the down cell and whose later cells are only
 * emitted when [StrandsBoardGeometry.cellAt] resolves them (the 35% hit
 * radius). Releasing the drag submits; backtracking is the engine's job.
 */
private suspend fun PointerInputScope.strandsGestures(
    geometry: StrandsBoardGeometry,
    onGestureActive: (Boolean) -> Unit,
    onTap: (Cell) -> Unit,
    onDragStart: (Cell?) -> Unit,
    onDragTo: (Cell) -> Unit,
    onRelease: () -> Unit,
) {
    val slop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        down.consume()
        onGestureActive(true)
        val start = StrandsPoint(down.position.x, down.position.y)
        val startCell = geometry.cellAt(start)
        var dragging = false
        var lastCell: Cell? = null
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id }
                    ?: event.changes.lastOrNull()
                    ?: break
                val point = StrandsPoint(change.position.x, change.position.y)
                if (!dragging && point.distanceTo(start) > slop) {
                    dragging = true
                    onDragStart(startCell)
                    lastCell = startCell
                }
                if (dragging) {
                    val cell = geometry.cellAt(point)
                    if (cell != null && cell != lastCell) {
                        onDragTo(cell)
                        lastCell = cell
                    }
                }
                change.consume()
                if (!change.pressed) break
            }
            if (dragging) onRelease() else if (startCell != null) onTap(startCell)
        } finally {
            onGestureActive(false)
        }
    }
}
