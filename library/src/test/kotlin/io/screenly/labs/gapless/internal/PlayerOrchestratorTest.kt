package io.screenly.labs.gapless.internal

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.screenly.labs.gapless.GaplessAsset
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayerOrchestratorTest {

    private val scope = TestScope(StandardTestDispatcher())
    private val commands = MutableSharedFlow<PlayerCommand>(extraBufferCapacity = 16)
    private val preloadErrors = mutableListOf<Pair<String, String>>()
    private val errors = mutableListOf<String>()
    private var orchestrator: PlayerOrchestrator? = null

    private val limits = mutableListOf<Pair<java.util.UUID, Int>>()
    private val shown = mutableListOf<java.util.UUID>()
    private val missed = mutableListOf<String>()

    private fun start(
        budget: io.screenly.labs.gapless.internal.video.DecoderBudget =
            io.screenly.labs.gapless.internal.video.DecoderBudget(io.screenly.labs.gapless.internal.video.DecoderBudget.UNLIMITED),
        surfaceView: Boolean = false,
    ): PlayerOrchestrator =
        PlayerOrchestrator(
            context = ApplicationProvider.getApplicationContext(),
            scope = scope.backgroundScope,
            commands = commands,
            decoderBudget = budget,
            surfaceView = surfaceView,
            // Every input is there, as on a TV.
            inputCheck = { null },
        ).also { o ->
            o.onPreloadError = { assetId, message -> preloadErrors += assetId to message }
            o.onError = { errors += it }
            o.onDecoderLimit = { id, limit -> limits += id to limit }
            o.onShown = { id, _ -> shown += id }
            o.onPreloadMissed = { assetId, _ -> missed += assetId }
            orchestrator = o
            scope.runCurrent()
        }

    @After
    fun tearDown() {
        orchestrator?.release()
    }

    private fun send(command: PlayerCommand) {
        commands.tryEmit(command)
        scope.runCurrent()
    }

    private fun video(id: String) = PlaybackItem.Video("file:///$id.mp4").also { it.assetId = id }



    @Test
    fun `a video beyond the decoder limit is not played`() {
        val budget = io.screenly.labs.gapless.internal.video.DecoderBudget(1)
        budget.acquire(playing = true) {} // another player's clip is on screen
        val o = start(budget = budget)
        val clip = video("clip")

        send(PlayerCommand.Prepare(clip))
        send(PlayerCommand.Play(clip))

        assertEquals(listOf(clip.playbackId to 1), limits)
        assertEquals(listOf("No video decoder is free: all 1 allowed by maxVideoDecoders are in use"), errors)
        assertEquals("the player keeps what it was showing", ActiveContent.NONE, o.activeContent)
        assertEquals(1, budget.inUse)
    }


    private fun content(id: String) = PlaybackItem.Content(content = {}).also { it.assetId = id }

    private fun input(id: String) = PlaybackItem.Input(inputId = "hdmi2").also { it.assetId = id }



    @Test
    fun `a rotated player refuses a TV input`() {
        val o = start()
        o.updateRotation(90)

        send(PlayerCommand.Play(input("tv")))

        assertEquals(listOf("A TV input can't be shown in a rotated player"), errors)
        assertNull(o.input.renderState)
    }

    @Test
    fun `staged app content is ready once laid out, and its cut shows it`() {
        val o = start()
        val clock = content("clock")

        send(PlayerCommand.Prepare(clock))
        assertFalse(o.isReady(clock.playbackId))
        o.content.onLaidOut(clock.playbackId)
        assertTrue(o.isReady(clock.playbackId))

        send(PlayerCommand.Play(clock))
        assertEquals(ActiveContent.CONTENT, o.activeContent)
        assertEquals(clock.playbackId, o.content.renderState.showing)
    }

    @Test
    fun `stop clears app content`() {
        val o = start()
        send(PlayerCommand.Play(content("clock")))

        send(PlayerCommand.Stop)

        assertTrue(o.content.renderState.slots.all { it == null })
    }

    private fun image(id: String) = PlaybackItem.Image("file:///$id.png").also { it.assetId = id }

    private fun web(id: String) = PlaybackItem.Web("https://example.com/$id").also { it.assetId = id }

    private fun item(kind: ActiveContent, id: String): PlaybackItem = when (kind) {
        ActiveContent.VIDEO -> video(id)
        ActiveContent.IMAGE -> image(id)
        ActiveContent.WEB -> web(id)
        ActiveContent.INPUT -> input(id)
        ActiveContent.CONTENT -> content(id)
        ActiveContent.NONE -> error("no item for NONE")
    }

    // Whether each engine other than video holds anything, staged or shown.
    private fun PlayerOrchestrator.holding(): Set<ActiveContent> = buildSet {
        if (image.renderState.slotA != null || image.renderState.slotB != null) add(ActiveContent.IMAGE)
        if (web.holdsPage) add(ActiveContent.WEB)
        if (input.renderState != null) add(ActiveContent.INPUT)
        if (content.renderState.slots.any { it != null }) add(ActiveContent.CONTENT)
    }

    private val kinds = ActiveContent.entries - ActiveContent.NONE

    @Test
    fun `staging one kind keeps what is on screen and clears the other kinds`() {
        for (from in kinds) for (to in kinds) {
            if (from == to) continue
            val o = start()
            send(PlayerCommand.Play(item(from, "a")))
            assertEquals("$from on screen", from, o.activeContent)

            send(PlayerCommand.Prepare(item(to, "b")))

            assertEquals("$from stays on screen while $to is staged", from, o.activeContent)
            val stray = o.holding() - from - to
            assertTrue("$from to $to left $stray loaded", stray.isEmpty())
            o.release()
            orchestrator = null
        }
    }

    @Test
    fun `staging over a staged asset of another kind frees it`() {
        for (shown in kinds) for (replaced in kinds) for (staged in kinds) {
            if (replaced == shown || replaced == staged || replaced == ActiveContent.INPUT) continue
            val o = start()
            send(PlayerCommand.Play(item(shown, "a")))
            send(PlayerCommand.Prepare(item(replaced, "b")))

            send(PlayerCommand.Prepare(item(staged, "c")))

            assertTrue("$replaced staged over by $staged, with $shown shown, is still loaded", replaced !in o.holding())
            o.release()
            orchestrator = null
        }
    }

    @Test
    fun `a cut to another kind shows it and frees the kind it replaced`() {
        for (from in kinds) for (to in kinds) {
            if (from == to) continue
            val o = start()
            send(PlayerCommand.Play(item(from, "a")))
            val next = item(to, "b")
            send(PlayerCommand.Prepare(next))

            send(PlayerCommand.Play(next))

            assertEquals("$from to $to", to, o.activeContent)
            if (to != ActiveContent.INPUT) {
                assertTrue("$from to $to left $from loaded", from !in o.holding())
            }
            o.release()
            orchestrator = null
        }
    }

    @Test
    fun `an input is ready as soon as it is prepared, since it is tuned at its cut`() {
        val o = start()
        val tv = input("tv")
        assertFalse(o.isReady(tv.playbackId))

        send(PlayerCommand.Prepare(tv))

        assertTrue(o.isReady(tv.playbackId))
    }

    private fun idle(ms: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test
    fun `a cut to an input keeps what it replaced up until the input's picture comes`() {
        val o = start()
        val clock = content("clock")
        send(PlayerCommand.Play(clock))
        val tv = input("tv")
        send(PlayerCommand.Prepare(tv))

        send(PlayerCommand.Play(tv))
        assertEquals(ActiveContent.INPUT, o.activeContent)
        assertEquals(ActiveContent.CONTENT, o.cover)
        assertEquals("the content under the cover stays", clock.playbackId, o.content.renderState.showing)

        o.input.onVideoAvailable(tv.playbackId)
        assertEquals(listOf(tv.playbackId), shown)
        idle(300)
        assertEquals("a couple of frames for the picture first", ActiveContent.CONTENT, o.cover)
        idle(200)
        assertEquals(ActiveContent.NONE, o.cover)
        assertTrue(ActiveContent.CONTENT !in o.holding())
    }

    @Test
    fun `an input with no picture takes its cover down once its own error is due`() {
        val o = start()
        send(PlayerCommand.Play(content("clock")))
        send(PlayerCommand.Play(input("tv")))

        idle(10_000)
        assertEquals(ActiveContent.CONTENT, o.cover)
        assertEquals(1, errors.size)
        idle(600)
        assertEquals(ActiveContent.NONE, o.cover)
        assertTrue(ActiveContent.CONTENT !in o.holding())
    }

    @Test
    fun `a prepare while a cover is up waits for it to go`() {
        val o = start()
        send(PlayerCommand.Play(content("clock")))
        val tv = input("tv")
        send(PlayerCommand.Play(tv))
        val next = content("next")

        send(PlayerCommand.Prepare(next))
        assertFalse("held, so the covering content isn't replaced", o.content.renderState.slots.any { it?.playbackId == next.playbackId })

        o.input.onVideoAvailable(tv.playbackId)
        idle(500)
        assertEquals(ActiveContent.NONE, o.cover)
        assertTrue(o.content.renderState.slots.any { it?.playbackId == next.playbackId })
        o.content.onLaidOut(next.playbackId)
        assertTrue(o.isReady(next.playbackId))
    }

    @Test
    fun `stop drops the cover and the prepare waiting on it`() {
        val o = start()
        send(PlayerCommand.Play(content("clock")))
        send(PlayerCommand.Play(input("tv")))
        val next = content("next")
        send(PlayerCommand.Prepare(next))

        send(PlayerCommand.Stop)
        idle(15_000)

        assertEquals(ActiveContent.NONE, o.cover)
        assertEquals(ActiveContent.NONE, o.activeContent)
        assertTrue(o.holding().isEmpty())
        assertFalse(o.isReady(next.playbackId))
    }

    @Test
    fun `on SurfaceView a cut to video keeps the content it replaced up for a while`() {
        val o = start(surfaceView = true)
        send(PlayerCommand.Play(content("clock")))

        send(PlayerCommand.Play(video("clip")))
        assertEquals(ActiveContent.VIDEO, o.activeContent)
        assertEquals(ActiveContent.CONTENT, o.cover)
        // Robolectric draws no frame, so the cover goes at its timeout.
        idle(1_600)
        assertEquals(ActiveContent.NONE, o.cover)
        assertTrue(ActiveContent.CONTENT !in o.holding())
    }

    @Test
    fun `on TextureView a cut to video needs no cover`() {
        val o = start()
        send(PlayerCommand.Play(content("clock")))
        send(PlayerCommand.Play(video("clip")))
        assertEquals(ActiveContent.NONE, o.cover)
        assertTrue(ActiveContent.CONTENT !in o.holding())
    }

    @Test
    fun `on SurfaceView video cut away from stays under what replaced it until that is drawn`() {
        val o = start(surfaceView = true)
        send(PlayerCommand.Play(video("clip")))
        val clock = content("clock")

        send(PlayerCommand.Play(clock))
        assertTrue(o.videoHold)
        o.content.onDrawn(clock.playbackId)
        idle(50)
        assertTrue("a couple of frames for the window first", o.videoHold)
        idle(60)
        assertFalse(o.videoHold)
    }

    @Test
    fun `on SurfaceView the video hold ends by itself if nothing is drawn`() {
        val o = start(surfaceView = true)
        send(PlayerCommand.Play(video("clip")))
        send(PlayerCommand.Play(content("clock")))
        assertTrue(o.videoHold)
        idle(450)
        assertFalse(o.videoHold)
    }

    @Test
    fun `a cut to something not staged, or not ready yet, is reported as missed`() {
        val o = start()
        send(PlayerCommand.Play(content("cold")))
        val warm = content("warm")
        send(PlayerCommand.Prepare(warm))
        o.content.onLaidOut(warm.playbackId)
        send(PlayerCommand.Play(warm))
        val late = content("late")
        send(PlayerCommand.Prepare(late))
        send(PlayerCommand.Play(late))

        assertEquals(listOf("cold", "late"), missed)
    }

    @Test
    fun `the same prepare twice stages once`() {
        val o = start()
        val clock = content("clock")
        send(PlayerCommand.Prepare(clock))
        o.content.onLaidOut(clock.playbackId)
        send(PlayerCommand.Prepare(clock))
        assertTrue(o.isReady(clock.playbackId))
    }

    @Test
    fun `a staged item stops counting as ready once it is played`() {
        val o = start()
        val clock = content("clock")
        send(PlayerCommand.Prepare(clock))
        o.content.onLaidOut(clock.playbackId)
        send(PlayerCommand.Play(clock))
        assertFalse(o.isReady(clock.playbackId))
    }

    @Test
    fun `a rotated player refuses to stage a TV input and keeps what it shows`() {
        val o = start()
        o.updateRotation(90)
        val clock = content("clock")
        send(PlayerCommand.Play(clock))

        send(PlayerCommand.Prepare(input("tv")))

        assertEquals(listOf("tv" to "A TV input can't be shown in a rotated player"), preloadErrors)
        assertEquals(clock.playbackId, o.content.renderState.showing)
        assertEquals(ActiveContent.CONTENT, o.activeContent)
    }

    @Test
    fun `a player that stood down stops what it plays and takes no more commands`() {
        val o = start()
        send(PlayerCommand.Play(content("clock")))

        o.standDown()
        assertTrue(o.stoodDown)
        assertTrue(o.holding().isEmpty())

        send(PlayerCommand.Play(content("after")))
        assertEquals(ActiveContent.NONE, o.activeContent)
        assertTrue(o.holding().isEmpty())
    }

    @Test
    fun `app content shown is reported with its playback id`() {
        val o = start()
        val clock = content("clock")
        send(PlayerCommand.Play(clock))
        o.content.onDrawn(clock.playbackId)
        assertEquals(listOf(clock.playbackId), shown)
    }

    @Test
    fun `the video engine is built up front`() {
        assertNotNull(start().video)
    }
}
