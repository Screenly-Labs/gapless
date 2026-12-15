package io.screenly.labs.gapless

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import io.screenly.labs.gapless.internal.requireValidHeaders
import io.screenly.labs.gapless.internal.audio.AudioChannel
import io.screenly.labs.gapless.internal.audio.ExoAudioEngine
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A track for [GaplessAudio]: a file or stream with sound, such as background music or an
 * announcement.
 *
 * @property id Identifies the track in events. Stable across calls, like an asset's id.
 * @property uri A local path, `content://` or remote URL, as for a video.
 * @property volume 0.0 (silent) to 1.0 (full, the default), multiplied by [GaplessAudio.volume].
 * @property requestHeaders Sent with each request for the track.
 */
public data class GaplessAudioTrack(
    val id: String,
    val uri: String,
    val volume: Float = 1f,
    val requestHeaders: Map<String, String> = emptyMap(),
)

/** What a track's file says about itself, as far as it says: tags such as ID3, and cover art. */
public data class GaplessAudioInfo(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    /** The cover image's encoded bytes (JPEG or PNG, usually), or null if the file has none. */
    val artwork: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean = other is GaplessAudioInfo &&
        title == other.title && artist == other.artist && album == other.album &&
        artwork.contentEquals(other.artwork)

    override fun hashCode(): Int = listOf(title, artist, album, artwork?.contentHashCode()).hashCode()
}

/** The track [GaplessAudio] is playing now. */
public data class GaplessAudioState(
    val track: GaplessAudioTrack,
    val playbackId: java.util.UUID,
    /** The file's own tags; empty until they have been read, which is usually as it starts. */
    val info: GaplessAudioInfo = GaplessAudioInfo(),
    /** How long the track is, once known; null for a live stream or before it is known. */
    val durationMs: Long? = null,
)

/** What happened to a [GaplessAudioTrack]. Every event names the play it is about by [playbackId]. */
public sealed class GaplessAudioEvent {
    public abstract val track: GaplessAudioTrack
    public abstract val playbackId: java.util.UUID
    public abstract val timestamp: Long

    /** The track started to sound. */
    public data class Started(override val track: GaplessAudioTrack, override val playbackId: java.util.UUID, override val timestamp: Long = System.currentTimeMillis()) : GaplessAudioEvent()

    /** The track played to its end. [Ended] follows. */
    public data class Completed(override val track: GaplessAudioTrack, override val playbackId: java.util.UUID, override val timestamp: Long = System.currentTimeMillis()) : GaplessAudioEvent()

    /** The track stopped sounding: it ended, was replaced, failed or was stopped. */
    public data class Ended(override val track: GaplessAudioTrack, override val playbackId: java.util.UUID, override val timestamp: Long = System.currentTimeMillis()) : GaplessAudioEvent()

    /**
     * The track couldn't be loaded or played. If a track was staged with [GaplessAudio.prepareNext],
     * it plays next; otherwise the channel falls silent.
     */
    public data class Error(override val track: GaplessAudioTrack, override val playbackId: java.util.UUID, val message: String, override val timestamp: Long = System.currentTimeMillis()) : GaplessAudioEvent()
}

/**
 * Sound with no picture: background music or announcements, played apart from any
 * [GaplessPlayer]. Tracks staged with [prepareNext] follow the one playing with no gap
 * between them, as Media3 plays a playlist: an encoder's padding is trimmed where the file
 * records it (MP3 with a LAME or iTunes header, AAC in MP4).
 *
 * Like [GaplessController], it plays what it is asked to and reports what happened through
 * [events]; which track comes next is the app's choice. Create it on the main thread and [close]
 * it when done. Its other calls are safe from any thread: called from another, they run on the
 * main thread, where the player lives, a moment later. It takes no audio focus, so it plays
 * alongside the sound of a player's videos and pages, and nothing pauses it but the app.
 *
 * Several can play at once, for example music in one and announcements in another, with the app
 * lowering the music's [volume] while an announcement plays.
 */
public class GaplessAudio @MainThread constructor(context: Context) : AutoCloseable {
    init {
        // Before the player below is built, which would be left running on a thread of its own.
        check(Looper.myLooper() == Looper.getMainLooper()) { "GaplessAudio must be created on the main thread" }
    }

    private val channel = AudioChannel(ExoAudioEngine(context.applicationContext))

    private val main = Handler(Looper.getMainLooper())

    /**
     * What happened to each track, in order. The latest event is replayed to a new collector, so
     * an app whose collector paused while the screen was off (`repeatOnLifecycle`) still hears of
     * the track that started meanwhile, and can stage the next one.
     */
    public val events: SharedFlow<GaplessAudioEvent> get() = channel.events

    /** The track playing now, with what its file says about itself; null when silent. */
    public val current: StateFlow<GaplessAudioState?> get() = channel.current

    /**
     * How far into the current track playback is, in milliseconds; 0 when silent. From another
     * thread it waits up to a second for the main thread to read it, and gives 0 if it can't.
     */
    public val positionMs: Long get() = if (onMain()) channel.positionMs else readOnMain { channel.positionMs } ?: 0L

    /** The volume of everything this channel plays, 0.0 to 1.0, multiplying each track's own. */
    public var volume: Float
        get() = channel.volume
        set(value) {
            require(value in 0f..1f) { "Volume $value is outside 0.0..1.0" }
            runOnMain { channel.volume = value }
        }

    /**
     * Plays [track] now, cutting off what was playing. A track staged with [prepareNext] is
     * forgotten.
     *
     * @throws IllegalArgumentException for a blank id or uri, a volume outside 0..1 or malformed
     * request headers.
     */
    public fun play(track: GaplessAudioTrack) {
        validate(track)
        runOnMain { channel.play(track) }
    }

    /**
     * Stages [track] to play straight after the current one ends, with no gap. A track staged
     * earlier is replaced. With nothing playing, it plays at once.
     *
     * @throws IllegalArgumentException as for [play].
     */
    public fun prepareNext(track: GaplessAudioTrack) {
        validate(track)
        runOnMain { channel.prepareNext(track) }
    }

    /** Stops the sound and forgets the current and staged tracks. [play] starts again. */
    public fun stop() {
        runOnMain { channel.stop() }
    }

    /** Stops the sound and releases the player. The channel can't be used after this. */
    override fun close() {
        runOnMain { channel.close() }
    }

    private fun onMain() = Looper.myLooper() == Looper.getMainLooper()

    // Media3 throws when a player is used off the thread it was built on: an hourly announcement
    // from a timer would otherwise crash the app the first time it ran.
    private fun runOnMain(block: () -> Unit) {
        if (onMain()) block() else main.post(block)
    }

    private fun <T> readOnMain(read: () -> T): T? {
        var result: T? = null
        val done = CountDownLatch(1)
        main.post {
            try {
                result = read()
            } finally {
                done.countDown()
            }
        }
        return if (done.await(1, TimeUnit.SECONDS)) result else null
    }

    private fun validate(track: GaplessAudioTrack) {
        require(track.id.isNotBlank()) { "Track with uri \"${track.uri}\" has a blank id" }
        require(track.uri.isNotBlank()) { "Track \"${track.id}\" has a blank uri" }
        require(track.volume in 0f..1f) { "Track \"${track.id}\" volume ${track.volume} is outside 0.0..1.0" }
        requireValidHeaders("Track \"${track.id}\"", track.requestHeaders)
    }
}
