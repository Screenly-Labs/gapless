package io.screenly.labs.gapless.internal

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import io.screenly.labs.gapless.GaplessFit
import io.screenly.labs.gapless.GaplessPlacement
import kotlin.math.roundToInt

/** Where an asset sits on the player, how it is fitted to that area, and the colour around it. */
internal data class Framing(
    val fit: GaplessFit = GaplessFit.Contain,
    val backgroundColor: Int = BLACK,
    val placement: GaplessPlacement = GaplessPlacement.Full,
) {
    val contentScale: ContentScale
        get() = when (fit) {
            GaplessFit.Contain -> ContentScale.Fit
            GaplessFit.Cover -> ContentScale.Crop
            GaplessFit.Stretch -> ContentScale.FillBounds
            GaplessFit.Original -> ContentScale.None
        }

    companion object {
        const val BLACK: Int = 0xFF000000.toInt()
    }
}

/** The pixels [placement] covers in a [width] x [height] player: left, top, width, height. */
internal fun placedBox(width: Int, height: Int, placement: GaplessPlacement): IntArray {
    val left = (placement.x * width).roundToInt()
    val top = (placement.y * height).roundToInt()
    // From the rounded far edges, so areas that meet in fractions meet in pixels too.
    val right = ((placement.x + placement.width) * width).roundToInt().coerceAtMost(width)
    val bottom = ((placement.y + placement.height) * height).roundToInt().coerceAtMost(height)
    return intArrayOf(left, top, (right - left).coerceAtLeast(1), (bottom - top).coerceAtLeast(1))
}

/**
 * Takes the whole space and gives the content only the part [placement] names. Modifiers after
 * this one, such as a background, apply to that part alone, so the rest stays see-through.
 */
internal fun Modifier.placed(placement: GaplessPlacement): Modifier =
    if (placement == GaplessPlacement.Full) {
        fillMaxSize()
    } else {
        layout { measurable, constraints ->
            if (!constraints.hasBoundedWidth || !constraints.hasBoundedHeight) {
                val placeable = measurable.measure(constraints)
                return@layout layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            }
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val (left, top, w, h) = placedBox(width, height, placement)
            val placeable = measurable.measure(Constraints.fixed(w, h))
            layout(width, height) { placeable.place(left, top) }
        }
    }

/** The size of a video's picture in pixels, after any non-square pixels are made square. */
internal data class ContentSize(val width: Float, val height: Float) {
    val aspectRatio: Float get() = width / height

    companion object {
        /** Null unless both sides are known and positive. */
        fun of(width: Number?, height: Number?): ContentSize? {
            val w = width?.toFloat() ?: return null
            val h = height?.toFloat() ?: return null
            return if (w > 0f && h > 0f) ContentSize(w, h) else null
        }
    }
}

/**
 * The size content of [aspectRatio] (width / height) takes in a [width] x [height] box: the largest
 * that fits inside it, or with [cover] the smallest that covers it.
 */
internal fun fittedSize(width: Int, height: Int, aspectRatio: Float, cover: Boolean): Pair<Int, Int> {
    // The box is narrower than the content, so fitting inside it is limited by its width.
    val widthBound = width.toFloat() / height <= aspectRatio
    return if (widthBound != cover) {
        width to (width / aspectRatio).roundToInt()
    } else {
        (height * aspectRatio).roundToInt() to height
    }
}

/**
 * The size content of [size] is laid out at in a [width] x [height] box as [fit] says, or null when
 * it simply fills the box: stretched, or of unknown size.
 */
internal fun contentBox(width: Int, height: Int, size: ContentSize?, fit: GaplessFit): Pair<Int, Int>? = when {
    size == null || fit == GaplessFit.Stretch -> null
    fit == GaplessFit.Original -> withinLayoutLimit(size.width, size.height)
    else -> fittedSize(width, height, size.aspectRatio, cover = fit == GaplessFit.Cover)
        .let { (w, h) -> withinLayoutLimit(w.toFloat(), h.toFloat()) }
}

/**
 * Compose can't lay anything out larger than about 8000 by 8000 pixels, and throws in measure past
 * it. Content an extreme size or aspect ratio would take beyond that, such as a 1920 x 1 page
 * covering a screen, is scaled down to the limit, keeping its shape; it spills over the player all
 * the same.
 */
internal fun withinLayoutLimit(width: Float, height: Float): Pair<Int, Int> {
    val scale = minOf(1f, MAX_LAYOUT_SIDE / width, MAX_LAYOUT_SIDE / height)
    return (width * scale).roundToInt().coerceIn(1, MAX_LAYOUT_SIDE) to (height * scale).roundToInt().coerceIn(1, MAX_LAYOUT_SIDE)
}

/** Two sides this size or smaller always fit in Compose's Constraints. */
internal const val MAX_LAYOUT_SIDE = 8191

/**
 * Lays content of [size] out in the available space as [contentBox] says, centred. Covered content
 * and original-size content larger than the space spill over it, so the parent must clip it.
 */
internal fun Modifier.fitted(size: ContentSize?, fit: GaplessFit): Modifier =
    if (size == null || fit == GaplessFit.Stretch) {
        fillMaxSize()
    } else {
        layout { measurable, constraints ->
            val box = if (constraints.hasBoundedWidth && constraints.hasBoundedHeight && constraints.maxHeight > 0) {
                contentBox(constraints.maxWidth, constraints.maxHeight, size, fit)
            } else {
                null
            }
            if (box == null) {
                val placeable = measurable.measure(constraints)
                return@layout layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            }
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val (w, h) = box
            val placeable = measurable.measure(Constraints.fixed(w.coerceAtLeast(1), h.coerceAtLeast(1)))
            layout(width, height) { placeable.place((width - w) / 2, (height - h) / 2) }
        }
    }

/**
 * Lays content of [size] out as [fit] says, like [fitted], but stretches by scaling: the content is
 * laid out at the size [GaplessFit.Contain] gives and scaled to fill. For content that lays itself
 * out at its given size, such as a web page, which can't be measured to a distorted shape.
 */
internal fun Modifier.fittedByScaling(size: ContentSize?, fit: GaplessFit): Modifier =
    if (size == null) {
        fillMaxSize()
    } else {
        layout { measurable, constraints ->
            val stretch = fit == GaplessFit.Stretch
            val box = if (constraints.hasBoundedWidth && constraints.hasBoundedHeight && constraints.maxHeight > 0) {
                contentBox(constraints.maxWidth, constraints.maxHeight, size, if (stretch) GaplessFit.Contain else fit)
            } else {
                null
            }
            if (box == null) {
                val placeable = measurable.measure(constraints)
                return@layout layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            }
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val w = box.first.coerceAtLeast(1)
            val h = box.second.coerceAtLeast(1)
            val placeable = measurable.measure(Constraints.fixed(w, h))
            layout(width, height) {
                if (stretch) {
                    placeable.placeWithLayer((width - w) / 2, (height - h) / 2) {
                        scaleX = width.toFloat() / w
                        scaleY = height.toFloat() / h
                    }
                } else {
                    placeable.place((width - w) / 2, (height - h) / 2)
                }
            }
        }
    }
