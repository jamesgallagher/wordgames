package io.github.jamesgallagher.wordgames.ui.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every millisecond of the "Whomp Whomp" drop — plain functions, no UI. */
class WhompTimelineTest {

    private val everyMs = (0..WhompTimeline.TOTAL_MS.toInt()).map { it.toFloat() }
    private val resting = WhompPose(alpha = 1f, liftDp = 0f, scaleX = 1f, scaleY = 1f)

    private fun pose(word: Int, ms: Float) = WhompTimeline.poseAt(word, ms)

    @Test
    fun `both words finish identical, at normal size and on the floor`() {
        assertEquals(resting, pose(0, WhompTimeline.TOTAL_MS))
        assertEquals(resting, pose(1, WhompTimeline.TOTAL_MS))
        assertEquals(resting, pose(1, WhompTimeline.TOTAL_MS + 5_000f))
    }

    @Test
    fun `the second word is hidden until the first has come to rest`() {
        everyMs.filter { it <= WhompTimeline.WORD_MS }.forEach { assertEquals(0f, pose(1, it).alpha, 0f) }
        everyMs.filter { it >= WhompTimeline.WORD_MS }.forEach { assertEquals(resting, pose(0, it)) }
    }

    @Test
    fun `both words make exactly the same move`() {
        everyMs.filter { it <= WhompTimeline.WORD_MS }.forEach {
            assertEquals(pose(0, it), pose(1, it + WhompTimeline.WORD_MS))
        }
    }

    @Test
    fun `a word only ever falls, and never goes below the floor`() {
        val lifts = everyMs.map { pose(0, it).liftDp }
        assertEquals(WhompTimeline.DROP_DP, lifts.first(), 0f)
        lifts.zipWithNext { a, b -> assertTrue(b <= a) }
        assertTrue(lifts.all { it >= 0f })
    }

    @Test
    fun `a word keeps its shape in the air and squashes only on the floor`() {
        val poses = everyMs.map { pose(0, it) }
        poses.filter { it.liftDp > 0f }.forEach {
            assertEquals(1f, it.scaleX, 0f)
            assertEquals(1f, it.scaleY, 0f)
        }
        assertTrue("there is a visible squash", poses.minOf { it.scaleY } < 0.85f)
    }

    @Test
    fun `size never jumps from one frame to the next`() {
        everyMs.map { pose(0, it) }.zipWithNext { a, b ->
            assertEquals(a.scaleX, b.scaleX, 0.01f)
            assertEquals(a.scaleY, b.scaleY, 0.01f)
        }
    }

    @Test
    fun `the widest squash stays well inside the gap between the words`() {
        // "Whomp" is under 4 em wide; a squash widens it equally on both sides.
        val widest = everyMs.maxOf { pose(0, it).scaleX }
        val spreadEm = 4f * (widest - 1f) / 2f
        assertTrue(spreadEm < WhompTimeline.GAP_EM / 2f)
    }
}
