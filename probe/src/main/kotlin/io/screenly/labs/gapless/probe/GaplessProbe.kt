package io.screenly.labs.gapless.probe

import android.app.ActivityManager
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.screenly.labs.gapless.GaplessVideoConfig
import io.screenly.labs.gapless.probe.internal.ProbeClip
import io.screenly.labs.gapless.probe.internal.suggest
import io.screenly.labs.gapless.probe.internal.testAtOnce
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the app plays, and how far the probe may go. */
public data class GaplessProbeOptions(
    /** Whether the content includes video above 1080p. It decides whether SurfaceView is suggested. */
    val plays4K: Boolean = false,
    /**
     * Whether to try two 4K decoders at once. They're tried only if the 4K decoder declares two
     * instances and [minFreeMemoryForTwoLargeMb] is free, and afterwards the probe checks that a
     * 1080p decoder still opens and draws; see [GaplessProbeMeasurements.decodersWorkAfter].
     */
    val tryTwoLargeDecoders: Boolean = true,
    /** The free memory, in MB, below which two 4K decoders aren't tried. */
    val minFreeMemoryForTwoLargeMb: Long = 500,
    /**
     * The most 1080p decoders to try at once. Four is enough for two players of video, each
     * with a clip on screen and the next staged.
     */
    val maxDecodersToTry: Int = 4,
)

/**
 * Measures what this device's video decoders, display and memory manage, and suggests a
 * configuration for [io.screenly.labs.gapless.GaplessPlayer] from it.
 *
 * It decodes short test clips into surfaces nobody sees, so nothing shows on screen, but it uses
 * the decoders a player would: run it while nothing plays, such as at first start. It takes up to
 * about half a minute. Keep the result, keyed by [GaplessProbeMeasurements.fingerprint], rather
 * than running it at every start.
 */
public object GaplessProbe {

    /** Runs the probe. Call it from any coroutine; the work happens off the main thread. */
    public suspend fun run(context: Context, options: GaplessProbeOptions = GaplessProbeOptions()): GaplessProbeResult {
        val app = context.applicationContext
        val activities = app.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also { activities.getMemoryInfo(it) }
        val freeMb = memory.availMem / MB
        val twoLargeNotTried = when {
            !options.tryTwoLargeDecoders -> "tryTwoLargeDecoders is off"
            // Android TV's memory guide budgets a low-RAM device for one video stream.
            activities.isLowRamDevice -> "the device calls itself low on memory (isLowRamDevice)"
            freeMb < options.minFreeMemoryForTwoLargeMb -> "only $freeMb MB free, under ${options.minFreeMemoryForTwoLargeMb} MB"
            else -> null
        }
        var workAfter: Boolean? = null
        val tests = withContext(Dispatchers.Default) {
            buildList {
                for (clip in listOf(ProbeClip.H264_1080P, ProbeClip.HEVC_1080P)) {
                    add(testAtOnce(app.assets, clip, options.maxDecodersToTry))
                }
                // testAtOnce also stops at what the decoder declares, so a decoder that declares
                // one instance gets one.
                val largeLimit = if (twoLargeNotTried == null) 2 else 1
                for (clip in listOf(ProbeClip.HEVC_2160P, ProbeClip.H264_2160P)) {
                    add(testAtOnce(app.assets, clip, largeLimit))
                }
                // Whether the decoders still work after the test, two 4K ones included: a decoder
                // pushed too far can leave the device unable to open another until a reboot.
                val after = testAtOnce(app.assets, ProbeClip.H264_1080P, 1)
                if (after.decoder != null) workAfter = after.ranAtOnce >= 1
            }
        }
        val (window, display) = displaySizes(app)
        val measured = GaplessProbeMeasurements(
            fingerprint = Build.FINGERPRINT,
            manufacturer = Build.MANUFACTURER,
            socManufacturer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MANUFACTURER.takeUnless { it.isBlank() || it == Build.UNKNOWN } else null,
            socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.takeUnless { it.isBlank() || it == Build.UNKNOWN } else null,
            hardware = Build.HARDWARE,
            sdkInt = Build.VERSION.SDK_INT,
            decoderTests = tests,
            windowWidth = window.x,
            windowHeight = window.y,
            displayMaxWidth = display.x,
            displayMaxHeight = display.y,
            totalMemoryMb = memory.totalMem / MB,
            availableMemoryMb = freeMb,
            lowRamDevice = activities.isLowRamDevice,
            twoLargeNotTriedBecause = twoLargeNotTried,
            decodersWorkAfter = workAfter,
            webRendererReplaceable = withContext(Dispatchers.Main) { webRendererReplaceable() },
        )
        val s = suggest(measured, options)
        return GaplessProbeResult(
            measured = measured,
            maxVideoDecoders = s.maxVideoDecoders,
            maxLargeVideoDecoders = s.maxLargeVideoDecoders,
            videoConfig = GaplessVideoConfig(surfaceView = s.surfaceView, surfaceControlLayers = s.surfaceControlLayers),
            reasons = s.reasons,
        )
    }

    /**
     * The app's window as the display reports it to apps, and the largest mode the display has.
     * On many TVs the first is 1080p while the panel is 4K.
     */
    @Suppress("DEPRECATION")
    private fun displaySizes(context: Context): Pair<Point, Point> {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val window = Point().also { display.getRealSize(it) }
        val largest = display.supportedModes.maxByOrNull { it.physicalWidth.toLong() * it.physicalHeight }
        val max = largest?.let { Point(it.physicalWidth, it.physicalHeight) } ?: Point(window)
        // Sizes are given landscape; a display in portrait reports its window turned.
        return Point(maxOf(window.x, window.y), minOf(window.x, window.y)) to Point(maxOf(max.x, max.y), minOf(max.x, max.y))
    }

    private fun webRendererReplaceable(): Boolean? = runCatching {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@runCatching false
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROCESS)) return@runCatching null
        WebViewCompat.isMultiProcessEnabled()
    }.getOrNull()

    private const val MB = 1024L * 1024
}
