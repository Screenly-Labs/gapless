package io.screenly.labs.gapless.internal.video

import io.screenly.labs.gapless.GaplessEvent
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.TextureView
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Timeline
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import io.screenly.labs.gapless.GaplessVideoConfig
import io.screenly.labs.gapless.internal.ContentSize
import io.screenly.labs.gapless.internal.Engine
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.PlaybackItem
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * A/B video engine backed by two [ExoPlayer]s, one per slot. The next clip is staged and rendered
 * on the hidden player, then [play] flips the visible slot for a seamless cut.
 *
 * This class owns the two slots: what is loaded in each, which one is playing, and how a clip gets
 * from staged to on screen to gone. Each of the jobs around that has a class of its own, which
 * reads the slots through [VideoSlots] and asks for changes through callbacks:
 *
 * - [VideoSurfaces]: where the slots draw, and on a shared SurfaceView who has it.
 * - [StartWatch]: when the clip that was played really starts moving.
 * - [DecoderLeases]: the decoders the slots hold from the budget the players share.
 * - [RetrySchedule]: counting and delaying retries.
 * - [StallWatchdog]: a playing clip that stops advancing.
 * - [LargeVideoGuard]: how many decoders the players hold at once for clips above 1080p.
 * - [TimelineSync]: keeping a clip on a timeline of the host's clock.
 *
 * Failures are handled per slot before anything is reported:
 * - Transient errors (network, decoder reclaimed or failing to open, audio output) are retried
 *   with a growing delay; the last retry rebuilds the slot's ExoPlayer in case the old one is
 *   wedged. Only when retries run out is the error reported.
 * - A live stream that fell behind its window rejoins the live edge.
 * - Video with no decoder on the device is reported at once instead of playing with no picture.
 * - Some devices can't open a second hardware decoder while one is in use. The clip that failed
 *   then gets a hard cut: it opens its decoder only after the outgoing one releases it, and the
 *   outgoing clip's last frame stays up until it draws. The next clip is staged as usual.
 * - A playing clip that stops advancing for [GaplessVideoConfig.stallTimeoutMs], or advances
 *   with no new frame on screen for as long, is restarted.
 * - A decoder that opens and draws nothing within [FIRST_FRAME_TIMEOUT_MS] counts as one that
 *   failed to open: a staged clip is parked for a hard cut, a clip being cut to is retried.
 */
