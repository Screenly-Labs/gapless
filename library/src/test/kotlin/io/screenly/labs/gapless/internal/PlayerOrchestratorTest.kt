package io.screenly.labs.gapless.internal

import androidx.test.core.app.ApplicationProvider
import io.screenly.labs.gapless.GaplessAsset
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayerOrchestratorTest {

    private val scope = TestScope(StandardTestDispatcher())
    private val commands = MutableSharedFlow<PlayerCommand>(extraBufferCapacity = 16)
    private val preloadErrors = mutableListOf<Pair<String, String>>()
    private val errors = mutableListOf<String>()
    private var orchestrator: PlayerOrchestrator? = null

    private fun start(allow: Set<GaplessAsset.Kind>, eagerVideo: Boolean = false): PlayerOrchestrator =
        PlayerOrchestrator(
            context = ApplicationProvider.getApplicationContext(),
            scope = scope.backgroundScope,
            commands = commands,
            allow = allow,
            eagerVideo = eagerVideo,
        ).also { o ->
            o.onPreloadError = { assetId, message -> preloadErrors += assetId to message }
            o.onError = { errors += it }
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
    fun `a layer that doesn't allow video refuses to stage one`() {
        val o = start(allow = setOf(GaplessAsset.Kind.Image, GaplessAsset.Kind.Web))

        send(PlayerCommand.Prepare(video("clip")))

        assertEquals(listOf("clip" to "Video assets are not allowed in this layer"), preloadErrors)
        assertNull(o.video) // no ExoPlayers were built for it
        assertEquals(ActiveContent.NONE, o.activeContent)
    }

    @Test
    fun `a layer that doesn't allow video refuses to play one`() {
        val o = start(allow = setOf(GaplessAsset.Kind.Image, GaplessAsset.Kind.Web))

        send(PlayerCommand.Play(video("clip")))

        assertEquals(listOf("Video assets are not allowed in this layer"), errors)
        assertNull(o.video)
        assertEquals(ActiveContent.NONE, o.activeContent)
    }

    @Test
    fun `a layer that doesn't allow pages refuses one`() {
        start(allow = setOf(GaplessAsset.Kind.Image))

        send(PlayerCommand.Prepare(PlaybackItem.Web("https://example.com").also { it.assetId = "page" }))

        assertEquals(listOf("page" to "Web assets are not allowed in this layer"), preloadErrors)
    }

    @Test
    fun `the video engine is built for the first video unless asked for up front`() {
        val lazy = start(allow = GaplessAsset.Kind.entries.toSet())
        assertNull(lazy.video)
        send(PlayerCommand.Prepare(video("clip")))
        assertNotNull(lazy.video)
        lazy.release()

        assertNotNull(start(allow = GaplessAsset.Kind.entries.toSet(), eagerVideo = true).video)
    }
}
