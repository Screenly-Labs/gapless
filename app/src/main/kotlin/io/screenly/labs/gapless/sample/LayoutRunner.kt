package io.screenly.labs.gapless.sample

import android.util.Log
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessController
import io.screenly.labs.gapless.GaplessEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Loops through [layouts] on [controller]: each is a whole screen of assets, one per layer. The
 * next layout is staged [PRELOAD_MS] before its turn and cut to in one call, so the layers
 * change together.
 */
class LayoutRunner(
    private val scope: CoroutineScope,
    private val controller: GaplessController,
    private val layouts: List<List<GaplessAsset>>,
    private val holdMs: Long,
) {
    fun start() {
        scope.launch {
            controller.events.collect { event ->
                when (event) {
                    is GaplessEvent.Started ->
                        Log.d(TAG, "Started: ${event.asset.id} layer ${event.asset.layer} at ${event.timestamp}")
                    is GaplessEvent.Ended -> Log.d(TAG, "Ended: ${event.asset.id} layer ${event.asset.layer}")
                    is GaplessEvent.PreloadError -> Log.e(TAG, "PreloadError on ${event.asset.id}: ${event.message}")
                    is GaplessEvent.PlaybackError -> Log.e(TAG, "Error on ${event.asset.id}: ${event.message}")
                    is GaplessEvent.PreloadMissed ->
                        Log.w(TAG, "PreloadMissed: ${event.asset.id} took ${event.elapsedMs}ms")
                    else -> Unit
                }
            }
        }
        scope.launch {
            var index = 0
            controller.play(layouts[0])
            while (true) {
                delay(holdMs - PRELOAD_MS)
                index = (index + 1) % layouts.size
                controller.prepareNext(layouts[index])
                delay(PRELOAD_MS)
                Log.d(TAG, "Layout ${index + 1}: ${layouts[index].map { it.id }}")
                controller.play(layouts[index])
            }
        }
    }

    private companion object {
        const val TAG = "GaplessPlayer"
        const val PRELOAD_MS = 2_000L
    }
}
