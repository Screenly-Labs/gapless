package io.screenly.labs.gapless

/**
 * Configuration for the two ExoPlayers the library plays video with. One plays while the other
 * loads the next clip, so a cut only swaps which one is on screen.
 *
 * @param enableDecoderFallback When the preferred (usually hardware) decoder fails to open, try the
 * device's other decoders, typically a software one, instead of failing. Off by default: a hardware
 * decoder usually fails to open because the device's decoders are all in use, and a software decoder
 * taking over then decodes on the CPU, which stutters on the weak CPUs of TVs and signage players.
 * Off, a clip whose second decoder can't open gets a hard cut instead, which keeps it on the
 * hardware decoder but holds the last frame briefly at its cut. Formats that only
 * a software decoder supports play in software either way; this only decides what happens when the
 * first choice won't open.
 * @param minBufferMs Minimum duration of media to buffer before playback can start, in milliseconds.
 * At least [bufferForPlaybackMs] and [bufferForPlaybackAfterRebufferMs].
 * @param maxBufferMs Maximum duration of media to buffer at any point, in milliseconds. At least [minBufferMs].
 * @param bufferForPlaybackMs Duration of media buffered before playback starts or resumes, in milliseconds.
 * @param bufferForPlaybackAfterRebufferMs Duration of media buffered to resume after a rebuffer, in milliseconds.
 * @param stallTimeoutMs How long the playing video may sit without advancing (stuck buffering a
 * stream, a hung decoder), or advance with no new frame on screen, before the player restarts it,
 * in milliseconds, and at least 1000. Repeated stalls end in a [GaplessEvent.PlaybackError]. Zero or negative
 * disables the check, except that a clip on screen whose decoder never opens is restarted after 20
 * seconds. Separately, a video decoder that opens and draws nothing within 5 seconds
 * counts as one that failed to open, which is how many TV chips fail when their video memory runs
 * out.
 * @param targetBufferBytes The most media each player buffers, in bytes, whatever the durations
 * above allow. Buffers are on the Java heap, and there are two players, so this
 * bounds video memory at about twice this value. Defaults to 32 MB, about 5 seconds of 50 Mbps 4K.
 * Zero or negative uses Media3's own limit of up to about 144 MB per player; otherwise at least 1 MB.
 * @param playBeyondDecoderCapabilities Off by default. A video whose size, frame rate or profile is
 * beyond what the device's decoder declares it can play, such as 4K H.264 on a decoder that
 * declares 1080p, fails at once with a [GaplessEvent.PlaybackError] instead of being tried. Such a
 * decoder may play a clip or two and then fail to open, or hang, and on some TV chips (Amlogic S4)
 * the video memory it took stays taken until the device restarts. On, the video is played anyway,
 * as ExoPlayer does by default; for a device whose decoders declare less than they play. Either
 * way, a decoder error on such a video is reported at once, not retried.
 * @param surfaceView Off by default. Draw video on a `SurfaceView`, which the system composites by
 * itself, so that a web page or anything else redrawn in the player can't hold video frames back.
 * On TV chips a busy page beside a `TextureView` video, the default, can make the video stutter.
 * The player's two ExoPlayers then take turns on one `SurfaceView`. A cut between videos shows no black,
 * but the outgoing clip's last frame holds a little longer than with `TextureView`. A hard cut shows black
 * where `TextureView` holds the last frame, which is every video cut when
 * [GaplessDecoders.maxVideoDecoders] or the device leaves no spare decoder. It only applies while the player's rotation is [GaplessRotation.Deg0]: a
 * `SurfaceView` can't be turned, so a rotated player keeps using `TextureView`. Video then sits
 * beneath every view in the window: an image or page in another player stacked over it still
 * covers it, but two players on SurfaceViews must not overlap.
 * Frames go to a `SurfaceView` about 100 ms ahead of their time instead of Media3's 50, rounded
 * to whole refreshes of the display, which keeps 60 fps smooth on sticks that drop most of its
 * frames at the default.
 * @param surfaceControlLayers Off by default, and only used with [surfaceView] on Android 10 and later.
 * Each of the player's two ExoPlayers draws on a child `SurfaceControl` layer of its own under the
 * one `SurfaceView`, and keeps it: a cut is one transaction that shows one layer and hides the other. By default the two take
 * turns on the `SurfaceView` itself, and a staged clip's decoder is moved onto it at the cut. Some
 * devices lose video memory on every such move until they restart: the Fire TV Stick 4K loses
 * about 1 to 2 MB a clip. Turn this on for a device like that. On some devices it causes black
 * blinks at cuts: where a decoder that draws on a layer of its own takes the hardware video plane,
 * the plane closes at every other cut. Watch a few cuts on the device before shipping it.
 * @param compositor Off by default, and experimental ([ExperimentalGaplessApi]): it may change or
 * be removed in any release. Draw video with the library's own renderer: each of the
 * player's two ExoPlayers draws into a texture of its own, and a render thread of the library
 * draws the clip on screen into one `SurfaceView` with OpenGL, once a refresh. With `TextureView`
 * the app's main thread draws every video frame, so any work there, the app's included, costs
 * frames; here the main thread has no part in them, and a cut only changes which texture is drawn.
 * On the TVs and sticks tested it lost fewer frames than `TextureView` everywhere, about a third as
 * many at a hard cut on a TV. Like [surfaceView], video sits beneath every view in the window: an
 * image or page stacked over it covers it, and two players drawing this way must not overlap.
 * Unlike it, a rotated player keeps using it, turned by the renderer, and a hard cut holds the
 * outgoing clip's last frame. Pages and images are drawn as usual. Every frame is drawn once more
 * by the GPU, at the size of the window, as with `TextureView`; video isn't in screenshots taken
 * from inside the app. Where OpenGL can't be set up the player draws on `TextureView`, and logs
 * why. Takes the place of [surfaceView] when both are set.
 * @param reuseDecoder Off by default. A video file that follows another video file in the player, with
 * the same codec, profile, colour, size and frame rate, and unless muted the same audio codec,
 * sample rate and channels, is queued behind it in the same player and plays on the same decoders.
 * Such a cut loses no frame, and no second decoder runs while the clip on screen plays, which on a
 * slow TV costs the clip on screen frames as the next one starts. The next clip's formats are read
 * when it is prepared, without a decoder; one that differs is staged on its own decoder as usual.
 * Encode a playlist alike to get the most from it. Streams (HLS, DASH, RTSP), clips with other
 * request headers, and a clip that plays sound after a muted one, or the other way round, take the
 * usual way, and so does a clip prepared after the clip on screen has ended. The player plays on
 * into the queued clip when the clip on screen ends, so its first frame is on time; its `Started`
 * comes once [GaplessController.play] asks for it, with the time it really began. A `play()` more
 * than half a second before the end cuts at once, on the same decoder.
 */
