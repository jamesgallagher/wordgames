package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.Cell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The T4 board's geometry, hit radius, visual precedence and TalkBack labels
 * (research/trails-plan.md §1.2/§7.2). Pure JVM — the exact rules the Canvas
 * gesture detector and the drawing code feed, verified for real (D26).
 */
class TrailsBoardGeometryTest {

    private val geometry = trailsBoardGeometry(width = 600f, height = 800f)
    private val cellWidth: Float get() = geometry.cellWidth

    private fun centre(row: Int, col: Int): TrailsPoint = geometry.centre(Cell(row, col))

    // --- board geometry -----------------------------------------------------

    @Test
    fun `the board is 8 rows by 6 columns`() {
        assertEquals(8, TRAILS_ROWS)
        assertEquals(6, TRAILS_COLS)
        assertEquals(8, geometry.rows)
        assertEquals(6, geometry.cols)
    }

    @Test
    fun `cells are square and centred in the given area`() {
        assertEquals(100f, cellWidth, 1e-4f)
        assertEquals(0f, geometry.originX, 1e-4f)
        assertEquals(0f, geometry.originY, 1e-4f)
    }

    @Test
    fun `a wider area centres the square grid horizontally`() {
        val wide = trailsBoardGeometry(720f, 800f)
        assertEquals(100f, wide.cellWidth, 1e-4f)
        assertEquals(60f, wide.originX, 1e-4f)
        assertEquals(0f, wide.originY, 1e-4f)
    }

    @Test
    fun `centres are half a cell in from the cell's top left`() {
        assertEquals(TrailsPoint(50f, 50f), centre(0, 0))
        assertEquals(TrailsPoint(550f, 750f), centre(7, 5))
        assertEquals(TrailsPoint(250f, 350f), centre(3, 2))
    }

    // --- the 35% hit radius -------------------------------------------------

    @Test
    fun `the hit radius is 35 percent of the cell width`() {
        assertEquals(0.35f, TRAILS_HIT_RADIUS_FRACTION, 1e-6f)
    }

    @Test
    fun `a finger on a cell centre registers that cell`() {
        assertEquals(Cell(3, 2), geometry.cellAt(centre(3, 2)))
        assertEquals(Cell(0, 0), geometry.cellAt(centre(0, 0)))
        assertEquals(Cell(7, 5), geometry.cellAt(centre(7, 5)))
    }

    @Test
    fun `inside the 35 percent radius still registers the cell`() {
        val c = centre(3, 2)
        assertEquals(Cell(3, 2), geometry.cellAt(TrailsPoint(c.x + 0.34f * cellWidth, c.y)))
        assertEquals(Cell(3, 2), geometry.cellAt(TrailsPoint(c.x, c.y - 0.34f * cellWidth)))
        assertEquals(
            Cell(3, 2),
            geometry.cellAt(TrailsPoint(c.x + 0.24f * cellWidth, c.y + 0.24f * cellWidth)),
        )
    }

    @Test
    fun `outside the 35 percent radius is a gap, never a neighbouring cell`() {
        val c = centre(3, 2)
        assertNull(geometry.cellAt(TrailsPoint(c.x + 0.36f * cellWidth, c.y)))
        assertNull(geometry.cellAt(TrailsPoint(c.x, c.y - 0.36f * cellWidth)))
        // Just under halfway to the diagonal neighbour must not clip it.
        assertNull(geometry.cellAt(TrailsPoint(c.x + 0.49f * cellWidth, c.y + 0.49f * cellWidth)))
    }

    @Test
    fun `points outside the board never register a cell`() {
        assertNull(geometry.cellAt(TrailsPoint(-1f, 50f)))
        assertNull(geometry.cellAt(TrailsPoint(50f, -1f)))
        assertNull(geometry.cellAt(TrailsPoint(620f, 50f)))
        assertNull(geometry.cellAt(TrailsPoint(50f, 820f)))
    }

    @Test
    fun `a zero-width geometry never registers a cell`() {
        val empty = TrailsBoardGeometry(0f)
        assertNull(empty.cellAt(TrailsPoint(0f, 0f)))
    }

    @Test
    fun `a diagonal drag can be sampled centre by centre`() {
        // A drag from (0,0) to (1,1) passes through both centres; the gap
        // between them is deliberately ignored (no accidental neighbour).
        assertEquals(Cell(0, 0), geometry.cellAt(centre(0, 0)))
        assertNull(geometry.cellAt(TrailsPoint(100f, 100f)))
        assertEquals(Cell(1, 1), geometry.cellAt(centre(1, 1)))
    }

    // --- visual precedence ---------------------------------------------------

    private val found = listOf(
        TrailsFoundWord("THEME", listOf(Cell(1, 1), Cell(1, 2), Cell(1, 3), Cell(1, 4)), false),
        TrailsFoundWord("CROSSING", listOf(Cell(0, 0), Cell(0, 1), Cell(0, 2), Cell(0, 3)), true),
    )

    @Test
    fun `an untouched cell is plain`() {
        assertEquals(TrailsCellVisual.Plain, trailsCellVisual(Cell(2, 2), emptyList(), found))
    }

