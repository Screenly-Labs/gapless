@file:OptIn(GaplessDiagnosticsApi::class)

package io.screenly.labs.gapless.internal.video

import android.util.Log
import android.view.Choreographer
import android.view.TextureView
import io.screenly.labs.gapless.GaplessDiagnostics
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import java.util.UUID

/**
 * Reports a player's video engine to the host's [GaplessDiagnostics]. What the host's sink throws
 * is logged and dropped: on the main thread it would end the app, and on a playback thread it
 * would take the player down with every clip after.
 */
internal class VideoProbe(private val sink: GaplessDiagnostics) {

    enum class Cut { Seamless, Hard, Queued, Seek }

    fun frameReleased(playbackId: UUID?, presentationTimeUs: Long, releaseTimeNs: Long) =
        report("onVideoFrameReleased") { sink.onVideoFrameReleased(playbackId, presentationTimeUs, releaseTimeNs) }

    fun frameShown(releaseTimeNs: Long, shownNs: Long) =
        report("onVideoFrameShown") { sink.onVideoFrameShown(releaseTimeNs, shownNs) }

    fun frameDrawn(releaseTimeNs: Long, frameTimeNs: Long) =
        report("onVideoFrameDrawn") { sink.onVideoFrameDrawn(releaseTimeNs, frameTimeNs) }

    fun cut(playbackId: UUID, cut: Cut, reason: String? = null) =
        report("onVideoCut") { sink.onVideoCut(playbackId, GaplessDiagnostics.Cut.valueOf(cut.name), reason) }

    fun frameCounts(playbackId: UUID, rendered: Int, dropped: Int, skipped: Int, maxConsecutiveDropped: Int) =
        report("onVideoFrameCounts") { sink.onVideoFrameCounts(playbackId, rendered, dropped, skipped, maxConsecutiveDropped) }

    fun decoder(name: String, opened: Boolean, initMs: Long) =
        report("onVideoDecoder") { sink.onVideoDecoder(name, opened, initMs) }

    private inline fun report(name: String, call: () -> Unit) {
        try {
            call()
        } catch (e: Exception) {
            Log.w("GaplessDiagnostics", "The app's $name threw; ignored", e)
        }
    }

    /**
     * Follows the frames drawn by whichever TextureView [visible] gives, on every refresh, until
     * [stop] is given the watch this returns. A view's texture timestamp changes when it draws a
     * new frame, to that frame's release time; read at the refresh after.
     *
     * A player's ExoPlayers can be rebuilt, and the new engine starts its watch before the old one is
     * released, so each engine stops only its own.
     */
    fun watchTextures(visible: () -> TextureView?): Any {
        var last = 0L
        var lastView: TextureView? = null
        watching = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (watching !== this) return
                val view = visible()
                val stamp = view?.surfaceTexture?.timestamp ?: 0L
                // A view that has just come on screen shows the frame it holds from now, so that
                // counts as drawn too.
                if (stamp != 0L && (view !== lastView || stamp != last)) {
                    report("onVideoFrameDrawn") { sink.onVideoFrameDrawn(stamp, frameTimeNanos) }
                }
                last = stamp
                lastView = view
                Choreographer.getInstance().postFrameCallback(this)
            }
        }.also { Choreographer.getInstance().postFrameCallback(it) }
        return watching!!
    }

    fun stop(watch: Any?) {
        if (watching === watch) watching = null
    }

    private var watching: Choreographer.FrameCallback? = null
}
