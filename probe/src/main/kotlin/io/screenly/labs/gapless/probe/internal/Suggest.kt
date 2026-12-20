package io.screenly.labs.gapless.probe.internal

import io.screenly.labs.gapless.probe.GaplessProbeMeasurements
import io.screenly.labs.gapless.probe.GaplessProbeOptions

/** The probe's suggestion, before it becomes a [io.screenly.labs.gapless.probe.GaplessProbeResult]. */
internal data class Suggestion(
    val maxVideoDecoders: Int?,
    val maxLargeVideoDecoders: Int?,
    val surfaceView: Boolean,
    val surfaceControlLayers: Boolean,
    val reasons: List<String>,
)

/**
 * Turns what the probe measured into settings, following docs/signage/configuration.md. Every
 * choice and every finding the app should know comes with a line in [Suggestion.reasons].
 */
internal fun suggest(m: GaplessProbeMeasurements, options: GaplessProbeOptions): Suggestion {
    val reasons = mutableListOf<String>()
    if (m.decodersWorkAfter == false) {
        reasons += "After the tests a 1080p decoder no longer drew: they left the decoders in a bad state. " +
            "Reboot the device before it plays video, then run the probe again with tryTwoLargeDecoders = false."
    }
    val fullHd = m.decoderTests.filter { it.width * it.height <= 1920 * 1088 && it.decoder != null }
    val large = m.decoderTests.filter { it.width * it.height > 1920 * 1088 && it.decoder != null }

    // How many 1080p decoders run at once, for the codecs the device has hardware for: the
    // fewest of them, since a playlist can mix codecs.
    val atOnce = fullHd.minOfOrNull { it.ranAtOnce }
    val maxVideoDecoders = when {
        atOnce == null -> {
            reasons += "No hardware decoder declares 1080p H.264 or HEVC, so video will play on software decoders, if at all."
            null
        }
        atOnce == 0 -> {
            reasons += "Not even one 1080p decoder drew frames in the test; video may not play here."
            null
        }
        atOnce == 1 -> {
            reasons += "Only one 1080p decoder ran at a time, so cuts between videos are hard cuts (maxVideoDecoders = 1). " +
                "With clips encoded alike, reuseDecoder = true makes them clean."
            1
        }
        atOnce < SEAMLESS_TWO_PLAYERS -> {
            reasons += "$atOnce 1080p decoders ran at once: seamless cuts for one player of video. " +
                "Give every player the same GaplessDecoders so that two players of video share them."
            atOnce
        }
        else -> {
            val upTo = if (fullHd.all { it.stoppedBecause == null }) "$atOnce or more" else "$atOnce"
            reasons += "$upTo 1080p decoders ran at once: seamless cuts, two players of video included, so no limit."
            null
        }
    }

    // Whether any codec plays 4K, and how many 4K decoders the weakest one runs at once: like
    // the 1080p limit, the 4K limit has to hold for every codec a playlist might mix.
    val playsLarge = large.any { it.ranAtOnce > 0 }
    val largeAtOnce = large.filter { it.ranAtOnce > 0 }.minOfOrNull { it.ranAtOnce } ?: large.maxOfOrNull { it.ranAtOnce }
    val maxLargeVideoDecoders = when {
        m.decodersWorkAfter == false && largeAtOnce != null && largeAtOnce > 0 -> 1
        largeAtOnce == null || largeAtOnce == 0 -> {
            reasons += if (large.isEmpty()) {
                "No hardware decoder declares 4K: clips above 1080p will be refused. Encode for 1080p."
            } else {
                "A 4K decoder opened but didn't draw in the test. Encode for 1080p."
            }
            1
        }
        largeAtOnce >= 2 -> {
            reasons += "Two 4K decoders ran at once for a few seconds, so cuts between 4K clips can be seamless " +
                "(maxLargeVideoDecoders = 2). On some devices two 4K decoders run out of video memory only after " +
                "several cuts: soak this before shipping it."
            2
        }
        else -> {
            val whyNot = m.twoLargeNotTriedBecause
            val one = large.firstOrNull { it.ranAtOnce == 1 }
            reasons += when {
                whyNot != null -> "One 4K decoder ran. Two weren't tried ($whyNot), so cuts between 4K clips stay hard cuts."
                large.any { it.ranAtOnce >= 2 } -> {
                    val two = large.filter { it.ranAtOnce >= 2 }.joinToString { codecOf(it.clip) }
                    val notTwo = large.filter { it.ranAtOnce == 1 }.joinToString { codecOf(it.clip) }
                    "Two 4K decoders ran at once for $two but not for $notTwo, so cuts between 4K clips are hard " +
                        "cuts. Content only in $two could use maxLargeVideoDecoders = 2, after a soak."
                }
                one != null && one.tried < 2 -> "One 4K decoder ran, and the decoder declares only one at a time: cuts between 4K clips are hard cuts."
                else -> "One 4K decoder ran, and two didn't: cuts between 4K clips are hard cuts."
            }
            1
        }
    }

    val windowSmaller = m.windowWidth.toLong() * m.windowHeight < m.displayMaxWidth.toLong() * m.displayMaxHeight
    // 4K always goes on SurfaceView: on TextureView every frame also passes through the GPU
    // into the window, which costs memory and frames whatever the window's size.
    val surfaceView = options.plays4K && playsLarge
    if (surfaceView) {
        reasons += "surfaceView = true for 4K content: on TextureView every 4K frame is also drawn through the GPU into " +
            "the app's window, which costs memory and frames. A stick with 1.7 GB ran out of memory with 10-bit HEVC 4K " +
            "on TextureView and played it cleanly on SurfaceView; a TV with 4.6 GB played it cleanly on both. " +
            "SurfaceView doesn't rotate, so a rotated player stays on TextureView."
        if (windowSmaller) {
            reasons += "The app's window is ${m.windowWidth}x${m.windowHeight} and the display goes up to " +
                "${m.displayMaxWidth}x${m.displayMaxHeight}, so only SurfaceView shows 4K at 4K here. " +
                "Watch a few cuts: on some TVs SurfaceView blinks."
        }
    } else if (options.plays4K && windowSmaller) {
        reasons += "The app's window is smaller than the display, but this device can't play 4K, so SurfaceView gains nothing."
    }

    // TextureView video is drawn into the window, so a window under 1080p shows 1080p video
    // smaller than the panel could.
    val windowUnderFullHd = m.windowWidth < 1920 && m.displayMaxWidth >= 1920
    if (windowUnderFullHd && !surfaceView) {
        reasons += "The app's window is ${m.windowWidth}x${m.windowHeight} on a display that goes up to " +
            "${m.displayMaxWidth}x${m.displayMaxHeight}, so 1080p video on TextureView is drawn at " +
            "${m.windowWidth}x${m.windowHeight}. SurfaceView shows it at full size, with later cuts."
    }

    val slowOpen = fullHd.mapNotNull { it.openMs }.maxOrNull()
    if (slowOpen != null && slowOpen >= SLOW_OPEN_MS && atOnce != null && atOnce >= 1) {
        reasons += "A decoder took $slowOpen ms to open. With clips encoded alike, reuseDecoder = true saves that at every cut."
    }

    if (m.lowRamDevice) {
        reasons += "Android calls this a low-RAM device (${m.totalMemoryMb} MB). Android TV's memory guide gives an app " +
            "about 280 MB in all there, for one video stream; seamless cuts keep two decoders open, and two players " +
            "four. Keep pages and images light, leave two players of pages out, and soak the config you ship."
    } else if (m.totalMemoryMb < LOW_MEMORY_MB) {
        reasons += "This device has ${m.totalMemoryMb} MB of memory: keep pages light, and leave 4K and two players of pages out."
    }

    // The two settings the probe can't measure, since neither leaves a trace offscreen: what
    // was found on the devices tested, matched on both the maker and the chip, since either
    // could be the cause and only that combination was tried.
    val surfaceControlLayers = surfaceView && amazonMediatek(m) && m.sdkInt >= ANDROID_10
    if (surfaceControlLayers) {
        reasons += "surfaceControlLayers = true: on an Amazon stick with a MediaTek chip, plain SurfaceView lost 1 to 2 MB " +
            "of video memory per clip until a reboot, and this option stopped it. Found on one model, so soak it on yours."
    }
    if (tclT56(m)) {
        reasons += "Leave surfaceControlLayers off: on a TCL TV with a MediaTek T56 the screen blinked black at every other cut with it."
    }

    if (m.webRendererReplaceable == false) {
        reasons += "WebView runs pages in the app's process here, so a page that hangs can't be recovered from " +
            "without restarting the app."
    }

    return Suggestion(maxVideoDecoders, maxLargeVideoDecoders, surfaceView, surfaceControlLayers, reasons)
}

private fun amazonMediatek(m: GaplessProbeMeasurements): Boolean =
    m.manufacturer.equals("Amazon", ignoreCase = true) &&
        (m.socManufacturer?.contains("mediatek", ignoreCase = true) == true || m.hardware.lowercase().startsWith("mt"))

private fun tclT56(m: GaplessProbeMeasurements): Boolean =
    m.manufacturer.equals("TCL", ignoreCase = true) &&
        (m.socModel.equals("t56", ignoreCase = true) || m.hardware.equals("mt5867", ignoreCase = true))

private const val ANDROID_10 = 29

/** The codec a test clip is in, for messages: "HEVC" for "hevc_2160p". */
private fun codecOf(clip: String): String = clip.substringBefore('_').uppercase().replace("H264", "H.264")

/** Two players of video need two decoders each for seamless cuts. */
private const val SEAMLESS_TWO_PLAYERS = 4

/** A decoder this slow to open makes a hard cut freeze noticeably. */
private const val SLOW_OPEN_MS = 300L

/** Below this, heavy pages and 4K run a device out of memory. */
private const val LOW_MEMORY_MB = 1_536L
