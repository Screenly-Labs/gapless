package io.screenly.labs.gapless.internal

/**
 * What the orchestrator asks of the engine for one kind of asset. Each engine reports back through
 * callbacks of the same names: `onShown` (`onStarted` for video, which knows when the clip's
 * position was zero), `onError` for what is on screen or cut to, and `onPreloadError` for what is
 * staged. Main thread only.
 */
internal interface Engine<T : PlaybackItem> {
    /** Loads [item] out of sight, ready for its cut. */
    fun prepare(item: T)

    /** Cuts to [item], whether it was staged or not. */
    fun play(item: T)

    /** Whether the staged item can be cut to without a wait. */
    val isStagedReady: Boolean

    /** Drops what is shown and what is staged. */
    fun clear()
}
