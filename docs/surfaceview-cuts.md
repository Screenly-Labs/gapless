# SurfaceView cuts: measurements and open questions

Notes from making video cuts clean in SurfaceView mode (`GaplessVideoConfig(surfaceView = true)`), kept so
the next attempt at making them faster starts from numbers and not from memory. Measured in December 2026
on Media3 1.11.1.

## Devices

| Device | Chip | Android | Decoders | Notes |
| --- | --- | --- | --- | --- |
| TCL Smart TV | MediaTek mt5867 | 14 | 2 Full HD at 30 fps | 1080p panel, Codec2 decoders (`c2.mtk.avc.decoder`) |
| Amazon Fire TV Stick 4K | MediaTek mt8696 | 11 (Fire OS 8) | reports 5 at 4K | 1.7 GB RAM, 1080p output, OMX decoders (`OMX.MTK.VIDEO.DECODER.AVC`) |

## How cut time is measured

The sample app loops two 6-second clips, `h264_1080p30` and `h264_720p30`, and logs `Started` for each. Cut
time here is the interval between one clip's start and the next clip's start, minus the 6 seconds the clip
plays. It is how long the outgoing clip's last frame stays up past its slot, and it includes the sample
runner's own scheduling, so read the numbers against each other and not as absolute frame counts.

```bash
adb shell am start -S -n io.screenly.labs.gapless.sample/.MainActivity --ez surface true --es ids h264_1080p30,h264_720p30
```

Add `--ei decoders 1` for hard cuts, and leave out `--ez surface true` for TextureView.

## Cut times

Milliseconds, five or six cuts each, with everything in this document applied. Clips play with sound unless
the row says muted.

| Device | Mode | Staged cut | Hard cut |
| --- | --- | --- | --- |
| TV | TextureView | 138 to 185 | 554 to 621 |
| TV | SurfaceView | 380 to 544 | 572 to 709 |
| TV | SurfaceView, muted | 88 to 152 | 20 to 29 |
| Stick | TextureView | 198 to 221 | 443 to 548 |
| Stick | SurfaceView | 207 to 233 | 469 to 537 |
| Stick | SurfaceView, muted | 23 to 40 | 8 to 20 |

Three things stand out:

- Sound is most of every cut. The clock of a clip with sound waits for the audio output to start, about
  170 to 250 ms on the stick, in either view mode. A muted hard cut is reported almost at once because the
  clip's clock runs while its decoder opens; see "A hard cut skips the clip's first frames".
- On the stick a staged SurfaceView cut now takes as long as a TextureView one. On the TV it still costs
  about 250 ms more, which is the decoder restart described below.
- A SurfaceView hard cut takes about as long as a TextureView hard cut on both devices.

### An earlier table that was wrong

A first version of this document said the blink fix made SurfaceView hard cuts 250 to 300 ms slower (TV
317 to 417 before and 572 to 709 after, stick 165 to 265 before and 469 to 537 after). The "before" numbers
were a reporting artefact. The old handover seeked the parked player at the cut, which produced a change
to ready before the decoder existed, so `Started` was reported from the frame the decoder showed while the
clip was still buffering. Measured from `play()` on the TV, with sound:

| | First frame | Playing | `Started` reported |
| --- | --- | --- | --- |
| Before the blink fix | 352 to 472 | 475 to 555 | 288 to 397 |
| After | 395 to 486 | 438 to 550 | 560 to 698 |

The frame arrives at the same time and the clip plays at the same time. Only the report moved, to where it
belongs. The stick's "before" numbers were not re-measured this way and are very likely the same artefact.

## The black blink on the TV

### What was seen

In SurfaceView mode the TV showed a short black blink at about every second cut between two videos. Screen
recordings showed nothing, because they capture what Android composes and not the chip's video plane.

### What the logs showed

The TV logs its hardware video plane in logcat. A blinking cut has these lines, and a clean cut has none of
them:

