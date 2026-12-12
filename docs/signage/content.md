# Preparing content

Most playback problems in the field start with a file the device was never going to play well. A player that checks or transcodes content before it reaches a screen avoids them. This page is what to aim for, and what to check.

## Video

Aim for this, which every device we've tested plays seamlessly:

- H.264 High or HEVC Main, 1920x1080, 25, 30, 50 or 60 fps.
- AAC at 48 kHz for sound, or no audio track for silent content. A muted clip with an audio track still plays fine, since the library doesn't select its audio, but an unneeded track wastes bandwidth.
- A keyframe every one or two seconds. It keeps seeks cheap, and synced playback seeks to correct drift.
- MP4 for H.264 and HEVC, WebM for VP9.

What to watch for:

- **4K needs checking per device and per codec.** A decoder declares the sizes, frame rates, profiles and levels it takes, and the library refuses what it doesn't declare. A Xiaomi TV Stick 4K plays 4K HEVC but refuses 4K H.264, because its H.264 decoder declares 1080p. It also refuses cinema 4K (4096x2160) HEVC, because its HEVC decoder declares 3840 wide at most. HEVC is the safer codec for 4K.
- **AV1 isn't everywhere.** The Fire, Xiaomi and TCL devices decode it at 1080p; RK3528 and Allwinner H616 boxes don't.
- **Frame rates above the display's.** A 60 fps clip on a display mode at 30 Hz, or 120 fps on 60 Hz, shows only the frames the display has refreshes for. That isn't a fault, but it wastes decoding. Don't use 120 fps for signage.
- **Above 4K** plays only where the device declares it, and two decoders that size at once are beyond nearly all of them.
- **Sound-only files** (an MP3 given as a video) play over the asset's background colour. If that isn't what you meant, filter them out.

### Encoding a playlist alike

With `reuseDecoder = true`, a clip encoded exactly like the one on screen plays on the same decoder, which saves frames at the cut on slow TVs. To get that, encode every clip with the same codec, profile, size and frame rate, and the same audio codec, sample rate and channels. One way, with ffmpeg:

```bash
ffmpeg -i in.mov -c:v libx264 -profile:v high -pix_fmt yuv420p -vf scale=1920:1080 -r 30 -g 30 \
  -c:a aac -ar 48000 -ac 2 -movflags +faststart out.mp4
```

`-movflags +faststart` puts the index at the front, so a file played over HTTP can start before it has downloaded.

## Images

- JPEG, PNG, WebP, GIF, animated WebP and SVG all play. Images are decoded at the layer's size, so a large photo costs decode time but not memory, and an 8000x6000 JPEG plays.
- A GIF or animated WebP loops by its own count, or by the asset's `animationLoops`. `Completed` comes when it stops.
- EXIF rotation is applied.
- Very wide or tall images are scaled to at most 4096 pixels on their long side before display.

## Pages

- Give a page a fixed viewport (`viewportWidth`, `viewportHeight`) if it was designed for one screen size, so it lays out the same on every device. See [Laying a page out at its own size](../../README.md#laying-a-page-out-at-its-own-size).
- The page gets the WebView's own user agent, so some sites serve their mobile layout. Set `userAgent` if you need the desktop one.
- A page that loads data before it's presentable can say when it's ready; see [Showing a page only when it is ready](../../README.md#showing-a-page-only-when-it-is-ready).
- A page that plays its own video uses a decoder too, which counts against the device even though the library doesn't manage it.

## Live streams

- HLS and DASH play as video assets. RTSP does too, over UDP by default, falling back to TCP after about eight seconds with no video. Set `rtspTransport` to TCP where UDP is known to be filtered or lossy, so the stream doesn't wait out the fallback.
- A camera that stops sending is reconnected, with a `Recovered` for each try, and reported with `PlaybackError` once retries run out.
- RTSP audio Media3 can't read, such as Opus from many cameras, is dropped and the video plays.
