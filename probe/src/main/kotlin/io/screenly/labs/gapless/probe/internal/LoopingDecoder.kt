package io.screenly.labs.gapless.probe.internal

import android.content.res.AssetManager
import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One decoder playing a test clip in a loop, at the clip's own speed, into an offscreen surface,
 * on a thread of its own. [frames] counts the frames that reached the surface: a decoder can open
 * without an error and then draw nothing, so only frames say it works.
 */
internal class LoopingDecoder(
    private val assets: AssetManager,
    private val clip: ProbeClip,
    private val codecName: String,
) {
    /** Frames drawn so far. */
    val frames = AtomicInteger()

    /** The decoder's own error, if it reported one. */
    @Volatile
    var error: String? = null
        private set

    /** How long creating, configuring and starting the decoder took. */
    var openMs: Long = -1
        private set

    private val thread = HandlerThread("GaplessProbe").apply { start() }
    private val handler = Handler(thread.looper)
    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var reader: ImageReader? = null
    private var startNs = 0L
    private var loopOffsetUs = 0L
    private var lastPtsUs = 0L

    @Volatile
    private var closed = false

    /** Opens the decoder and starts playing. Throws if it won't open within [OPEN_TIMEOUT_MS]. */
    fun start() {
        var failure: Throwable? = null
        val done = CountDownLatch(1)
        handler.post {
            try {
                open()
            } catch (t: Throwable) {
                failure = t
            } finally {
                done.countDown()
            }
        }
        if (!done.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) error("didn't open within $OPEN_TIMEOUT_MS ms")
        failure?.let { throw it }
    }

    private fun open() {
        val source = MediaExtractor()
        extractor = source
        assets.openFd(clip.path).use { source.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
        val track = (0 until source.trackCount).first {
            source.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
        source.selectTrack(track)
        val format = source.getTrackFormat(track)

        val surface = newReader().also { reader = it }
        surface.setOnImageAvailableListener({ r ->
            runCatching { r.acquireNextImage()?.close() }
            frames.incrementAndGet()
        }, handler)

        val began = SystemClock.elapsedRealtime()
        val c = MediaCodec.createByCodecName(codecName)
        codec = c
        c.setCallback(callback, handler)
        c.configure(format, surface.surface, null, 0)
        c.start()
        openMs = SystemClock.elapsedRealtime() - began
        startNs = System.nanoTime()
    }

    /**
     * A surface nobody shows. On Android 10 and later the frames stay in video memory, as they
     * would on screen; before that they're copied out as YUV.
     */
    private fun newReader(): ImageReader =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ImageReader.newInstance(clip.width, clip.height, ImageFormat.PRIVATE, IMAGES, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
        } else {
            ImageReader.newInstance(clip.width, clip.height, ImageFormat.YUV_420_888, IMAGES)
        }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            if (closed) return
            val source = extractor ?: return
            val buffer = codec.getInputBuffer(index) ?: return
            var size = source.readSampleData(buffer, 0)
            if (size < 0) {
                // Round again, carrying on from the last frame's time.
                loopOffsetUs = lastPtsUs + FRAME_US
                source.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                size = source.readSampleData(buffer, 0)
            }
            if (size < 0) {
                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return
            }
            val pts = source.sampleTime + loopOffsetUs
            lastPtsUs = pts
            codec.queueInputBuffer(index, 0, size, pts, 0)
            source.advance()
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (closed) return
            // Drawn when due, as a player would, so that several decoders share the hardware as
            // they would playing: not as fast as each can go.
            val dueNs = startNs + info.presentationTimeUs * 1_000
            val delayMs = ((dueNs - System.nanoTime()) / 1_000_000).coerceAtLeast(0)
            handler.postDelayed({
                if (!closed) runCatching { codec.releaseOutputBuffer(index, info.size > 0) }
            }, delayMs)
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            error = e.diagnosticInfo ?: e.message ?: e.toString()
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
    }

    /** Stops and releases the decoder and its surface, and waits until they're gone. */
    fun close() {
        closed = true
        val done = CountDownLatch(1)
        handler.post {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { reader?.close() }
            runCatching { extractor?.release() }
            codec = null
            reader = null
            extractor = null
            done.countDown()
        }
        done.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        thread.quitSafely()
    }

    companion object {
        /** The test clips are 30 fps. */
        private const val FRAME_US = 33_333L
        private const val IMAGES = 3
        const val OPEN_TIMEOUT_MS = 5_000L
    }
}

/** A test clip in the probe's assets. */
internal data class ProbeClip(val name: String, val mime: String, val width: Int, val height: Int) {
    val path: String get() = "gapless-probe/$name.mp4"
    val large: Boolean get() = width * height > 1920 * 1088

    companion object {
        val H264_1080P = ProbeClip("h264_1080p", MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
        val HEVC_1080P = ProbeClip("hevc_1080p", MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080)
        val HEVC_2160P = ProbeClip("hevc_2160p", MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160)
        val H264_2160P = ProbeClip("h264_2160p", MediaFormat.MIMETYPE_VIDEO_AVC, 3840, 2160)
    }
}
