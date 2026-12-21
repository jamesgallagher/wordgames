package io.github.jamesgallagher.wordgames.ui

import android.app.Application
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamesgallagher.wordgames.domain.Game
import io.github.jamesgallagher.wordgames.data.remote.dto.toDomain
import io.github.jamesgallagher.wordgames.testing.TestFixtures
import io.github.jamesgallagher.wordgames.ui.game.ConnectionsControls
import io.github.jamesgallagher.wordgames.ui.game.SudokuBoard
import io.github.jamesgallagher.wordgames.ui.game.SudokuGameUiState
import io.github.jamesgallagher.wordgames.ui.game.SudokuNumberPad
import io.github.jamesgallagher.wordgames.ui.game.SudokuTools
import io.github.jamesgallagher.wordgames.ui.game.WordleKeyboard
import io.github.jamesgallagher.wordgames.ui.game.WordleColours
import io.github.jamesgallagher.wordgames.ui.menu.GameButton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implements

/**
 * Robolectric 4.18's own shadow of this class refers to a class that Android 14
 * does not have, which breaks every activity window; these tests never use it.
 */
@Implements(className = "android.companion.virtual.VirtualDeviceManager", isInAndroidSdk = false)
class PlainVirtualDeviceManager

/**
 * Lays real composables out at phone widths and system text sizes, with real
 * text measurement (native graphics), and checks that no label is split or cut.
 */
