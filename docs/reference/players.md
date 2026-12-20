# Several players

A `GaplessPlayer` shows one asset at a time. For several things on screen at once, such as a video with a
ticker under it, use a controller and a player for each, laid out with Compose:

```kotlin
val decoders = remember { GaplessDecoders(maxVideoDecoders = 3) }

Column(Modifier.fillMaxSize()) {
    GaplessPlayer(promoController, Modifier.weight(4f).fillMaxWidth(), decoders = decoders)
    GaplessPlayer(tickerController, Modifier.weight(1f).fillMaxWidth(), decoders = decoders)
}
```

Each controller has its own schedule, events and state, so nothing needs to say which part of the screen an
event belongs to. Give every player on the screen the same [`GaplessDecoders`](#sharing-video-decoders):
the decoders are the device's, not the player's.

Players can also be stacked, and then a later one in the composition is drawn over an earlier one. Each
asset's `placement` is the part of its player it fills, in fractions of the player's width and height, and
nothing is drawn outside it, so a stacked player shows only its asset's placement and the player beneath
shows everywhere else. That is how a clock goes in a corner of a full-screen video, or a strip over its
bottom:

```kotlin
Box(Modifier.fillMaxSize()) {
    GaplessPlayer(videoController, Modifier.fillMaxSize(), decoders = decoders)
    GaplessPlayer(overlayController, Modifier.fillMaxSize(), decoders = decoders)   // drawn over it
}
overlayController.play(GaplessAsset.Web(id = "clock", uri = clockUrl, placement = GaplessPlacement(x = 0.75f, width = 0.25f, height = 0.2f)))
```

Each asset has its own placement, so the layout inside a player isn't fixed either: the next asset can sit
somewhere else or fill the player, and the cut to it is still one frame. An asset with a transparent
`backgroundColor` lets what is beneath show where it draws nothing, a web page included.

With a `rotation`, give each player the same one. Placements turn with the content, so they are always as
the viewer sees them.

[docs/split-screen.md](../split-screen.md) is a guide to building a screen this way: a schedule for each
player, switching layouts, and what to set when more than one player plays video.

## Changing the whole layout

Changing several players at once is the app's job. A few seconds before the change is due, for each
player whose asset changes:

1. Call `prepareNext(asset)` to stage it.
2. Wait for its `GaplessEvent.Ready`, but no later than the change is due.
3. Call [`play(asset, startAtMs = cutAt)`](controller.md) with the same `cutAt` on every player.

At `cutAt`, call `stop()` on any player with nothing in the new layout, and leave alone a player whose asset
is already on screen.

```kotlin
controller.prepareNext(asset)
withTimeoutOrNull(cutAt - System.currentTimeMillis()) {
    controller.events.first { it is GaplessEvent.Ready && it.asset == asset }
}
controller.play(asset, startAtMs = cutAt)
```

Start waiting for `Ready` before calling `prepareNext` when the players are staged together, so an asset
that is ready at once isn't missed. A controller holds a timed cut until its start time, so the players
change together, each as close to that time as its cut allows, and each cut's `Started` says how late it
reached the screen (`cutLatencyMs`). An asset that isn't ready by then cuts as soon as it is. On screens
synced to a shared clock, the same steps with times on that clock change the layout on every screen at once.

What counts as unchanged is the app's choice; leave alone a player whose asset is the same as the one it
shows, and it keeps playing. Calling `play` with the asset already on screen loads it again and cuts to it.
Assets are compared by value, except a `Content`'s composable (see [`GaplessAsset`](assets.md)). An asset
with anything changed, its `placement` included, is a new item: it is loaded at its new place and cut to, so a
video starts from the beginning and a page is loaded again. To restart an asset that hasn't changed, a page to
load afresh say, give it a new `id`.

## Sharing video decoders

A player that plays video uses up to two decoders: one for the clip on screen and one for the next clip,
which is what makes its cuts seamless. Two players of video would use four, and most TV and signage chips
have fewer. Left alone, each player finds that out by failing, and the clip playing in one player can lose its
decoder to a clip another player is staging.

`GaplessDecoders(maxVideoDecoders = 3)`, given to every player on the screen, is a count they share:

- The clip on screen in each player always gets a decoder. If the others are all in use, it takes one from
  a clip that is only staged, in whichever player.
- A next clip gets a decoder only while one is spare. Otherwise its cut is a hard cut: the outgoing clip
  holds its last frame while the new clip's decoder opens. `prepareNext()` still opens that clip's file or
  stream ahead of time, so the decoder is all that is left to open. That is decided clip by clip, so a player
  goes back to seamless cuts when a decoder is spare again, for example while the other player shows an image
  or a web page.

With two players of video, 2 means hard cuts in both whenever both show video, 3 lets one player at a time
cut seamlessly, and 4 is the same as no limit. Pick what the device runs reliably at the resolution you play.
`MediaCodecInfo.CodecCapabilities.getMaxSupportedInstances()` is a starting point, though many devices
report more than they manage. A player that only ever shows images, pages or app content opens no decoder.

The limit holds. A video that would need a decoder past it is not played: the player keeps showing what it
had, and the clip gets `GaplessEvent.DecoderLimitReached` followed by `PlaybackError`, so a schedule moves
on as it does after any failed clip. The player that already has the decoder is unaffected and goes on
cutting between its own clips. A clip that is only staged still gives its decoder up to another player's
first clip, so nothing is refused while a decoder is merely being held for a next clip. Set the limit to the
number of players that play video for hard cuts throughout.

Both limits can be changed while playing, on the main thread, and a new limit applies to the running
players from the next clip:

```kotlin
decoders.maxVideoDecoders = 1   // hard cuts from now on
```

`maxLargeVideoDecoders`, 1 by default, is the same for clips larger than 1080p, which take four times the
video memory. Many TV and signage chips can't hold two 4K decoders: the second opens and never draws, or
stops partway, without an error. Within the limit a large clip is staged as usual; beyond it the cut to it is
a hard cut. Raise it only on a device tested with that many 4K decoders at once.

The decoder limit helps a single player too, on a device that opens two decoders but can't keep both
running at the size you play. A Fire TV Stick 4K reports five 4K decoders, yet with one 4K clip playing and
the next 4K clip staged, playback stalled for seconds at a time and the device ran short of memory. A 4K
clip staged behind a Full HD one, or the other way round, was fine. Two ways around it:

- `maxVideoDecoders = 1` makes every video cut a hard cut.
- Leave the limit alone and don't call `prepareNext()` for a 4K clip while another 4K clip plays. `play()`
  then loads it at the cut, and the other cuts in the playlist are unaffected.

A player given no `GaplessDecoders` has its own, with no limit on decoders and one large decoder.

## Reusing one decoder

By default the next clip plays on a second decoder, staged on its first frame while the clip on screen
plays. On a slow TV that second decoder costs the clip on screen frames while it starts, and the cut
itself drops a frame or two on TextureViews. `GaplessVideoConfig(reuseDecoder = true)` instead queues a
video file behind the one on screen in the same player, so it plays on the same decoder.

When the next clip is prepared, gapless reads its formats without opening a decoder. It's queued only if it
matches the clip on screen: the same codec, profile, colour, size and frame rate, and, unless muted, the
same audio codec, sample rate and channels. Any other clip is staged on its own decoder as usual, because
playing it on the same one would make the decoder reopen at the cut, holding the last frame for 200 to
300 ms. So the setting is safe for any playlist, and it pays off in a playlist encoded alike, for example
H.264 High at 1920x1080 and 30 fps with AAC at 48 kHz for every clip. A keyframe every second or two also
keeps seeks and late starts in synced playback cheap.

Measured on TextureViews, two H.264 1080p30 clips in turn, frames lost per clip:

| Device | Default | `reuseDecoder` |
| --- | --- | --- |
| TCL TV (MediaTek, Android 14) | 4.3 | 1.8 |
| Xiaomi TV Stick 4K (Amlogic, Android 11) | 1.0 | 0 |

With `reuseDecoder` the picture held for one frame at each of those cuts, and the new clip began at its first
frame.

A `play()` that comes well before the clip on screen ends, from a button, a sensor or a message, cuts by a
seek on the same decoder. The decoder has to start on the new clip from its first keyframe, so the last
frame holds a little longer than with a second decoder, and the new clip waits on its first frame until it's
shown. A `play()` within the last half second waits for the end and plays on. Triggered cuts with two
H.264 1080p30 clips, on TextureViews:

| Device | Freeze, default | Freeze, `reuseDecoder` |
| --- | --- | --- |
| TCL TV (MediaTek, Android 14) | 54 to 105 ms | 41 to 82 ms |
| Xiaomi TV Stick 4K (Amlogic, Android 11) | 26 to 64 ms | 85 to 134 ms |

For a screen driven mostly by triggers, the default mode cuts sooner and as cleanly; `reuseDecoder` suits
scheduled playlists, where the next clip starts as the last one ends.

Streams (HLS, DASH, RTSP), clips with other request headers, a change between sound and muted, and a clip
prepared after the one on screen ended take the usual way. Images and pages between videos are unaffected.

## Video beside a web page

Video is drawn through a `TextureView`, in the same window as everything else. Each video frame redraws
that window, pages included, and the device's GPU scales every frame. That has two costs on TV-class
hardware:

- A busy page beside a video can make the video stutter. On the test TV, about one video frame in four
  arrived late next to a page that animates every frame.
- Video larger than the GPU handles comfortably drops frames. On a Fire TV Stick 4K, a 4K clip through a
  `TextureView` showed between a quarter and two thirds of its frames, and almost none beside an animated
  page.

`GaplessVideoConfig(surfaceView = true)` draws video on a `SurfaceView`, which the system composites by
itself, on most TV chips straight from the decoder to a hardware video plane. On the test TV that brought
late frames beside the page down to about one in forty, and on the stick the same 4K clip played at its
full 30 frames a second. Each player then has one `SurfaceView` that its two ExoPlayers take turns on:
the next clip is prepared with no surface and takes it over at the cut.

It is off by default because it trades some things away, and how much depends on the device:

- At a cut from one video to the next, the incoming decoder takes the surface, and some decoders have to
  start over after that. The test TV's does, and its cuts hold the outgoing clip's last frame about 0.25 s
  longer than with `TextureView`. The stick's doesn't, and its cuts take the same time in both modes.
- A layout change that gives the video a different size can show the new clip at the old size for about
  half a second, while the surface is resized.
- It applies only while `rotation` is `Deg0`; a rotated player keeps using `TextureView`.
- Video sits beneath every view in the window, whichever player it is in, so two players of video on
  `SurfaceView`s must not overlap, and a page or image can be laid over a video but not the other way round.
- On a Fire TV Stick 4K every clip leaks 1 to 2 MB of video memory that only a reboot returns ([androidx/media#3634](https://github.com/androidx/media/issues/3634)).
  Keep `TextureView` there, or turn on `surfaceControlLayers` (below).
- The picture isn't in screenshots taken from inside the app (`PixelCopy` of the window, or drawing the view
  to a bitmap): the video is black there. An app that captures its screen for proof of play or monitoring
  needs `TextureView`, or a system screenshot (`adb shell screencap`, `MediaProjection`).

The other way round, a `TextureView` is drawn by the app at the size of its window. Many 4K TV boxes run their
interface at 1080p and scale it up, so a 4K clip on a `TextureView` reaches the screen at 1080p. Only a
`SurfaceView` can show it at 4K there.

A player is given the surface only once its decoder exists. On some TV chips a decoder that is created on
the `SurfaceView` itself is wired to the chip's hardware video plane, and the chip blanks that plane when
the decoder lets go of the surface at the next cut. On the test TV that was a black blink at every second
video cut. A decoder that gets the surface after it is created draws like any other surface, and the cuts
are clean. [docs/surfaceview-cuts.md](../surfaceview-cuts.md) has the measurements behind this and the ideas
not yet tried for making these cuts faster.

Turn it on for 4K video on a device that can't scale it through the GPU, or for a player that plays only
videos next to a busy page, and when the device's cuts look right with it.

### SurfaceControl layers

`GaplessVideoConfig(surfaceView = true, surfaceControlLayers = true)` keeps the one `SurfaceView` but gives
each of the player's two ExoPlayers a layer of its own under it, a child `SurfaceControl`, that its
decoder draws on for as long as the player lives. A gapless cut is one transaction that shows the next
clip's layer and hides the other; a hard cut keeps the outgoing clip's last frame up until the new
decoder draws. When an image or page takes over, the layers are detached from the view and attached
again when video comes back, so no decoder ever changes surface. It needs Android 10; below that the
option is ignored.

Without it, a staged clip's decoder is moved onto the `SurfaceView` at its cut, and that move is what
some devices get wrong. Use it on a device that loses memory on SurfaceView, like the Fire TV Stick 4K.
On that stick (MediaTek MT8696, Android 11) it stopped the leak, and its cuts were earlier than with the shared view (59 ms late at the median
for H.264 against 80, and 58 against 73 with mixed codecs) and lost fewer frames at a clip's start.

On some devices it causes black blinks or gaps at cuts. On a TV with a MediaTek T56 chip (Android 14), a
decoder that draws on a layer of its own takes the hardware video plane, the plane closes at every other
cut, and the screen blinks black. The Fire TV Stick 4K, also MediaTek, doesn't do this, so it depends on
the device, not the chip maker. The shared view avoids it by moving decoders onto the view only once they
exist, so leave the option off on a device that blinks.

On an Amlogic S4 stick (Android 11) its cuts were earlier than with the shared view too, 69 ms late at
the median against 110. Try it on any other device before shipping it: watch some cuts for a blink, and run a soak to see free
memory hold.

### The compositor (experimental)

`GaplessVideoConfig(compositor = true)` draws video with the library's own renderer. It's experimental,
like [synced playback](sync.md): it passed every device scenario on the devices below, but it's new, and
it may change or be removed in any release. Reading the option takes `@OptIn(ExperimentalGaplessApi::class)`;
setting it doesn't, because Kotlin doesn't check constructor arguments. Each of the player's
two ExoPlayers draws into a texture of its own, which it keeps for as long as it lives. A render thread
of the library wakes at every refresh of the display, takes each texture's latest frame, and draws the
one on screen into a single `SurfaceView` with OpenGL. A cut only changes which texture is drawn; a hard
cut keeps drawing the outgoing clip's last frame until the incoming decoder has drawn.

With `TextureView` the app's main thread draws every video frame, so anything else it does at that
moment, a cut being staged, the app handling an event, a layout, costs frames. The compositor takes the
main thread out of that. Paired runs on four devices, frames lost per clip at its start and later in
it, `TextureView` against the compositor:

| Device | Hard cuts | Seamless cuts | 60 fps |
| --- | --- | --- | --- |
| Android 14 TV, MediaTek T56 | 2.50 / 0.14 against 0.86 / 0.18 | 3.22 / 2.06 against 1.66 / 0.62 | 9.40 / 10.60 against 5.85 / 3.10 |
| Android 14 TV, MediaTek T56, a second one | 2.68 / 0.21 against 0.79 / 0.11 | 3.31 / 1.53 against 1.41 / 0.31 | 9.15 / 6.20 against 4.75 / 3.00 |
| Android 11 stick, Amlogic S4 | 1.21 / 0 against 1.07 / 0 | 1.75 / 0.59 against 1.44 / 0.28 | 6.29 / 3.67 against 5.00 / 1.00 |
| Android 11 stick, MediaTek MT8696 | 1.00 / 0.14 against 0.93 / 0 | 2.03 / 1.16 against 1.28 / 0.28 | 6.21 / 6.96 against 4.62 / 1.75 |

On the MT8696 stick 4K clips played at their full frame rate, where on `TextureView` they showed a
quarter to two thirds of their frames.

Pages, images, the app's own content and TV inputs are drawn as usual, as views in the window, so a
page keeps its own frame rate and takes touch and key input as before. What it shares with
`SurfaceView`:

- Video sits beneath every view in the window. A page or image can be laid over a video, not the other
  way round, and two players drawing this way must not overlap.
- The picture isn't in screenshots taken from inside the app.
- A cut between video and another kind of asset keeps the outgoing picture up until the new one is drawn.

Where it differs:

- A rotated player keeps using it. The renderer turns the picture, and its buffer takes the shape of the
  turned box, so the picture keeps its full resolution.
- Every frame is drawn once more by the GPU, at the size of the window. Like `TextureView`, it can't put
  4K pixels on a screen whose window is 1080p; use `surfaceView` for that.
- A decoder never changes surface, so the Fire TV Stick 4K's leak on `SurfaceView` doesn't apply. In a
  ten-minute soak there, free memory held as well as on `TextureView`.

Where OpenGL can't be set up, the player logs why and draws on `TextureView`. It takes the place of
`surfaceView` when both are set.