    @Test
    fun `a traced cell is selected`() {
        assertEquals(TrailsCellVisual.Selected, trailsCellVisual(Cell(2, 2), listOf(Cell(2, 2)), found))
    }

    @Test
    fun `found theme and crossing cells keep their answer visual`() {
        assertEquals(TrailsCellVisual.FoundTheme, trailsCellVisual(Cell(1, 2), emptyList(), found))
        assertEquals(TrailsCellVisual.FoundCrossing, trailsCellVisual(Cell(0, 2), emptyList(), found))
    }

    @Test
    fun `found cells stay selectable for non-theme traces without losing their fill`() {
        // plan §1.3/§7.2: found-answer letters can be reused by bonus words,
        // but the answer's colour must never be replaced by the selection.
        assertEquals(
            TrailsCellVisual.FoundTheme,
            trailsCellVisual(Cell(1, 2), listOf(Cell(2, 2), Cell(1, 2)), found),
        )
        assertEquals(
            TrailsCellVisual.FoundCrossing,
            trailsCellVisual(Cell(0, 2), listOf(Cell(0, 2)), found),
        )
        val palette = TrailsColours.palette(isDark = false)
        assertEquals(
            palette.theme,
            TrailsColours.cellFill(trailsCellVisual(Cell(1, 2), listOf(Cell(1, 2)), found), palette),
        )
    }

    // --- drawn state: ring membership is separate from the fill (B2) ---------

    @Test
    fun `a found theme cell inside the trace gets a ring on top of its answer fill`() {
        val path = listOf(Cell(2, 2), Cell(1, 2))
        val drawing = trailsCellDrawing(Cell(1, 2), path, found, hintCells = emptyList())
        assertTrue(drawing.selectionRing)
        assertEquals(TrailsCellVisual.FoundTheme, drawing.visual)
        // The answer's colour is never replaced by the selection.
        val palette = TrailsColours.palette(isDark = false)
        assertEquals(palette.theme, TrailsColours.cellFill(drawing.visual, palette))
        assertEquals(palette.letterOnFill, TrailsColours.letterColor(drawing.visual, palette))
    }

    @Test
    fun `a found crossing cell inside the trace also gets the ring`() {
        val drawing = trailsCellDrawing(Cell(0, 2), listOf(Cell(0, 2)), found, emptyList())
        assertTrue(drawing.selectionRing)
        assertEquals(TrailsCellVisual.FoundCrossing, drawing.visual)
        assertEquals(
            TrailsColours.palette(false).crossing,
            TrailsColours.cellFill(drawing.visual, TrailsColours.palette(false)),
        )
    }

    @Test
    fun `plain selected cells get a ring and untouched cells get none`() {
        val path = listOf(Cell(2, 2), Cell(2, 3))
        val selected = trailsCellDrawing(Cell(2, 3), path, found, emptyList())
        assertEquals(TrailsCellVisual.Selected, selected.visual)
        assertTrue(selected.selectionRing)
        val untouched = trailsCellDrawing(Cell(5, 5), path, found, emptyList())
        assertEquals(TrailsCellVisual.Plain, untouched.visual)
        assertFalse(untouched.selectionRing)
    }

    @Test
    fun `hint rings are independent of selection and fill`() {
        val hintCells = listOf(Cell(1, 1), Cell(1, 2))
        val hinted = trailsCellDrawing(Cell(1, 1), emptyList(), found, hintCells)
        assertTrue(hinted.hintRing)
        assertFalse(hinted.selectionRing)
        assertEquals(TrailsCellVisual.FoundTheme, hinted.visual)
        val hintedAndTraced = trailsCellDrawing(Cell(1, 1), listOf(Cell(1, 1)), found, hintCells)
        assertTrue(hintedAndTraced.hintRing)
        assertTrue(hintedAndTraced.selectionRing)
        assertFalse(trailsCellDrawing(Cell(5, 5), emptyList(), found, hintCells).hintRing)
    }

    // --- TalkBack ------------------------------------------------------------

    @Test
    fun `each cell reads letter and one-based row and column`() {
        assertEquals("P, row 1 column 1", trailsCellDescription('P', 0, 0))
        assertEquals("W, row 8 column 6", trailsCellDescription('W', 7, 5))
        assertEquals("A, row 4 column 3", trailsCellDescription('A', 3, 2))
    }

    @Test
    fun `cell descriptions name the state so tap mode works with TalkBack`() {
        assertEquals("P, row 1 column 1, selected", trailsCellDescription('P', 0, 0, TrailsCellVisual.Selected))
        assertEquals(
            "P, row 1 column 1, found theme word",
            trailsCellDescription('P', 0, 0, TrailsCellVisual.FoundTheme),
        )
        assertEquals(
            "P, row 1 column 1, found crossing word",
            trailsCellDescription('P', 0, 0, TrailsCellVisual.FoundCrossing),
        )
    }

    @Test
    fun `hinted cells are announced as part of the free hint`() {
        assertEquals(
            "P, row 1 column 1, in free hint",
            trailsCellDescription('P', 0, 0, TrailsCellVisual.Plain, hinted = true),
        )
        assertEquals(
            "P, row 1 column 1, found theme word, in free hint",
            trailsCellDescription('P', 0, 0, TrailsCellVisual.FoundTheme, hinted = true),
        )
    }
}