@RunWith(AndroidJUnit4::class)
@Config(
    application = Application::class,
    qualifiers = "w480dp-h900dp-mdpi",
    shadows = [PlainVirtualDeviceManager::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NarrowLayoutTest {

    private val sizes = listOf(320, 360, 412).flatMap { w -> listOf(1f, 1.5f, 2f).map { w to it } }

    /** One piece of drawn text: where it is, how it was laid out, and its button. */
    private class Label(val text: String, val layout: TextLayoutResult, val bounds: Rect, val button: Rect)

    private fun labels(width: Int, fontScale: Float, content: @Composable () -> Unit): List<Label> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                    Box(Modifier.requiredWidth(width.dp)) { content() }
                }
            }
            shadowOf(activity.mainLooper).idle()
            val root = activity.window.decorView
            root.measure(
                MeasureSpec.makeMeasureSpec(480, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(900, MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, 480, 900)
            shadowOf(activity.mainLooper).idle()
            val found = mutableListOf<Label>()
            collect(root.composeRoot()!!.semanticsOwner.unmergedRootSemanticsNode, null, found)
            return found
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun View.composeRoot(): RootForTest? = when {
        this is RootForTest -> this
        this is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).composeRoot() }
        else -> null
    }

    private fun collect(node: SemanticsNode, button: Rect?, into: MutableList<Label>) {
        val ownButton = if (SemanticsActions.OnClick in node.config) node.boundsInRoot else button
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.let { read ->
            val results = mutableListOf<TextLayoutResult>()
            read(results)
            val layout = results.single()
            into += Label(layout.layoutInput.text.text, layout, node.boundsInRoot, ownButton ?: node.boundsInRoot)
        }
        node.children.forEach { collect(it, ownButton, into) }
    }

    private fun assertWholeOnOneLine(label: Label, where: String) {
        assertEquals("$where: lines of ${label.text}", 1, label.layout.lineCount)
        // Not hasVisualOverflow: it is unreliable on a result read through semantics.
        val needed = label.layout.getLineRight(0) - label.layout.getLineLeft(0)
        assertTrue("$where: ${label.text} needs $needed of ${label.bounds.width}", needed <= label.bounds.width + 1)
        assertTrue(
            "$where: ${label.text} ${label.bounds} leaves its button ${label.button}",
            label.bounds.left >= label.button.left - 1 && label.bounds.right <= label.button.right + 1,
        )
    }

    private fun controls(width: Int, scale: Float) = labels(width, scale) {
        Box(Modifier.padding(horizontal = 12.dp)) {
            ConnectionsControls(canSubmit = true, onShuffle = {}, onDeselectAll = {}, onSubmit = {})
        }
    }

    @Test
    fun `connections buttons keep whole labels and never overlap`() {
        for ((width, scale) in sizes) {
            val where = "$width dp x$scale"
            val found = controls(width, scale)
            assertEquals(where, listOf("Shuffle", "Deselect All", "Submit"), found.map { it.text })
            found.forEach { label ->
                assertWholeOnOneLine(label, where)
                assertTrue("$where: ${label.text} off screen", label.button.left >= 12f && label.button.right <= width - 12f)
                assertTrue("$where: ${label.text} height", label.button.height >= 40f)
            }
            for (a in found) for (b in found) {
                if (a !== b) assertTrue("$where: ${a.text} and ${b.text} overlap", !a.button.overlaps(b.button))
            }
        }
    }

    @Test
    fun `connections buttons share one row at normal size`() {
        for (width in listOf(360, 412)) {
            val (shuffle, deselect, submit) = controls(width, 1f)
            assertEquals(12f, shuffle.button.left, 1f)
            assertEquals(shuffle.button.right + 8f, deselect.button.left, 1f)
            assertEquals(width - 12f, submit.button.right, 1f)
            assertEquals(shuffle.button.center.y, submit.button.center.y, 1f)
        }
    }

    @Test
    fun `connections submit moves to its own row when the text is large`() {
        val (shuffle, _, submit) = controls(320, 1.5f)
        assertTrue(submit.button.top >= shuffle.button.bottom)
        assertEquals(160f, submit.button.center.x, 1f)
    }

    private fun gameName(name: String, width: Int, scale: Float): Label = labels(width, scale) {
        Box(Modifier.padding(horizontal = 20.dp)) {
            GameButton(
                game = Game(key = name.lowercase(), name = name, description = "Find the groups", available = true, puzzleEndpoint = null, hintEndpoint = null),
                onClick = {},
            )
        }
    }.first { it.text == name }

    @Test
    fun `menu game names stay whole on one line`() {
        for ((width, scale) in sizes) for (name in listOf("Connections", "Wordle", "Strands")) {
            assertWholeOnOneLine(gameName(name, width, scale), "$width dp x$scale")
        }
    }

    @Test
    fun `menu descriptions never split a word`() {
        val description = "Group 16 words into four themed categories"
        for ((width, scale) in sizes) {
            val label = labels(width, scale) {
                Box(Modifier.padding(horizontal = 20.dp)) {
                    GameButton(Game("connections", "Connections", description, true, null, null), onClick = {})
                }
            }.first { it.text == description }
            for (line in 1 until label.layout.lineCount) {
                val start = label.layout.getLineStart(line)
                assertEquals("$width dp x$scale: line $line starts mid-word", ' ', description[start - 1])
            }
            if (scale == 1f) assertEquals(14f, label.layout.layoutInput.style.fontSize.value, 0.01f)
        }
    }

    @Test
    fun `menu game names that fit keep their normal size`() {
        assertEquals(22f, gameName("Connections", 412, 1f).layout.layoutInput.style.fontSize.value, 0.01f)
        assertEquals(22f, gameName("Wordle", 320, 1f).layout.layoutInput.style.fontSize.value, 0.01f)
        assertTrue(gameName("Connections", 320, 1f).layout.layoutInput.style.fontSize.value < 24f)
    }

    @Test
    fun `wordle keys keep whole labels`() {
        for ((width, scale) in sizes) {
            val found = labels(width, scale) {
                Box(Modifier.padding(horizontal = 12.dp)) {
                    WordleKeyboard(
                        letterStates = emptyMap(),
                        canSubmit = true,
                        palette = WordleColours.palette(isDark = false),
                        onTypeLetter = {},
                        onDeleteLetter = {},
                        onSubmit = {},
                    )
                }
            }
            assertEquals(28, found.size)
            assertNotNull(found.find { it.text == "Enter" })
            found.forEach { assertWholeOnOneLine(it, "$width dp x$scale") }
        }
    }

    @Test
    fun `sudoku number pad keeps whole labels at every phone width and text size`() {
        for ((width, scale) in sizes) {
            val found = labels(width, scale) {
                Box(Modifier.padding(horizontal = 12.dp)) {
                    SudokuNumberPad(digitsLeft = listOf(9, 4, 0, 1, 2, 3, 5, 6, 7), onDigit = {})
                }
            }
            val where = "$width dp x$scale"
            // Nine digits, each with its count (a finished digit shows a tick).
            assertEquals(where, 18, found.size)
            val digits = found.filterIndexed { index, _ -> index % 2 == 0 }.map { it.text }
            assertEquals(where, (1..9).map { "$it" }, digits)
            assertNotNull(found.find { it.text == "\u2713" })
            found.forEach { assertWholeOnOneLine(it, where) }
            // One row: every key on the same line and inside the screen.
            val keys = found.map { it.button }.distinct()
            assertEquals(where, 9, keys.size)
            keys.forEach {
                assertEquals("$where: key row", keys.first().top, it.top, 1f)
                assertTrue("$where: key off screen", it.left >= 12f - 1 && it.right <= width - 12f + 1)
            }
        }
    }

    @Test
    fun `sudoku tool row keeps whole labels at every phone width and text size`() {
        for ((width, scale) in sizes) {
            val found = labels(width, scale) {
                Box(Modifier.padding(horizontal = 12.dp)) {
                    SudokuTools(onUndo = {}, onErase = {}, onReset = {})
                }
            }
            assertEquals(listOf("Undo", "Erase", "Reset"), found.map { it.text })
            found.forEach { assertWholeOnOneLine(it, "$width dp x$scale") }
        }
    }

    @Test
    fun `sudoku digits stay inside their cells at every phone width and text size`() {
        val puzzle = TestFixtures.sudoku().toDomain().puzzles.getValue("easy")
        for ((width, scale) in sizes) {
            val found = labels(width, scale) {
                Box(Modifier.padding(horizontal = 12.dp)) {
                    SudokuBoard(
                        game = SudokuGameUiState(
                            date = puzzle.date,
                            difficulty = puzzle.difficulty,
                            difficultyOptions = listOf("easy", "medium", "hard"),
                            digits = puzzle.givens,
                            givens = puzzle.givens,
                        ),
                        onSelectCell = {},
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            assertEquals("$width dp x$scale: one label per given", puzzle.givens.count { it != 0 }, found.size)
            found.forEach { label ->
                assertEquals("$width dp x$scale: lines of ${label.text}", 1, label.layout.lineCount)
                val needed = label.layout.getLineRight(0) - label.layout.getLineLeft(0)
                assertTrue(
                    "$width dp x$scale: ${label.text} needs $needed of ${label.bounds.width}",
                    needed <= label.bounds.width + 1,
                )
            }
        }
    }
}
