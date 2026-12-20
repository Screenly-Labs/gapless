# Known traps

Things that look like library bugs and aren't, or that only show up on some devices. Each one has cost someone time.

## Video

- **SurfaceView video is black in screenshots.** The picture is composited outside the app's window, so `PixelCopy` of the window and most proof-of-play screenshot code see black. Use TextureView where screenshots matter, or capture the screen with `MediaProjection`.
- **TextureView video is 1080p on a 4K screen** on boxes whose app window is 1080p. The video is fine; the window is the limit.
- **A clip refused at once with "declares it can't play it".** The device's decoder doesn't list that size, frame rate, profile or level. That's the hardware, and playing it anyway usually gives a black screen or worse. Re-encode it.
- **Cuts between 4K clips are hard cuts.** That's `maxLargeVideoDecoders = 1` on `GaplessDecoders`, the default. Raise it only on a device tested with two 4K decoders.
- **A clip that stalls only when the next one is staged.** Some chips can't run two decoders together even though both open. Watch for `Recovered` with `otherDecoderOpen` and give that device one decoder per player of video with `GaplessDecoders.maxVideoDecoders`. See [events](events.md#a-device-that-keeps-recovering).
- **A few frames lost after a hard cut.** About one frame on TextureView is expected (issue #115). More than that, look for main-thread work in the app at the moment of the cut, such as recomposing a big tree on `Started`.
- **Stutter in video beside an animated page,** on TextureView. Every video frame redraws the window, page included. Use SurfaceView, or calm the page.
- **Free memory that falls and only a reboot brings back,** on a Fire TV Stick 4K playing on SurfaceView. Every clip loses 1 to 2 MB of video memory below the app, so stopping or reinstalling the app doesn't return it. It's a bug between Media3 and that stick's decoders ([androidx/media#3634](https://github.com/androidx/media/issues/3634)). Use TextureView, the default, on that device, or `surfaceControlLayers = true` if it needs SurfaceView. Another device that loses memory the same way may be helped by `surfaceControlLayers` too, on Android 10 and later; below that it's unused, and the log says so.
- **Black blinks or gaps at cuts with `surfaceControlLayers`,** on some devices. On a TV whose chip gives a decoder drawing on its own layer the hardware video plane, the plane closes when that decoder lets go, at every other cut. One TV tested (MediaTek T56, Android 14) does this; a stick with another MediaTek chip doesn't. Leave the option off on a device that blinks.
- **A decoder pushed past its limits stays broken.** On some chips (seen on an Amlogic stick with an 8K clip), a decoder that failed badly leaves the device unable to open new decoders until a reboot. This is why `playBeyondDecoderCapabilities` is off by default.

## Pages

- **A site shows its mobile layout.** The WebView's own user agent says it's a phone. Set `userAgent` to a desktop one if the site needs it.
- **A page with video can draw over what's stacked above it** on some WebView versions, since its video may get its own hardware surface. On the devices we've tested it stays under (`page_video_under_texture` checks this), but check a new device with that layout.
- **A page that stops updating** may have a hung renderer. The library checks a page that doesn't paint within 5 seconds, and the page on screen every 30 seconds. A renderer that answers nothing for about 6 seconds counts as hung, so a page whose scripts keep it busy for more than about 11 seconds after its cut is taken for a hung one. Split heavy work so the page answers in between. The library replaces a hung renderer, taking every page in the app with it, but only on Android 10 and later; earlier versions can't kill a renderer, and the error then says to restart the app (issue #109).
- A WebView of the app's own, or inside a library it uses, that doesn't handle `onRenderProcessGone` takes the app down when the player kills a hung renderer, since all WebViews share one. Handle it there, or set `GaplessWebConfig(killHungRenderer = false)`.
- A `GaplessAsset.Content` composable that throws crashes the app, even while it's only staged: Compose can't catch it. Guard what it reads.
- An image replaced at the same URL keeps showing the old one, because Coil serves its disk cache without revalidating. Version the URL when the image changes.
- **A page's sound** is stopped when it leaves the screen. If it isn't, that's a bug worth reporting with the page.
- **JavaScript dialogs** (`alert`, `confirm`) are answered without showing anything, so a page can't block the screen. Set your own `WebChromeClient` through `configureWebView` to handle them differently.

## Live streams

- **An RTSP camera with Opus or other audio Media3 can't read** used to fail whole; its audio is now dropped and the video plays.
- **A camera that freezes** used to report `Completed` and leave the last frame up. It's now reconnected, with `Recovered` events, then reported with `PlaybackError`.
- **RTSP over UDP through a router** gets no video, and falls back to TCP after about eight seconds. Set TCP for cameras on another network.

## Testing

- **A device that kills the app while recording the screen.** Recording uses memory and the encoder. A Fire TV Stick 4K with little memory free does this. Reboot it first, or record at a lower size.
- **Timed screenshots miss every cut.** `screencap` takes most of a second and lands late. Use a screen recording.
- **Results that change after the first run of the day,** especially memory. Reboot test devices before a comparison.
- **A device that loses its network ADB connection** after sleeping. Reconnect before each run.
- **Testing a TV and a stick plugged into it at the same time.** Over HDMI-CEC the stick can switch the TV to its input, and the TV's own app then plays behind it, with much worse numbers. Test them one after the other.
