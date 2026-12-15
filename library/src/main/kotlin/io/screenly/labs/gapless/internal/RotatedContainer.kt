package io.screenly.labs.gapless.internal

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout

/**
 * Turns [content] by [rotation] degrees. It paints nothing of its own, so what is behind the player
 * shows wherever the content draws nothing, a player stacked over another included.
 */
@Composable
internal fun RotatedContainer(
    rotation: Int,
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { rotationZ = rotation.toFloat() }
            .layout { measurable, constraints ->
                val isSwapped = rotation == 90 || rotation == 270
                val placeable = measurable.measure(
                    if (isSwapped) constraints.copy(
                        minWidth = constraints.minHeight,
                        maxWidth = constraints.maxHeight,
                        minHeight = constraints.minWidth,
                        maxHeight = constraints.maxWidth
                    ) else constraints
                )
                // A parent that doesn't bound the player, such as a scrolling column, gives it the
                // size its content takes; Compose throws on an infinite one.
                val width = if (constraints.hasBoundedWidth) constraints.maxWidth else placeable.width.coerceAtLeast(constraints.minWidth)
                val height = if (constraints.hasBoundedHeight) constraints.maxHeight else placeable.height.coerceAtLeast(constraints.minHeight)
                layout(width, height) {
                    placeable.placeRelative((width - placeable.width) / 2, (height - placeable.height) / 2)
                }
            }
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            content()
        }
    }
}
