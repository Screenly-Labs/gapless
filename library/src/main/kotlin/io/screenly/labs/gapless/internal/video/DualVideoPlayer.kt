package io.screenly.labs.gapless.internal.video

import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.viewinterop.AndroidView
import io.screenly.labs.gapless.internal.ContentSize
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.fitted
import io.screenly.labs.gapless.internal.placed

internal data class DualVideoPlayerState(
    val viewA: View,
    val viewB: View,
    val activeSlot: Int = 0,
    val sizeA: ContentSize? = null,
    val sizeB: ContentSize? = null,
    val framingA: Framing = Framing(),
    val framingB: Framing = Framing(),
    /** Both slots share one SurfaceView, [viewA]. */
    val surfaceView: Boolean = false,
)

/**
 * Renders the two A/B slots. A hidden slot keeps a live surface, so its clip can decode its first
 * frame ahead of the cut.
 *
 * TextureViews are hidden with alpha. On SurfaceViews the two slots share one view, laid out for
 * whichever slot is active. Its picture is behind the window and shows through the hole the view
 * punches, and a SurfaceView that isn't drawn gives up its surface, so while video isn't what the
 * layer shows the view is laid out off the screen, not hidden.
 *
 * @param visible Whether video is what the layer shows.
 */
@Composable
internal fun DualVideoPlayer(
    state: DualVideoPlayerState,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
) {
    // No background of its own: each slot paints its asset's colour inside its placement, and
    // the rest stays see-through for the layers below.
    Box(
        modifier = if (state.surfaceView) modifier else modifier.graphicsLayer { alpha = if (visible) 1f else 0f },
        contentAlignment = Alignment.Center,
    ) {
        if (state.surfaceView) {
            val first = state.activeSlot == 0
            VideoSlot(
                view = state.viewA,
                size = if (first) state.sizeA else state.sizeB,
                framing = if (first) state.framingA else state.framingB,
                isActive = visible,
                surfaceView = true,
            )
            return@Box
        }
        VideoSlot(
            view = state.viewA,
            size = state.sizeA,
            framing = state.framingA,
            isActive = visible && state.activeSlot == 0,
            surfaceView = state.surfaceView,
        )
        VideoSlot(
            view = state.viewB,
            size = state.sizeB,
            framing = state.framingB,
            isActive = visible && state.activeSlot == 1,
            surfaceView = state.surfaceView,
        )
    }
}

@Composable
internal fun VideoSlot(
    view: View,
    size: ContentSize?,
    framing: Framing,
    isActive: Boolean,
    surfaceView: Boolean,
) {
    // A surface taken off the screen is gone at once, while the window frame that draws what
    // replaces it is still on its way, which would show as a few frames of black. So it stays where
    // it is until that frame is out: covered by then, or revealed to be under the surface that left.
    var lingering by remember { mutableStateOf(false) }
    LaunchedEffect(isActive) {
        if (isActive) {
            lingering = true
        } else if (lingering) {
            repeat(LINGER_FRAMES) { withFrameNanos { } }
            lingering = false
        }
    }
    val offScreen = surfaceView && !isActive && !lingering
    Box(
        modifier = Modifier
            .then(if (offScreen) Modifier.offScreen() else Modifier)
            .placed(framing.placement)
            .graphicsLayer { alpha = if (isActive || surfaceView) 1f else 0f }
            .background(Color(framing.backgroundColor))
            .clipToBounds(),
    ) {
        // Clipped to the video's own box, not only to the placement. Some decoders hand over a
        // buffer larger than the picture, and a TextureView can draw the unused part, which shows
        // as a green band, past its own edge: seen beside portrait video on a Fire TV Stick 4K.
        Box(modifier = Modifier.fitted(size, framing.fit).clipToBounds()) {
            AndroidView(
                factory = {
                    // A view moves between holders when the engine is recomposed elsewhere.
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** Lays the content out as usual, far to the right of anything a screen shows. */
private fun Modifier.offScreen(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) { placeable.place(OFF_SCREEN_PX, 0) }
}

private const val OFF_SCREEN_PX = 20_000
private const val LINGER_FRAMES = 3
