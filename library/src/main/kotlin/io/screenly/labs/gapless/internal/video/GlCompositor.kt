package io.screenly.labs.gapless.internal.video

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One SurfaceView that a render thread of the library draws with OpenGL; see
 * [io.screenly.labs.gapless.GaplessVideoConfig.compositor]. Each slot's
 * player draws into a texture of its own, which it keeps for as long as it lives; once a refresh
 * the render thread takes each texture's latest frame and draws the shown slot's. A cut only
 * changes which slot is drawn, and nothing on the main thread is in the way of a frame.
 *
 * Shaped like [SurfaceControlLayers]: a hard cut's slot is shown once its decoder has drawn.
 */
internal class GlCompositor(
    context: Context,
    /** Told of each frame drawn, as (the frame's release time, the refresh it was drawn for). */
    private val onDrawn: ((releaseTimeNs: Long, frameTimeNs: Long) -> Unit)?,
) : VideoSurfaces {
    private val view = SurfaceView(context)
    override val views: Array<View> = arrayOf(view, view)
    override val shared = true
    override val drawnByApp: Boolean get() = true

    private val thread = HandlerThread("gapless-gl", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val gl = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private val players = arrayOfNulls<ExoPlayer>(2)

    /** The slot drawn. Written on the main thread, read on the render thread. */
    @Volatile private var shown = 0

    /** Quarter turns clockwise the picture is drawn at. Written on the main thread. */
    @Volatile private var quarterTurns = 0

    /** A hard cut's slot, shown once its decoder has drawn; -1 for none. Main thread. */
    private var showOnFrame = -1

    // --- Render thread only ---
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private lateinit var eglConfig: EGLConfig
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowWidth = 0
    private var windowHeight = 0
    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uTex = 0
    private val textures = IntArray(2)
    private val surfaceTextures = arrayOfNulls<SurfaceTexture>(2)
    private val newFrame = BooleanArray(2)
    private val stamp = LongArray(2)
    private val stampBefore = LongArray(2)
    private var drawnSlot = -1
    private var drawnStamp = 0L
    private val matrix = FloatArray(16)
    private val waiters = ArrayList<Waiter>()
    private var running = true

    /** The surfaces the players draw on, one per slot. Main thread. */
    private val surfaces = arrayOfNulls<Surface>(2)

    private class Waiter(val slot: Int, var frames: Int, var lastStamp: Long, val firstOnly: Boolean, val fired: AtomicBoolean, val then: () -> Unit)

    // Declared before init, which posts it: properties are set in the order they appear.
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            try {
                for (slot in 0..1) {
                    if (!newFrame[slot]) continue
                    newFrame[slot] = false
                    val st = surfaceTextures[slot] ?: continue
                    st.updateTexImage()
                    stamp[slot] = st.timestamp
                }
                val slot = shown
                if (window != EGL14.EGL_NO_SURFACE && stamp[slot] != 0L && (slot != drawnSlot || stamp[slot] != drawnStamp)) {
                    draw(slot)
                    drawnSlot = slot
                    drawnStamp = stamp[slot]
                    onDrawn?.invoke(drawnStamp, frameTimeNanos)
                    waiters.removeAll { check(it) }
                }
            } catch (e: RuntimeException) {
                Log.w(VIDEO_TAG, "GL compositor frame failed", e)
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val holderCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = Unit
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            onGl { attachWindow(holder.surface, width, height) }
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            onGl { detachWindow() }
        }
    }

    init {
        try {
            onGl {
                setUpEgl()
                for (slot in 0..1) newTexture(slot)
                Choreographer.getInstance().postFrameCallback(frame)
            }
        } catch (e: RuntimeException) {
            thread.quitSafely()
            throw e
        }
        for (slot in 0..1) surfaces[slot] = Surface(surfaceTextures[slot])
        view.holder.addCallback(holderCallback)
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> sizeBuffer() }
    }

    /**
     * A view turned by a quarter is laid out with its width and height swapped, and the system puts
     * its surface on the screen at the turned box without turning it. Its buffer takes the shape of
     * that box, so the picture, turned when drawn, keeps its full resolution; laid out at the view's
     * own shape, the two stretches cancel out but halve the detail across the screen.
     */
    private fun sizeBuffer() {
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return
        if (quarterTurns % 2 == 1) view.holder.setFixedSize(h, w) else view.holder.setSizeFromLayout()
    }

    /** Runs [block] on the render thread and waits for it; what it throws is thrown here. */
    private fun onGl(block: () -> Unit) {
        if (Looper.myLooper() == thread.looper) return block()
        val done = CountDownLatch(1)
        var error: Throwable? = null
        gl.post {
            try {
                block()
            } catch (e: Throwable) {
                error = e
            } finally {
                done.countDown()
            }
        }
        done.await()
        error?.let { throw it }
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
        if (opening && slot != shown) {
            gl.post { stampBefore[slot] = stamp[slot] }
            showOnFrame = slot
        } else {
            show(slot)
        }
        return false
    }

    override fun settle(active: Int) {
        if (showOnFrame != active) show(active)
    }

    private fun show(slot: Int) {
        if (showOnFrame != slot) showOnFrame = -1
        shown = slot
    }

    // The clip of a hard cut waits on its first frame until the render thread has drawn it.
    override fun afterShown(slot: Int, then: () -> Unit) = wait(slot, 1, firstOnly = true, then)

    override fun afterFramesShown(slot: Int, count: Int, then: () -> Unit) = wait(slot, count, firstOnly = false, then)

    private fun wait(slot: Int, count: Int, firstOnly: Boolean, then: () -> Unit) {
        val fired = AtomicBoolean(false)
        val fire = { if (fired.compareAndSet(false, true)) then() }
        gl.post {
            val w = Waiter(slot, count, if (drawnSlot == slot) drawnStamp else -1L, firstOnly, fired, fire)
            if (!check(w)) waiters += w
        }
        // Long enough waited for a clip that has stopped moving.
        main.postDelayed({ fire() }, WAIT_LIMIT_MS)
    }

    /** Whether [w] is satisfied by what was drawn last; posts its callback if so. Render thread. */
    private fun check(w: Waiter): Boolean {
        if (w.fired.get()) return true
        if (drawnSlot != w.slot) return false
        if (w.firstOnly) {
            if (drawnStamp == 0L || drawnStamp == stampBefore[w.slot]) return false
        } else {
            if (drawnStamp == w.lastStamp) return false
            w.lastStamp = drawnStamp
            if (--w.frames > 0) return false
        }
        main.post(w.then)
        return true
    }

    private fun draw(slot: Int) {
        GLES20.glViewport(0, 0, windowWidth, windowHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[slot])
        surfaceTextures[slot]!!.getTransformMatrix(matrix)
        GLES20.glUniformMatrix4fv(uTex, 1, false, matrix, 0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, TEX[quarterTurns])
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        EGL14.eglSwapBuffers(display, window)
    }

    private fun setUpEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, version, 0, version, 1)) { "no EGL display" }
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val found = IntArray(1)
        check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, found, 0) && found[0] > 0) { "no EGL config" }
        eglConfig = configs[0]!!
        eglContext = EGL14.eglCreateContext(display, eglConfig, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "no EGL context: ${EGL14.eglGetError()}" }
        pbuffer = EGL14.eglCreatePbufferSurface(display, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)) { "couldn't use the EGL context: ${EGL14.eglGetError()}" }
        program = link(VERTEX, FRAGMENT)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uTex = GLES20.glGetUniformLocation(program, "uTex")
    }

    private fun newTexture(slot: Int) {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        textures[slot] = ids[0]
        val st = SurfaceTexture(ids[0])
        st.setOnFrameAvailableListener({ newFrame[slot] = true }, gl)
        surfaceTextures[slot] = st
        stamp[slot] = 0L
        newFrame[slot] = false
    }

    private fun attachWindow(surface: Surface, width: Int, height: Int) {
        if (window != EGL14.EGL_NO_SURFACE) detachWindow()
        window = EGL14.eglCreateWindowSurface(display, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
        windowWidth = width
        windowHeight = height
        EGL14.eglMakeCurrent(display, window, window, eglContext)
        // A new window shows nothing until drawn: draw the shown slot at the next refresh.
        drawnSlot = -1
    }

    private fun detachWindow() {
        if (window == EGL14.EGL_NO_SURFACE) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
        EGL14.eglDestroySurface(display, window)
        window = EGL14.EGL_NO_SURFACE
    }

    // The hung codec may never let go of the old texture: the new player gets one of its own.
    override fun onPlayerHung(slot: Int) {
        val old = surfaces[slot]
        var oldTexture: SurfaceTexture? = null
        onGl {
            oldTexture = surfaceTextures[slot]
            newTexture(slot)
        }
        surfaces[slot] = Surface(surfaceTextures[slot])
        old?.release()
        gl.post { oldTexture?.release() }
    }

    override fun release() {
        view.holder.removeCallback(holderCallback)
        surfaces.forEach { it?.release() }
        gl.post {
            running = false
            detachWindow()
            surfaceTextures.forEach { it?.release() }
            GLES20.glDeleteTextures(2, textures, 0)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, pbuffer)
            EGL14.eglDestroyContext(display, eglContext)
            EGL14.eglTerminate(display)
            thread.quitSafely()
        }
    }

    override fun updateRotation(degrees: Int) {
        val turns = ((degrees / 90) % 4 + 4) % 4
        if (turns == quarterTurns) return
        quarterTurns = turns
        sizeBuffer()
        // Drawn again at the next refresh, turned.
        gl.post { drawnSlot = -1 }
    }

    override fun onDecoderInitialized(slot: Int, decoderName: String) = Unit
    override fun onDecoderReleased(slot: Int) = Unit
    override fun onReady(slot: Int) = false
    override fun isStagedWithoutSurface(slot: Int) = false
    override fun takeStill(slot: Int) = false
    override fun clearStill(slot: Int) = Unit

    private companion object {
        const val WAIT_LIMIT_MS = 500L

        val QUAD = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        // Where each corner of the quad (bottom left, bottom right, top left, top right) samples the
        // frame, for the picture turned clockwise by 0, 90, 180 and 270 degrees.
        val TEX = arrayOf(
            floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f),
            floats(1f, 0f, 1f, 1f, 0f, 0f, 0f, 1f),
            floats(1f, 1f, 0f, 1f, 1f, 0f, 0f, 0f),
            floats(0f, 1f, 0f, 0f, 1f, 1f, 1f, 0f),
        )

        fun floats(vararg v: Float) = ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(v)
            position(0)
        }

        const val VERTEX = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uTex;
            varying vec2 vTex;
            void main() {
                gl_Position = aPos;
                vTex = (uTex * aTex).xy;
            }
        """

        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() {
                gl_FragColor = texture2D(sTex, vTex);
            }
        """

        fun link(vertex: String, fragment: String): Int {
            fun compile(type: Int, source: String): Int {
                val shader = GLES20.glCreateShader(type)
                GLES20.glShaderSource(shader, source)
                GLES20.glCompileShader(shader)
                val ok = IntArray(1)
                GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
                check(ok[0] != 0) { "shader: ${GLES20.glGetShaderInfoLog(shader)}" }
                return shader
            }
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, compile(GLES20.GL_VERTEX_SHADER, vertex))
            GLES20.glAttachShader(program, compile(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(program)
            return program
        }
    }
}