```
I/vsyncbridge: MS_Video_Disp_Close, win: 0
I/vsyncbridge: VideoSetWrapper: Wrapper_Video_setMute, enWin=0, enable=1
I/vsyncbridge: VideoSetWrapper: Wrapper_disconnect IN, enWin: 0
```

The plane was reopened (`MS_Video_Disp_Open, win: 0`) at the cut after that. So alternate clips were taking
different routes to the screen: one through the hardware video plane, the next through GPU composition like
any other layer. The blink was the plane closing when the clip that used it gave up the surface.

Counting those lines is the test:

| Playlist | Cuts | Plane closes before | Plane closes after |
| --- | --- | --- | --- |
| Two clips, staged | 8 | 4 or 5 | 0 (24 cuts) |
| Two clips, hard cuts | 8 | 7 | 0 (7 cuts) |

### What decided the route

On staged cuts each player keeps its decoder across clips: a new clip is loaded with `setMediaItem` and
`prepare()` and no `stop()`, and Media3 then flushes the decoder and reuses it if the new format fits
(`MediaCodecInfo.canReuseCodec`; a decoder made for 720p is not reused for 1080p). In 30 seconds of a
two-clip playlist no decoder was created or released, and each cut was two `setOutputSurface` calls. On a
hard cut the outgoing decoder is released and the incoming one is new. So the route was fixed when a
decoder was created:

- A decoder created directly on the SurfaceView's surface used the hardware plane every time it had the
  surface. That was the first clip's decoder, and every hard cut's.
- A decoder created while the player had no surface (Media3 gives it a placeholder surface) never used the
  plane, also after it was given the SurfaceView.

One run supported this from the other side. With three clips in the playlist the system reclaimed and
recreated the first decoder while it was staged, and from then on that run had no plane closes at all.

The gralloc log shows the two routes. A decoder started on the SurfaceView allocates its output buffers as
`format=0x32315659 usage=0x40000933`, and `MS_Video_Disp_Open` follows at the first queued buffer. A decoder
started on the placeholder allocates `format=0x15` buffers the log calls MM_META, and keeps doing so after
it is moved. The decoder picks when it starts and does not look again on `setOutputSurface`. The placeholder
is a `SurfaceTexture`, whose consumer asks for texture use only, where a SurfaceView's also asks for
hardware composer use; that difference is the likely trigger, though nothing in the logs states it.

### The fix

A player is given the SurfaceView only once its decoder exists (`onVideoDecoderInitialized`), so no decoder
is created on it. If no decoder reports within a second the player takes the surface anyway, which covers a
device where Media3 can't open a decoder with no surface. When a decoder is released while its player holds
the surface, the player lets go of it until the next decoder is open.

The code is `giveSurface` and `attachSurface` in `DualVideoStateMachine.kt`.

### What it costs

- On the TV, video in SurfaceView mode no longer uses the hardware video plane at all. Video beside the
  animated clock page still ran at 30 frames a second between cuts, so the reason for SurfaceView mode
  held, but the plane's own benefits (the chip's picture processing, less GPU work) are gone.
- It does not cost cut time. See "An earlier table that was wrong".

What a hard cut looks like changed on the TV. It used to go black for the length of the cut, and now holds
the outgoing clip's last frame.

### Timeline of one hard cut on the TV, with sound

