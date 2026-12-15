# `GaplessController`

Owns the playback state. Create it once; the host decides what plays next and when.

```kotlin
val controller = GaplessController(
    scope          = lifecycleScope, // cancelled automatically with the scope
    readyTimeoutMs = 10_000,         // how long play() waits for an asset that wasn't staged; must be positive
)
```

When `scope` is cancelled the controller stops the player, as `close()` does, so a player that outlives it
doesn't go on showing the last asset with its sound. Build the controller on a scope that lives as long as
the controller is kept: one kept in a `ViewModel` but built on an activity's `lifecycleScope` closes for
good when the activity is recreated, and every call after that does nothing. Calls made to a closed
controller are logged once, saying what closed it, and so is a `GaplessPlayer` composed for one.

Call `play` with the first asset: it is loaded and cut to as soon as it can be shown. On each `Started` event, call `prepareNext` to begin buffering the next asset and `play` when it is time to transition. The host controls all timing.

`Started` fires once the asset is really on screen, and for a video once its frames are moving, which with audio on can be a few hundred milliseconds after the cut. Its `timestamp` is when the clip's position was zero, so time each slot from `event.timestamp` rather than from when the event arrives. `Ended` for the previous asset fires just before it.

`events` replays its last event to each new collector. A collector started again, as `repeatOnLifecycle`
does after every stop and start (a TV's standby or input switch is one), gets the last `Started` a second
time. Scheduling the next asset from it twice skips assets, so collect for scheduling once, for the
controller's whole life, or skip a `Started` whose `playbackId` was already handled, as below.

```kotlin
val durations = mapOf("promo-video" to 15_000L, "poster" to 8_000L)
controller.play(firstAsset)

lifecycleScope.launch {
    var handled: UUID? = null
    controller.events.collect { event ->
        if (event is GaplessEvent.Started && event.playbackId != handled) {
            handled = event.playbackId
            val next = nextAsset()
            controller.prepareNext(next)
            val elapsed = System.currentTimeMillis() - event.timestamp
            launch {
                delay((durations[event.asset.id] ?: return@launch) - elapsed)
                controller.play(next)
            }
        }
    }
}
```

| Method / Property | Description |
| :---------------- | :---------- |
| `prepareNext(asset)` | Start buffering the next asset. Call this early, as soon as `Started` fires, so it is ready when `play` is called. |
| `play(asset)` | Transition to the asset. If already preloading, transitions immediately. If not, prepares it first and plays as soon as the renderer is ready. |
| `play(asset, startAtMs)` | Experimental. Like `play`, held until `startAtMs`, and keeps a video on a timeline while it plays; see [Synced playback](sync.md). |
| `stop()` | Halt playback: the player shows nothing and goes silent, and the current and staged assets are forgotten. `play` resumes. |
| `close()` | Stop and shut the controller down for good. The player is stopped first; calls made afterwards are ignored. |
| `events: SharedFlow<GaplessEvent>` | Stream of playback events (collect in a coroutine). |
| `currentState: StateFlow<GaplessPlaybackState?>` | Currently-playing asset, playback ID, and start timestamp. |
| `videoPositionMs()` | How far into the video in `currentState` playback is, in milliseconds, or null when no video plays there. From another thread it waits up to a second for the main thread to read it. |

A controller drives one `GaplessPlayer`, which shows one asset at a time. For several things on screen at
once, use a controller and a player for each; see [Several players](players.md).
