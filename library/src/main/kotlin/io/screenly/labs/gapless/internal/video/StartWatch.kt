package io.screenly.labs.gapless.internal.video

import android.os.Handler
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reports when the clip that was just played starts moving on screen.
 *
 * A staged clip already shows its first frame, paused; it starts once its clock runs, which with
 * audio waits for the audio output. The first frame released after the cut marks that.
 *
 * Some clips must not be timed from the frames they release straight away. After a hard cut those
 * are shown while the clip is still buffering, up to half a second before it runs. After a surface
 * handover the decoder is starting over, and they were decoded for the surface it had before and
 * may never be shown. Such a clip is watched only from when it is next ready.
 */
internal class StartWatch(
    private val slots: VideoSlots,
    private val handler: Handler,
    /** Runs the block once [slot]'s view has shown a few of its frames; see [expect]. */
    private val afterFramesShown: (slot: Int, then: () -> Unit) -> Unit = { _, then -> then() },
    /** The clip started; startedAt is the wall-clock time its position was zero. */
    private val onStarted: (playbackId: UUID, startedAt: Long) -> Unit,
) {
    // The clip whose start hasn't been reported yet.
    private var awaiting: UUID? = null

    // Per slot: report the next frame the player releases. Set on the main thread, read and
    // cleared on the playback thread, which is where frames are released.
    private val watchFrames = arrayOf(AtomicBoolean(false), AtomicBoolean(false))

    // Per slot: start watching frames once the player is ready, not before.
    private val whenReady = booleanArrayOf(false, false)

    // Per slot: report only once the view has shown some of the clip's frames.
    private val whenShown = booleanArrayOf(false, false)

    /**
     * [slot]'s clip was played and its start is to be reported. With [afterReady] only frames
     * released once the player is next ready count.
     *
     * With [afterShown] the start is reported once the view has shown a few of the clip's frames,
     * still dated from when the clip started. An app reacts to a start with work of its own on
     * the main thread, preparing the next asset and redrawing; a TextureView only takes a new
     * frame when the app draws, so that work right at the start of a hard cut cost the clip its
     * next three to five frames on a TCL TV.
     */
    fun expect(slot: Int, playbackId: UUID, afterReady: Boolean, afterShown: Boolean = false) {
        awaiting = playbackId
        whenReady[slot] = afterReady
        whenShown[slot] = afterShown
        watchFrames[slot].set(!afterReady)
    }

    /** Whether the start of [playbackId] is still to come. */
    fun isAwaiting(playbackId: UUID) = playbackId == awaiting

    /** [slot]'s player is ready. */
    fun onReady(slot: Int) {
        if (!whenReady[slot]) return
        whenReady[slot] = false
        if (slot == slots.currentSlot && awaiting == slots.item(slot)?.playbackId) watchFrames[slot].set(true)
    }

    /** Playback thread, for every frame; only a watched slot posts anything. */
    fun onFrame(slot: Int) {
        if (watchFrames[slot].compareAndSet(true, false)) handler.post { report(slot) }
    }

    /**
     * [slot]'s clip has sound and no picture: it starts when its player starts playing, which the
     * caller reports through [onFrame], and there are no frames to wait to be shown.
     */
    fun soundOnly(slot: Int) {
        whenShown[slot] = false
    }

    /** Stops watching [slot]'s frames; a start still expected can be reported another way. */
    fun stopWatching(slot: Int) = watchFrames[slot].set(false)

    /** [slot] was emptied. */
    fun forget(slot: Int) {
        watchFrames[slot].set(false)
        whenReady[slot] = false
        whenShown[slot] = false
    }

    /** No start is expected any more. */
    fun reset() {
        awaiting = null
    }

    private fun report(slot: Int) {
        val id = slots.item(slot)?.playbackId ?: return
        if (id != awaiting || slot != slots.currentSlot) return
        if (whenShown[slot]) {
            whenShown[slot] = false
            afterFramesShown(slot) { report(slot) }
            return
        }
        awaiting = null
        val position = slots.player(slot).currentPosition.coerceAtLeast(0L)
        onStarted(id, System.currentTimeMillis() - position)
    }
}
