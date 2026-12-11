package io.screenly.labs.gapless.internal.video

import android.os.Handler
import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer
import io.mockk.every
import io.mockk.mockk
import io.screenly.labs.gapless.internal.PlaybackItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartWatchTest {
    private val clip = PlaybackItem.Video(uri = "https://example.com/a.mp4", mimeType = "video/mp4")
    private val player = mockk<ExoPlayer>(relaxed = true).apply { every { currentPosition } returns 0L }
    private val slots = object : VideoSlots {
        override val released = false
        override val currentSlot = 0
        override fun player(slot: Int) = player
        override fun item(slot: Int) = if (slot == 0) clip else null
        override fun generation(slot: Int) = 0L
        override fun isDeferred(slot: Int) = false
    }

    // The frames-shown wait, held until the test lets it finish.
    private var waiting: (() -> Unit)? = null
    private val started = mutableListOf<UUID>()
    private val watch = StartWatch(
        slots,
        Handler(Looper.getMainLooper()),
        afterFramesShown = { _, then -> waiting = then },
    ) { id, _ -> started += id }

    @Test
    fun `a start to report once frames are shown waits for them`() {
        watch.expect(0, clip.playbackId, afterReady = false, afterShown = true)
        watch.onFrame(0)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("not before its frames are on the view", started.isEmpty())

        waiting!!.invoke()
        assertEquals(listOf(clip.playbackId), started)
    }

    @Test
    fun `a start that isn't waiting on frames is reported at the first frame`() {
        watch.expect(0, clip.playbackId, afterReady = false)
        watch.onFrame(0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(clip.playbackId), started)
        assertEquals(null, waiting)
    }

    @Test
    fun `a clip replaced while its frames are awaited is not reported`() {
        watch.expect(0, clip.playbackId, afterReady = false, afterShown = true)
        watch.onFrame(0)
        shadowOf(Looper.getMainLooper()).idle()
        watch.reset()

        waiting!!.invoke()
        assertTrue(started.isEmpty())
    }
}
