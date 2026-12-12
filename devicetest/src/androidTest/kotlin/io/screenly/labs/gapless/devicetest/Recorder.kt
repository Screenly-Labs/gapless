package io.screenly.labs.gapless.devicetest

import android.view.Choreographer
import io.screenly.labs.gapless.GaplessDiagnostics
import io.screenly.labs.gapless.GaplessDiagnosticsApi
import io.screenly.labs.gapless.GaplessEvent
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Everything that happened in one scenario run, each with the [System.nanoTime] it happened at:
 * the frames the engine released and the ones that reached the screen, cuts, decoder counts, the
 * controller's events, the plays the scenario made and every refresh of the app's window.
 */
@OptIn(GaplessDiagnosticsApi::class)
class Recorder : GaplessDiagnostics {
    data class Release(val layer: Int, val playbackId: UUID?, val ptsUs: Long, val releaseNs: Long)
    data class Shown(val layer: Int, val releaseNs: Long, val shownNs: Long)
    data class Cut(val layer: Int, val playbackId: UUID, val kind: GaplessDiagnostics.Cut, val reason: String?, val atNs: Long)
    data class Counts(val layer: Int, val playbackId: UUID, val rendered: Int, val dropped: Int, val skipped: Int, val maxConsecutiveDropped: Int)
    data class Decoder(val layer: Int, val name: String, val opened: Boolean, val initMs: Long, val atNs: Long)
    data class Event(val event: GaplessEvent, val atNs: Long)

    /** A play() the scenario made: [assetId] was due on screen at [dueNs]. */
    data class Play(val layer: Int, val assetId: String, val dueNs: Long)

    val releases = ConcurrentLinkedQueue<Release>()
    /** Frames a TextureView drew, from the view; [Shown.shownNs] is the refresh after the draw. */
    val drawn = ConcurrentLinkedQueue<Shown>()
    /** Frames the display reported shown, from the codec. */
    val rendered = ConcurrentLinkedQueue<Shown>()
    val cuts = ConcurrentLinkedQueue<Cut>()
    val counts = ConcurrentLinkedQueue<Counts>()
    val decoders = ConcurrentLinkedQueue<Decoder>()
    val events = ConcurrentLinkedQueue<Event>()
    val plays = ConcurrentLinkedQueue<Play>()
    /** The start of every refresh of the window while recording. */
    val refreshes = ConcurrentLinkedQueue<Long>()
    /** Display modes, when the scenario began and at each change: size and refresh rate. */
    data class Mode(val width: Int, val height: Int, val hz: Float, val atNs: Long)
    val modes = ConcurrentLinkedQueue<Mode>()
    /** Something the scenario did to the app while it played: sent it to the background, and the like. */
    data class Action(val name: String, val atNs: Long)
    val actions = ConcurrentLinkedQueue<Action>()

    /** Whether the app was playing any sound, sampled every tenth of a second while recording. */
    data class Sound(val playing: Boolean, val atNs: Long)
    val sound = ConcurrentLinkedQueue<Sound>()

    fun sound(playing: Boolean) {
        if (recording) sound += Sound(playing, System.nanoTime())
    }

    /** Decoders open now, counted whether recording or not, to find one left open at the end. */
    val decodersOpen = AtomicInteger()

    @Volatile private var recording = false

    override fun onVideoFrameReleased(layer: Int, playbackId: UUID?, presentationTimeUs: Long, releaseTimeNs: Long) {
        if (recording) releases += Release(layer, playbackId, presentationTimeUs, releaseTimeNs)
    }

    override fun onVideoFrameDrawn(layer: Int, releaseTimeNs: Long, frameTimeNs: Long) {
        if (recording) drawn += Shown(layer, releaseTimeNs, frameTimeNs)
    }

    override fun onVideoFrameShown(layer: Int, releaseTimeNs: Long, shownNs: Long) {
        if (recording) rendered += Shown(layer, releaseTimeNs, shownNs)
    }

    override fun onVideoCut(layer: Int, playbackId: UUID, cut: GaplessDiagnostics.Cut, reason: String?) {
        if (recording) cuts += Cut(layer, playbackId, cut, reason, System.nanoTime())
    }

    override fun onVideoFrameCounts(layer: Int, playbackId: UUID, rendered: Int, dropped: Int, skipped: Int, maxConsecutiveDropped: Int) {
        if (recording) counts += Counts(layer, playbackId, rendered, dropped, skipped, maxConsecutiveDropped)
    }

    override fun onVideoDecoder(layer: Int, name: String, opened: Boolean, initMs: Long) {
        if (opened) decodersOpen.incrementAndGet() else decodersOpen.decrementAndGet()
        if (recording) decoders += Decoder(layer, name, opened, initMs, System.nanoTime())
    }

    fun event(event: GaplessEvent) {
        if (recording) events += Event(event, System.nanoTime())
    }

    fun play(layer: Int, assetId: String, dueNs: Long) {
        plays += Play(layer, assetId, dueNs)
    }

    fun mode(width: Int, height: Int, hz: Float) {
        modes += Mode(width, height, hz, System.nanoTime())
    }

    fun action(name: String) {
        actions += Action(name, System.nanoTime())
    }

    private val onRefresh = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!recording) return
            refreshes += frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Starts recording. Call on the main thread. */
    fun start() {
        recording = true
        Choreographer.getInstance().postFrameCallback(onRefresh)
    }

    /** Stops recording; what came later is dropped. */
    fun stop() {
        recording = false
    }
}
