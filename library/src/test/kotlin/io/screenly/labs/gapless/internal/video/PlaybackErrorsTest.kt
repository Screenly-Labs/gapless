package io.screenly.labs.gapless.internal.video

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlaybackException
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PlaybackErrorsTest {

    @Test
    fun `transient failures are retried`() {
        listOf(
            PlaybackException.ERROR_CODE_UNSPECIFIED,
            PlaybackException.ERROR_CODE_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        ).forEach { assertEquals(ErrorAction.RETRY, classifyError(it), "code $it") }
    }

    @Test
    fun `failures retrying can't fix are reported at once`() {
        listOf(
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DRM_UNSPECIFIED,
            PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED,
        ).forEach { assertEquals(ErrorAction.FATAL, classifyError(it), "code $it") }
    }

    @Test
    fun `a renderer's failed runtime check is retried on a new player`() {
        assertEquals(ErrorAction.RETRY, classifyError(PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK))
    }

    @Test
    fun `server errors and rate limits are retried, other bad statuses are not`() {
        val code = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        listOf(408, 429, 500, 502, 503, 504).forEach {
            assertEquals(ErrorAction.RETRY, classifyError(code, it), "status $it")
        }
        listOf(400, 401, 403, 404, 410).forEach {
            assertEquals(ErrorAction.FATAL, classifyError(code, it), "status $it")
        }
        assertEquals(ErrorAction.FATAL, classifyError(code, null))
    }

    @Test
    fun `damaged media gets a single retry`() {
        assertEquals(1, retryLimit(PlaybackException.ERROR_CODE_DECODING_FAILED))
        assertEquals(MAX_RETRIES, retryLimit(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        assertEquals(MAX_RETRIES, retryLimit(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
    }

    @Test
    fun `a live stream behind its window rejoins the live edge`() {
        assertEquals(ErrorAction.REJOIN_LIVE, classifyError(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW))
    }

    @Test
    fun `only decoder exhaustion counts as a resource error`() {
        assertTrue(isDecoderResourceError(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        assertTrue(isDecoderResourceError(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED))
        assertFalse(isDecoderResourceError(PlaybackException.ERROR_CODE_DECODING_FAILED))
        assertFalse(isDecoderResourceError(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
    }

    private val uhdAvc = Format.Builder()
        .setSampleMimeType(MimeTypes.VIDEO_H264).setCodecs("avc1.640033").setWidth(3840).setHeight(2160).setFrameRate(30f).build()

    private fun videoTracks(support: Int) =
        Tracks(listOf(Tracks.Group(TrackGroup(uhdAvc), false, intArrayOf(support), booleanArrayOf(false))))

    @Test
    fun `a video beyond what its decoder declares is refused unless allowed`() {
        val tracks = videoTracks(C.FORMAT_EXCEEDS_CAPABILITIES)
        val message = tracks.unsupportedVideoMessage()
        assertEquals("The device's decoder for this video declares it can't play it (video/avc avc1.640033, 3840x2160 at 30 fps)", message)
        assertNull(tracks.unsupportedVideoMessage(beyondCapabilities = true))
    }

    @Test
    fun `a video the decoder handles passes, and one with no decoder is refused either way`() {
        assertNull(videoTracks(C.FORMAT_HANDLED).unsupportedVideoMessage())
        val none = videoTracks(C.FORMAT_UNSUPPORTED_SUBTYPE)
        assertEquals("No decoder on this device can play the video (video/avc avc1.640033)", none.unsupportedVideoMessage(beyondCapabilities = true))
    }

    @Test
    fun `a file with sound and no video is sound only, not unsupported video`() {
        val mp3 = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_MPEG).build()
        val audioOnly = Tracks(listOf(Tracks.Group(TrackGroup(mp3), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))))
        assertNull(audioOnly.unsupportedVideoMessage())
        assertTrue(audioOnly.isSoundOnly())
        assertFalse(videoTracks(C.FORMAT_HANDLED).isSoundOnly())
        assertFalse(Tracks.EMPTY.isSoundOnly(), "tracks not known yet")
    }

    private fun rendererError(code: Int, support: Int) = ExoPlaybackException.createForRenderer(
        IllegalStateException("codec"), "video", 0, uhdAvc, support, false, code,
    )

    @Test
    fun `a decoder error on a format beyond the decoder's capabilities is not retried`() {
        // As an AV1 decoder on an Allwinner H616 box reported it, four times over, before this.
        val error = rendererError(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED, C.FORMAT_EXCEEDS_CAPABILITIES)
        assertTrue(error.exceedsCapabilities())
        assertEquals(ErrorAction.FATAL, classifyError(error))
    }

    @Test
    fun `a decoder error on a format the decoder handles is still retried`() {
        val error = rendererError(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED, C.FORMAT_HANDLED)
        assertFalse(error.exceedsCapabilities())
        assertEquals(ErrorAction.RETRY, classifyError(error))
    }

    @Test
    fun `an error from an RTSP audio reader is recognised anywhere in the cause chain`() {
        val fromReader = IllegalArgumentException("ID Header missing").apply {
            stackTrace = arrayOf(
                StackTraceElement("com.google.common.base.Preconditions", "checkArgument", null, 1),
                StackTraceElement("androidx.media3.exoplayer.rtsp.reader.RtpOpusReader", "consume", null, 90),
            )
        }
        val wrapped = PlaybackException("Source error", RuntimeException(fromReader), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        assertTrue(wrapped.isUnreadableStreamAudio())

        val video = IllegalStateException().apply {
            stackTrace = arrayOf(StackTraceElement("androidx.media3.exoplayer.rtsp.reader.RtpH264Reader", "consume", null, 1))
        }
        assertFalse(PlaybackException("Source error", video, PlaybackException.ERROR_CODE_IO_UNSPECIFIED).isUnreadableStreamAudio())
        assertFalse(PlaybackException("x", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED).isUnreadableStreamAudio())
    }
}
