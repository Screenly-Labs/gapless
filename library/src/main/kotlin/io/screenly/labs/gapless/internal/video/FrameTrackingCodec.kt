package io.screenly.labs.gapless.internal.video

import android.media.MediaCodec
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter

/**
 * Makes codec adapters that report when each frame they release reaches the screen, as
 * (release time, time shown), from the codec's frame-rendered reports. Some devices don't send
 * them, and others send them in batches.
 */
@OptIn(UnstableApi::class)
internal class FrameTrackingCodecFactory(
    private val factory: MediaCodecAdapter.Factory,
    private val onShown: (releaseTimeNs: Long, shownNs: Long) -> Unit,
) : MediaCodecAdapter.Factory {
    override fun createAdapter(configuration: MediaCodecAdapter.Configuration): MediaCodecAdapter {
        val codec = factory.createAdapter(configuration)
        // Audio codecs render nothing.
        return if (configuration.surface == null) codec else FrameTrackingCodec(codec, onShown)
    }
}

@OptIn(UnstableApi::class)
private class FrameTrackingCodec(
    private val codec: MediaCodecAdapter,
    private val onShown: (releaseTimeNs: Long, shownNs: Long) -> Unit,
) : MediaCodecAdapter by codec {
    /** The presentation time of each output buffer dequeued and not yet released, by index. */
    private val ptsOf = HashMap<Int, Long>()

    /** When each frame released to be shown was to be shown, by presentation time. */
    private val releasedAt = object : LinkedHashMap<Long, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Long>?) = size > MAX_PENDING
    }

    /** Set by the player in tunneled playback, which this passes reports on to. */
    private var playerListener: Pair<MediaCodecAdapter.OnFrameRenderedListener, Handler>? = null

    init {
        codec.setOnFrameRenderedListener(::onRendered, Handler(Looper.getMainLooper()))
    }

    private fun onRendered(adapter: MediaCodecAdapter, presentationTimeUs: Long, nanoTime: Long) {
        val release = synchronized(releasedAt) { releasedAt.remove(presentationTimeUs) }
        if (release != null) onShown(release, nanoTime)
        playerListener?.let { (listener, handler) -> handler.post { listener.onFrameRendered(this, presentationTimeUs, nanoTime) } }
    }

    override fun setOnFrameRenderedListener(listener: MediaCodecAdapter.OnFrameRenderedListener, handler: Handler) {
        playerListener = listener to handler
    }

    override fun registerOnBufferAvailableListener(listener: MediaCodecAdapter.OnBufferAvailableListener): Boolean =
        codec.registerOnBufferAvailableListener(listener)

    override fun dequeueOutputBufferIndex(bufferInfo: MediaCodec.BufferInfo): Int {
        val index = codec.dequeueOutputBufferIndex(bufferInfo)
        if (index >= 0) ptsOf[index] = bufferInfo.presentationTimeUs
        return index
    }

    override fun releaseOutputBuffer(index: Int, renderTimeStampNs: Long) {
        ptsOf.remove(index)?.let { pts -> synchronized(releasedAt) { releasedAt[pts] = renderTimeStampNs } }
        codec.releaseOutputBuffer(index, renderTimeStampNs)
    }

    override fun releaseOutputBuffer(index: Int, render: Boolean) {
        val pts = ptsOf.remove(index)
        if (render && pts != null) synchronized(releasedAt) { releasedAt[pts] = System.nanoTime() }
        codec.releaseOutputBuffer(index, render)
    }

    override fun flush() {
        ptsOf.clear()
        codec.flush()
    }

    override fun setParameters(params: Bundle) = codec.setParameters(params)

    private companion object {
        const val MAX_PENDING = 240
    }
}
