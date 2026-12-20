# Failure handling

The library is built so that a bad asset or a flaky device costs one asset, not the app.

Video failures are retried inside the player before you hear about them:

- Network errors, HTTP timeouts, rate limits and 5xx responses, decoders that fail to open or are
  reclaimed, and audio output errors are retried up to three times with a growing delay. The last retry
  rebuilds that slot's ExoPlayer on a new playback thread, so a codec that hangs inside a call, holding its
  thread for good, doesn't hold up the new player too. Other HTTP errors, such as 404, are reported at once.
- A clip with sound whose audio output fails twice, as when the HDMI sink is switched off, plays on without
  sound, with a `Recovered`, rather than failing while its picture could play. The next clip tries its sound
  again. A stream whose audio the player can't read is played without it the same way, and stays so when its
  player is rebuilt.
- A file with no duration in its container, such as a WebM from a phone's recorder, a fragmented MP4 or a
  chunked MP3, completes at its end. A stream with no duration, such as MPEG-TS over HTTP, has no end, and
  one that stops sending is reconnected.
- A decoding error mid-stream, which usually means a damaged file, gets one retry on a new player before
  it is reported.
- A live stream that falls behind its window jumps back to the live edge.
- A clip that stops advancing for `stallTimeoutMs` (15 seconds by default) is restarted. With the check off,
  a clip on screen whose decoder never opens is still restarted, after 20 seconds: nothing else ends that
  wait, and the frame before it would stay up for good.
- A codec that hangs and doesn't answer its release is abandoned: its thread, its decoder and the video
  memory it holds are freed only when the app restarts. The slot gets a new player and surface, and
  `Recovered` says how many codecs have been abandoned since the app started. On a device with two
  decoders, two of them leave no video at all, so an app can restart itself once the count matters.
- Each video player buffers at most `targetBufferBytes` (32 MB by default), whatever the buffer durations
  allow. There are two players, so video buffers take at most about twice that.
- `enableDecoderFallback` is off by default, so a hardware decoder that won't open is not replaced by a
  software one. It usually won't open because the device's decoders are all in use, and decoding on the CPU
  instead stutters on TV-class hardware. A second decoder that won't open means hard cuts (below), and a clip
  that gets no decoder at all is retried and then reported. Turn it on to let a software decoder take over
  instead. Formats that only a software decoder supports play in software either way.
- Muted clips (`volume = 0`) don't select an audio track at all, so they need no audio decoder and an audio
  output failure can't stop them.
- Some devices can't run two hardware decoders at once, which seamless cuts need. When the second decoder fails to
  open or draws nothing, that clip gets a hard cut, and the player says so with a `Recovered`: the old clip
  holds its last frame while the new one starts, instead of failing. If the new clip's decoder still won't
  open once the old one is released, it is retried and then reported like any clip. The next clip is
  staged on a second decoder again. The clip on screen losing its decoder to the staged one is reported
  too. Whether that device should get hard cuts from then on is the app's call, through
  `GaplessDecoders.maxVideoDecoders`.
- A file with sound and no video track, such as an MP3 given as a video, plays over the asset's
  `backgroundColor`, holds no video decoder and is reported started once it plays. Whether to give the
  library such files is the app's choice.
- On some devices two decoders open but running them together goes wrong in other ways, such as glitches, a
  crashed media service or a hung decoder. For those, a `GaplessDecoders` whose `maxVideoDecoders` is the
  number of players that play video makes every video-to-video cut a hard cut from the start: while another clip plays, the next
  clip's file or stream is opened but its decoder is not, and the decoder opens at the cut.
- A player that can't be rebuilt, because the device is out of memory or threads, fails its clip instead
  of ending the app, and the next clip loaded in its place builds it again. A rebuilt player whose old
  codec hung, still holding the surface it drew on, gets a new surface: a TextureView gets a new texture
  (Android 8 and later) and a SurfaceControl layer is replaced. Taking a surface from a player waits at most
  a second on the main thread, so a hung codec can't freeze the screen at every cut for long.
- A renderer's own check failing in Media3 (`ERROR_CODE_FAILED_RUNTIME_CHECK`), such as the placeholder
  surface a staged clip draws on failing to set up its EGL context, is retried like a decoder error.
- A staged clip whose player reached its end while it waited, as one started at or past its end does,
  reports `Started` at its cut, then `Completed`, or `PlaybackError` if it never showed a frame.
- On SurfaceView, a clip whose decoder was released while the activity was stopped (devices that can't
  keep one without a surface) is put back on the view when the activity starts again.
- Each ExoPlayer does its playback work on a thread the library owns, the background audio channel's
  too. If something inside Media3 throws
  there past the player's own error handling, which on ExoPlayer's own thread would end the process, the
  library catches it, replaces that player and reports the clip as failed. A stream from a misbehaving
  RTSP server is one way to get there.
- When several players play video, give them one `GaplessDecoders` with a `maxVideoDecoders`, so they don't
  take each other's decoders; see [Sharing video decoders](players.md#sharing-video-decoders).
- An image that doesn't load within 60 seconds, on a server that stops sending, fails: with `PreloadError`
  while staged, or `PlaybackError` once cut to.
- A TV input played again after it failed is tuned afresh, and an error from the TV input service while
  tuning is reported as the input's error.
- A second `GaplessPlayer` for a controller that takes over, with the first still composed, stops what the
  first one plays, and the first one's reports are dropped, so a player in a stopped activity doesn't go on
  playing with sound and decoders beside the new one.
- A web page given as a `data:` URL, such as HTML the app generates, is ready when it paints like any
  other page.
