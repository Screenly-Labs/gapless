package io.screenly.labs.gapless.internal.input

import android.media.tv.TvInputManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.screenly.labs.gapless.internal.PlaybackItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InputStateMachineTest {
    private val shown = mutableListOf<UUID>()
    private val errors = mutableListOf<String>()
    private var problem: String? = null
    private val machine = InputStateMachine(ApplicationProvider.getApplicationContext()) { problem }.also {
        it.onShown = { id -> shown += id }
        it.onError = { message -> errors += message }
    }

    private fun hdmi(id: String = "hdmi2") = PlaybackItem.Input(inputId = id)

    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test
    fun `started only once the input's picture arrives`() {
        val item = hdmi()
        machine.play(item)
        idle()
        assertTrue(shown.isEmpty())
        assertEquals("hdmi2", machine.renderState?.inputId)

        machine.onVideoAvailable(item.playbackId)
        machine.onVideoAvailable(item.playbackId)
        assertEquals(listOf(item.playbackId), shown)
    }

    @Test
    fun `a picture for an input no longer shown is ignored`() {
        val first = hdmi()
        machine.play(first)
        machine.play(hdmi("hdmi1"))
        machine.onVideoAvailable(first.playbackId)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun `an input with no picture in 10 seconds is reported`() {
        machine.play(hdmi())
        idle(9_000)
        assertTrue(errors.isEmpty())
        idle(1_500)
        assertEquals(1, errors.size)
    }

    @Test
    fun `an input shown before is not reported late`() {
        val item = hdmi()
        machine.play(item)
        machine.onVideoAvailable(item.playbackId)
        idle(15_000)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `playing the input on screen again starts at once`() {
        val first = hdmi()
        machine.play(first)
        machine.onVideoAvailable(first.playbackId)
        val again = hdmi()
        machine.play(again)
        idle()
        assertEquals(listOf(first.playbackId, again.playbackId), shown)
        idle(15_000)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a lost picture is reported once, and tuning is not a loss`() {
        val item = hdmi()
        machine.play(item)
        machine.onVideoAvailable(item.playbackId)
        machine.onVideoUnavailable(item.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_TUNING)
        assertTrue(errors.isEmpty())
        machine.onVideoUnavailable(item.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
        machine.onVideoUnavailable(item.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
        assertEquals(1, errors.size)
    }

    @Test
    fun `an input the device doesn't have is reported and nothing is tuned`() {
        problem = "No TV input \"hdmi9\" on this device"
        machine.play(hdmi("hdmi9"))
        assertEquals(listOf("No TV input \"hdmi9\" on this device"), errors)
        assertNull(machine.renderState)
    }

    @Test
    fun `an input played again after losing its picture is tuned afresh`() {
        val first = hdmi()
        machine.play(first)
        machine.onVideoAvailable(first.playbackId)
        val session = machine.renderState!!.session
        machine.onVideoUnavailable(first.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)

        val again = hdmi()
        machine.play(again)
        idle()
        assertNotEquals("a new TvView", session, machine.renderState!!.session)
        assertEquals("not started until its picture comes", listOf(first.playbackId), shown)
        machine.onVideoAvailable(again.playbackId)
        assertEquals(listOf(first.playbackId, again.playbackId), shown)
    }

    @Test
    fun `an input played again after its connection failed is tuned afresh`() {
        val first = hdmi()
        machine.play(first)
        machine.onVideoAvailable(first.playbackId)
        val session = machine.renderState!!.session
        machine.onConnectionFailed(first.playbackId, "session failed")
        assertEquals(listOf("Input hdmi2: session failed"), errors)

        machine.play(hdmi())
        assertNotEquals(session, machine.renderState!!.session)
    }

    @Test
    fun `a connection failure stops the picture timeout, so it is reported once`() {
        val item = hdmi()
        machine.play(item)
        machine.onConnectionFailed(item.playbackId, "session failed")
        idle(15_000)
        assertEquals(1, errors.size)
    }

    @Test
    fun `reports about an input no longer shown are ignored`() {
        val first = hdmi()
        machine.play(first)
        machine.onVideoAvailable(first.playbackId)
        machine.play(hdmi("hdmi1"))
        machine.onVideoUnavailable(first.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
        machine.onConnectionFailed(first.playbackId, "session failed")
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a picture lost before it ever came isn't reported as lost`() {
        val item = hdmi()
        machine.play(item)
        machine.onVideoUnavailable(item.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a picture that comes back can be reported lost again`() {
        val item = hdmi()
        machine.play(item)
        machine.onVideoAvailable(item.playbackId)
        machine.onVideoUnavailable(item.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
        machine.onVideoAvailable(item.playbackId)
        machine.onVideoUnavailable(item.playbackId, TvInputManager.VIDEO_UNAVAILABLE_REASON_UNKNOWN)
        assertEquals(2, errors.size)
    }

    @Test
    fun `switching to another input waits for its picture`() {
        val first = hdmi()
        machine.play(first)
        machine.onVideoAvailable(first.playbackId)
        val other = hdmi("hdmi1")
        machine.play(other)
        idle()
        assertEquals(listOf(first.playbackId), shown)
        idle(10_500)
        assertEquals(1, errors.size)
    }

    @Test
    fun `the input's volume and framing reach what is shown`() {
        val item = PlaybackItem.Input(inputId = "hdmi2", volume = 0.25f)
        machine.play(item)
        assertEquals(0.25f, machine.renderState!!.volume)
        assertEquals(item.framing, machine.renderState!!.framing)
    }

    @Test
    fun `clear takes the input off and stops its timeout`() {
        machine.play(hdmi())
        machine.clear()
        idle(15_000)
        assertNull(machine.renderState)
        assertTrue(errors.isEmpty())
    }
}
