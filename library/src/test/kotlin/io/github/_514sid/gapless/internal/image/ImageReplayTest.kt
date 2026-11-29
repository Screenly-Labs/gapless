package io.github._514sid.gapless.internal.image

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github._514sid.gapless.internal.PlaybackItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

/** The slots as they are composed, with Coil loading their images, driven as the controller drives them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageReplayTest {

    @get:Rule
    val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val shown = mutableListOf<UUID>()
    private val machine = ImageStateMachine(
        ApplicationProvider.getApplicationContext(),
        scope,
        // The preload only warms Coil's cache; the slot's own request is what reports the image shown.
        loadImage = { _, _, _ -> },
    ).also { it.onShown = { id -> shown += id } }

    /** Runs what the preload posts back to the main thread. */
    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun `the same image played again is reported shown every time, in either slot`() {
        compose.setContent {
            ImagePlayer(
                state = machine.renderState,
                modifier = Modifier.size(100.dp),
                onDisplayed = machine::onDisplayed,
                onDisplayError = machine::onDisplayError,
            )
        }
        machine.updateContainerSize(100, 100)
        val bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)

        // Both slots end up having shown the image before, as when a host stops and plays the
        // same image again. Each play is a new item, as GaplessController makes one per play().
        repeat(4) {
            val item = PlaybackItem.Image(bitmap)
            compose.runOnIdle { machine.prepare(item) }
            compose.waitUntil(5_000) { idleMain(); machine.isPrepareComplete }
            compose.runOnIdle { machine.play(item) }
            compose.waitUntil(3_000) { idleMain(); item.playbackId in shown }
        }
    }
}
