package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import io.github.jamesgallagher.wordgames.domain.game.GameOutcome
import io.github.jamesgallagher.wordgames.domain.game.SudokuGame

/*
 * The 9×9 board (A3; research/sudoku-plan.md §5.3).
 *
 * One Canvas draws the cell faces, the red duplicate dots and the three
 * weights of grid line (near-black outer border, mid-grey box lines, thin
 * light-grey cell lines). 81 real Text overlays sit on top so digits stay
 * crisp at any density and every cell has its own TalkBack label and tap
 * target — the same Canvas + Text-overlay pattern as TrailsBoard.
 *
 * All geometry and visual decisions come from the pure helpers below, so the
 * board's rules are unit-testable without a Compose host (AGENTS.md D26).
 */

/** A cap so a landscape/tablet screen never grows an enormous square board. */
private val BOARD_MAX_SIDE = 420.dp

/** Row, column and 3×3 box of a row-major cell index (0..80). */
fun sudokuRow(cell: Int): Int = cell / SudokuGame.GRID_SIZE
fun sudokuColumn(cell: Int): Int = cell % SudokuGame.GRID_SIZE
fun sudokuBox(cell: Int): Int = (sudokuRow(cell) / 3) * 3 + sudokuColumn(cell) / 3

/** Two cells share a row, a column or a 3×3 box (NYT "peer" highlighting). */
fun sudokuArePeers(a: Int, b: Int): Boolean =
    a != b && (sudokuRow(a) == sudokuRow(b) || sudokuColumn(a) == sudokuColumn(b) || sudokuBox(a) == sudokuBox(b))

/** Every peer of [cell], excluding the cell itself. */
fun sudokuPeers(cell: Int): Set<Int> =
    (0 until SudokuGame.BOARD_SIZE).filter { sudokuArePeers(cell, it) }.toSet()

/**
 * Cells whose digit clashes with another digit in its row, column or box —
 * the small red dot of §5.3 ("conflicting / duplicate digit"). Pure
 * decoration derived from the displayed digits; the engine owns the rules.
 */
fun sudokuConflicts(digits: List<Int>): Set<Int> {
    val marked = HashSet<Int>()
    for (cell in 0 until SudokuGame.BOARD_SIZE) {
        val digit = digits.getOrNull(cell) ?: 0
        if (digit == 0) continue
        for (other in cell + 1 until SudokuGame.BOARD_SIZE) {
            if (digits.getOrNull(other) == digit && sudokuArePeers(cell, other)) {
                marked += cell
                marked += other
            }
        }
    }
    return marked
}

/** Cells holding the selected cell's digit (the darker-orange highlight). */
fun sudokuSameNumberCells(digits: List<Int>, selected: Int?): Set<Int> {
    if (selected == null) return emptySet()
    val digit = digits.getOrNull(selected) ?: 0
    if (digit == 0) return emptySet()
    return (0 until SudokuGame.BOARD_SIZE)
        .filter { it != selected && digits[it] == digit }
        .toSet()
}

/** What a screen reader says for one cell. */
fun sudokuCellDescription(
    cell: Int,
    digit: Int,
    given: Boolean,
    revealed: Boolean,
    selected: Boolean,
    marked: Boolean,
): String = buildString {
    append("Row ${sudokuRow(cell) + 1}, column ${sudokuColumn(cell) + 1}, ")
    when {
        digit == 0 -> append("empty")
        given -> append("given $digit")
        revealed -> append("$digit, revealed")
        else -> append(digit.toString())
    }
    if (selected) append(", selected")
    if (marked) append(", wrong")
}