| From `play()` | Event |
| --- | --- |
| 0 ms | `play()` |
| about 70 | Outgoing decoder fully released |
| about 105 | New decoder being created |
| about 230 | Decoder started (the vendor's create and start take about 125 ms) |
| about 420 | First frame on the SurfaceView |
| about 470 | Ready and playing |
| about 600 | Clip position zero, the reported start, once the audio output runs |

Muted, the first frame is at 277 to 349 ms. The difference is the audio decoder and the AudioTrack, about
50 ms each, created on the same playback thread.

## The restart after a staged handover

A staged clip is paused on its first frame with more frames decoded behind it, all in buffers of the
placeholder surface. On the TV those frames are lost when the decoder moves to the SurfaceView, so the
player is seeked a millisecond forward and back to make the decoder start over. That restart is the whole
extra cost of a staged SurfaceView cut. One staged cut on the stick, with audio, in milliseconds after
`play()`:

| Event | With the restart | Without |
| --- | --- | --- |
| Surface cleared from the old player | 3 | 7 |
| Surface set on the new decoder | 5 | 8 |
| Decoder flushed by the first seek | 10 | none |
| Decoder flushed by the second seek | 67 | none |
| Clip's first frame released | 109 | 23 |
| New AudioTrack created (the seek released the staged one) | 124 | none |
| `STATE_READY` | 167 | already ready |
| Second frame released, which is the reported start | 412 | 219 |

The last row is the audio output starting, about 170 to 250 ms on the stick in either view mode. With muted
clips the audio track is off and the same cut is 64 to 91 ms with the restart and 26 to 46 ms without.

The stick does not need the restart. Its decoder is an OMX one, and Android moves an OMX decoder's buffers
to the new surface with it. Without the seeks SurfaceFlinger shows the first frame presented about 50 ms
after `play()` and then one frame every 33 ms from the start of playback, none missing. So a decoder whose
name starts with `OMX.` is not restarted, and every other decoder is, the TV's `c2.mtk.avc.decoder`
included. No OMX device other than the stick has been checked.

Without the seeks the player draws the paused frame on the new surface at once, before the clock runs.
The start is reported from the frame after it, as in TextureView mode. Reporting it from the still frame
put the start about 150 ms early and cut every clip that much short.

| Stick, staged cut | With the restart | Without | TextureView |
| --- | --- | --- | --- |
| With audio | 318 to 409 | 205 to 217 | 195 to 306 |
| Muted | 64 to 91 | 26 to 46 | 9 to 21 |

Doing the first seek while the clip is staged, so that the cut needs one, was also measured: 326 to 350 ms
with audio and no change muted. Not kept.

## A hard cut skips the clip's first frames

Seen on both devices and not fixed. With sound, a hard-cut clip shows its first frame while it buffers and
then drops two or three frames when the audio clock starts: `Started` says the clip began 108 to 158 ms
before the event. Muted it is larger, 345 to 440 ms on the TV, 10 to 13 frames: the parked player is
already ready from having its source opened ahead, so with `playWhenReady` set its clock runs for the whole
time the decoder is opening.

Holding `playWhenReady` until the first frame would start a muted clip at its first frame, about 300 ms
later. That is wrong for a clip on a timeline, which today comes up already at its place, and it hides the
clip from the stall watchdog while it waits. Not decided.

A related bug is fixed: a muted hard-cut clip never left the ready state, so the watch for its first moving
frame was never started and `Started` came from the 10-second timeout. It is now started from the first
frame drawn.

## Ideas tried that did not help hard cuts

All on the TV, measured from `play()` to the first frame.

- Moving the surface inside the step that creates the decoder (a wrapping `MediaCodecAdapter.Factory` that
  configures on a `PlaceholderSurface` and calls `setOutputSurface` before returning). It keeps the decoder
  off the plane, 0 closes in 34 hard cuts, so it could replace the wait for `onVideoDecoderInitialized`.
  It is no faster with sound and about 70 ms slower muted.
- Removing the hop to the main thread between the decoder existing and the surface being set. Not on the
  critical path: the playback thread spends that time creating the audio decoder and AudioTrack.
- `MediaFormat.KEY_LOW_LATENCY`. The decoder advertises and accepts it; the effect is within noise.

## What the gralloc errors at each cut mean

Every staged SurfaceView cut on the TV logs six of these, 16,772 in a run of 2,790 cuts:

```
W Codec2-OutputBufferQueue: configure() failed to update usage, original usage=0, consumer usage=900
E mali_gralloc: Usage not a subset. Buffer usage = 0x4000000000000133, Descriptor usage = 0x4000000000000933
E GraphicBufferMapper: validateBufferSize(0x88e4b900) failed: 3
D Codec2-OutputBufferQueue: remote graphic buffer migration 2/8
```

When a Codec2 decoder is given a new surface, Android tries to take its output buffers along
(`OutputBufferQueue::configure()` in `frameworks/av/media/codec2/hal/client/output.cpp`). A buffer whose
usage flags don't cover what the new surface asks for is imported again with both sets of flags, and the
TV's graphics driver refuses that, so the buffer is left behind. The placeholder's buffers have usage
`0x133` and the SurfaceView asks for `0x900`, so two of eight survive each handover.

The lost buffers hold the frames the staged clip had already decoded. That is why this decoder needs the
restart described above, and the restart is the extra 250 ms of a staged SurfaceView cut on the TV. Nothing
else is wrong: the decoder allocates new buffers, and the long run had no errors and flat memory.
[androidx/media issue 1328](https://github.com/androidx/media/issues/1328) reports the same message on
another signage display and was closed as platform log spam.

### An off-screen placeholder with the right flags: faster, but it blinks

Tried on the TV: each waiting player was parked on its own off-screen surface (a `Surface` made from a
`SurfaceControl` with no parent), which asks for the same usage as the SurfaceView, and the restart was
skipped. Staged cuts, six each, in ms over the clip length:

| Variant | With sound | Muted | Buffers kept | Plane opens / closes |
| --- | --- | --- | --- | --- |
| Placeholder as shipped | 428 to 537 | 111 to 220 | 2 of 8 | 0 / 0 |
| Off-screen surface, restart kept | 381 to 450 | not run | all | 6 / 16 |
| Off-screen surface, no restart | 185 to 224 | 47 to 59 | all | 6 / 16 |

All buffers move, the errors stop and the cut is as fast as TextureView. But a decoder created on that
surface is wired to the hardware video plane, which opened at each cut to the 1080p clip and closed at
each cut to the 720p clip, and the screen blinked black, confirmed by eye. Not kept. On this TV the buffer
usage that lets buffers move to the SurfaceView is the same thing that selects the plane, so the two
can't be had together this way.

### One child `SurfaceControl` layer per player: no restart, but it blinks

Each player drew on a child `SurfaceControl` layer of its own under the SurfaceView, and a cut was one
transaction that showed one layer and hid the other, as in Media3's surface demo. No decoder changed
surface. The next frame came 29 ms after each cut, but a decoder on such a layer takes the hardware video
plane, which closed (`MS_Video_Disp_Close`) at every other cut, 42 times in 41 cuts, and the screen blinked
black, confirmed by eye. Not usable on this TV. It is kept as the `surfaceControlLayers` option for devices
that don't do this, like the Fire TV Stick 4K (also MediaTek), where it stops a memory leak.

## Ideas not tried

- On a hard cut, load the next clip into the player that already has the surface, with no `stop()`, so its
  decoder is flushed and reused. Saves the roughly 125 ms of creating a decoder. Needs `getCodecMaxValues`
  overridden so that a larger clip can reuse the decoder, and gives up opening the source ahead.
- Start the audio output sooner, or let video run before it. It is the largest part of every cut with
  sound, in both view modes.
- A cheaper restart for the TV's decoder after a staged handover.
- Media3's own pre-warming (`experimentalSetEnableMediaCodecVideoRendererPrewarming`), which hands the
  surface between two renderers of one player on the playback thread. It is still a surface move.
- On Android 15 and later Media3 gives a decoder with no surface a detached surface, not the placeholder
  `SurfaceTexture`. Whether a TV like this one then picks the plane again is unknown; overriding
  `shouldUseDetachedSurface` to return false would keep today's behaviour.

## Still unverified

- That the blink is gone to the eye on the TV. The logs say the plane no longer closes.
- Any OMX device other than the stick, for skipping the restart.
- The occasional slow hard cut on the stick (0.5 to 1.9 s outliers).
- Any device outside these two.
