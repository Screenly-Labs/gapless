package io.screenly.labs.gapless.internal.input

import android.content.Context
import android.media.tv.TvInputManager
import android.media.tv.TvView
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.screenly.labs.gapless.internal.Engine
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.PlaybackItem
import java.util.UUID

/** The input a player shows: which one, for which playback, and how it is framed. */
internal data class InputSlotState(
    val playbackId: UUID,
    val inputId: String,
    val volume: Float,
    val framing: Framing,
    /** A new value tunes the input afresh, in a new TvView. */
    val session: Int = 0,
)

/**
 * Shows a TV input, such as an HDMI port, in a [TvView]. An input can't be staged: tuning one takes
 * the TV's video path and sound, so it is tuned at its cut, and [onShown] comes once its picture
 * arrives.
 */
internal class InputStateMachine(
    private val context: Context,
    /** Why an input can't be shown, or null if it can; tests replace the device's own list. */
    private val check: ((String) -> String?)? = null,
) : Engine<PlaybackItem.Input> {
    var renderState: InputSlotState? by mutableStateOf(null)
        private set

    var onShown: ((UUID) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private var shown = false
    private var sessions = 0
    private var lostPicture = false

    /** Nothing to stage: an input is tuned at its cut. */
    override fun prepare(item: PlaybackItem.Input) = Unit

    override val isStagedReady: Boolean get() = true

    override fun play(item: PlaybackItem.Input) {
        handler.removeCallbacksAndMessages(null)
        (check ?: ::unavailable)(item.inputId)?.let { problem ->
            renderState = null
            onError?.invoke(problem)
            return
        }
        val current = renderState
        val reuse = current?.inputId == item.inputId && shown
        // An input played again after it failed gets a new session: its TvView may be tuned to a
        // service that went away, and showing it again would report a picture that isn't there.
        renderState = InputSlotState(item.playbackId, item.inputId, item.volume, item.framing, if (reuse) current!!.session else ++sessions)
        if (reuse) {
            // Already tuned and showing: the new asset takes over the picture as it is.
            handler.post { onShown?.invoke(item.playbackId) }
            return
        }
        shown = false
        lostPicture = false
        handler.postDelayed({
            if (!shown && renderState?.playbackId == item.playbackId) {
                onError?.invoke("No picture from input ${item.inputId} in ${PICTURE_TIMEOUT_MS / 1000} s")
            }
        }, PICTURE_TIMEOUT_MS)
    }

    override fun clear() {
        handler.removeCallbacksAndMessages(null)
        renderState = null
        shown = false
    }

    fun onVideoAvailable(playbackId: UUID) {
        if (renderState?.playbackId != playbackId) return
        lostPicture = false
        if (shown) return
        shown = true
        handler.removeCallbacksAndMessages(null)
        onShown?.invoke(playbackId)
    }

    fun onVideoUnavailable(playbackId: UUID, reason: Int) {
        if (renderState?.playbackId != playbackId || !shown || lostPicture) return
        if (reason == TvInputManager.VIDEO_UNAVAILABLE_REASON_TUNING ||
            reason == TvInputManager.VIDEO_UNAVAILABLE_REASON_BUFFERING
        ) return
        lostPicture = true
        // Not shown any more: a play() of the same input after this error tunes it again,
        // instead of reporting a picture that isn't there.
        shown = false
        onError?.invoke("Input ${renderState?.inputId} lost its picture (reason $reason)")
    }

    fun onConnectionFailed(playbackId: UUID, what: String) {
        if (renderState?.playbackId != playbackId) return
        handler.removeCallbacksAndMessages(null)
        shown = false
        onError?.invoke("Input ${renderState?.inputId}: $what")
    }

    /** Why [inputId] can't be shown here, or null if it can. */
    private fun unavailable(inputId: String): String? {
        val manager = context.getSystemService(TvInputManager::class.java)
            ?: return "This device has no TV inputs"
        val inputs = try {
            manager.tvInputList
        } catch (e: RuntimeException) {
            return "TV inputs can't be read: ${e.message ?: e.javaClass.simpleName}"
        }
        val input = inputs.firstOrNull { it.id == inputId } ?: return "No TV input \"$inputId\" on this device"
        return if (input.isPassthroughInput) null else "TV input \"$inputId\" is a tuner; only inputs such as HDMI can be shown"
    }

    private companion object {
        const val PICTURE_TIMEOUT_MS = 10_000L
    }
}
