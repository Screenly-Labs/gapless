package io.screenly.labs.gapless.probe.internal

import io.screenly.labs.gapless.probe.GaplessDecoderTest
import io.screenly.labs.gapless.probe.GaplessProbeMeasurements
import io.screenly.labs.gapless.probe.GaplessProbeOptions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SuggestTest {

    private fun test(clip: String, width: Int, height: Int, tried: Int, ran: Int, decoder: String? = "c2.hw.$clip", openMs: Long = 120) =
        GaplessDecoderTest(clip, width, height, decoder, null, tried, ran, openMs, if (ran < tried) "decoder ${ran + 1} drew nothing" else null)

    private fun device(
        h264: Int,
        hevc: Int = h264,
        tried: Int = 4,
        large: Int? = 1,
        largeTried: Int = 1,
        window: Pair<Int, Int> = 1920 to 1080,
        display: Pair<Int, Int> = 1920 to 1080,
        memoryMb: Long = 2_048,
        replaceable: Boolean? = true,
        openMs: Long = 120,
        twoLargeNotTried: String? = null,
        workAfter: Boolean? = true,
        manufacturer: String = "Test",
        socManufacturer: String? = null,
        socModel: String? = null,
        hardware: String = "test",
        sdkInt: Int = 30,
    ) = GaplessProbeMeasurements(
        fingerprint = "test",
        manufacturer = manufacturer,
        socManufacturer = socManufacturer,
        socModel = socModel,
        hardware = hardware,
        sdkInt = sdkInt,
        decoderTests = listOfNotNull(
            test("h264_1080p", 1920, 1080, tried, h264, openMs = openMs),
            test("hevc_1080p", 1920, 1080, tried, hevc, openMs = openMs),
            if (large == null) test("hevc_2160p", 3840, 2160, 0, 0, decoder = null) else test("hevc_2160p", 3840, 2160, largeTried, large),
        ),
        windowWidth = window.first,
        windowHeight = window.second,
        displayMaxWidth = display.first,
        displayMaxHeight = display.second,
        totalMemoryMb = memoryMb,
        availableMemoryMb = memoryMb / 2,
        lowRamDevice = false,
        twoLargeNotTriedBecause = twoLargeNotTried,
        decodersWorkAfter = workAfter,
        webRendererReplaceable = replaceable,
    )

    private val defaults = GaplessProbeOptions()

    @Test
    fun `four or more decoders at once need no limit`() {
        val s = suggest(device(h264 = 4), defaults)
        assertNull(s.maxVideoDecoders)
        assertTrue(s.reasons.first().startsWith("4 or more"), s.reasons.first())
    }

    @Test
    fun `two decoders at once become the limit, for players to share`() {
        assertEquals(2, suggest(device(h264 = 2), defaults).maxVideoDecoders)
    }

    @Test
    fun `the codec with fewest decoders sets the limit, since playlists mix codecs`() {
        assertEquals(2, suggest(device(h264 = 4, hevc = 2), defaults).maxVideoDecoders)
    }

    @Test
    fun `one decoder at a time means hard cuts, and reuseDecoder is mentioned`() {
        val s = suggest(device(h264 = 1), defaults)
        assertEquals(1, s.maxVideoDecoders)
        assertTrue(s.reasons.any { "reuseDecoder" in it })
    }

    @Test
    fun `4K stays at one decoder unless two were tried and ran`() {
        assertEquals(1, suggest(device(h264 = 4, large = 1, largeTried = 2), defaults).maxLargeVideoDecoders)
        val two = suggest(device(h264 = 4, large = 2, largeTried = 2), defaults)
        assertEquals(2, two.maxLargeVideoDecoders)
        assertTrue(two.reasons.any { "soak" in it }, "a short test isn't proof")
    }

    @Test
    fun `the 4K codec with fewer decoders sets the limit, and the note names both`() {
        val m = device(h264 = 4, large = 2, largeTried = 2).let {
            it.copy(decoderTests = it.decoderTests + test("h264_2160p", 3840, 2160, 2, 1))
        }
        val s = suggest(m, defaults)
        assertEquals(1, s.maxLargeVideoDecoders)
        assertTrue(s.reasons.any { "for HEVC but not for H.264" in it }, s.reasons.toString())
    }

    @Test
    fun `a 4K codec that doesn't draw doesn't stop another one counting`() {
        val m = device(h264 = 4, large = 1).let {
            it.copy(decoderTests = it.decoderTests + test("h264_2160p", 3840, 2160, 1, 0))
        }
        val s = suggest(m.copy(windowWidth = 1920, displayMaxWidth = 3840, displayMaxHeight = 2160), GaplessProbeOptions(plays4K = true))
        assertEquals(1, s.maxLargeVideoDecoders)
        assertTrue(s.surfaceView, "HEVC still plays 4K")
    }

    @Test
    fun `why two 4K decoders weren't tried is said`() {
        val low = suggest(device(h264 = 4, large = 1, twoLargeNotTried = "only 300 MB free, under 500 MB"), defaults)
        assertTrue(low.reasons.any { "only 300 MB free" in it })
        val declaresOne = suggest(device(h264 = 4, large = 1, largeTried = 1), defaults)
        assertTrue(declaresOne.reasons.any { "declares only one" in it })
    }

    @Test
    fun `decoders that stop working after the test mean a reboot, and one 4K decoder`() {
        val s = suggest(device(h264 = 4, large = 2, largeTried = 2, workAfter = false), defaults)
        assertEquals(1, s.maxLargeVideoDecoders)
        assertTrue(s.reasons.first().startsWith("After the tests"), s.reasons.first())
        assertTrue("Reboot" in s.reasons.first())
    }

    @Test
    fun `no 4K decoder says to encode for 1080p`() {
        val s = suggest(device(h264 = 2, large = null), defaults)
        assertEquals(1, s.maxLargeVideoDecoders)
        assertTrue(s.reasons.any { "Encode for 1080p" in it })
    }

    @Test
    fun `4K content on a 1080p window over a 4K display needs SurfaceView`() {
        val m = device(h264 = 4, window = 1920 to 1080, display = 3840 to 2160)
        assertTrue(suggest(m, GaplessProbeOptions(plays4K = true)).surfaceView)
        assertTrue(suggest(m, GaplessProbeOptions(plays4K = true)).reasons.any { "only SurfaceView shows 4K" in it })
        assertFalse(suggest(m, defaults).surfaceView, "not without 4K content")
    }

    @Test
    fun `SurfaceView isn't suggested where 4K can't play anyway`() {
        val m = device(h264 = 2, large = null, window = 1920 to 1080, display = 3840 to 2160)
        assertFalse(suggest(m, GaplessProbeOptions(plays4K = true)).surfaceView)
    }

    @Test
    fun `4K content goes on SurfaceView whatever the window, for memory and frames`() {
        for (window in listOf(3840 to 2160, 1920 to 1080)) {
            val s = suggest(device(h264 = 4, window = window, display = window), GaplessProbeOptions(plays4K = true))
            assertTrue(s.surfaceView, "window $window")
            assertTrue(s.reasons.any { "through the GPU" in it })
            assertFalse(s.reasons.any { "only SurfaceView shows 4K" in it }, "the window is the display's size")
        }
    }

    @Test
    fun `a window under 1080p on a 1080p display is mentioned, without switching to SurfaceView`() {
        val s = suggest(device(h264 = 2, large = null, window = 1280 to 720), defaults)
        assertFalse(s.surfaceView)
        assertTrue(s.reasons.any { "drawn at 1280x720" in it })
        assertFalse(suggest(device(h264 = 2), defaults).reasons.any { "drawn at" in it })
    }

    private val fireOn4KTv = { sdk: Int ->
        device(h264 = 4, window = 1920 to 1080, display = 3840 to 2160, manufacturer = "Amazon", hardware = "mt8696", sdkInt = sdk)
    }

    @Test
    fun `an Amazon stick with a MediaTek chip gets surfaceControlLayers with SurfaceView`() {
        val s = suggest(fireOn4KTv(30), GaplessProbeOptions(plays4K = true))
        assertTrue(s.surfaceView)
        assertTrue(s.surfaceControlLayers)
        assertTrue(s.reasons.any { "surfaceControlLayers = true" in it })
    }

    @Test
    fun `surfaceControlLayers only comes with SurfaceView, and needs Android 10`() {
        assertFalse(suggest(fireOn4KTv(30), defaults).surfaceControlLayers, "no 4K content, no SurfaceView")
        assertFalse(suggest(fireOn4KTv(28), GaplessProbeOptions(plays4K = true)).surfaceControlLayers)
        val amlogic = fireOn4KTv(30).copy(hardware = "amlogic")
        assertFalse(suggest(amlogic, GaplessProbeOptions(plays4K = true)).surfaceControlLayers, "only MediaTek leaked")
        val otherMediatek = fireOn4KTv(30).copy(manufacturer = "Other")
        assertFalse(suggest(otherMediatek, GaplessProbeOptions(plays4K = true)).surfaceControlLayers)
    }

    @Test
    fun `a TCL TV with a MediaTek T56 is told to leave surfaceControlLayers off`() {
        val byModel = suggest(device(h264 = 2, large = null, manufacturer = "TCL", socManufacturer = "Mediatek", socModel = "t56", sdkInt = 34), defaults)
        assertFalse(byModel.surfaceControlLayers)
        assertTrue(byModel.reasons.any { "Leave surfaceControlLayers off" in it })
        assertTrue(suggest(device(h264 = 2, manufacturer = "TCL", hardware = "mt5867"), defaults).reasons.any { "Leave surfaceControlLayers off" in it })
    }

    @Test
    fun `the T56 note needs both TCL and the T56, the only combination tried`() {
        val otherT56 = device(h264 = 2, manufacturer = "Other", socManufacturer = "Mediatek", socModel = "t56", sdkInt = 34)
        assertFalse(suggest(otherT56, defaults).reasons.any { "surfaceControlLayers" in it })
        val tclOtherChip = device(h264 = 2, manufacturer = "TCL", socManufacturer = "Realtek", socModel = "rtd2851", sdkInt = 34)
        assertFalse(suggest(tclOtherChip, defaults).reasons.any { "surfaceControlLayers" in it })
    }

    @Test
    fun `slow decoders, little memory and an unreplaceable renderer are each mentioned`() {
        val s = suggest(device(h264 = 2, memoryMb = 1_024, replaceable = false, openMs = 450), defaults)
        assertTrue(s.reasons.any { "450 ms to open" in it })
        assertTrue(s.reasons.any { "1024 MB of memory" in it })
        val lowRam = suggest(device(h264 = 2, memoryMb = 2_048).copy(lowRamDevice = true), defaults)
        assertTrue(lowRam.reasons.any { "low-RAM device" in it && "280 MB" in it }, lowRam.reasons.toString())
        assertTrue(s.reasons.any { "restarting the app" in it })
    }

    @Test
    fun `no hardware decoder at all leaves the limits alone and says so`() {
        val m = device(h264 = 0).copy(decoderTests = emptyList())
        val s = suggest(m, defaults)
        assertNull(s.maxVideoDecoders)
        assertTrue(s.reasons.first().startsWith("No hardware decoder"))
    }
}
