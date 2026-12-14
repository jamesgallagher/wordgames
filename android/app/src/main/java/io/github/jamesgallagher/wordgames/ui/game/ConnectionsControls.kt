package io.github.jamesgallagher.wordgames.ui.game

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Shuffle and Deselect All on the left, Submit on the right. When they do not
 * fit side by side (narrow phone, large system text) Submit moves to its own
 * centred row, so no button is ever squeezed.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConnectionsControls(
    canSubmit: Boolean,
    onShuffle: () -> Unit,
    onDeselectAll: () -> Unit,
    onSubmit: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = ApartOrCentred,
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
            TextButton(onClick = onShuffle) {
                Text("Shuffle")
            }
            TextButton(onClick = onDeselectAll) {
                Text("Deselect All")
            }
        }
        Button(onClick = onSubmit, enabled = canSubmit) {
            Text("Submit")
        }
    }
}

/** Pushes the items of a row to its two ends, or centres an item that has a row to itself. */
private object ApartOrCentred : Arrangement.Horizontal {
    override val spacing = 8.dp

    override fun Density.arrange(
        totalSize: Int,
        sizes: IntArray,
        layoutDirection: LayoutDirection,
        outPositions: IntArray,
    ) {
        val arrangement = if (sizes.size == 1) Arrangement.Center else Arrangement.SpaceBetween
        with(arrangement) { arrange(totalSize, sizes, layoutDirection, outPositions) }
    }
}
