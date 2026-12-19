package io.screenly.labs.gapless.probe.internal

import android.content.res.AssetManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import io.screenly.labs.gapless.probe.GaplessDecoderTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The first hardware decoder that declares it can play [clip], as a player would pick it. A
 * software decoder isn't counted: how many of those run at once says nothing about the hardware.
 */
internal fun hardwareDecoderFor(clip: ProbeClip): MediaCodecInfo? =
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
        !info.isEncoder && isHardware(info) && info.supportedTypes.any { it.equals(clip.mime, ignoreCase = true) } &&
            runCatching {
                info.getCapabilitiesForType(clip.mime).videoCapabilities?.areSizeAndRateSupported(clip.width, clip.height, 30.0) == true
            }.getOrDefault(false)
    }

private fun isHardware(info: MediaCodecInfo): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        info.isHardwareAccelerated && !info.isSoftwareOnly
    } else {
        val name = info.name.lowercase()
        !name.startsWith("omx.google.") && !name.startsWith("c2.android.") && !name.contains(".sw.")
    }

/**
 * Opens decoders for [clip] one at a time, up to [limit], each playing the clip in a loop. After
 * each one opens, every decoder open must keep drawing at least [MIN_SHARE] of the clip's frames
 * over [WINDOW_MS]. A step that fails is tried once more, with the new decoder opened again, since
 * a decoder can be slow to start once: a result the app keeps shouldn't rest on a one-off. Stops
 * at the second failure of a step, and closes every decoder before returning.
 */
internal suspend fun testAtOnce(assets: AssetManager, clip: ProbeClip, limit: Int): GaplessDecoderTest {
    val info = hardwareDecoderFor(clip)
        ?: return GaplessDecoderTest(clip.name, clip.width, clip.height, null, null, 0, 0, null, null)
    val declared = runCatching { info.getCapabilitiesForType(clip.mime).maxSupportedInstances }.getOrNull()?.takeIf { it > 0 }
    // Never more than the decoder declares: past that some fail in ways that last until a reboot.
    val tried = minOf(limit, declared ?: limit)
    val open = mutableListOf<LoopingDecoder>()
    val openTimes = mutableListOf<Long>()
    var ran = 0
    var stopped: String? = null
    try {
        for (n in 1..tried) {
            var failure = addOne(assets, clip, info.name, open, openTimes)
            if (failure != null) {
                withContext(Dispatchers.IO) { open.removeAt(open.lastIndex).close() }
                delay(RETRY_PAUSE_MS)
                failure = addOne(assets, clip, info.name, open, openTimes)
            }
            if (failure != null) {
                stopped = failure
                break
            }
            ran = n
        }
    } finally {
        withContext(Dispatchers.IO) { open.forEach { it.close() } }
    }
    return GaplessDecoderTest(
        clip = clip.name,
        width = clip.width,
        height = clip.height,
        decoder = info.name,
        declaredInstances = declared,
        tried = tried,
        ranAtOnce = ran,
        openMs = openTimes.sorted().getOrNull(openTimes.size / 2),
        stoppedBecause = stopped,
    )
}

/**
 * Opens one more decoder into [open], and checks that it and every one before it keep drawing.
 * Returns why not, or null if they do. The new decoder is in [open] either way.
 */
private suspend fun addOne(
    assets: AssetManager,
    clip: ProbeClip,
    codecName: String,
    open: MutableList<LoopingDecoder>,
    openTimes: MutableList<Long>,
): String? {
    val n = open.size + 1
    val decoder = LoopingDecoder(assets, clip, codecName)
    open += decoder
    val opened = withContext(Dispatchers.IO) { runCatching { decoder.start() } }
    if (opened.isFailure) return "decoder $n wouldn't open: ${opened.exceptionOrNull()?.message ?: "no reason given"}"
    openTimes += decoder.openMs
    if (!awaitFirstFrames(decoder)) {
        return decoder.error?.let { "decoder $n failed: $it" } ?: "decoder $n opened but drew nothing"
    }
    val before = open.map { it.frames.get() }
    delay(WINDOW_MS)
    val failed = open.indexOfFirst { it.error != null }
    if (failed >= 0) return "with $n open, decoder ${failed + 1} failed: ${open[failed].error}"
    val rates = open.mapIndexed { i, d -> (d.frames.get() - before[i]) * 1000.0 / WINDOW_MS }
    val slow = rates.indexOfFirst { it < CLIP_FPS * MIN_SHARE }
    if (slow >= 0) return "with $n open, decoder ${slow + 1} drew %.0f frames a second of %d".format(rates[slow], CLIP_FPS)
    return null
}

/** Whether [decoder] draws its first few frames within [FIRST_FRAMES_TIMEOUT_MS]. */
private suspend fun awaitFirstFrames(decoder: LoopingDecoder): Boolean {
    val until = System.currentTimeMillis() + FIRST_FRAMES_TIMEOUT_MS
    while (System.currentTimeMillis() < until) {
        if (decoder.error != null) return false
        if (decoder.frames.get() >= FIRST_FRAMES) return true
        delay(50)
    }
    return false
}

private const val CLIP_FPS = 30
private const val MIN_SHARE = 2.0 / 3
private const val WINDOW_MS = 1_500L
private const val FIRST_FRAMES = 5
private const val FIRST_FRAMES_TIMEOUT_MS = 3_000L
private const val RETRY_PAUSE_MS = 500L
