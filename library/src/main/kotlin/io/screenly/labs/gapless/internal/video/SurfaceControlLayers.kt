package io.screenly.labs.gapless.internal.video

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.annotation.RequiresApi
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * One SurfaceView with a layer of its own under it for each slot. A slot's player draws on its
 * layer for as long as the player lives, so a decoder never changes surfaces; a cut shows one
 * layer and hides the other in one transaction.
 *
 * [SharedSurface] moves a staged clip's decoder from Media3's placeholder surface onto the view
 * at the cut. The Fire TV Stick 4K loses video memory on every such move until it restarts. On some
 * TVs a decoder that draws on a layer like this one takes the hardware video plane, which closes at
 * every other cut and blinks, so this is an option per device, not the default.
 *
 * The layers are made with no parent and are attached to the view while it has a surface. When
 * video gives way to an image or a page the view gives its surface up, and the layers are only
 * detached: the decoders keep drawing on them, unseen, and nothing moves. Main thread only.
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal class SurfaceControlLayers(context: Context) : VideoSurfaces {
    private val view = SurfaceView(context)
    override val views: Array<View> = arrayOf(view, view)
    override val shared = true

    private val layers = Array(2) { slot -> newLayer(slot) }
    private val surfaces = Array(2) { Surface(layers[it]) }

    // The view's surface size while the layers are attached.
    private var attachedSize = Rect()

    private fun newLayer(slot: Int): SurfaceControl = SurfaceControl.Builder()
        .setName("gapless-video-$slot")
        .setBufferSize(DEFAULT_WIDTH, DEFAULT_HEIGHT)
        .build()
    private val players = arrayOfNulls<ExoPlayer>(2)

    // The slot whose layer is shown.
    private var shown = 0

    // A hard cut's slot, shown once its decoder has drawn; -1 for none.
    private var showOnFrame = -1

    // Whether the layers are attached to the view's surface.
    private var attached = false

    // Declared before init, which registers it: properties are set in the order they appear.
    private val holderCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = Unit

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            attach(width, height)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            // Before the view's own surface goes, or the layers would go with it.
            SurfaceControl.Transaction().apply {
                layers.forEach { reparent(it, null) }
            }.apply()
            attached = false
        }
    }

    init {
        view.holder.addCallback(holderCallback)
    }

    private fun attach(width: Int, height: Int) {
        val parent = view.surfaceControl
        attachedSize = Rect(0, 0, width, height)
        SurfaceControl.Transaction().apply {
            layers.forEachIndexed { slot, layer -> place(slot, layer, parent) }
        }.apply()
        attached = true
    }

    private fun SurfaceControl.Transaction.place(slot: Int, layer: SurfaceControl, parent: SurfaceControl) {
        reparent(layer, parent)
        setGeometry(layer, null, attachedSize, Surface.ROTATION_0)
        setLayer(layer, slot)
        setVisibility(layer, slot == shown)
    }

    override fun onPlayerBuilt(slot: Int, player: ExoPlayer) {
        players[slot] = player
        player.setVideoSurface(surfaces[slot])
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (showOnFrame == slot && players[slot] === player) {
                    showOnFrame = -1
                    show(slot)
                }
            }
        })
    }

    override fun give(slot: Int, opening: Boolean): Boolean {
        // A hard cut: the outgoing clip's frame stays up until the incoming decoder draws.
        if (opening && slot != shown) showOnFrame = slot else show(slot)
        return false
    }

    override fun settle(active: Int) {
        if (showOnFrame != active) show(active)
    }

    private fun show(slot: Int) {
        if (showOnFrame != slot) showOnFrame = -1
        if (slot == shown) return
        shown = slot
        if (!attached) return
        SurfaceControl.Transaction()
            .setVisibility(layers[slot], true)
            .setVisibility(layers[1 - slot], false)
            .apply()
    }

    // The clip of a hard cut waits on its first frame until the window has drawn its new layout,
    // as on [SharedSurface].
    override fun afterShown(slot: Int, then: () -> Unit) {
        Choreographer.getInstance().postFrameCallback {
            Choreographer.getInstance().postFrameCallback { then() }
        }
    }

    // The hung codec may never let go of the old layer, and a layer's surface takes one decoder at
    // a time: the new player gets a layer of its own.
    override fun onPlayerHung(slot: Int) = replaceLayer(slot)

    private fun replaceLayer(slot: Int) {
        val old = layers[slot]
        val oldSurface = surfaces[slot]
        layers[slot] = newLayer(slot)
        surfaces[slot] = Surface(layers[slot])
        SurfaceControl.Transaction().apply {
            if (attached) place(slot, layers[slot], view.surfaceControl)
            reparent(old, null)
        }.apply()
        oldSurface.release()
        old.release()
    }

    override fun release() {
        // A surface change after this would reparent layers already released.
        view.holder.removeCallback(holderCallback)
        surfaces.forEach { it.release() }
        layers.forEach { it.release() }
    }

    override fun onDecoderInitialized(slot: Int, decoderName: String) = Unit
    override fun onDecoderReleased(slot: Int) = Unit
    override fun onReady(slot: Int) = false
    override fun isStagedWithoutSurface(slot: Int) = false
    override fun takeStill(slot: Int) = false
    override fun clearStill(slot: Int) = Unit

    private companion object {
        // A layer's buffers take each decoder's own size; this is only where they start.
        const val DEFAULT_WIDTH = 1920
        const val DEFAULT_HEIGHT = 1080
    }
}
