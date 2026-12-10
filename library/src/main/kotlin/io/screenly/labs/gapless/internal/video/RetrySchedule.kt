package io.screenly.labs.gapless.internal.video

import android.os.Handler
import android.os.SystemClock

/**
 * Counts each slot's retries and runs them after a delay that grows with each one. A retry queued
 * for a clip that has since been replaced does nothing.
 */
internal class RetrySchedule(
    private val slots: VideoSlots,
    private val handler: Handler,
    /** Try [slot]'s clip again; with rebuild, on a new player. */
    private val retry: (slot: Int, rebuild: Boolean) -> Unit,
) {
    private val count = IntArray(2)
    private val lastAt = LongArray(2)

    /** Retries [slot]'s clip has used up. */
    fun used(slot: Int) = count[slot]

    /** [slot] has a new clip, or none. */
    fun reset(slot: Int) {
        count[slot] = 0
    }

    /** Counts a retry the caller carries out itself. */
    fun spend(slot: Int) {
        count[slot]++
        lastAt[slot] = SystemClock.elapsedRealtime()
    }

    /** Uses up one of [limit] retries for [slot]; the last one rebuilds the player. */
    fun schedule(slot: Int, limit: Int = MAX_RETRIES) {
        spend(slot)
        val attempt = count[slot]
        after(slot, RETRY_DELAY_MS * attempt, rebuild = attempt >= limit)
    }

    /** Retries [slot]'s clip after [delayMs] without counting it. */
    fun after(slot: Int, delayMs: Long, rebuild: Boolean = false) {
        val generation = slots.generation(slot)
        handler.postDelayed({
            if (!slots.released && slots.generation(slot) == generation) retry(slot, rebuild)
        }, delayMs)
    }

    /** [slot]'s clip is playing again at [now]: after a while its earlier failures no longer count. */
    fun forgiveAfterProgress(slot: Int, now: Long) {
        if (count[slot] > 0 && now - lastAt[slot] > RETRY_FORGET_MS) count[slot] = 0
    }

    private companion object {
        const val RETRY_DELAY_MS = 1_000L
        const val RETRY_FORGET_MS = 30_000L
    }
}