@Composable
internal fun SudokuBoard(
    game: SudokuGameUiState,
    onSelectCell: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // One explicit square, limited by BOTH dimensions (D54): while playing
        // the weight(1f) region has an exact height, so the board shrinks to
        // fit rather than hiding rows; on the ended (scrolling) screen the
        // height is unbounded and the board takes the full width.
        val side = min(min(maxWidth, maxHeight), BOARD_MAX_SIDE)
        val cellDp = side / SudokuGame.GRID_SIZE
        val playing = game.outcome == GameOutcome.Ongoing
        val peers = game.selected?.let(::sudokuPeers) ?: emptySet()
        val sameNumber = sudokuSameNumberCells(game.digits, game.selected)
        val marked = game.conflicts + game.checkedWrongCells

        Box(Modifier.size(side).align(Alignment.Center)) {
            Canvas(Modifier.matchParentSize()) {
                drawSudokuBoard(game, peers, sameNumber, marked)
            }

            for (cell in 0 until SudokuGame.BOARD_SIZE) {
                val digit = game.digits[cell]
                val selected = game.selected == cell
                val given = game.givens[cell] != 0
                val revealed = cell in game.revealed
                Box(
                    modifier = Modifier
                        .offset(
                            x = cellDp * sudokuColumn(cell),
                            y = cellDp * sudokuRow(cell),
                        )
                        .size(cellDp)
                        .semantics(mergeDescendants = true) {
                            contentDescription = sudokuCellDescription(
                                cell, digit, given, revealed, selected, cell in marked,
                            )
                            if (playing) role = Role.Button
                        }
                        // A real pointer handler: a semantics onClick action
                        // alone is an accessibility action, NOT a tap target.
                        .clickable(enabled = playing) { onSelectCell(cell) },
                    contentAlignment = Alignment.Center,
                ) {
                    if (digit != 0) {
                        Text(
                            text = digit.toString(),
                            color = Color(SudokuColours.DIGIT),
                            fontWeight = FontWeight.Bold,
                            // px → sp through the current density (TrailsBoard /
                            // D53): a large system font scale cannot overflow a cell.
                            fontSize = with(density) { (cellDp.toPx() * 0.56f).toSp() },
                        )
                    }
                }
            }
        }
    }
}

/** The whole board picture, back to front: faces, red dots, grid lines, border. */
private fun DrawScope.drawSudokuBoard(
    game: SudokuGameUiState,
    peers: Set<Int>,
    sameNumber: Set<Int>,
    marked: Set<Int>,
) {
    val cell = size.width / SudokuGame.GRID_SIZE
    val board = size.width

    for (index in 0 until SudokuGame.BOARD_SIZE) {
        val face = SudokuColours.cellBackground(
            selected = game.selected == index,
            sameNumber = index in sameNumber,
            peer = index in peers,
            filled = game.givens[index] != 0 || game.digits[index] != 0,
        )
        drawRect(
            color = Color(face),
            topLeft = Offset(sudokuColumn(index) * cell, sudokuRow(index) * cell),
            size = Size(cell, cell),
        )
    }

    // A small red dot bottom-right marks a conflicting / duplicate digit.
    marked.forEach { index ->
        drawCircle(
            color = Color(SudokuColours.CONFLICT_DOT),
            radius = cell * 0.075f,
            center = Offset(
                (sudokuColumn(index) + 1) * cell - cell * 0.14f,
                (sudokuRow(index) + 1) * cell - cell * 0.14f,
            ),
        )
    }

    val thin = 1.dp.toPx()
    val boxLine = 2.dp.toPx()
    val outer = 3.dp.toPx()
    for (i in 1 until SudokuGame.GRID_SIZE) {
        val at = i * cell
        val width = if (i % 3 == 0) boxLine else thin
        val colour = if (i % 3 == 0) SudokuColours.BOX_LINE else SudokuColours.CELL_LINE
        drawLine(Color(colour), Offset(at, 0f), Offset(at, board), strokeWidth = width)
        drawLine(Color(colour), Offset(0f, at), Offset(board, at), strokeWidth = width)
    }
    // The thick near-black outer border, drawn last so it covers the line ends.
    val border = Color(SudokuColours.OUTER_BORDER)
    drawLine(border, Offset(0f, 0f), Offset(board, 0f), strokeWidth = outer * 2)
    drawLine(border, Offset(0f, board), Offset(board, board), strokeWidth = outer * 2)
    drawLine(border, Offset(0f, 0f), Offset(0f, board), strokeWidth = outer * 2)
    drawLine(border, Offset(board, 0f), Offset(board, board), strokeWidth = outer * 2)
}
