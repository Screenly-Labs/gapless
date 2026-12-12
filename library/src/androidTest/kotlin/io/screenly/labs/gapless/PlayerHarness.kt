package io.screenly.labs.gapless

import androidx.test.core.app.ActivityScenario
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A [GaplessPlayer] on screen with a controller, and every event it has sent so far.
 *
 * The tests drive the controller the way an app does and wait on events: they play real media on
 * the device's own decoders, surfaces and WebView, which unit tests can't.
 */
class PlayerHarness(videoConfig: GaplessVideoConfig = GaplessVideoConfig()) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val controller = GaplessController(scope)
    private val log = MutableStateFlow<List<GaplessEvent>>(emptyList())

    @PublishedApi internal val eventFlow: StateFlow<List<GaplessEvent>> get() = log
    private val scenario: ActivityScenario<PlayerTestActivity> = ActivityScenario.launch(PlayerTestActivity::class.java)

    init {
        scope.launch { controller.events.collect { event -> log.value += event } }
        scenario.onActivity {
            it.videoConfig.value = videoConfig
            it.show(controller)
        }
    }

    /** Every event so far, oldest first. */
    val events: List<GaplessEvent> get() = log.value

    /** Changes the player's video config while it plays. */
    fun setVideoConfig(config: GaplessVideoConfig) {
        scenario.onActivity { it.videoConfig.value = config }
    }

    /** The first event, already sent or still to come, that matches [match], or null after [timeoutMs]. */
    suspend inline fun <reified T : GaplessEvent> await(timeoutMs: Long, crossinline match: (T) -> Boolean = { true }): T? =
        withTimeoutOrNull(timeoutMs) {
            eventFlow.first { all -> all.any { it is T && match(it) } }.first { it is T && match(it) } as T
        }

    /** The errors sent so far. */
    val errors: List<GaplessEvent>
        get() = events.filter { it is GaplessEvent.PlaybackError || it is GaplessEvent.PreloadError }

    override fun close() {
        controller.close()
        scope.cancel()
        scenario.close()
    }

    companion object {
        private const val MEDIA = "file:///android_asset/media/"

        /** A six-second 1080p30 H.264 clip with no sound. */
        fun video(id: String) = GaplessAsset.Video(id = id, uri = MEDIA + "h264_1080p30.mp4", mimeType = "video/mp4", width = 1920, height = 1080)

        fun image(id: String) = GaplessAsset.Image(id = id, uri = MEDIA + "image_1920x1080_jpg.jpg")

        fun page(id: String) = GaplessAsset.Web(id = id, uri = MEDIA + "web_timer.html")

        /** How long the clip from [video] plays. */
        const val VIDEO_MS = 6_000L
    }
}
