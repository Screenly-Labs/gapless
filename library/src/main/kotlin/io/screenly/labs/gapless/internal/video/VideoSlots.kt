package io.screenly.labs.gapless.internal.video

import androidx.media3.exoplayer.ExoPlayer
import io.screenly.labs.gapless.internal.PlaybackItem

internal const val VIDEO_TAG = "GaplessVideo"

/**
 * What the parts of the video engine may read of its two slots. The engine owns the slots and is
 * the only one to change them; a part that needs something done asks through a callback it was
 * given. Main thread only.
 */
internal interface VideoSlots {
    /** The engine has been released; anything still queued must do nothing. */
    val released: Boolean

    /** The slot whose clip is playing, or is about to. */
    val currentSlot: Int

    fun player(slot: Int): ExoPlayer

    /** The clip loaded in [slot], or null when it is empty. */
    fun item(slot: Int): PlaybackItem.Video?

    /** Changes whenever [slot]'s clip does, so work queued for an earlier clip can tell. */
    fun generation(slot: Int): Long

    /** [slot]'s clip is parked: its decoder is opened only at its cut. */
    fun isDeferred(slot: Int): Boolean
}