@OptIn(UnstableApi::class)
internal class DualVideoStateMachine(
    private val context: Context,
    private var config: GaplessVideoConfig = GaplessVideoConfig(),
    /** The decoders this engine shares with other players. The default counts nothing. */
    decoderBudget: DecoderBudget = DecoderBudget(DecoderBudget.UNLIMITED),
    /** Draw on SurfaceViews, not TextureViews. See [GaplessVideoConfig.surfaceView]. */
    surfaceView: Boolean = false,
    /** Limits decoders for clips above 1080p across the players sharing it. The default doesn't. */
    private val largeGuard: LargeVideoGuard = LargeVideoGuard(LargeVideoGuard.UNLIMITED),
    /** Where to report frames, cuts and decoders, for measuring playback; null for nowhere. */
    private val diagnostics: VideoProbe? = null,
    /**
     * Creates each slot's player; tests substitute a scripted one. The last argument gives the
     * headers to send with every request the player makes, read as each request is opened, and
     * the looper is the one the player does its playback work on.
     */
    private val createExoPlayer: (Context, GaplessVideoConfig, () -> Map<String, String>, Looper) -> ExoPlayer =
        { c, cfg, headers, looper -> defaultExoPlayer(c, cfg, headers, looper, diagnostics?.let { it::frameShown }) },
) : Engine<PlaybackItem.Video> {

    // --- The slots ---

    private val handler = Handler(Looper.getMainLooper())

    private var released = false

    /** The slot the controller treats as playing. Normally also the visible one. */
    private var currentSlot = 0

    private val inactiveSlot: Int
        get() = 1 - currentSlot

    /** Everything the engine keeps about one slot and the clip loaded there. */
    private class SlotState {
        /** The clip loaded here, or null when the slot is empty. */
        var item: PlaybackItem.Video? = null

        /** Bumped whenever the item changes, so delayed work for the old item does nothing. */
        var generation = 0L

        /** The clip's decoder is opened only at its cut, a hard cut. */
        var deferred = false

        /** Why the cut to a deferred clip is a hard cut, logged at the cut for the soak report. */
        var hardCutReason: String? = null

        /** The request headers of the clip loaded here. Read on the loading threads. */
        @Volatile var requestHeaders: Map<String, String> = emptyMap()

        /** Whether the clip can be shown now. */
        var ready = false

        /** When the player last released a frame, zero for none since the clip was loaded. Written on the playback thread. */
        val lastFrameAt = AtomicLong(0L)

        /** When the video decoder last opened, zero while it has none. */
        var decoderOpenedAt = 0L

        /** A clip cut away from on a shared SurfaceView, paused until the slot is cleared. */
        var holding = false

        /** The clip plays without its audio, which the player couldn't read; see [isUnreadableStreamAudio]. */
        var audioDropped = false

        /** The clip has sound and no video track; the player shows its background while it plays. */
        var soundOnly = false

        /** The staged clip was found waiting on a source that sends nothing; logged once. */
        var starvedLogged = false

        /** A crash on the playback thread has been posted to the main thread and not yet handled. */
        val crashPending = AtomicBoolean(false)

        /**
         * The slot's player was released with no new one, because building it failed (out of
         * memory or threads, most likely). The next clip loaded here tries again.
         */
        var playerDead = false

        /** What the slot's player's listeners reach the engine through; see [buildPlayer]. */
        var link: EngineLink? = null
    }

    private val state = arrayOf(SlotState(), SlotState())

    /** During a hard cut, the slot to show once it draws its first frame; -1 otherwise. */
    private var pendingFlip = -1

    /** Whether the incoming clip of the current hard cut has had its quick decoder retry. */
    private var cutRetryUsed = false

    // Video has left the screen for an image or a page, and its slots are being released.
    private var retired = false

    /** The last clip [onCompleted] was called for, so a repeated end isn't reported twice. */
    private var completedId: UUID? = null

    private val largeSlots = LargeSlots(largeGuard)

    /** With [GaplessVideoConfig.reuseDecoder]: the staged clip that is to share the player of the clip on screen. */
    private sealed interface Reuse {
        object None : Reuse

        /**
         * Opened in the other slot with its tracks off, to read its formats before deciding
         * whether it can be queued behind the clip on screen; see onTracksChanged.
         */
        class Probing(val item: PlaybackItem.Video, var checks: Int = 0) : Reuse

        /**
         * Staged behind the clip on screen, in the same player, and whether it has been played.
         * Played or not, the player plays on into it when the clip before ends: paused there, it
         * would stop decoding ahead, and the cut would hold the last frame for a quarter of a
         * second and skip the new clip's first frames.
         */
        class Queued(val item: PlaybackItem.Video, var played: Boolean = false) : Reuse
    }

    private var reuse: Reuse = Reuse.None
    private val queued: PlaybackItem.Video? get() = (reuse as? Reuse.Queued)?.item
    private val probing: PlaybackItem.Video? get() = (reuse as? Reuse.Probing)?.item

    /** How the clip on screen got there, when it was through its own player's list. */
    private sealed interface Arrival {
        /** By a cut from the other slot, or one of the two below that is done with. */
        object Cut : Arrival

        /** The player moved on to it, queued, before it was played; its start is reported once it is. */
        class PlayedOnto(val item: PlaybackItem.Video) : Arrival

        /** Cut to by a seek on its own player, it waits paused for its first frame; see onFirstFrame. */
        object SeekHold : Arrival
    }

    private var arrival: Arrival = Arrival.Cut
    private val playedOnto: PlaybackItem.Video? get() = (arrival as? Arrival.PlayedOnto)?.item
    private val seekHold: Boolean get() = arrival === Arrival.SeekHold

    /** The clip on screen is going: so is what was queued behind it, and how it arrived. */
    private fun forgetReuse() {
        if (reuse is Reuse.Queued) reuse = Reuse.None
        arrival = Arrival.Cut
    }

    private val slots = object : VideoSlots {
        override val released get() = this@DualVideoStateMachine.released
        override val currentSlot get() = this@DualVideoStateMachine.currentSlot
        override fun player(slot: Int) = players[slot]
        override fun item(slot: Int) = state[slot].item
        override fun generation(slot: Int) = state[slot].generation
        override fun isDeferred(slot: Int) = state[slot].deferred
    }

    // --- The parts ---

    private val surfaces: VideoSurfaces =
        when {
            config.compositor -> try {
                GlCompositor(context, diagnostics?.let { d -> { r: Long, f: Long -> d.frameDrawn(r, f) } })
            } catch (e: RuntimeException) {
                Log.w(VIDEO_TAG, "The compositor couldn't set up OpenGL; this player draws video on TextureViews", e)
                TextureSurfaces(context)
            }
            // Said once per player built: an app that set it for a device whose SurfaceView loses
            // memory at every move would otherwise go on losing it, unaware.
            config.surfaceControlLayers && !surfaceView -> {
                Log.w(VIDEO_TAG, "surfaceControlLayers is set but unused: it applies only with surfaceView, on a player that isn't rotated")
                TextureSurfaces(context)
            }
            config.surfaceControlLayers && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q -> {
                Log.w(VIDEO_TAG, "surfaceControlLayers is set but needs Android 10; this player shares one SurfaceView between its decoders")
                SharedSurface(context, slots, handler)
            }
            surfaceView && config.surfaceControlLayers && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                SurfaceControlLayers(context)
            surfaceView -> SharedSurface(context, slots, handler)
            else -> TextureSurfaces(context)
        }

    private val starts = StartWatch(
        slots,
        handler,
        afterFramesShown = { slot, then -> surfaces.afterFramesShown(slot, FRAMES_BEFORE_START_REPORT, then) },
    ) { playbackId, startedAt ->
        onStarted?.invoke(playbackId, startedAt)
    }

    private val leases = DecoderLeases(
        budget = decoderBudget,
        onRevoked = ::onDecoderRevoked,
    )

    private val retries = RetrySchedule(slots, handler, ::retry)


    /** Tracks the current clip's progress: refills its retry budget, and catches stalls. */
    private val watchdog = StallWatchdog(
        slots, handler, config.stallTimeoutMs,
        lastFrameAt = { slot -> state[slot].lastFrameAt.get() },
        onProgress = retries::forgiveAfterProgress,
        onStall = ::onStall,
    )

    private val timeline = TimelineSync(slots, handler) { slot, item ->
        pendingFlip == -1 && !state[slot].deferred && !starts.isAwaiting(item.playbackId)
    }

    // --- The players ---

    // Each player works on a thread of ours, where an exception that escapes Media3 is caught.
    private val playbackThreads = Array(2) { slot -> newPlaybackThread(slot) }

    private fun newPlaybackThread(slot: Int): PlaybackThread {
        lateinit var thread: PlaybackThread
        thread = PlaybackThread("GaplessPlayback-$slot") { error ->
            handler.post {
                // From a thread already replaced, as a message still due on it when it was told to
                // quit: the slot's new player is fine.
                if (playbackThreads[slot] !== thread) {
                    Log.w(VIDEO_TAG, "Slot $slot: a replaced playback thread threw: $error")
                } else if (state[slot].crashPending.compareAndSet(false, true)) {
                    onPlaybackThreadCrash(slot, error)
                }
            }
        }
        return thread
    }

    // Both or neither: a second player that fails to build (out of memory or threads) would leave
    // the first one, and both started threads, running with nothing to release them.
    private val players = try {
        arrayOf(buildPlayer(0), buildPlayer(1))
    } catch (e: Throwable) {
        state.forEach { it.link?.engine = null }
        runCatching { surfaces.release() }
        playbackThreads.forEach { it.quit() }
        throw e
    }

    private val onLargeTaken: () -> Unit = { holdBackLarge() }

    /** This engine's watch of the frames its TextureViews draw, for [diagnostics]. */
    private var textureWatch: Any? = null

    init {
        players.forEachIndexed { slot, p -> surfaces.onPlayerBuilt(slot, p) }
        largeSlots.addListener(onLargeTaken)
        // On TextureViews the frames drawn can be read from the view on screen.
        if (diagnostics != null && !surfaces.shared) {
            textureWatch = diagnostics.watchTextures { surfaces.views[surfaces.shownOn(renderState.activeSlot)] as? TextureView }
        }
    }

    // --- What the player draws ---

    var renderState by mutableStateOf(
        DualVideoPlayerState(
            viewA = surfaces.views[0],
            viewB = surfaces.views[1],
            surfaceView = surfaces.shared,
            activeSlot = 0,
        )
    )
        private set

    var onError: ((String) -> Unit)? = null
    var onPreloadError: ((assetId: String, message: String) -> Unit)? = null

    /**
     * The clip passed to [play] has started moving on screen. startedAt is the wall-clock time its
     * position was zero. With audio on this can be a few hundred milliseconds after [play], while
     * the audio output starts.
     */
    var onStarted: ((playbackId: UUID, startedAt: Long) -> Unit)? = null

    /** The clip on screen reached its end. Reported once per play. */
    var onCompleted: ((playbackId: UUID) -> Unit)? = null

    /** A clip is being retried after a fault; see [GaplessEvent.Recovered]. */
    var onRecovered: ((playbackId: UUID, cause: GaplessEvent.Recovered.Cause, attempt: Int, otherDecoderOpen: Boolean, message: String) -> Unit)? = null

    override val isStagedReady: Boolean
        get() = queued != null || playedOnto != null || state[inactiveSlot].ready

    /**
     * Whether the clip with [playbackId] can be put on screen here within the shared budget. A clip
     * queued on the decoder of the clip on screen needs no other. See [DecoderLeases.canPlay].
     */
    fun canPlay(playbackId: UUID? = null): Boolean =
        (playbackId != null && (queued?.playbackId == playbackId || playedOnto?.playbackId == playbackId)) ||
            leases.canPlay()

    @Composable
    fun Content(modifier: Modifier, visible: Boolean) {
        DualVideoPlayer(state = renderState, modifier = modifier, visible = visible)
    }

    // --- Staging a clip ---

    /** The clip on screen and how far into it it is, or null with none playing. */
    fun position(): Pair<UUID, Long>? {
        val item = state[currentSlot].item ?: return null
        if (state[currentSlot].deferred || pendingFlip != -1) return null
        return item.playbackId to players[currentSlot].currentPosition
    }

    /** Whether video is drawn beneath the window: on a SurfaceView, the compositor's included. */
    val drawsBeneath: Boolean get() = surfaces.shared

    /** How far the player is turned, in degrees clockwise. */
    fun updateRotation(degrees: Int) = surfaces.updateRotation(degrees)

    /**
     * Takes the settings of [config] that apply without new players; see
     * [GaplessVideoConfig.withoutLiveSettings]. The others must be what this engine was built with.
     */
    fun updateConfig(config: GaplessVideoConfig) {
        this.config = config
        watchdog.timeoutMs = config.stallTimeoutMs
    }

    override fun prepare(item: PlaybackItem.Video) {
        if (queued?.playbackId == item.playbackId && canQueue(item)) return
        if (probing?.playbackId == item.playbackId && isProbing(item)) return
        unqueue()
        reuse = Reuse.None
        if (canQueue(item)) {
            // Its formats decide; the other slot reads them without opening a decoder.
            load(inactiveSlot, item, probe = true)
            return
        }
        load(inactiveSlot, item)
    }

    /**
     * Whether, with [GaplessVideoConfig.reuseDecoder], [item] could be queued behind the clip on
     * screen in the same player, formats aside. A clip that can't takes the usual way: staged in
     * the other slot.
     */
    private fun canQueue(item: PlaybackItem.Video): Boolean {
        if (!config.reuseDecoder || retired || pendingFlip != -1 || (reuse as? Reuse.Queued)?.played == true) return false
        val slot = currentSlot
        if (state[slot].soundOnly) return false
        val playing = state[slot].item ?: return false
        if (state[slot].deferred || !isProgressive(playing) || !isProgressive(item)) return false
        // The player loads both clips with one set of headers, and switches audio on or off for
        // both at once.
        if (playing.requestHeaders != item.requestHeaders) return false
        if ((playing.volume <= 0f) != (item.volume <= 0f)) return false
        // A looping clip repeats its whole player, so it can't share one with another clip. A queued
        // clip starts at its beginning, so one that should start elsewhere takes the other slot.
        if (playing.timeline?.loop == true || item.timeline?.loop == true) return false
        if (item.startPositionMs != null) return false
        val p = players[slot]
        // An ended player doesn't move on by itself; the clip takes the other slot.
        return p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED
    }

    private fun isProbing(item: PlaybackItem.Video): Boolean {
        val slot = inactiveSlot
        return state[slot].item?.playbackId == item.playbackId && state[slot].deferred
    }

    /** Queues [item] behind the clip on screen, in the same player. */
    private fun queue(item: PlaybackItem.Video) {
        unqueue()
        // A clip staged in the other slot holds a decoder this one doesn't need. One still held
        // on a shared surface after a cut is cleared on its own; see releaseSlot().
        val other = inactiveSlot
        if (state[other].item != null && !state[other].holding) clearSlot(other, keepFrame = true)
        players[currentSlot].addMediaItem(buildMediaItem(item))
        reuse = Reuse.Queued(item)
    }

    /**
     * The clip being probed in [slot] listed its tracks. It is queued if it can play on the
     * decoders of the clip on screen, and otherwise staged in [slot] as usual. Returns false
     * while the tracks don't tell yet.
     */
    private fun decideProbe(slot: Int, tracks: Tracks): Boolean {
        val probe = reuse as? Reuse.Probing ?: return false
        val item = probe.item
        if (slot != inactiveSlot || !isProbing(item)) return false
        val p = players[currentSlot]
        val shares = sharesDecoders(p.videoFormat, p.audioFormat, tracks, muted = item.volume <= 0f)
        if (shares == null) {
            // The clip on screen has no formats right now, during a retry of its own say, and the
            // probe's tracks won't be listed again: look again shortly, and after a few seconds
            // stage the clip on its own decoder rather than leave it waiting.
            if (probe.checks++ < MAX_PROBE_CHECKS) {
                handler.postDelayed({ if (reuse === probe) decideProbe(slot, players[slot].currentTracks) }, PROBE_RECHECK_MS)
                return false
            }
            Log.i(VIDEO_TAG, "Slot $slot (${item.assetId}): the clip on screen shows no formats; staged on its own decoder")
            reuse = Reuse.None
            load(slot, item)
            return true
        }
        reuse = Reuse.None
        if (shares && canQueue(item)) {
            queue(item)
        } else {
            Log.i(VIDEO_TAG, "Slot $slot (${item.assetId}): formats differ from the clip on screen; staged on its own decoder")
            load(slot, item)
        }
        return true
    }

    /** Takes the queued clip, if any, out of the player of the clip on screen. */
    private fun unqueue() {
        val item = queued ?: return
        reuse = Reuse.None
        val p = players[currentSlot]
        val index = indexOf(p, item)
        if (index >= 0 && index != p.currentMediaItemIndex) p.removeMediaItem(index)
    }

    private fun indexOf(p: ExoPlayer, item: PlaybackItem.Video): Int {
        val id = item.playbackId.toString()
        return (0 until p.mediaItemCount).firstOrNull { p.getMediaItemAt(it).mediaId == id } ?: -1
    }

    /** Lets go of the staged clip with [playbackId], which is not going to be played. */
    fun dropStaged(playbackId: UUID) {
        if (queued?.playbackId == playbackId) {
            unqueue()
            return
        }
        val slot = inactiveSlot
        if (state[slot].item?.playbackId == playbackId) clearSlot(slot, keepFrame = true)
    }

    /**
     * Loads [item] into [slot], paused. A clip that gets no decoder yet is parked for a hard cut.
     * With [probe] it is only opened, with its tracks off, so its formats can be read.
     */
    private fun load(slot: Int, item: PlaybackItem.Video, probe: Boolean = false) {
        if (state[slot].playerDead && !rebuildDeadPlayer(slot)) {
            resetSlot(slot, item)
            fail(slot, "No player could be built for this clip")
            return
        }
        resetSlot(slot, item)
        layOut(slot, item)
        setMedia(slot, item)

        // With nothing playing here this clip is the one about to be on screen, so it counts as
        // playing and gets a decoder. A clip staged behind another gets one only if the device
        // runs two at once and one is spare.
        val behindAnother = slot != currentSlot && state[currentSlot].item != null
        // A clip above 1080p is staged with a decoder only while the guard has room for it. One
        // of unknown size, while a large clip holds a decoder, is opened without one to read its
        // size first; see onTracksChanged.
        val heldBack = behindAnother && largeSlots.mustWait(slot)
        if (probe) {
            reuse = Reuse.Probing(item)
            state[slot].hardCutReason = "played before its formats were read"
            state[slot].deferred = true
            openAhead(slot)
            return
        }
        if (heldBack || !leases.acquire(slot, playing = !behindAnother)) {
            // Reported ready so the cut is not held up; play() opens the decoder once the
            // outgoing clip has let go of its own.
            state[slot].hardCutReason = when {
                heldBack -> "another clip above 1080p holds a decoder"
                else -> "decoder limit"
            }
            largeSlots.setSizing(slot, heldBack && largeSlots.isLarge(slot) == null)
            state[slot].deferred = true
            setReady(slot, true)
            openAhead(slot)
            syncLarge(slot)
            return
        }
        players[slot].prepare()
        syncLarge(slot)
        watchFirstFrame(slot)
    }

    /** Forgets everything about the clip [slot] held, for [item] to be loaded there. */
    private fun resetSlot(slot: Int, item: PlaybackItem.Video) {
        if (slot == currentSlot) forgetReuse()
        state[slot].generation++
        retries.reset(slot)
        state[slot].item = item
        countFrom(slot)
        state[slot].deferred = false
        state[slot].holding = false
        state[slot].audioDropped = false
        state[slot].soundOnly = false
        state[slot].starvedLogged = false
        leases.release(slot)
        setReady(slot, false)
        state[slot].lastFrameAt.set(0L)
        state[slot].decoderOpenedAt = 0L
        largeSlots.reset(slot, item.sizeHint)
    }

    /** Lays [slot]'s view out for [item], unless the slot is still on screen in a hard cut. */
    private fun layOut(slot: Int, item: PlaybackItem.Video) {
        // During a hard cut the inactive slot is still the one on screen; leave its layout alone.
        val frozen = isFrozen(slot)
        if (!frozen) {
            // A clip of no declared size keeps the slot's layout until the decoder reports its
            // size: the slot is hidden until its cut, and clearing the size would lay the player
            // out twice while the clip on screen plays, costing a slow TV frames of it. Only a
            // slot that holds no layout of a clip's waits without one.
            if (item.sizeHint != null || !surfaces.drawnByApp) setSize(slot, item.sizeHint)
            setFraming(slot, item.framing)
        }
        surfaces.ensureOwnView(slot, keepShown = frozen)
        if (renderState.blankSlot == slot && !frozen) renderState = renderState.copy(blankSlot = -1)
        syncViews()
    }

    /** Gives [slot]'s player [item]'s media, paused and muted, without opening a decoder. */
    private fun setMedia(slot: Int, item: PlaybackItem.Video) {
        state[slot].requestHeaders = item.requestHeaders
        val p = players[slot]
        p.volume = 0f
        p.setPlaybackSpeed(1f)
        setTracksOff(slot, false)
        p.setMedia(item, item.startPositionMs)
        // A clip looping on its timeline repeats in its own player, on its own decoder.
        p.repeatMode = if (item.timeline?.loop == true) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        p.playWhenReady = false
    }

    /** Tells the guard whether [slot] holds a decoder for a clip above 1080p. */
    private fun syncLarge(slot: Int) {
        largeSlots.holdsDecoder(slot, state[slot].item != null && !state[slot].deferred)
    }

    /**
     * Parks the staged clip if it is above 1080p and the guard has no room for its decoder: a
     * large clip took a decoder since it was staged, here or in another player.
     */
    private fun holdBackLarge() {
        val slot = inactiveSlot
        if (released || state[currentSlot].item == null || state[slot].item == null) return
        if (state[slot].deferred || slot == pendingFlip || largeSlots.isLarge(slot) != true) return
        if (largeSlots.hasRoom(slot)) return
        Log.w(VIDEO_TAG, "Slot $slot (${state[slot].item?.assetId}): another clip above 1080p holds a decoder; its cut will be a hard cut")
        park(slot, "another clip above 1080p holds a decoder")
    }

    /**
     * Gives a clip that was parked only until its size was known a decoder after all: it is not
     * above 1080p, or the guard has room for it.
     */
    private fun unparkSized(slot: Int) {
        if (!state[slot].deferred || slot == pendingFlip) return
        if (slot == currentSlot || state[currentSlot].item == null) return
        if (!leases.acquire(slot, playing = false)) return
        state[slot].deferred = false
        setReady(slot, false)
        setTracksOff(slot, false)
        syncLarge(slot)
        watchFirstFrame(slot)
    }

    /**
     * Opens a parked clip's source with every track switched off: the file or stream is opened and
     * its header read, but no decoder is. The cut then only has to open the decoder.
     */
    private fun openAhead(slot: Int) {
        setTracksOff(slot, true)
        players[slot].prepare()
    }

    private fun setTracksOff(slot: Int, off: Boolean) {
        players[slot].setTracksOff(off, muted = (state[slot].item?.volume ?: 0f) <= 0f || state[slot].audioDropped)
    }

    /**
     * Parks [slot]'s staged clip without a decoder; play() opens it at the cut. The player keeps
     * its media item for that later prepare(). Bumping the generation drops any retry still queued
     * for it, which would reopen a decoder.
     */
    private fun park(slot: Int, reason: String) {
        state[slot].hardCutReason = reason
        players[slot].stop()
        state[slot].generation++
        retries.reset(slot)
        state[slot].deferred = true
        leases.release(slot)
        setReady(slot, true)
        syncLarge(slot)
        // stop() closed the source too. Opened again now, with no decoder, the cut doesn't have
        // to open it while the outgoing clip's last frame is held.
        openAhead(slot)
    }

    /** Another player's clip on screen needed the decoder [slot]'s staged clip was holding. */
    private fun onDecoderRevoked(slot: Int) {
        if (state[slot].item == null) return
        Log.w(VIDEO_TAG, "Slot $slot (${state[slot].item?.assetId}): decoder given to another player; its cut will be a hard cut")
        park(slot, "decoder given to another player")
    }

    // --- Cutting to a clip ---

    override fun play(item: PlaybackItem.Video) {
        if (playedOnto?.playbackId == item.playbackId && !retired) {
            diagnostics?.cut(item.playbackId, VideoProbe.Cut.Queued)
            arrival = Arrival.Cut
            if (players[currentSlot].playbackState == Player.STATE_ENDED) {
                // The player moved on to this clip and played it to its end before the cut was
                // asked for. No frame is coming to report its start, and the Completed it sent went
                // to a controller that didn't play it yet: both are reported now, so the host
                // moves on instead of waiting on a frozen last frame.
                onStarted?.invoke(item.playbackId, System.currentTimeMillis())
                onCompleted?.invoke(item.playbackId)
                return
            }
            expectQueuedStart(currentSlot, item)
            return
        }
        arrival = Arrival.Cut
        // Played before its formats were read: it is opened at the cut, as a parked clip is.
        if (reuse is Reuse.Probing) reuse = Reuse.None
        if (queued?.playbackId == item.playbackId && !retired) {
            playQueued()
            return
        }
        unqueue()
        val target = inactiveSlot
        val old = currentSlot
        // Whether a clip of this engine is what the player shows now, to be cut away from.
        val replacesClip = state[old].item != null && !retired
        retired = false

        if (state[target].item?.playbackId != item.playbackId) load(target, item)

        val p = players[target]
        // Before the clip starts, so that the first frame released, which reports the start, is
        // one on the screen. A parked clip gets the surface once the outgoing one has let go.
        surfaces.clearStill(target)
        val placed = placeOnTimeline(target, item)
        val startsOver = (!state[target].deferred && surfaces.give(target)) || placed
        p.volume = item.volume
        // A parked clip has no tracks to render, so it is ready at once and its clock would run
        // while hardCut() rebinds the views and opens its decoder: the frames due by then would be
        // skipped. hardCut() starts it once its first frame is drawn.
        starts.expect(target, item.playbackId, afterReady = startsOver, afterShown = surfaces.drawnByApp && !state[target].soundOnly)
        currentSlot = target
        if (!state[target].deferred) {
            // A staged clip on a TextureView is shown once the window draws the swap of views, and
            // a slow TV took 60 to 100 ms to get there. Running meanwhile, the clip released frames
            // that no draw picked up: it went from its first frame to its fourth. It waits on its
            // first frame until the swap is drawn, then runs. On a SurfaceView the wait is none and
            // this runs at once, so it comes after currentSlot is set.
            val generation = state[target].generation
            surfaces.afterNextDraw {
                if (!released && state[target].generation == generation && target == currentSlot) {
                    players[target].playWhenReady = true
                }
            }
        }
        watchdog.reset()
        watchdog.start()
        if (item.timeline != null) timeline.start(target) else timeline.stop()

        if (state[target].deferred) {
            hardCut(from = old, to = target, item, replacesClip)
            return
        }

        diagnostics?.cut(item.playbackId, VideoProbe.Cut.Seamless)
        // The staged clip's decoder can't be taken any more. A clip with no video holds none.
        if (!state[target].soundOnly) leases.acquire(target, playing = true)
        pendingFlip = -1
        renderState = renderState.copy(activeSlot = target, blankSlot = if (state[target].soundOnly) target else -1)
        surfaces.settle(target)
        syncViews()
        releaseSlot(old)
        if (players[target].playbackState == Player.STATE_ENDED) endedBeforeItsCut(target, item)
    }

    /**
     * A staged clip whose player reached its end while it waited, as one started at or past its
     * end does (a saved position in a file since replaced by a shorter one, or a screen joining a
     * timeline that ended). The end was ignored then, as a staged clip's is, and no frame is coming
     * to report its start: both are reported now, so the host isn't left waiting on it.
     */
    private fun endedBeforeItsCut(slot: Int, item: PlaybackItem.Video) {
        starts.forget(slot)
        onStarted?.invoke(item.playbackId, System.currentTimeMillis())
        val generation = state[slot].generation
        handler.post { if (!released && state[slot].generation == generation) onPlaybackEnded(slot) }
    }

    /**
     * Seeks [slot]'s clip, still hidden, to where its timeline will be shortly, if it's far from
     * there: one prepared well before its cut, or for a screen joining late, would otherwise show
     * the wrong frames and then jump. The cut waits for the seek; the timeline closes what's left.
     * Whether it seeked.
     */
    private fun placeOnTimeline(slot: Int, item: PlaybackItem.Video): Boolean {
        val timeline = item.timeline ?: return false
        if (state[slot].deferred) return false
        val p = players[slot]
        if (!p.followsTimeline()) return false
        val duration = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: item.durationMs ?: C.TIME_UNSET
        val expected = timeline.expectedPositionAt(timeline.clock.nowMs() + PLACE_AHEAD_MS, duration.coerceAtLeast(0L))
        if (expected < 0) return false
        if (!TimelineKeeper.seekFits(expected, duration, timeline.loop)) return false
        val error = TimelineKeeper.errorMs(p.currentPosition, expected, duration, timeline.loop)
        if (abs(error) < TimelineKeeper.SEEK_ERROR_MS) return false
        Log.i(VIDEO_TAG, "Slot $slot (${item.assetId}): ${error}ms off its timeline before it's shown; seeking to ${expected}ms")
        p.seekTo(expected)
        return true
    }

    /**
     * Plays the clip queued behind the one on screen. One whose clip ends within [QUEUE_WAIT_MS]
     * is left to play on into it, which loses no frame. Otherwise the cut is now: a seek to it, on
     * the same decoder. [onMediaItemTransition] takes it from there.
     */
    private fun playQueued() {
        val slot = currentSlot
        val p = players[slot]
        (reuse as? Reuse.Queued)?.played = true
        val remaining = if (p.duration == C.TIME_UNSET) Long.MAX_VALUE else p.duration - p.currentPosition
        queued?.let { diagnostics?.cut(it.playbackId, if (remaining <= QUEUE_WAIT_MS) VideoProbe.Cut.Queued else VideoProbe.Cut.Seek) }
        if (remaining <= QUEUE_WAIT_MS) {
            p.playWhenReady = true
            return
        }
        // The seek flushes the decoder, which starts on the new clip from its first keyframe.
        // Playing, its clock would run meanwhile and its first frames be skipped: it waits paused
        // on its first frame, as a hard cut's clip does.
        arrival = Arrival.SeekHold
        p.playWhenReady = false
        state[slot].lastFrameAt.set(0L)
        state[slot].decoderOpenedAt = SystemClock.elapsedRealtime()
        p.seekToNextMediaItem()
        watchFirstFrame(slot)
    }

    /** The start of [item], now playing in [slot], is to be reported, and its timeline kept. */
    private fun expectQueuedStart(slot: Int, item: PlaybackItem.Video) {
        if (seekHold) {
            starts.expect(slot, item.playbackId, afterReady = true, afterShown = surfaces.drawnByApp)
        } else {
            starts.expect(slot, item.playbackId, afterReady = false)
        }
        if (item.timeline != null) timeline.start(slot) else timeline.stop()
    }

    /** [slot]'s player moved on to another clip in its list: the queued one, if it's that. */
    private fun onMediaItemTransition(slot: Int, mediaItem: MediaItem?, reason: Int) {
        val next = reuse as? Reuse.Queued ?: return
        val item = next.item
        if (slot != currentSlot || mediaItem?.mediaId != item.playbackId.toString()) return
        val played = next.played
        reuse = Reuse.None
        // The clip before reached its end, unless it was cut short.
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) onPlaybackEnded(slot)
        reportCounts(slot)
        val p = players[slot]
        // The clip that ended is done with.
        if (p.currentMediaItemIndex > 0) p.removeMediaItems(0, p.currentMediaItemIndex)
        state[slot].generation++
        retries.reset(slot)
        state[slot].item = item
        countFrom(slot)
        p.volume = item.volume
        largeSlots.reset(slot, item.sizeHint)
        syncLarge(slot)
        // Equal to what is set already when the clips are alike, which changes nothing on screen.
        item.sizeHint?.let { setSize(slot, it) }
        setFraming(slot, item.framing)
        watchdog.reset()
        watchdog.start()
        // Not played yet: the host is told it started once it is, dated from when it did.
        if (played) expectQueuedStart(slot, item) else arrival = Arrival.PlayedOnto(item)
    }

    /**
     * Frees the outgoing clip's decoder, then opens the incoming one. The outgoing slot stays on
     * screen, frozen on its last frame, until the new clip draws; see [onFirstFrame].
     *
     * Without [replacesClip] the player was showing an image, a page or nothing, and there is no
     * frame to hold. A shared SurfaceView is then laid out for the incoming clip at once: it comes
     * into view with this cut, and the outgoing slot's layout is that of a clip long gone.
     */
    private fun hardCut(from: Int, to: Int, item: PlaybackItem.Video, replacesClip: Boolean) {
        // One line per hard cut, read by samples/soak/report.py.
        Log.i(VIDEO_TAG, "Slot $to (${item.assetId}): hard cut: ${state[to].hardCutReason ?: "unknown"}")
        diagnostics?.cut(item.playbackId, VideoProbe.Cut.Hard, state[to].hardCutReason ?: "unknown")
        state[to].hardCutReason = null
        state[to].deferred = false
        largeSlots.setSizing(to, false)
        setReady(to, false)
        clearSlot(from, keepFrame = true)
        syncLarge(to)
        surfaces.give(to, opening = true)
        syncViews()
        if (size(to) == null) {
            setSize(to, item.sizeHint)
            setFraming(to, item.framing)
        }
        pendingFlip = to
        if (surfaces.shared && !replacesClip) renderState = renderState.copy(activeSlot = to)
        // On a TextureView the incoming clip draws over the frozen frame in the same view, laid
        // out for the outgoing clip until it does. A clip of another shape would be stretched for
        // a frame or two, so the view takes the new clip's shape now and shows the background
        // until the clip draws. Without a declared size the shape isn't known, and the frame stays.
        if (!surfaces.shared && replacesClip && changesShape(size(from), item.sizeHint)) {
            setSize(to, item.sizeHint)
            setFraming(to, item.framing)
            renderState = renderState.copy(activeSlot = to, blankSlot = to)
        }
        cutRetryUsed = false
        leases.acquire(to, playing = true)
        // The decoder shows the clip's first frame while the clip is still buffering, up to half
        // a second before it runs. The start is the first frame released once it is ready.
        starts.expect(to, item.playbackId, afterReady = true, afterShown = surfaces.drawnByApp)
        // The parked clip has its source open with every track off, and a player with nothing to
        // render is ready at once: playing, its clock would run while the decoder opens, and the
        // frames due by then would be skipped, half a second of them on a TV. It waits paused on
        // its first frame and runs from there; see onFirstFrame.
        players[to].playWhenReady = false
        setTracksOff(to, false)
        players[to].prepare()
        watchFirstFrame(to)
    }

    /**
     * Checks that [slot]'s decoder draws within [FIRST_FRAME_TIMEOUT_MS] of opening. One that
     * opens and draws nothing is how a device that ran out of video memory fails, with no error.
     * A staged clip is then parked, as when its decoder fails to open next to a playing one; a
     * clip being cut to, or the first clip, is retried. The time a stream takes to buffer before
     * its decoder opens doesn't count.
     *
     * A clip meant to be on screen whose decoder doesn't even open within
     * [GaplessVideoConfig.stallTimeoutMs] is retried too. A codec that hangs while it opens reports
     * nothing, and the clip of a hard cut is held paused until it draws, which the stall watchdog
     * doesn't watch, so nothing else would ever end the wait.
     */
    private fun watchFirstFrame(slot: Int) {
        val generation = state[slot].generation
        val askedAt = SystemClock.elapsedRealtime()
        val check = object : Runnable {
            override fun run() {
                if (released || state[slot].generation != generation || state[slot].item == null) return
                val onScreen = slot == currentSlot
                if (state[slot].deferred || state[slot].soundOnly || state[slot].lastFrameAt.get() != 0L) return
                if (!onScreen && surfaces.isStagedWithoutSurface(slot)) return
                val playbackState = players[slot].playbackState
                if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) return
                val openedAt = state[slot].decoderOpenedAt
                val now = SystemClock.elapsedRealtime()
                // Kept on when stall checks are off: nothing else ends this wait, and a codec that
                // hangs while opening would freeze the frame before it for good.
                val openTimeoutMs = config.stallTimeoutMs.takeIf { it > 0 } ?: NEVER_OPENED_MS
                if (openedAt == 0L && onScreen && now - askedAt >= openTimeoutMs) {
                    onStall(slot, "No video decoder opened in ${openTimeoutMs / 1000}s")
                    return
                }
                val waited = if (openedAt == 0L) 0L else now - openedAt
                if (waited < FIRST_FRAME_TIMEOUT_MS) {
                    handler.postDelayed(this, if (openedAt == 0L) FIRST_FRAME_POLL_MS else FIRST_FRAME_TIMEOUT_MS - waited)
                    return
                }
                onNoFirstFrame(slot)
            }
        }
        handler.postDelayed(check, FIRST_FRAME_POLL_MS)
    }

    private fun onNoFirstFrame(slot: Int) {
        val seconds = FIRST_FRAME_TIMEOUT_MS / 1000
        if (slot != currentSlot && state[currentSlot].item != null) {
            // A decoder can only be blamed if it had something to decode. A stream that sends
            // nothing, such as a camera that hung, leaves the staged clip with no data at all:
            // that's the source, and the staged clip waits for it, out of sight.
            if (players[slot].totalBufferedDuration <= 0L) {
                if (!state[slot].starvedLogged) {
                    state[slot].starvedLogged = true
                    Log.w(VIDEO_TAG, "Slot $slot (${state[slot].item?.assetId}): staged clip has had no data in ${seconds}s; waiting for its source")
                }
                state[slot].decoderOpenedAt = SystemClock.elapsedRealtime()
                watchFirstFrame(slot)
                return
            }
            Log.w(VIDEO_TAG, "Slot $slot (${state[slot].item?.assetId}): staged decoder drew nothing in ${seconds}s")
            recovered(slot, GaplessEvent.Recovered.Cause.Decoder, true, "a second video decoder drew nothing; this clip gets a hard cut")
            park(slot, "staged decoder drew nothing")
        } else {
            onStall(slot, "Video decoder drew nothing in ${seconds}s")
        }
    }

    private fun onFirstFrame(slot: Int) {
        setReady(slot, true)
        // A clip with no audio track to open can stay ready all through its hard cut, and then no
        // change of state follows to start the watch for its first moving frame.
        if (players[slot].playbackState == Player.STATE_READY) starts.onReady(slot)
        if (seekHold && slot == currentSlot) {
            arrival = Arrival.Cut
            val generation = state[slot].generation
            surfaces.afterShown(slot) {
                if (!released && state[slot].generation == generation && slot == currentSlot) {
                    players[slot].playWhenReady = true
                }
            }
            return
        }
        if (slot != pendingFlip) return
        pendingFlip = -1
        val generation = state[slot].generation
        surfaces.afterShown(slot) {
            if (!released && state[slot].generation == generation && slot == currentSlot) {
                players[slot].playWhenReady = true
            }
        }
        val other = 1 - slot
        renderState = renderState.copy(activeSlot = slot, blankSlot = -1)
        surfaces.settle(slot)
        syncViews()
        // The slot just hidden was frozen on the old clip's frame; it may since have been given
        // the next item, whose own declared ratio applies. An empty one keeps its layout until a
        // clip is staged there: cleared now and set again then, the hidden view was laid out
        // twice in the new clip's first quarter second, and a TextureView takes no new frame while
        // the main thread does that. On a slow TV the clip lost two or three frames to it.
        state[other].item?.let { next ->
            setSize(other, next.sizeHint)
            setFraming(other, next.framing)
        }
    }

    private fun onPlaybackStateChanged(slot: Int, playbackState: Int) {
        val isReady = playbackState == Player.STATE_READY
        // The clip starts over on its surface; its next ready state is the one that counts.
        if (isReady && surfaces.onReady(slot)) return
        if (playbackState == Player.STATE_ENDED) onPlaybackEnded(slot)
        if (isReady && surfaces.isStagedWithoutSurface(slot) && !state[slot].deferred) setReady(slot, true)
        if (isReady && state[slot].soundOnly) setReady(slot, true)
        if (isReady) starts.onReady(slot)
    }

    /** A clip with sound and no picture starts when it starts playing; there's no frame to mark it. */
    private fun onIsPlayingChanged(slot: Int, isPlaying: Boolean) {
        if (isPlaying && state[slot].soundOnly) starts.onFrame(slot)
    }

    /** [slot]'s player reached the end of its media. */
    private fun onPlaybackEnded(slot: Int) {
        val item = state[slot].item ?: return
        // Only the clip that is playing; a staged one sits paused on its first frame.
        if (slot != currentSlot || state[slot].deferred || item.playbackId == completedId) return
        if (isLiveStream(slot)) {
            onLiveStreamEnded(slot)
            return
        }
        // A clip that played through without a single frame on screen, its decoder outputting
        // nowhere, failed: Completed would tell the app it was shown.
        if (!state[slot].soundOnly && state[slot].lastFrameAt.get() == 0L) {
            fail(slot, "The video played to its end without showing a frame")
            return
        }
        completedId = item.playbackId
        onCompleted?.invoke(item.playbackId)
    }

    /** A stream with no end of its own, such as a camera: its media never reaches an end on purpose. */
    private fun isLiveStream(slot: Int): Boolean {
        val p = players[slot]
        if (p.isCurrentMediaItemLive) return true
        if (p.duration != C.TIME_UNSET) return false
        // A stream with no duration has no end. A file in a recording format with none, such as a
        // WebM recorded on a phone, a fragmented MP4 or a chunked MP3, does end, and has played
        // through when it does. A live stream over plain HTTP is MPEG-TS or FLV, nearly always.
        val container = (p.videoFormat ?: p.audioFormat)?.containerMimeType
        return container !in RECORDED_CONTAINERS
    }

    /**
     * A live stream's media ended: the source stopped sending, as a camera does when it hangs or
     * restarts, and ExoPlayer took the silence for the end. It is reconnected like a stall, and
     * reported as a [GaplessEvent.PlaybackError] once the retries run out, never as completed.
     */
    private fun onLiveStreamEnded(slot: Int) {
        val message = "The live stream stopped sending"
        Log.w(VIDEO_TAG, "Slot $slot (${state[slot].item?.assetId}): $message")
        if (retries.used(slot) < MAX_RETRIES) {
            val otherOpen = otherDecoderOpen(slot)
            players[slot].stop()
            players[slot].seekToDefaultPosition()
            retries.schedule(slot)
            recovered(slot, GaplessEvent.Recovered.Cause.Error, otherOpen, message)
        } else {
            fail(slot, message)
        }
    }

    // --- Taking a clip off ---

    /**
     * Stops [slot] and forgets its item. With [keepFrame] the slot keeps its layout so the last
     * decoded frame, which the TextureView holds on to, stays correctly shaped on screen.
     *
     * On a shared SurfaceView the layout is always kept. The view is laid out for the active slot,
     * and may still be on screen with that slot's last frame while what replaced the video is
     * drawn. Laid out afresh it would fill the player and cover what is under it. The next clip
     * brings its own layout.
     */
    private fun clearSlot(slot: Int, keepFrame: Boolean) {
        reportCounts(slot)
        if (slot == currentSlot) forgetReuse()
        state[slot].generation++
        state[slot].item = null
        state[slot].holding = false
        state[slot].soundOnly = false
        state[slot].requestHeaders = emptyMap()
        state[slot].deferred = false
        state[slot].hardCutReason = null
        largeSlots.forget(slot)
        state[slot].lastFrameAt.set(0L)
        syncLarge(slot)
        leases.release(slot)
        retries.reset(slot)
        starts.forget(slot)
        surfaces.clearStill(slot)
        if (pendingFlip == slot) pendingFlip = -1
        timeline.stopIfOn(slot)
        val p = players[slot]
        // The player is reused for later clips, which must not inherit a corrected speed.
        p.setPlaybackSpeed(1f)
        p.stop()
        p.clearMediaItems()
        p.playWhenReady = false
        setReady(slot, false)
        if (!keepFrame && !surfaces.shared) {
            setSize(slot, null)
            setFraming(slot, null)
        }
    }

    /**
     * Frees [slot] now that its clip is off the screen. A stopped player's SurfaceView goes black
     * at once, while the window frame that covers it or moves it away is still on its way, so there
     * the clip is only paused, and stopped once that frame is long out. Loading the slot meanwhile
     * replaces the clip and nothing is left to stop.
     */
    private fun releaseSlot(slot: Int) {
        if (!surfaces.shared) {
            // Its view is hidden now, and keeps its layout until a clip is staged in it. Clearing
            // it here would lay the player out again at the moment the new clip starts.
            clearSlot(slot, keepFrame = true)
            return
        }
        players[slot].pause()
        state[slot].holding = true
        starts.stopWatching(slot)
        timeline.stopIfOn(slot)
        // Its decoder stays open a moment longer, but it no longer plays; let others count on it.
        leases.release(slot)
        val generation = state[slot].generation
        handler.postDelayed({
            if (!released && state[slot].generation == generation && (slot != currentSlot || retired)) {
                clearSlot(slot, keepFrame = false)
                if (retired) stageParked(1 - slot)
            }
        }, SURFACE_HOLD_MS)
    }

    /**
     * Gives [slot]'s clip its decoder now that the retired clip has let go of its own. A clip
     * staged while the retired one was still held on its surface was parked behind it, as for a
     * hard cut, though nothing of this engine will be playing at its cut.
     */
    private fun stageParked(slot: Int) {
        val item = state[slot].item ?: return
        if (state[slot].deferred && state[1 - slot].item == null) load(slot, item)
    }

    /**
     * Video is no longer what the player shows: an image or a page took over. Like [clear], but on
     * SurfaceViews the picture stays until what replaced it has been drawn. See [releaseSlot].
     */
    fun retire() {
        if (!surfaces.shared) {
            clear()
            return
        }
        retired = true
        reuse = Reuse.None
        arrival = Arrival.Cut
        forgetCut()
        releaseSlot(0)
        releaseSlot(1)
    }

    override fun clear() {
        retired = false
        timeline.stop()
        clearSlot(0, keepFrame = false)
        clearSlot(1, keepFrame = false)
        currentSlot = 0
        forgetCut()
        surfaces.settle(0)
        renderState = renderState.copy(activeSlot = 0, blankSlot = -1)
        syncViews()
    }

    /** Nothing is being cut to, started or watched any more. */
    private fun forgetCut() {
        pendingFlip = -1
        starts.reset()
        watchdog.stop()
        watchdog.reset()
    }

    fun release() {
        reportCounts(0)
        reportCounts(1)
        diagnostics?.stop(textureWatch)
        released = true
        handler.removeCallbacksAndMessages(null)
        largeSlots.removeListener(onLargeTaken)
        clear()
        players.forEachIndexed { slot, p ->
            p.clearVideoSurface()
            val started = SystemClock.elapsedRealtime()
            p.release()
            // A player that hung keeps its listeners for good, so they mustn't reach this engine.
            // One that released normally still reports its decoder closing, a moment from now.
            if (SystemClock.elapsedRealtime() - started >= HUNG_RELEASE_MS) state[slot].link?.engine = null
        }
        surfaces.release()
        playbackThreads.forEach { it.quit() }
    }

    // --- Failures ---

    private fun onPlayerError(slot: Int, error: PlaybackException) {
        val item = state[slot].item ?: return
        val message = error.message ?: error.errorCodeName
        if (slot == currentSlot && isForQueued(slot, error)) {
            onQueuedFailed(slot, error.errorCodeName, message)
            return
        }
        Log.w(VIDEO_TAG, "Slot $slot (${item.assetId}): ${error.errorCodeName}: $message")
        if (probing?.playbackId == item.playbackId && isProbing(item)) {
            // A probe that fails is never retried, since its slot is deferred, and would stay
            // staged with no Ready and no error. Staged on its own decoder instead, it gets the
            // usual retries, and an error if they run out.
            reuse = Reuse.None
            load(slot, item)
            return
        }
        if (retryWithoutAudio(slot, item, error)) return
        if (recover(slot, error, message)) return
        fail(slot, message)
    }

    /**
     * A stream whose audio the player can't read fails as a whole, picture included, and so does
     * a clip whose audio output is gone, as when the HDMI sink is switched off. Played again
     * without its audio, the picture shows; once only, so it can't loop. Returns whether it was.
     * A lost audio output gets one ordinary retry first, since an output that is only
     * renegotiating comes back. The next clip tries its sound again.
     */
    private fun retryWithoutAudio(slot: Int, item: PlaybackItem.Video, error: PlaybackException): Boolean {
        if (state[slot].audioDropped || item.volume <= 0f) return false
        val reason = when {
            error.isUnreadableStreamAudio() -> "The stream's audio can't be read; playing it without sound"
            error.errorCode / 1000 == 5 && retries.used(slot) >= 1 -> "The audio output failed; playing the clip without sound"
            else -> return false
        }
        val otherOpen = otherDecoderOpen(slot)
        state[slot].audioDropped = true
        retries.spend(slot)
        recovered(slot, GaplessEvent.Recovered.Cause.Error, otherOpen, reason)
        players[slot].setAudioEnabled(false)
        players[slot].prepare()
        return true
    }

    /**
     * Rejoins a live stream, waits for a decoder freed at a cut, gives up a staged decoder, or
     * schedules a retry, as [error] calls for. Returns whether it did; if not, the clip has failed.
     */
    private fun recover(slot: Int, error: PlaybackException, message: String): Boolean {
        val code = error.errorCode
        when (classifyError(error)) {
            ErrorAction.REJOIN_LIVE -> if (retries.used(slot) < MAX_RETRIES) {
                val otherOpen = otherDecoderOpen(slot)
                retries.spend(slot)
                recovered(slot, GaplessEvent.Recovered.Cause.LiveRejoin, otherOpen, message)
                players[slot].seekToDefaultPosition()
                players[slot].prepare()
                return true
            }
            ErrorAction.RETRY -> {
                if (isDecoderResourceError(code)) {
                    if (slot == pendingFlip) {
                        if (!cutRetryUsed) {
                            // stop() on the outgoing player runs on its own playback thread, so
                            // this one can reach codec init before the old codec is freed. Try
                            // again shortly, without counting it against the clip.
                            cutRetryUsed = true
                            retries.after(slot, CUT_RETRY_DELAY_MS)
                            return true
                        }
                    } else if (onOutOfDecoders(slot)) {
                        return true
                    }
                }
                val limit = retryLimit(code)
                if (retries.used(slot) < limit) {
                    val otherOpen = otherDecoderOpen(slot)
                    retries.schedule(slot, limit)
                    val cause = if (isDecoderError(code)) GaplessEvent.Recovered.Cause.Decoder else GaplessEvent.Recovered.Cause.Error
                    recovered(slot, cause, otherOpen, message)
                    return true
                }
            }
            ErrorAction.FATAL -> Unit
        }
        return false
    }

    /** Whether [error] came from the clip queued behind the one on [slot], which the player loads ahead. */
    @OptIn(UnstableApi::class)
    private fun isForQueued(slot: Int, error: PlaybackException): Boolean {
        val item = queued ?: return false
        val period = (error as? ExoPlaybackException)?.mediaPeriodId ?: return false
        val p = players[slot]
        val timeline = p.currentTimeline
        val index = timeline.getIndexOfPeriod(period.periodUid)
        if (index < 0) return false
        val window = timeline.getPeriod(index, Timeline.Period()).windowIndex
        return window != p.currentMediaItemIndex && window == indexOf(p, item)
    }

    /**
     * The queued clip failed while the player loaded it ahead, which stops the clip on screen too.
     * One already played fails as a played clip does, on the frozen frame of the one before. One
     * still only staged is reported as a staged clip that failed, and the clip on screen plays on
     * from where it stopped.
     */
    private fun onQueuedFailed(slot: Int, code: String, message: String) {
        val failed = reuse as? Reuse.Queued ?: return
        val item = failed.item
        val played = failed.played
        Log.w(VIDEO_TAG, "Slot $slot (${item.assetId}, queued): $code: $message")
        unqueue()
        val p = players[slot]
        if (played) {
            watchdog.stop()
            onError?.invoke(message)
        } else {
            p.prepare()
            onPreloadError?.invoke(item.assetId, message)
        }
    }

    /**
     * Handles running out of decoders when both slots hold one. Returns true if that was the cause
     * and it has been dealt with, so the error is not reported.
     */
    private fun onOutOfDecoders(failedSlot: Int): Boolean {
        val other = 1 - failedSlot
        if (state[other].item == null || state[other].deferred) return false
        val staged = if (failedSlot == currentSlot) other else failedSlot
        if (staged == failedSlot) {
            Log.w(VIDEO_TAG, "Second video decoder failed to open; this clip gets a hard cut")
            recovered(staged, GaplessEvent.Recovered.Cause.Decoder, true, "a second video decoder failed to open; this clip gets a hard cut")
        } else {
            // The app hears of it through Recovered below, and can lower maxVideoDecoders.
            Log.w(VIDEO_TAG, "Playing clip lost its decoder; the next cut is a hard cut")
        }
        // Its player is idle after the error, or is stopped here.
        park(staged, if (staged == failedSlot) "staged decoder failed" else "playing clip lost its decoder")
        // If the clip on screen was the one that lost out, it can have the decoder back now.
        if (failedSlot == currentSlot) {
            retries.schedule(failedSlot)
            recovered(failedSlot, GaplessEvent.Recovered.Cause.Decoder, true, "the clip on screen lost its decoder to a staged clip")
        }
        return true
    }

    /** Whether the slot other than [slot] holds a decoder, for a clip staged or on screen. */
    private fun otherDecoderOpen(slot: Int): Boolean {
        val other = 1 - slot
        return state[other].item != null && !state[other].deferred
    }

    private fun recovered(slot: Int, cause: GaplessEvent.Recovered.Cause, otherOpen: Boolean, message: String) {
        val item = state[slot].item ?: return
        onRecovered?.invoke(item.playbackId, cause, retries.used(slot), otherOpen, message)
    }

    private fun onStall(slot: Int, message: String) {
        Log.w(VIDEO_TAG, "Slot $slot (${state[slot].item?.assetId}): $message")
        if (retries.used(slot) < MAX_RETRIES) {
            val otherOpen = otherDecoderOpen(slot)
            players[slot].stop() // leaves the media item and position for the retry's prepare()
            retries.schedule(slot)
            recovered(slot, GaplessEvent.Recovered.Cause.Stall, otherOpen, message)
        } else {
            fail(slot, message)
        }
    }

    private fun onTracksChanged(slot: Int, tracks: Tracks) {
        if (state[slot].item == null) return
        if (tracks.isSoundOnly()) {
            onSoundOnly(slot)
            return
        }
        val message = tracks.unsupportedVideoMessage(config.playBeyondDecoderCapabilities)
        if (message != null) {
            Log.w(VIDEO_TAG, "Slot $slot: $message")
            fail(slot, message)
            return
        }
        if (decideProbe(slot, tracks)) return
        learnSize(slot, tracks)
    }

    /**
     * [slot]'s clip turned out to have sound and no video track, such as an MP3. It plays like any
     * clip, but holds no video decoder, is ready once its player is, and shows the asset's
     * background in the player while it plays. Whether to give the library such files is the app's
     * choice.
     */
    private fun onSoundOnly(slot: Int) {
        val item = state[slot].item ?: return
        if (state[slot].soundOnly) return
        // Probed to see whether it could share the decoders of the clip on screen: it can't, so it
        // is loaded in its slot as usual, and comes back here once its tracks are listed again.
        if (probing?.playbackId == item.playbackId) {
            reuse = Reuse.None
            load(slot, item)
            return
        }
        Log.i(VIDEO_TAG, "Slot $slot (${item.assetId}): sound only; the player shows its background while it plays")
        state[slot].soundOnly = true
        starts.soundOnly(slot)
        largeSlots.markNotLarge(slot)
        syncLarge(slot)
        leases.release(slot)
        if (state[slot].deferred) {
            // Parked for a hard cut, with its tracks off: it needs no decoder to wait for.
            state[slot].deferred = false
            state[slot].hardCutReason = null
            setTracksOff(slot, false)
        }
        if (players[slot].playbackState == Player.STATE_READY) setReady(slot, true)
        if (slot != currentSlot) return
        renderState = renderState.copy(activeSlot = slot, blankSlot = slot)
        syncViews()
        if (pendingFlip == slot) {
            // A hard cut waits for the first frame before the clip runs; there won't be one.
            pendingFlip = -1
            players[slot].playWhenReady = true
        }
    }

    /**
     * The clip's video size is known from its tracks, which are listed even while they are off.
     * A clip parked to learn it gets its decoder if it isn't large; a staged clip found to be
     * large is parked if the guard has no room for it.
     */
    private fun learnSize(slot: Int, tracks: Tracks) {
        val format = tracks.firstFormat(C.TRACK_TYPE_VIDEO) ?: return
        if (format.width <= 0 || format.height <= 0) return
        val isLarge = format.width.toLong() * format.height > LargeVideoGuard.LARGE_PIXELS
        val wasSizing = largeSlots.learn(slot, isLarge) ?: return
        if (wasSizing) {
            if (!isLarge || largeSlots.hasRoom(slot)) unparkSized(slot)
            return
        }
        syncLarge(slot)
        if (slot == inactiveSlot) holdBackLarge()
    }

    private fun retry(slot: Int, rebuild: Boolean) {
        val item = state[slot].item ?: return
        if (state[slot].deferred) return
        setReady(slot, false)
        state[slot].lastFrameAt.set(0L)
        watchFirstFrame(slot)
        if (!rebuild) {
            players[slot].prepare()
            return
        }
        // Last attempt: a codec or renderer can be left in a state only a new player clears. The
        // new player gets the one clip; a clip queued behind it takes the usual way when played.
        if (slot == currentSlot && reuse is Reuse.Queued) reuse = Reuse.None
        val old = players[slot]
        val position = old.currentPosition
        val playWhenReady = old.playWhenReady
        val volume = old.volume
        val generation = state[slot].generation
        // A release that outlasts Media3's timeout reports ERROR_CODE_TIMEOUT from inside
        // release(), and with no retries left that fails the slot: its decoder lease is given back
        // and the slot cleared. The slot still needs a new player, but starting the clip on it
        // would run a decoder nothing counts.
        val releaseStarted = SystemClock.elapsedRealtime()
        old.release()
        // A release that took the whole of Media3's timeout left a codec that never answered,
        // still connected to the slot's surface.
        if (SystemClock.elapsedRealtime() - releaseStarted >= HUNG_RELEASE_MS) onPlayerHung(slot)
        val p = try {
            replacePlayer(slot, newThread = true)
        } catch (e: Throwable) {
            // Run from a Handler: out of memory or threads here would end the app.
            state[slot].playerDead = true
            Log.e(VIDEO_TAG, "Slot $slot: building a new player failed", e)
            fail(slot, "The player couldn't be rebuilt: $e")
            return
        }
        if (state[slot].generation != generation || state[slot].item?.playbackId != item.playbackId) return
        p.volume = volume
        p.setAudioEnabled(item.volume > 0f && !state[slot].audioDropped)
        p.setMedia(item, position)
        p.playWhenReady = playWhenReady
        p.prepare()
    }

    /**
     * [slot]'s player didn't answer its release: its codec, the decoder memory it holds and its
     * thread stay taken until the process ends. The slot gets a new surface, the old player's
     * listeners are cut from the engine, and the app hears of it, since on a device with two
     * decoders two of these leave no video at all, and only restarting the app frees them.
     */
    private fun onPlayerHung(slot: Int) {
        surfaces.onPlayerHung(slot)
        state[slot].link?.engine = null
        val abandoned = abandonedCodecs.incrementAndGet()
        val message = "A video codec hung and was abandoned; $abandoned since the app started. " +
            "Each one keeps a hardware decoder until the app restarts."
        Log.e(VIDEO_TAG, "Slot $slot: $message")
        recovered(slot, GaplessEvent.Recovered.Cause.Error, otherDecoderOpen(slot), message)
    }

    /** Gives up on [slot]'s item and reports it. A failed current clip stays frozen on screen. */
    private fun fail(slot: Int, message: String) {
        val item = state[slot].item ?: return
        val isCurrent = slot == currentSlot
        val visible = renderState.activeSlot
        clearSlot(slot, keepFrame = isCurrent && slot == visible)
        if (isCurrent && slot != visible) {
            // A hard cut to this slot never drew, so the outgoing slot is still on screen with its
            // last frame. Make that slot current again so the frozen frame stays up until the next
            // cut. A clip already staged there (parked, so its decoder is closed) moves to the
            // hidden slot, where the next play() expects it.
            val staged = state[visible].item
            if (staged != null) clearSlot(visible, keepFrame = true)
            currentSlot = visible
            surfaces.settle(visible)
            syncViews()
            watchdog.reset()
            if (staged != null) load(inactiveSlot, staged)
        }
        if (isCurrent) {
            watchdog.stop()
            onError?.invoke(message)
        } else {
            onPreloadError?.invoke(item.assetId, message)
        }
    }

    /**
     * Main thread: something in Media3 threw on [slot]'s playback thread, past the player's own
     * error handling. The player can't be trusted after that, so it is replaced, and the clip it
     * held fails like one with any other fatal error.
     */
    internal fun onPlaybackThreadCrash(slot: Int, error: Throwable) {
        if (released) return
        val message = "Media3 threw on the playback thread: $error"
        Log.e(VIDEO_TAG, "Slot $slot (${state[slot].item?.assetId}): $message", error)
        val broken = players[slot]
        try {
            broken.clearVideoSurface()
            broken.release()
        } catch (e: Exception) {
            Log.w(VIDEO_TAG, "Slot $slot: releasing the broken player failed: $e")
        }
        state[slot].crashPending.set(false)
        try {
            replacePlayer(slot, newThread = true)
        } catch (e: Throwable) {
            // Out of memory, most likely, which is often what crashed the thread. The clip fails
            // all the same, and the next one loaded here builds the player again.
            state[slot].playerDead = true
            Log.e(VIDEO_TAG, "Slot $slot: building a new player failed", e)
        }
        fail(slot, message)
    }

    // --- Slot state the player draws from ---

    /**
     * True while a hard cut keeps [slot] on screen, frozen on the outgoing clip's last frame. The
     * incoming slot never counts, even when a newer clip reuses the slot on screen.
     */
    private fun isFrozen(slot: Int) =
        pendingFlip != -1 && slot != pendingFlip && slot == renderState.activeSlot

    /** Tells the player which view shows each slot. */
    private fun syncViews() {
        val a = surfaces.shownOn(0)
        val b = surfaces.shownOn(1)
        if (renderState.viewOfA != a || renderState.viewOfB != b) {
            renderState = renderState.copy(viewOfA = a, viewOfB = b)
        }
    }

    /** Whether a clip of size [to] has a noticeably different shape from one of size [from]. */
    private fun changesShape(from: ContentSize?, to: ContentSize?): Boolean {
        if (from == null || to == null) return false
        return abs(from.aspectRatio / to.aspectRatio - 1f) > SHAPE_TOLERANCE
    }

    private fun setReady(slot: Int, value: Boolean) {
        state[slot].ready = value
    }

    private fun size(slot: Int) = if (slot == 0) renderState.sizeA else renderState.sizeB

    private fun setSize(slot: Int, value: ContentSize?) {
        renderState = if (slot == 0) renderState.copy(sizeA = value) else renderState.copy(sizeB = value)
    }

    private fun setFraming(slot: Int, value: Framing?) {
        val framing = value ?: Framing()
        renderState = if (slot == 0) renderState.copy(framingA = framing) else renderState.copy(framingB = framing)
    }

    // --- Diagnostics ---

    private val frameCounts = FrameCounts(diagnostics)

    /** The clip now in [slot] counts frames from here. */
    private fun countFrom(slot: Int) = frameCounts.start(slot, players[slot].videoDecoderCounters)

    /** Reports the decoder's counts for the clip in [slot], which is leaving it. */
    private fun reportCounts(slot: Int) =
        frameCounts.report(slot, state[slot].item?.playbackId, players[slot].videoDecoderCounters)

    // --- Building players ---

    /**
     * Puts a new player in [slot]; the caller has released the old one. With [newThread] it gets
     * a new playback thread too: a codec that hangs in a blocking call holds its thread for good,
     * and a player built on that thread would wait behind it forever. The old thread is left to
     * end once it is free, if it ever is.
     */
    private fun replacePlayer(slot: Int, newThread: Boolean = false): ExoPlayer {
        if (newThread) {
            playbackThreads[slot].quit()
            playbackThreads[slot] = newPlaybackThread(slot)
        }
        return buildPlayer(slot).also {
            players[slot] = it
            state[slot].playerDead = false
            surfaces.onPlayerBuilt(slot, it)
        }
    }

    /** Whether a slot whose player couldn't be built has one now. */
    private fun rebuildDeadPlayer(slot: Int): Boolean = try {
        replacePlayer(slot, newThread = true)
        true
    } catch (e: Throwable) {
        Log.e(VIDEO_TAG, "Slot $slot: building a new player failed again", e)
        false
    }

    private fun buildPlayer(slot: Int): ExoPlayer {
        // The listeners reach the engine through a link, cut when the player hangs: Media3 keeps
        // them on a playback thread that will never end, and through the engine they would keep
        // the activity, its views and the other player alive with it.
        val link = EngineLink(this)
        state[slot].link = link
        return createExoPlayer(context, config, { link.engine?.state?.get(slot)?.requestHeaders.orEmpty() }, playbackThreads[slot].looper)
            .apply {
                videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                repeatMode = Player.REPEAT_MODE_OFF
                // Runs on the playback thread for every frame.
                setVideoFrameMetadataListener { presentationTimeUs, releaseTimeNs, _, _ ->
                    val e = link.engine ?: return@setVideoFrameMetadataListener
                    e.state[slot].lastFrameAt.set(SystemClock.elapsedRealtime())
                    e.diagnostics?.frameReleased(e.state[slot].item?.playbackId, presentationTimeUs, releaseTimeNs)
                    if (!e.surfaces.takeStill(slot)) e.starts.onFrame(slot)
                }
                // When decoders come and go, for the first-frame check and a shared surface. A
                // report from a player that has since been replaced says nothing about the slot.
                addAnalyticsListener(object : AnalyticsListener {
                    override fun onVideoDecoderInitialized(
                        eventTime: AnalyticsListener.EventTime,
                        decoderName: String,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long,
                    ) {
                        val e = link.engine ?: return
                        // Reported for a replaced player too: its decoder is as real as any.
                        e.diagnostics?.decoder(decoderName, opened = true, initializationDurationMs)
                        if (e.players[slot] !== this@apply) return
                        e.state[slot].decoderOpenedAt = SystemClock.elapsedRealtime()
                        e.surfaces.onDecoderInitialized(slot, decoderName)
                    }

                    override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                        val e = link.engine ?: return
                        // A player replaced after an error releases its decoder after the new one
                        // took the slot; that release still has to be reported.
                        e.diagnostics?.decoder(decoderName, opened = false, 0L)
                        if (e.players[slot] !== this@apply) return
                        e.state[slot].decoderOpenedAt = 0L
                        e.surfaces.onDecoderReleased(slot)
                    }
                })
                addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() {
                        link.engine?.onFirstFrame(slot)
                    }
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        link.engine?.onPlaybackStateChanged(slot, playbackState)
                    }
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        link.engine?.onIsPlayingChanged(slot, isPlaying)
                    }
                    // TextureView stretches frames to its bounds, so the slot has to carry the real ratio.
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        val e = link.engine ?: return
                        if (e.isFrozen(slot)) return
                        videoSize.displaySize()?.let { e.setSize(slot, it) }
                    }
                    override fun onTracksChanged(tracks: Tracks) {
                        link.engine?.onTracksChanged(slot, tracks)
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        link.engine?.onPlayerError(slot, error)
                    }
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        val e = link.engine ?: return
                        if (e.players[slot] === this@apply) e.onMediaItemTransition(slot, mediaItem, reason)
                    }
                })
            }
    }

    /** See [buildPlayer]. Not an inner class, so a hung player's listeners hold only this. */
    private class EngineLink(@Volatile var engine: DualVideoStateMachine?)

    private companion object {

        /** Media3's release timeout is 500 ms; a release this long ran into it. */
        const val HUNG_RELEASE_MS = 450L

        /** Codecs abandoned to a hang in this process; they're freed only when it ends. */
        val abandonedCodecs = java.util.concurrent.atomic.AtomicInteger()

        /** How long a clip on screen waits for its decoder to open when stall checks are off. */
        const val NEVER_OPENED_MS = 20_000L

        /** Frames a TextureView shows after a hard cut before the clip's start is reported. */
        const val FRAMES_BEFORE_START_REPORT = 3

        const val SURFACE_HOLD_MS = 500L

        /** A clip placed on its timeline before it's shown is placed where it'll be this long after. */
        const val PLACE_AHEAD_MS = 100L
        const val CUT_RETRY_DELAY_MS = 150L
        const val PROBE_RECHECK_MS = 250L

        /** Containers of recorded files: one of these with no duration has an end all the same. */
        val RECORDED_CONTAINERS = setOf(
            "video/webm", "audio/webm", "video/x-matroska", "audio/x-matroska",
            "video/mp4", "audio/mp4", "audio/mpeg", "audio/ogg", "audio/flac", "audio/wav",
        )
        const val MAX_PROBE_CHECKS = 20
        const val SHAPE_TOLERANCE = 0.02f
        const val FIRST_FRAME_TIMEOUT_MS = 5_000L
        const val FIRST_FRAME_POLL_MS = 1_000L

        /** How close to its end a clip plays on into the clip queued behind it, rather than cut. */
        const val QUEUE_WAIT_MS = 500L
    }
}
