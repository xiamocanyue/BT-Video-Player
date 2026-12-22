package com.btplayer.app.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

internal data class PlayerActionPlacement(val height: Int, val leadingY: Int, val actionsY: Int)

internal fun playerActionPlacement(width: Int, leading: IntSize, actions: IntSize, gap: Int): PlayerActionPlacement {
    if (leading.width + gap + actions.width > width) {
        val actionsY = leading.height + gap
        return PlayerActionPlacement(actionsY + actions.height, 0, actionsY)
    }
    val height = maxOf(leading.height, actions.height)
    return PlayerActionPlacement(height, (height - leading.height) / 2, (height - actions.height) / 2)
}

// Measure both groups against the full width. A Row would give the speed button
// only the space left over after laying out five fixed-size playback buttons.
@Composable
internal fun PlayerActionRow(
    spacing: Dp = 8.dp,
    leading: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(spacing),
                verticalAlignment = Alignment.CenterVertically,
            ) { leading() }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(spacing, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(spacing),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) { actions() }
        },
    ) { children, constraints ->
        val available = constraints.copy(minWidth = 0, minHeight = 0)
        val start = children[0].measure(available)
        val end = children[1].measure(available)
        val width = constraints.maxWidth
        val placement = playerActionPlacement(
            width, IntSize(start.width, start.height), IntSize(end.width, end.height), spacing.roundToPx(),
        )
        layout(width, placement.height) {
            start.placeRelative(0, placement.leadingY)
            end.placeRelative(width - end.width, placement.actionsY)
        }
    }
}