public data class GaplessVideoConfig(
    val enableDecoderFallback: Boolean = false,
    val minBufferMs: Int = 1_000,
    val maxBufferMs: Int = 3_000,
    val bufferForPlaybackMs: Int = 500,
    val bufferForPlaybackAfterRebufferMs: Int = 1_000,
    val stallTimeoutMs: Long = 15_000,
    val targetBufferBytes: Int = 32 * 1024 * 1024,
    val surfaceView: Boolean = false,
    val playBeyondDecoderCapabilities: Boolean = false,
    val reuseDecoder: Boolean = false,
    val surfaceControlLayers: Boolean = false,
    @property:ExperimentalGaplessApi
    val compositor: Boolean = false,
) {
    init {
        // Media3's DefaultLoadControl throws on these while the player is built, inside
        // composition; said here, at the call that made them.
        require(bufferForPlaybackMs >= 0) { "bufferForPlaybackMs must be 0 or more, was $bufferForPlaybackMs" }
        require(bufferForPlaybackAfterRebufferMs >= 0) {
            "bufferForPlaybackAfterRebufferMs must be 0 or more, was $bufferForPlaybackAfterRebufferMs"
        }
        require(minBufferMs >= bufferForPlaybackMs && minBufferMs >= bufferForPlaybackAfterRebufferMs) {
            "minBufferMs ($minBufferMs) must be at least bufferForPlaybackMs ($bufferForPlaybackMs) and " +
                "bufferForPlaybackAfterRebufferMs ($bufferForPlaybackAfterRebufferMs)"
        }
        require(maxBufferMs >= minBufferMs) { "maxBufferMs ($maxBufferMs) must be at least minBufferMs ($minBufferMs)" }
        require(stallTimeoutMs <= 0 || stallTimeoutMs >= MIN_STALL_TIMEOUT_MS) {
            "stallTimeoutMs must be 0 or less to turn the check off, or at least $MIN_STALL_TIMEOUT_MS ms, was $stallTimeoutMs"
        }
        require(targetBufferBytes <= 0 || targetBufferBytes >= MIN_TARGET_BUFFER_BYTES) {
            "targetBufferBytes must be 0 or less for Media3's limit, or at least $MIN_TARGET_BUFFER_BYTES, was $targetBufferBytes"
        }
    }

    private companion object {
        // Below this a clip at 24 fps or a decoder still opening reads as stalled.
        const val MIN_STALL_TIMEOUT_MS = 1_000L

        // Below this a player can't hold a second of 1080p, and Media3 stops loading altogether.
        const val MIN_TARGET_BUFFER_BYTES = 1024 * 1024
    }
}

/**
 * This config with the settings that apply to running players reset to their defaults. Two
 * configs that differ only in those need no new players: [stallTimeoutMs], [reuseDecoder] and
 * [playBeyondDecoderCapabilities] take effect at the next clip or cut.
 */
internal fun GaplessVideoConfig.withoutLiveSettings(): GaplessVideoConfig = copy(
    stallTimeoutMs = 0,
    reuseDecoder = false,
    playBeyondDecoderCapabilities = false,
)
