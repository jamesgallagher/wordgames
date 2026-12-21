package io.github.jamesgallagher.wordgames.ui.game

import io.github.jamesgallagher.wordgames.domain.game.Cell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The T4 board's geometry, hit radius, visual precedence and TalkBack labels
 * (research/strands-plan.md §1.2/§7.2). Pure JVM — the exact rules the Canvas
 * gesture detector and the drawing code feed, verified for real (D26).
 */
class StrandsBoardGeometryTest {

    private val geometry = strandsBoardGeometry(width = 600f, height = 800f)
    private val cellWidth: Float get() = geometry.cellWidth

    private fun centre(row: Int, col: Int): StrandsPoint = geometry.centre(Cell(row, col))

    // --- board geometry -----------------------------------------------------

    @Test
    fun `the board is 8 rows by 6 columns`() {
        assertEquals(8, STRANDS_ROWS)
        assertEquals(6, STRANDS_COLS)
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
        val wide = strandsBoardGeometry(720f, 800f)
        assertEquals(100f, wide.cellWidth, 1e-4f)
        assertEquals(60f, wide.originX, 1e-4f)
        assertEquals(0f, wide.originY, 1e-4f)
    }

    @Test
    fun `centres are half a cell in from the cell's top left`() {
        assertEquals(StrandsPoint(50f, 50f), centre(0, 0))
        assertEquals(StrandsPoint(550f, 750f), centre(7, 5))
        assertEquals(StrandsPoint(250f, 350f), centre(3, 2))
    }

    // --- the 35% hit radius -------------------------------------------------

    @Test
    fun `the hit radius is 35 percent of the cell width`() {
        assertEquals(0.35f, STRANDS_HIT_RADIUS_FRACTION, 1e-6f)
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
        assertEquals(Cell(3, 2), geometry.cellAt(StrandsPoint(c.x + 0.34f * cellWidth, c.y)))
        assertEquals(Cell(3, 2), geometry.cellAt(StrandsPoint(c.x, c.y - 0.34f * cellWidth)))
        assertEquals(
            Cell(3, 2),
            geometry.cellAt(StrandsPoint(c.x + 0.24f * cellWidth, c.y + 0.24f * cellWidth)),
        )
    }

    @Test
    fun `outside the 35 percent radius is a gap, never a neighbouring cell`() {
        val c = centre(3, 2)
        assertNull(geometry.cellAt(StrandsPoint(c.x + 0.36f * cellWidth, c.y)))
        assertNull(geometry.cellAt(StrandsPoint(c.x, c.y - 0.36f * cellWidth)))
        // Just under halfway to the diagonal neighbour must not clip it.
        assertNull(geometry.cellAt(StrandsPoint(c.x + 0.49f * cellWidth, c.y + 0.49f * cellWidth)))
    }

    @Test
    fun `points outside the board never register a cell`() {
        assertNull(geometry.cellAt(StrandsPoint(-1f, 50f)))
        assertNull(geometry.cellAt(StrandsPoint(50f, -1f)))
        assertNull(geometry.cellAt(StrandsPoint(620f, 50f)))
        assertNull(geometry.cellAt(StrandsPoint(50f, 820f)))
    }

    @Test
    fun `a zero-width geometry never registers a cell`() {
        val empty = StrandsBoardGeometry(0f)
        assertNull(empty.cellAt(StrandsPoint(0f, 0f)))
    }

    @Test
    fun `a diagonal drag can be sampled centre by centre`() {
        // A drag from (0,0) to (1,1) passes through both centres; the gap
        // between them is deliberately ignored (no accidental neighbour).
        assertEquals(Cell(0, 0), geometry.cellAt(centre(0, 0)))
        assertNull(geometry.cellAt(StrandsPoint(100f, 100f)))
        assertEquals(Cell(1, 1), geometry.cellAt(centre(1, 1)))
    }

    // --- visual precedence ---------------------------------------------------

    private val found = listOf(
        StrandsFoundWord("THEME", listOf(Cell(1, 1), Cell(1, 2), Cell(1, 3), Cell(1, 4)), false),
        StrandsFoundWord("CROSSING", listOf(Cell(0, 0), Cell(0, 1), Cell(0, 2), Cell(0, 3)), true),
    )

    @Test
    fun `an untouched cell is plain`() {
        assertEquals(StrandsCellVisual.Plain, strandsCellVisual(Cell(2, 2), emptyList(), found))
    }

    @Test
    fun `a traced cell is selected`() {
        assertEquals(StrandsCellVisual.Selected, strandsCellVisual(Cell(2, 2), listOf(Cell(2, 2)), found))
    }

    @Test
    fun `found theme and crossing cells keep their answer visual`() {
        assertEquals(StrandsCellVisual.FoundTheme, strandsCellVisual(Cell(1, 2), emptyList(), found))
        assertEquals(StrandsCellVisual.FoundCrossing, strandsCellVisual(Cell(0, 2), emptyList(), found))
    }