- An exception thrown by the app's `GaplessDiagnostics` is logged and dropped.
- A page that turns out to be a file to download, such as a PDF, fails with `PreloadError` or
  `PlaybackError`, and so does a certificate error on any address the page redirected through. A web
  `prepareNext()` that arrives while `play()` waits for a page to paint is loaded once that page is on
  screen, not over it.
- A page whose refresh takes longer than 5 seconds to paint, such as a dashboard waiting for its data, gets
  up to 60 seconds, while the page on screen stays up.
- An exception thrown by the app's own `WebViewClient` or `WebChromeClient` is logged and the library carries
  on as the default client would, instead of crashing the app from inside WebView.
- A `GaplessClock` that throws, as an NTP clock may before it has synced, gives the wall clock instead. A
  timed `play()` checks the clock every second while it waits, so a clock set forward meanwhile (a box
  without a real-time clock, corrected by NTP after it boots) doesn't leave the cut waiting out the jump.

What still reaches you:

- `PlaybackError` when retries run out or the video can't play on this device at all, including video in a
  format no decoder on the device handles (which ExoPlayer would otherwise play with no picture and no
  error), and when the clip on screen is the one whose player was replaced after an exception. A clip that
  plays to its end without a single frame reaching the screen also ends in `PlaybackError`, not
  `Completed`, since nothing was shown. A failed video stays frozen on its last frame. An image that decoded during preload but fails to
  decode on screen (out of memory, for example) also ends in `PlaybackError`, instead of a silent black screen.
- `PreloadError` for an asset that failed to load, including a staged clip whose player was replaced after
  an exception. For web assets this includes a device with no usable
  WebView, and a WebView whose renderer process crashed; the library replaces the crashed WebView instead
  of letting Android kill the app. A page that doesn't paint within 5 seconds gets a quick script check,
  with 3 seconds to answer. A page whose own scripts keep the renderer busy misses that answer just as a
  hung renderer does, so a missed answer gets a second check. If the renderer misses both, it has hung, so
  the library kills it, starts both web slots on a fresh one and reports `PlaybackError` for the page
  instead of showing it. A page that keeps its renderer busy for more than about 11 seconds from its cut
  is taken for a hung one, and every page in the app shares that renderer, so the page on screen stops
  moving meanwhile too. A hung renderer otherwise
  stops painting every page while its memory keeps growing. The page on screen is checked the same way
  every 30 seconds, so a renderer that hangs while it shows is caught too. Killing the renderer ends the app if a
  WebView of the app's own doesn't handle losing it; see
  [A hung renderer and your own WebViews](player.md#a-hung-renderer-and-your-own-webviews). A page staged in
  the player whose page hung shared that renderer, so it is loaded again on the new one. In another
  player on the same renderer, a page on screen ends in `PlaybackError` and a staged one in
  `PreloadError`, as after a crash. Before Android 10, or with
  WebView running in the app's process, a renderer can't be killed: the error then says that only
  restarting the app helps, which is the app's call.

The library doesn't react to memory pressure itself: what to give up when memory runs low is the app's
call. A staged clip holds a second decoder, tens of megabytes and more for 4K, and a staged page holds a
renderer, so on a 1 to 2 GB box staging can be what gets the app killed. Two levers cost the least:
a `maxVideoDecoders` of one per player of video on the `GaplessDecoders`, which stages clips without their
decoders and applies to running players, and not calling
`prepareNext()`, which costs the next asset its quick start. For example, in the activity:

```kotlin
override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
        decoders.maxVideoDecoders = videoPlayers // the GaplessDecoders given to the players; main thread
    }
}
```

`ActivityManager.getMemoryInfo()` says how close the device is before Android starts killing apps. Judge
"close" per device: a 1 GB TV can run with a few hundred megabytes free and still play two decoders.

## Resuming a long clip after a restart

A clip that fails while the app runs is retried where it was, and a `GaplessPlayer` that is torn down
and built again carries on where its clip was. A process that dies, or a device that reboots, loses
that: the library keeps nothing on disk. To carry on mid-clip, save the position every few seconds and
start from it next time:

```kotlin
// While playing, on the main thread:
lifecycleScope.launch {
    while (true) {
        delay(2_000)
        val asset = controller.currentState.value?.asset ?: continue
        controller.videoPositionMs()?.let { prefs.save(asset.id, it) }
    }
}

// After the restart:
controller.play(clip.copy(startPositionMs = prefs.positionFor(clip.id)))
```

A clip that should instead be wherever the time of day puts it, skipping the time the screen was down,
needs no saving: give it a `timeline` (see [a video's own timeline](sync.md#a-videos-own-timeline)).
`startPositionMs` applies each time the clip is loaded, so a playlist that loops back to the clip
should play it without one. A clip with a start position is staged on its own decoder rather than
queued with `reuseDecoder`.

Some failures happen where the library can't catch them:

- `GaplessAsset.Content` runs the app's composable inside the player's composition, where Compose has no
  way to catch an exception. One that throws crashes the app, even while the content is only staged. Keep
  it free of anything that can throw.
- Coil, which loads images, serves an image from its disk cache without asking the server whether it
  changed, so an image replaced at the same URL keeps showing the old one until it is evicted. Give a
  changed image a new URL, such as one with a version in its query string, or set up the app's
  `ImageLoader` with a cache strategy that follows `Cache-Control`.
- A large animated GIF shown at its own size on Android 8 is decoded into memory while it is drawn, where
  running out of memory can't be caught. Keep animated GIFs at screen size or smaller there.

Native crashes inside a vendor codec, and ANRs, can't be caught in-process. Run the player in its own
process with a watchdog, as the sample app does, if that matters for your deployment.
