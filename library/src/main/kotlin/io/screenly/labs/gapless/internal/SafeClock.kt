package io.screenly.labs.gapless.internal

import android.util.Log
import io.screenly.labs.gapless.ExperimentalGaplessApi
import io.screenly.labs.gapless.GaplessClock

/**
 * An app's clock that never throws: a read that fails, as an NTP-backed clock may before it has
 * synced, gives the wall clock instead. It is read on the main thread and in the controller, where
 * an exception would crash the app or end the controller's work for good.
 */
@OptIn(ExperimentalGaplessApi::class)
internal class SafeClock(private val inner: GaplessClock) : GaplessClock {
    private var lastFailure = 0L

    override fun nowMs(): Long = try {
        inner.nowMs()
    } catch (e: Exception) {
        val now = System.currentTimeMillis()
        // Read four times a second while a video keeps time: log a failure once a minute at most.
        if (now - lastFailure > 60_000L) {
            lastFailure = now
            Log.w("GaplessClock", "The app's clock failed; using the wall clock", e)
        }
        now
    }
}