    @Test
    fun `found cells stay selectable for non-theme traces without losing their fill`() {
        // plan §1.3/§7.2: found-answer letters can be reused by bonus words,
        // but the answer's colour must never be replaced by the selection.
        assertEquals(
            StrandsCellVisual.FoundTheme,
            strandsCellVisual(Cell(1, 2), listOf(Cell(2, 2), Cell(1, 2)), found),
        )
        assertEquals(
            StrandsCellVisual.FoundCrossing,
            strandsCellVisual(Cell(0, 2), listOf(Cell(0, 2)), found),
        )
        val palette = StrandsColours.palette(isDark = false)
        assertEquals(
            palette.theme,
            StrandsColours.cellFill(strandsCellVisual(Cell(1, 2), listOf(Cell(1, 2)), found), palette),
        )
    }

    // --- drawn state: ring membership is separate from the fill (B2) ---------

    @Test
    fun `a found theme cell inside the trace gets a ring on top of its answer fill`() {
        val path = listOf(Cell(2, 2), Cell(1, 2))
        val drawing = strandsCellDrawing(Cell(1, 2), path, found, hintCells = emptyList())
        assertTrue(drawing.selectionRing)
        assertEquals(StrandsCellVisual.FoundTheme, drawing.visual)
        // The answer's colour is never replaced by the selection.
        val palette = StrandsColours.palette(isDark = false)
        assertEquals(palette.theme, StrandsColours.cellFill(drawing.visual, palette))
        assertEquals(palette.letterOnFill, StrandsColours.letterColor(drawing.visual, palette))
    }

    @Test
    fun `a found crossing cell inside the trace also gets the ring`() {
        val drawing = strandsCellDrawing(Cell(0, 2), listOf(Cell(0, 2)), found, emptyList())
        assertTrue(drawing.selectionRing)
        assertEquals(StrandsCellVisual.FoundCrossing, drawing.visual)
        assertEquals(
            StrandsColours.palette(false).crossing,
            StrandsColours.cellFill(drawing.visual, StrandsColours.palette(false)),
        )
    }

    @Test
    fun `plain selected cells get a ring and untouched cells get none`() {
        val path = listOf(Cell(2, 2), Cell(2, 3))
        val selected = strandsCellDrawing(Cell(2, 3), path, found, emptyList())
        assertEquals(StrandsCellVisual.Selected, selected.visual)
        assertTrue(selected.selectionRing)
        val untouched = strandsCellDrawing(Cell(5, 5), path, found, emptyList())
        assertEquals(StrandsCellVisual.Plain, untouched.visual)
        assertFalse(untouched.selectionRing)
    }

    @Test
    fun `hint rings are independent of selection and fill`() {
        val hintCells = listOf(Cell(1, 1), Cell(1, 2))
        val hinted = strandsCellDrawing(Cell(1, 1), emptyList(), found, hintCells)
        assertTrue(hinted.hintRing)
        assertFalse(hinted.selectionRing)
        assertEquals(StrandsCellVisual.FoundTheme, hinted.visual)
        val hintedAndTraced = strandsCellDrawing(Cell(1, 1), listOf(Cell(1, 1)), found, hintCells)
        assertTrue(hintedAndTraced.hintRing)
        assertTrue(hintedAndTraced.selectionRing)
        assertFalse(strandsCellDrawing(Cell(5, 5), emptyList(), found, hintCells).hintRing)
    }

    // --- TalkBack ------------------------------------------------------------

    @Test
    fun `each cell reads letter and one-based row and column`() {
        assertEquals("P, row 1 column 1", strandsCellDescription('P', 0, 0))
        assertEquals("W, row 8 column 6", strandsCellDescription('W', 7, 5))
        assertEquals("A, row 4 column 3", strandsCellDescription('A', 3, 2))
    }

    @Test
    fun `cell descriptions name the state so tap mode works with TalkBack`() {
        assertEquals("P, row 1 column 1, selected", strandsCellDescription('P', 0, 0, StrandsCellVisual.Selected))
        assertEquals(
            "P, row 1 column 1, found theme word",
            strandsCellDescription('P', 0, 0, StrandsCellVisual.FoundTheme),
        )
        assertEquals(
            "P, row 1 column 1, found crossing word",
            strandsCellDescription('P', 0, 0, StrandsCellVisual.FoundCrossing),
        )
    }

    @Test
    fun `hinted cells are announced as part of the free hint`() {
        assertEquals(
            "P, row 1 column 1, in free hint",
            strandsCellDescription('P', 0, 0, StrandsCellVisual.Plain, hinted = true),
        )
        assertEquals(
            "P, row 1 column 1, found theme word, in free hint",
            strandsCellDescription('P', 0, 0, StrandsCellVisual.FoundTheme, hinted = true),
        )
    }
}
