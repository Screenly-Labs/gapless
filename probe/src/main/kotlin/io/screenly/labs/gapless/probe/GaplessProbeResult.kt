package io.screenly.labs.gapless.probe

import io.screenly.labs.gapless.GaplessDecoders
import io.screenly.labs.gapless.GaplessVideoConfig

/**
 * What [GaplessProbe.run] measured on this device, and the configuration it suggests from it.
 *
 * The suggestion is a starting point. The probe can't see visual faults, such as a blink at a cut,
 * or anything that only shows after hours, such as a decoder leaking memory; see
 * docs/reference/probe.md. The app decides whether to use it, and keeps it: [measured] carries
 * [GaplessProbeMeasurements.fingerprint], so a stored result can be run again after a firmware
 * update.
 */
public data class GaplessProbeResult(
    /** What the probe measured. */
    val measured: GaplessProbeMeasurements,
    /** The suggested [GaplessDecoders.maxVideoDecoders]: null for no limit. */
    val maxVideoDecoders: Int?,
    /** The suggested [GaplessDecoders.maxLargeVideoDecoders]: null for no limit. */
    val maxLargeVideoDecoders: Int?,
    /** The suggested video config. Settings the probe has no measurement for keep their defaults. */
    val videoConfig: GaplessVideoConfig,
    /** One line for each choice, and for each thing found that the app should know, in plain words. */
    val reasons: List<String>,
) {
    /** A new [GaplessDecoders] with the suggested limits, to give every player on the screen. */
    public fun newDecoders(): GaplessDecoders = GaplessDecoders(maxVideoDecoders, maxLargeVideoDecoders)

    /** The result in a few lines, for a log. */
    public fun summary(): String = buildString {
        appendLine("Gapless probe on ${measured.fingerprint}")
        appendLine("  ${measured.manufacturer}, chip ${listOfNotNull(measured.socManufacturer, measured.socModel).joinToString(" ").ifEmpty { measured.hardware }}, Android API ${measured.sdkInt}")
        for (t in measured.decoderTests) {
            append("  ${t.clip}: ")
            appendLine(
                when {
                    t.decoder == null -> "no hardware decoder declares it"
                    else -> "${t.ranAtOnce} of ${t.tried} ran at once on ${t.decoder}" +
                        (t.openMs?.let { ", $it ms to open" } ?: "") +
                        (t.stoppedBecause?.let { "; $it" } ?: "")
                },
            )
        }
        appendLine("  window ${measured.windowWidth}x${measured.windowHeight}, display up to ${measured.displayMaxWidth}x${measured.displayMaxHeight}")
        appendLine("  memory ${measured.totalMemoryMb} MB, ${measured.availableMemoryMb} MB free")
        measured.twoLargeNotTriedBecause?.let { appendLine("  two 4K decoders not tried: $it") }
        if (measured.decodersWorkAfter == false) appendLine("  a 1080p decoder no longer drew after the tests")
        appendLine("  maxVideoDecoders=$maxVideoDecoders, maxLargeVideoDecoders=$maxLargeVideoDecoders, surfaceView=${videoConfig.surfaceView}, surfaceControlLayers=${videoConfig.surfaceControlLayers}")
        reasons.forEach { appendLine("  - $it") }
    }
}

/** What [GaplessProbe.run] measured. */
public data class GaplessProbeMeasurements(
    /** `Build.FINGERPRINT`: the device and its firmware build. A result is good for this build only. */
    val fingerprint: String,
    /** `Build.MANUFACTURER`. */
    val manufacturer: String,
    /** `Build.SOC_MANUFACTURER` and `Build.SOC_MODEL`, null before Android 12 or where the device doesn't say. */
    val socManufacturer: String?,
    val socModel: String?,
    /** `Build.HARDWARE`, which names the chip on many devices that predate Android 12. */
    val hardware: String,
    /** `Build.VERSION.SDK_INT`. */
    val sdkInt: Int,
    /** How many decoders ran at once, for each test clip. */
    val decoderTests: List<GaplessDecoderTest>,
    /** The size of the app's window: what TextureView video is drawn into. */
    val windowWidth: Int,
    val windowHeight: Int,
    /** The largest mode the display has: what SurfaceView video can be shown at. */
    val displayMaxWidth: Int,
    val displayMaxHeight: Int,
    /** The device's memory, and what was free when the probe ran. */
    val totalMemoryMb: Long,
    val availableMemoryMb: Long,
    /** Whether the system calls this a low-memory device. */
    val lowRamDevice: Boolean,
    /**
     * Why two 4K decoders at once weren't tried, or null if they were (where the 4K decoder
     * declares two instances).
     */
    val twoLargeNotTriedBecause: String?,
    /**
     * Whether a 1080p decoder still opened and drew after the tests, or null with no hardware
     * H.264 decoder to check with. False means the tests left the decoders in a bad state, and the
     * device needs a reboot before it plays video.
     */
    val decodersWorkAfter: Boolean?,
    /**
     * Whether a hung web page's renderer can be killed and replaced, as the library does: it runs
     * in its own process, on Android 10 or later. Null when WebView couldn't say.
     */
    val webRendererReplaceable: Boolean?,
)

/** One clip tested with as many of its decoders running at once as allowed. */
public data class GaplessDecoderTest(
    /** The clip: codec and size, such as `h264_1080p`. */
    val clip: String,
    val width: Int,
    val height: Int,
    /** The hardware decoder that declares it can play the clip, or null for none. */
    val decoder: String?,
    /** How many instances the decoder declares it supports, if it says. */
    val declaredInstances: Int?,
    /** How many were tried: the most the probe would open of this clip. */
    val tried: Int,
    /** How many ran at once, each drawing at least two thirds of the clip's frames. */
    val ranAtOnce: Int,
    /** The median time to open one, in milliseconds. */
    val openMs: Long?,
    /** Why the test stopped short of [tried], or null if it didn't. */
    val stoppedBecause: String?,
)
