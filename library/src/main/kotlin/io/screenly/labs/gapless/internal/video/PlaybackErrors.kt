package io.screenly.labs.gapless.internal.video

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException

/** What a video slot should do about a [PlaybackException]. */
internal enum class ErrorAction {
    /** Likely to clear up on its own (network blip, codec reclaimed, audio device change): retry. */
    RETRY,

    /** A live stream fell behind its window: jump back to the live edge. */
    REJOIN_LIVE,

    /** Retrying won't help (bad URL, unsupported media, DRM): report it. */
    FATAL,
}

internal fun classifyError(error: PlaybackException): ErrorAction =
    // The decoder said ahead of time that it can't play this format: retrying fails the same way.
    if (error.exceedsCapabilities()) ErrorAction.FATAL else classifyError(error.errorCode, error.httpStatus())

/** True when a renderer failed on a format its decoder declared to be beyond what it can play. */
internal fun PlaybackException.exceedsCapabilities(): Boolean =
    this is ExoPlaybackException && type == ExoPlaybackException.TYPE_RENDERER &&
        rendererFormatSupport == C.FORMAT_EXCEEDS_CAPABILITIES

/**
 * [httpStatus] is the server's response code for [PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS],
 * when known. Without it a bad status counts as fatal.
 */
internal fun classifyError(errorCode: Int, httpStatus: Int? = null): ErrorAction = when (errorCode) {
    PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> ErrorAction.REJOIN_LIVE

    PlaybackException.ERROR_CODE_UNSPECIFIED,
    PlaybackException.ERROR_CODE_REMOTE_ERROR,
    PlaybackException.ERROR_CODE_TIMEOUT -> ErrorAction.RETRY

    // Timeouts, rate limits and server errors pass; a CDN can return a 503 for one segment.
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
        if (httpStatus != null && (httpStatus == 408 || httpStatus == 429 || httpStatus >= 500)) {
            ErrorAction.RETRY
        } else {
            ErrorAction.FATAL
        }

    // The server answered, and the answer was no.
    PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
    PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
    PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> ErrorAction.FATAL

    // Decoders that exist but could not be opened or were taken away: often a resource limit.
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> ErrorAction.RETRY

    // A renderer's own check failing, such as the placeholder surface a staged clip draws on
    // failing to set up its EGL context, or a surface abandoned under the decoder: a new player
    // usually gets past it.
    PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK -> ErrorAction.RETRY

    else -> when (errorCode / 1000) {
        2 -> ErrorAction.RETRY // remaining IO errors: connection failed, timed out, unspecified
        5 -> ErrorAction.RETRY // audio track errors, e.g. HDMI output switched
        else -> ErrorAction.FATAL
    }
}

/**
 * True when an RTSP stream failed because the player couldn't read its audio. Media3's Opus
 * reader, for one, needs header packets that IP cameras never send, and the whole stream fails
 * on the first audio packet. The stream plays if its audio track is left out.
 */
internal fun Throwable.isUnreadableStreamAudio(): Boolean =
    generateSequence(this) { it.cause }.take(10).any { t ->
        t.stackTrace.any { it.className in RTSP_AUDIO_READERS }
    }

private val RTSP_AUDIO_READERS = listOf("Opus", "Aac", "Mp4a", "Amr", "Pcm", "Ac3")
    .map { "androidx.media3.exoplayer.rtsp.reader.Rtp${it}Reader" }
    .toSet()

/** How many times to retry an error classified as [ErrorAction.RETRY]. */
internal fun retryLimit(errorCode: Int): Int =
    // Damaged media fails at the same spot every time; one retry (on a new player) is enough to
    // rule out a wedged codec.
    if (errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED) 1 else MAX_RETRIES

internal const val MAX_RETRIES = 3

/** The HTTP response code behind this error, if it came from a bad HTTP status. */
internal fun PlaybackException.httpStatus(): Int? {
    var cause: Throwable? = cause
    while (cause != null) {
        if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
        cause = cause.cause
    }
    return null
}

/**
 * True when the error means the device ran out of decoders rather than that the media is bad,
 * which is what happens when a second hardware decoder can't be opened next to the first.
 */
internal fun isDecoderError(errorCode: Int): Boolean = errorCode in setOf(
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
)

internal fun isDecoderResourceError(errorCode: Int): Boolean =
    errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
        errorCode == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED

/**
 * Explains why the media's video can't be shown, or returns null if it can. When no decoder on the
 * device handles the video format, ExoPlayer quietly leaves the video track unselected and plays on
 * with no picture and no error, so this has to be checked by hand.
 *
 * A video beyond what its decoder declares it can play (its size, frame rate or profile) counts as
 * unsupported too unless [beyondCapabilities] allows it. ExoPlayer plays such a video by default,
 * and the decoder may manage a clip or two before it fails to open or hangs.
 *
 * A file with sound and no video track has no video to judge; see [isSoundOnly].
 */
internal fun Tracks.unsupportedVideoMessage(beyondCapabilities: Boolean = false): String? {
    if (!containsType(C.TRACK_TYPE_VIDEO)) return null
    if (isTypeSupported(C.TRACK_TYPE_VIDEO, /* allowExceedsCapabilities = */ beyondCapabilities)) return null
    val format = groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }?.takeIf { it.length > 0 }?.getTrackFormat(0)
    val codec = listOfNotNull(format?.sampleMimeType, format?.codecs).joinToString(" ").ifEmpty { "unknown format" }
    if (isTypeSupported(C.TRACK_TYPE_VIDEO, /* allowExceedsCapabilities = */ true)) {
        return "The device's decoder for this video declares it can't play it (${describe(codec, format)})"
    }
    return "No decoder on this device can play the video ($codec)"
}

/** True for media with sound and no video track, such as an MP3. */
internal fun Tracks.isSoundOnly(): Boolean = !containsType(C.TRACK_TYPE_VIDEO) && containsType(C.TRACK_TYPE_AUDIO)

private fun describe(codec: String, format: Format?): String = buildString {
    append(codec)
    if (format != null && format.width > 0 && format.height > 0) append(", ${format.width}x${format.height}")
    if (format != null && format.frameRate > 0f) append(" at ${"%.0f".format(format.frameRate)} fps")
}
