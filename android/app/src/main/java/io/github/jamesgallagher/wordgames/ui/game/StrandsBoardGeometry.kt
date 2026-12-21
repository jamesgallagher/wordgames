package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.Cell
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.min

/*
 * T4 board geometry and cell-state helpers.
 *
 * Pure Kotlin (no Android/Compose): the hit radius, the cell centres, the
 * visual precedence and the TalkBack descriptions all run for real in the
 * unit suite, so the drag/tap rules in research/strands-plan.md §1.2/§7.2 are
 * verified rather than asserted (AGENTS.md D26). The Compose board only
 * converts [StrandsPoint] ↔ androidx.compose.ui.geometry.Offset and draws what
 * these functions decide.
 */

/** The board the server sends: 8 rows × 6 columns (plan §1.1). */
const val STRANDS_ROWS = 8
const val STRANDS_COLS = 6

/**
 * A drag registers a cell only when the finger is within **35% of a cell's
 * width** of its centre (plan §7.2), so a diagonal swipe cannot clip the
 * neighbouring letter.
 */
const val STRANDS_HIT_RADIUS_FRACTION = 0.35f

/** A plain x/y in the board's pixel coordinate space (Compose-free). */
data class StrandsPoint(val x: Float, val y: Float) {
    fun distanceTo(other: StrandsPoint): Float = hypot(x - other.x, y - other.y)
}

/**
 * The board's pixel geometry: a square [cellWidth] grid centred in the given
 * width/height. [originX]/[originY] are the top-left corner of cell (0, 0).
 */
data class StrandsBoardGeometry(
    val cellWidth: Float,
    val originX: Float = 0f,
    val originY: Float = 0f,
    val rows: Int = STRANDS_ROWS,
    val cols: Int = STRANDS_COLS,
) {
    /** Centre of [cell] in board pixels. */
    fun centre(cell: Cell): StrandsPoint = StrandsPoint(
        x = originX + (cell.col + 0.5f) * cellWidth,
        y = originY + (cell.row + 0.5f) * cellWidth,
    )

    /**
     * The cell under [point], or null when the finger is in a gap or off the
     * board. Only the nearest cell's centre is considered: distance must be
     * ≤ [STRANDS_HIT_RADIUS_FRACTION] × [cellWidth].
     */
    fun cellAt(point: StrandsPoint): Cell? {
        if (cellWidth <= 0f) return null
        val col = floor((point.x - originX) / cellWidth).toInt()
        val row = floor((point.y - originY) / cellWidth).toInt()
        if (row !in 0 until rows || col !in 0 until cols) return null
        val cell = Cell(row, col)
        val centre = centre(cell)
        return if (point.distanceTo(centre) <= cellWidth * STRANDS_HIT_RADIUS_FRACTION) cell else null
    }
}

/** Fit an [rows] × [cols] square-cell grid into [width] × [height] pixels. */
fun strandsBoardGeometry(
    width: Float,
    height: Float,
    rows: Int = STRANDS_ROWS,
    cols: Int = STRANDS_COLS,
): StrandsBoardGeometry {
    val cell = min(width / cols, height / rows)
    return StrandsBoardGeometry(
        cellWidth = cell,
        originX = (width - cell * cols) / 2f,
        originY = (height - cell * rows) / 2f,
        rows = rows,
        cols = cols,
    )
}

/** One found answer as the board draws it: its letters and their exact cells. */
data class StrandsFoundWord(
    val word: String,
    val cells: List<Cell>,
    /** The crossing word uses the second colour (plan §3, D42). */
    val crossing: Boolean,
)

/**
 * How a cell is drawn. Found answers keep their fill even when the player
 * traces a non-theme word through their letters (plan §1.3/§7.2): selection
 * is drawn as a ring on top, never as a replacement of the answer's colour.
 */
enum class StrandsCellVisual { Plain, Selected, FoundTheme, FoundCrossing }

/** Visual precedence: found answer → current path → plain. */
fun strandsCellVisual(
    cell: Cell,
    path: List<Cell>,
    found: List<StrandsFoundWord>,
): StrandsCellVisual {
    val answer = found.firstOrNull { cell in it.cells }
    return when {
        answer != null -> if (answer.crossing) StrandsCellVisual.FoundCrossing else StrandsCellVisual.FoundTheme
        cell in path -> StrandsCellVisual.Selected
        else -> StrandsCellVisual.Plain
    }
}

/**
 * Everything the Canvas draws for one cell, kept pure so the ring rules are
 * unit-testable without a Compose host (AGENTS.md D26).
 *
 * [visual] decides the **fill** (found answers win over selection), while the
 * rings are independent **membership** decisions. They must stay separate:
 * a found answer's letters can be reused by a bonus word (plan §1.3), so
 * those cells keep their answer colour AND wear a selection ring drawn on
 * top of it (§7.2). Driving the ring off `visual == Selected` loses the
 * ring on exactly that normal-play case (T4 review B2).
 */
data class StrandsCellDrawing(
    val visual: StrandsCellVisual,
    /** Draw the solid tan selection ring on top of the fill. */
    val selectionRing: Boolean,
    /** Draw the dashed amber level-1 hint ring. */
    val hintRing: Boolean,
)

/** The drawn state of [cell] for the current path, found answers and hint. */
fun strandsCellDrawing(
    cell: Cell,
    path: List<Cell>,
    found: List<StrandsFoundWord>,
    hintCells: List<Cell>,
): StrandsCellDrawing = StrandsCellDrawing(
    visual = strandsCellVisual(cell, path, found),
    selectionRing = cell in path,
    hintRing = cell in hintCells,
)

/**
 * TalkBack label for one cell (plan §7.2): "P, row 1 column 1", with the
 * cell's state appended so a screen-reader player can follow the board
 * without dragging. Rows and columns are 1-based for the player.
 */
fun strandsCellDescription(
    letter: Char,
    row: Int,
    col: Int,
    visual: StrandsCellVisual = StrandsCellVisual.Plain,
    hinted: Boolean = false,
): String {
    val base = "$letter, row ${row + 1} column ${col + 1}"
    val state = when (visual) {
        StrandsCellVisual.Plain -> null
        StrandsCellVisual.Selected -> "selected"
        StrandsCellVisual.FoundTheme -> "found theme word"
        StrandsCellVisual.FoundCrossing -> "found crossing word"
    }
    val hint = if (hinted) "in free hint" else null
    return listOfNotNull(base, state, hint).joinToString(", ")
}
