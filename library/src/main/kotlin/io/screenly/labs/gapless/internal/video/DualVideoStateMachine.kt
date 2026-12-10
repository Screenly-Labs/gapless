package io.screenly.labs.gapless.internal.video

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import io.screenly.labs.gapless.GaplessVideoConfig
import io.screenly.labs.gapless.internal.ContentSize
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.PlaybackItem
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * A/B video engine backed by two [ExoPlayer]s, one per slot. The next clip is staged and rendered
 * on the hidden player, then [play] flips the visible slot for a seamless cut.
 *
 * Failures are handled per slot before anything is reported:
 * - Transient errors (network, decoder reclaimed or failing to open, audio output) are retried
 *   with a growing delay; the last retry rebuilds the slot's ExoPlayer in case the old one is
 *   wedged. Only when retries run out is the error reported.
 * - A live stream that fell behind its window rejoins the live edge.
 * - Video with no decoder on the device is reported at once instead of playing with no picture.
 * - Some devices can't open a second hardware decoder while one is in use. When that happens the
 *   engine switches to hard cuts: the incoming clip opens its decoder only after the outgoing one
 *   releases it, and the outgoing clip's last frame stays up until the new one draws. The switch is
 *   provisional until the parked clip draws at its cut; if its decoder still fails with the other
 *   slot empty, the clip was at fault, so it is reported and seamless cuts resume.
 * - A playing clip that stops advancing for [GaplessVideoConfig.stallTimeoutMs] is restarted.
 *
 * A clip played with a timeline (a start time on the host's clock) is kept on it while it plays;
 * see [TimelineKeeper]. Every other clip plays at normal speed.
 */
@OptIn(UnstableApi::class)
internal class DualVideoStateMachine(
    private val context: Context,
    private val config: GaplessVideoConfig = GaplessVideoConfig(),
    /** The decoders this engine shares with the other zones on screen; null to use its own two. */
    private val decoderBudget: DecoderBudget? = null,
    /** Draw on SurfaceViews, not TextureViews. See [GaplessVideoConfig.surfaceView]. */
    private val surfaceView: Boolean = false,
    /**
     * Creates each slot's player; tests substitute a scripted one. The last argument gives the
     * headers to send with every request the player makes, read as each request is opened, and
     * the looper is the one the player does its playback work on.
     */
    private val createExoPlayer: (Context, GaplessVideoConfig, () -> Map<String, String>, Looper) -> ExoPlayer = ::defaultExoPlayer,
) {

    /** Per slot: the request headers of the clip loaded there. Read on the loading threads. */
    private val requestHeaders = AtomicReferenceArray(arrayOf<Map<String, String>>(emptyMap(), emptyMap()))

    private val handler = Handler(Looper.getMainLooper())

    // Each slot has its own TextureView. On SurfaceViews the two slots take turns on one view,
    // which never moves or hides at a cut between videos: two stacked surfaces, or one that is
    // moved, can show black while the window catches up.
    private val views: Array<View> = if (surfaceView) {
        SurfaceView(context).let { arrayOf<View>(it, it) }
    } else {
        arrayOf(TextureView(context).apply { isOpaque = true }, TextureView(context).apply { isOpaque = true })
    }

    // The slot whose clip belongs on the shared SurfaceView, or -1 before the first clip plays.
    private var surfaceOwner = -1

    // The slot whose player really has the SurfaceView, or -1. It trails [surfaceOwner] while the
    // owner's decoder does not exist yet.
    private var surfaceHolder = -1

    // Whether each slot's player has a video decoder open.
    private val decoderUp = BooleanArray(2)

    // Whether each slot's decoder takes the frames it has already decoded along to a new surface.
    // The older OMX decoders do: Android moves their buffers to the new surface with them. Any
    // other decoder is assumed to lose those frames, as the test TV's Codec2 decoder does.
    private val movesFrames = BooleanArray(2)

    // Per slot: the next frame released is the one the staged clip was paused on, drawn on the
    // surface it has just been given. Set on the main thread, cleared on the playback thread.
    private val stillNext = arrayOf(AtomicBoolean(false), AtomicBoolean(false))

    private fun ExoPlayer.attach(slot: Int) {
        when (val view = views[slot]) {
            // A new player has no decoder; it gets the surface once it has one. See giveSurface.
            is SurfaceView -> {
                decoderUp[slot] = false
                movesFrames[slot] = false
                if (surfaceHolder == slot) surfaceHolder = -1
            }
            is TextureView -> setVideoTextureView(view)
        }
    }

    /**
     * Hands the shared SurfaceView to [slot]. A surface takes one decoder at a time, so the slot
     * that had it lets go first; its last frame stays up until the new decoder draws.
     *
     * A player is given the surface only once its decoder exists. A decoder created with no
     * surface draws through the GPU, like any other layer. One created on the SurfaceView itself
     * may be wired to the chip's hardware video plane, and some TVs blank that plane when the
     * decoder lets go of the surface at the next cut, which shows as a black blink.
     * docs/surfaceview-cuts.md has the measurements and what this order costs.
     *
     * Returns true when the clip starts over on the surface, so its start is the first frame
     * after it is next ready.
     */
    private fun giveSurface(slot: Int, opening: Boolean = false): Boolean {
        val view = views[slot] as? SurfaceView ?: return false
        if (surfaceOwner == slot) return false
        if (surfaceHolder >= 0) players[surfaceHolder].clearVideoSurfaceView(view)
        surfaceHolder = -1
        surfaceOwner = slot
        // A clip that is ready with no decoder reported is on a device that opens none without
        // a surface. One whose decoder is only now being opened ([opening]) is ready already,
        // from having its source opened ahead, and still has to wait for the decoder.
        if (!decoderUp[slot] && (opening || players[slot].playbackState != Player.STATE_READY)) {
            val generation = slotGeneration[slot]
            handler.postDelayed({
                if (!released && slotGeneration[slot] == generation && surfaceOwner == slot && surfaceHolder != slot) {
                    attachSurface(slot)
                }
            }, DECODER_WAIT_MS)
            return true
        }
        return attachSurface(slot)
    }

    private fun attachSurface(slot: Int, fresh: Boolean = false): Boolean {
        val view = views[slot] as? SurfaceView ?: return false
        surfaceHolder = slot
        val p = players[slot]
        p.setVideoSurfaceView(view)
        // A decoder that has only just been created has shown nothing yet and has nothing to redo.
        if (fresh) return false
        // A staged clip has already decoded its first frames into buffers of the surface it had
        // while it waited. A decoder that brings them along needs nothing more: the player draws
        // the frame the clip is paused on at once, and the clip's start is the frame after that.
        if (movesFrames[slot]) {
            stillNext[slot].set(true)
            return false
        }
        // Other decoders can't show those frames on the new surface and drop them silently,
        // a third of a second of video on the test TV. A seek makes the decoder start over, on
        // buffers of this surface. A seek to where the player already is does nothing, so it goes
        // a millisecond on and straight back; staying there would skip the clip's first frame.
        // A live stream is left alone: it can't seek, and Media3's RTSP client crashes the process
        // on two seeks in a row. It shows its next frames once the decoder has caught up.
        val seekable = p.isCurrentMediaItemSeekable && !p.isCurrentMediaItemLive &&
            items[slot]?.let(::isRtsp) != true
        if (seekable && (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING)) {
            val position = p.currentPosition
            p.seekTo(position + 1)
            p.seekTo(position)
            return true
        }
        return false
    }

    // Per slot: the clip's start is reported from the first frame it releases once it is ready,
    // not from the frames before that. After a hard cut those are shown while the clip is still
    // buffering, up to half a second before it runs. After the surface handover the decoder is
    // starting over, and they were decoded for the surface it had before and may never be shown.
    private val startWhenReady = booleanArrayOf(false, false)

    // Per slot: an exception on its playback thread is waiting to be handled on the main thread.
    private val crashPending = arrayOf(AtomicBoolean(false), AtomicBoolean(false))

    // Each player works on a thread of ours, where an exception that escapes Media3 is caught.
    private val playbackThreads = Array(2) { slot ->
        PlaybackThread("GaplessPlayback-$slot") { error ->
            if (crashPending[slot].compareAndSet(false, true)) handler.post { onPlaybackThreadCrash(slot, error) }
        }
    }

    private val players = arrayOf(buildPlayer(0), buildPlayer(1))

    var renderState by mutableStateOf(
        DualVideoPlayerState(
            viewA = views[0],
            viewB = views[1],
            surfaceView = surfaceView,
            activeSlot = 0,
        )
    )
        private set

    var onErrorCallback: ((String) -> Unit)? = null
    var onPreloadErrorCallback: ((assetId: String, message: String) -> Unit)? = null

    /** The item loaded in each slot, or null when the slot is empty. */
    private val items = arrayOfNulls<PlaybackItem.Video>(2)

    /** Bumped whenever a slot's item changes, so delayed retries for the old item do nothing. */
    private val slotGeneration = LongArray(2)

    private val retryCount = IntArray(2)
    private val lastRetryAt = LongArray(2)

    /** Slots holding an item whose decoder is opened only at the cut (hard-cut mode). */
    private val deferred = BooleanArray(2)

    /** Per slot: the decoder it holds from [decoderBudget], when there is one. */
    private val leases = arrayOfNulls<DecoderBudget.Lease>(2)

    // Written on the main thread, read by the controller's readiness check.
    @Volatile private var readyA = false
    @Volatile private var readyB = false

    /** The slot the controller treats as playing. Normally also the visible one. */
    private var currentSlot = 0

    /** During a hard cut, the slot to show once it draws its first frame; -1 otherwise. */
    private var pendingFlip = -1

    /**
     * Set once the device fails to run two decoders at once, or from the start when the config asks
     * for hard cuts; from then on cuts are hard cuts. When the config asks, no trial is ever started,
     * so nothing turns it off.
     */
    private var singleDecoderMode = config.hardCuts

    /**
     * The parked clip whose decoder error turned on [singleDecoderMode]. The switch stays
     * provisional until this clip draws at its cut; null once it has, or when no switch is on trial.
     */
    private var trialPlaybackId: UUID? = null

    /** Whether the incoming clip of the current hard cut has had its quick decoder retry. */
    private var cutRetryUsed = false

    /**
     * Cuts in a row whose playing clip lost its decoder while the next clip was staged. One is
     * noise (another app took the codec); two in a row means staging the next clip is what costs
     * the playing one its decoder, so hard cuts are the fix.
     */
    private var reclaimStreak = 0

    /** Whether the playing clip lost its decoder to a staged one since the last cut. */
    private var reclaimedSinceCut = false

    private var released = false

    private var watchedSlot = -1
    private var watchedGeneration = -1L
    private var lastPosition = C.TIME_UNSET
    private var lastProgressAt = 0L

    private var watchdogRunning = false

    /** The slot whose clip is kept on its timeline, or -1. */
    private var timelineSlot = -1
    private var lastSeekAt = Long.MIN_VALUE / 2
    private var timelineTicks = 0

    /** Set when speeding the current clip up made it stall; it is then only ever slowed down. */
    private var speedUpBlocked = false

    private val timelineTick = object : Runnable {
        override fun run() {
            if (released || timelineSlot == -1) return
            keepTimeline()
            if (timelineSlot == -1) return
            handler.removeCallbacks(this)
            handler.postDelayed(this, TIMELINE_INTERVAL_MS)
        }
    }

    /** Tracks the current clip's progress: refills its retry budget, and catches stalls. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (released || !watchdogRunning) return
            checkForStall()
            // checkForStall() can fail the clip and stop the watchdog; don't revive it then. The
            // removeCallbacks keeps one chain at most, whatever ran in between.
            if (!watchdogRunning) return
            handler.removeCallbacks(this)
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    init {
        players.forEachIndexed { slot, p -> p.attach(slot) }
    }

    private fun startWatchdog() {
        if (watchdogRunning || released) return
        watchdogRunning = true
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
    }

    private fun stopWatchdog() {
        watchdogRunning = false
        handler.removeCallbacks(watchdog)
    }

    private val inactiveSlot: Int
        get() = 1 - currentSlot

    /**
     * True while a hard cut keeps [slot] on screen, frozen on the outgoing clip's last frame. The
     * incoming slot never counts, even when a newer clip reuses the slot on screen.
     */
    private fun isFrozen(slot: Int) =
        pendingFlip != -1 && slot != pendingFlip && slot == renderState.activeSlot

    private fun ready(slot: Int) = if (slot == 0) readyA else readyB

    private fun setReady(slot: Int, value: Boolean) {
        if (slot == 0) readyA = value else readyB = value
    }

    private fun size(slot: Int) = if (slot == 0) renderState.sizeA else renderState.sizeB

    private fun setSize(slot: Int, value: ContentSize?) {
        renderState = if (slot == 0) {
            renderState.copy(sizeA = value)
        } else {
            renderState.copy(sizeB = value)
        }
    }

    private fun setFraming(slot: Int, value: Framing?) {
        val framing = value ?: Framing()
        renderState = if (slot == 0) {
            renderState.copy(framingA = framing)
        } else {
            renderState.copy(framingB = framing)
        }
    }

    val isNextReady: Boolean
        get() = ready(inactiveSlot)

    /**
     * The clip passed to [play] has started moving on screen. startedAt is the wall-clock time its
     * position was zero. With audio on this can be a few hundred milliseconds after [play], while
     * the audio output starts.
     */
    var onStartedCallback: ((playbackId: UUID, startedAt: Long) -> Unit)? = null

    /** The clip on screen reached its end. Reported once per play. */
    var onCompletedCallback: ((playbackId: UUID) -> Unit)? = null

    /** The clip with [playbackId] was given a decoder beyond the shared budget. */
    var onOverLimitCallback: ((playbackId: UUID) -> Unit)? = null

    /**
     * Whether a clip can be put on screen here within the shared budget. Always true unless the
     * budget is strict. A decoder this engine already holds is enough: the playing clip's is
     * freed for the next one at a hard cut, and a staged clip's is its own.
     */
    fun canPlay(): Boolean {
        val budget = decoderBudget ?: return true
        return !budget.strict || leases.any { it != null } || budget.hasRoomToPlay()
    }

    /** Lets go of the staged clip with [playbackId], which is not going to be played. */
    fun dropStaged(playbackId: UUID) {
        val slot = inactiveSlot
        if (items[slot]?.playbackId == playbackId) clearSlot(slot, keepFrame = true)
    }

    /** The last clip [onCompletedCallback] was called for, so a repeated end isn't reported twice. */
    private var completedId: UUID? = null

    /** The clip passed to [play] whose start hasn't been reported yet. */
    private var awaitingStart: UUID? = null

    /**
     * Per slot: report the next frame the player releases. Set on the main thread by [play], read
     * and cleared on the playback thread, which is where frames are released.
     */
    private val watchFrames = arrayOf(AtomicBoolean(false), AtomicBoolean(false))

    fun prepare(item: PlaybackItem.Video) {
        load(inactiveSlot, item)
    }

    /** Loads [item] into [slot], paused. In hard-cut mode the decoder is not opened yet. */
    private fun load(slot: Int, item: PlaybackItem.Video) {
        val replaced = items[slot]?.playbackId
        if (replaced != null && replaced == trialPlaybackId && replaced != item.playbackId) {
            endTrial("the parked clip was replaced before its cut")
        }
        slotGeneration[slot]++
        retryCount[slot] = 0
        items[slot] = item
        deferred[slot] = false
        releaseDecoder(slot)
        setReady(slot, false)
        // During a hard cut the inactive slot is still the one on screen; leave its layout alone.
        if (!isFrozen(slot)) {
            setSize(slot, item.sizeHint)
            setFraming(slot, item.framing)
        }

        requestHeaders.set(slot, item.requestHeaders)
        val p = players[slot]
        p.volume = 0f
        p.setPlaybackSpeed(1f)
        setTracksOff(slot, false)
        p.setMedia(item)
        p.playWhenReady = false

        if (singleDecoderMode && slot != currentSlot && items[currentSlot] != null) {
            // Opening a second decoder fails on this device. Report ready so the cut is not
            // held up; play() opens the decoder once the outgoing clip has let go of its own.
            deferred[slot] = true
            setReady(slot, true)
            openAhead(slot)
            return
        }
        // With nothing playing here this clip is the one about to be on screen, so it counts as
        // playing and always gets a decoder. A clip staged behind another gets one only if spare.
        if (!acquireDecoder(slot, playing = slot == currentSlot || items[currentSlot] == null)) {
            deferred[slot] = true
            setReady(slot, true)
            openAhead(slot)
            return
        }
        p.prepare()
    }

    /**
     * Takes a decoder for [slot] from the shared budget. Always true without a budget, and for a
     * [playing] clip. False for a staged clip when no decoder is spare: it is then parked and cut
     * to hard, as on a device that can't open a second decoder.
     */
    private fun acquireDecoder(slot: Int, playing: Boolean): Boolean {
        val budget = decoderBudget ?: return true
        leases[slot]?.let {
            if (playing) budget.promote(it)
            return true
        }
        leases[slot] = budget.acquire(playing) { onDecoderRevoked(slot) } ?: return false
        if (budget.overLimit) items[slot]?.let { onOverLimitCallback?.invoke(it.playbackId) }
        return true
    }

    private fun releaseDecoder(slot: Int) {
        val lease = leases[slot] ?: return
        leases[slot] = null
        decoderBudget?.release(lease)
    }

    /** Another player's clip on screen needed the decoder [slot]'s staged clip was holding. */
    private fun onDecoderRevoked(slot: Int) {
        leases[slot] = null
        if (items[slot] == null) return
        Log.w(TAG, "Slot $slot (${items[slot]?.assetId}): decoder given to another zone; its cut will be a hard cut")
        park(slot)
    }

    /**
     * Parks [slot]'s staged clip without a decoder; play() opens it at the cut. The player keeps
     * its media item for that later prepare(). Bumping the generation drops any retry still queued
     * for it, which would reopen a decoder.
     */
    /**
     * Opens a parked clip's source with every track switched off: the file or stream is opened and
     * its header read, but no decoder is. The cut then only has to open the decoder.
     */
    private fun openAhead(slot: Int) {
        setTracksOff(slot, true)
        players[slot].prepare()
    }

    /** Audio stays off for a muted clip, whose audio track is never decoded. */
    private fun setTracksOff(slot: Int, off: Boolean) {
        val p = players[slot]
        val muted = (items[slot]?.volume ?: 0f) <= 0f
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, off)
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, off || muted)
            .build()
    }

    private fun park(slot: Int) {
        players[slot].stop()
        slotGeneration[slot]++
        retryCount[slot] = 0
        deferred[slot] = true
        releaseDecoder(slot)
        setReady(slot, true)
    }

    fun play(item: PlaybackItem.Video) {
        retired = false
        val target = inactiveSlot
        val old = currentSlot

        if (items[target]?.playbackId != item.playbackId) load(target, item)

        val p = players[target]
        // Before the clip starts, so that the first frame released, which reports the start, is
        // one on the screen. A parked clip gets the surface once the outgoing one has let go.
        stillNext[target].set(false)
        startWhenReady[target] = !deferred[target] && giveSurface(target)
        p.volume = item.volume
        p.playWhenReady = true
        // A staged clip already shows its first frame, paused; it starts once the clock runs,
        // which with audio waits for the audio output. The next frame released marks that.
        awaitingStart = item.playbackId
        watchFrames[target].set(!startWhenReady[target])
        currentSlot = target
        resetWatchdog()
        startWatchdog()
        if (item.timeline != null) startTimeline(target) else stopTimeline()
        if (!reclaimedSinceCut) reclaimStreak = 0
        reclaimedSinceCut = false

        if (deferred[target]) {
            // Hard cut: free the outgoing clip's decoder, then open the incoming one. The outgoing
            // slot stays on screen, frozen on its last frame, until the new clip draws.
            deferred[target] = false
            setReady(target, false)
            clearSlot(old, keepFrame = true)
            giveSurface(target, opening = true)
            if (size(target) == null) {
                setSize(target, item.sizeHint)
                setFraming(target, item.framing)
            }
            pendingFlip = target
            cutRetryUsed = false
            acquireDecoder(target, playing = true)
            // The decoder shows the clip's first frame while the clip is still buffering, up to
            // half a second before it runs. The start is the first frame released once it is ready.
            watchFrames[target].set(false)
            startWhenReady[target] = true
            setTracksOff(target, false)
            p.prepare()
            return
        }

        acquireDecoder(target, playing = true) // the staged clip's decoder can't be taken any more
        pendingFlip = -1
        renderState = renderState.copy(activeSlot = target)
        releaseSlot(old)
    }

    /** [slot]'s player reached the end of its media. */
    private fun onPlaybackEnded(slot: Int) {
        val item = items[slot] ?: return
        // Only the clip that is playing; a staged one sits paused on its first frame.
        if (slot != currentSlot || deferred[slot] || item.playbackId == completedId) return
        completedId = item.playbackId
        onCompletedCallback?.invoke(item.playbackId)
    }

    /** Main thread: the first frame since [play] was released on [slot]. */
    private fun onFrameReleased(slot: Int) {
        val id = items[slot]?.playbackId ?: return
        if (id != awaitingStart || slot != currentSlot) return
        awaitingStart = null
        val position = players[slot].currentPosition.coerceAtLeast(0L)
        onStartedCallback?.invoke(id, System.currentTimeMillis() - position)
    }

    private fun onFirstFrame(slot: Int) {
        setReady(slot, true)
        // A clip with no audio track to open can stay ready all through its hard cut, and then no
        // change of state follows to start the watch for its first moving frame.
        if (startWhenReady[slot] && players[slot].playbackState == Player.STATE_READY) {
            startWhenReady[slot] = false
            if (slot == currentSlot && awaitingStart == items[slot]?.playbackId) watchFrames[slot].set(true)
        }
        if (slot != pendingFlip) return
        pendingFlip = -1
        if (trialPlaybackId != null && items[slot]?.playbackId == trialPlaybackId) {
            // The parked clip opened its decoder once the other was released: the device really
            // can't run two at once.
            Log.w(TAG, "Confirmed: device can't run two video decoders at once; keeping hard cuts")
            trialPlaybackId = null
        }
        val other = 1 - slot
        renderState = renderState.copy(activeSlot = slot)
        // The slot just hidden was frozen on the old clip's frame; it may since have been given
        // the next item, whose own declared ratio applies.
        setSize(other, items[other]?.sizeHint)
        setFraming(other, items[other]?.framing)
    }

    /**
     * Stops [slot] and forgets its item. With [keepFrame] the slot keeps its layout so the last
     * decoded frame, which the TextureView holds on to, stays correctly shaped on screen.
     */
    private fun clearSlot(slot: Int, keepFrame: Boolean) {
        slotGeneration[slot]++
        items[slot] = null
        requestHeaders.set(slot, emptyMap())
        deferred[slot] = false
        releaseDecoder(slot)
        retryCount[slot] = 0
        watchFrames[slot].set(false)
        stillNext[slot].set(false)
        startWhenReady[slot] = false
        if (pendingFlip == slot) pendingFlip = -1
        if (timelineSlot == slot) stopTimeline()
        val p = players[slot]
        // The player is reused for later clips, which must not inherit a corrected speed.
        p.setPlaybackSpeed(1f)
        p.stop()
        p.clearMediaItems()
        p.playWhenReady = false
        setReady(slot, false)
        if (!keepFrame) {
            setSize(slot, null)
            setFraming(slot, null)
        }
    }

    private fun onPlayerError(slot: Int, error: PlaybackException) {
        val item = items[slot] ?: return
        val message = error.message ?: error.errorCodeName
        Log.w(TAG, "Slot $slot (${item.assetId}): ${error.errorCodeName}: $message")
        val code = error.errorCode

        when (classifyError(error)) {
            ErrorAction.REJOIN_LIVE -> if (retryCount[slot] < MAX_RETRIES) {
                retryCount[slot]++
                lastRetryAt[slot] = SystemClock.elapsedRealtime()
                players[slot].seekToDefaultPosition()
                players[slot].prepare()
                return
            }
            ErrorAction.RETRY -> {
                if (isDecoderResourceError(code)) {
                    if (slot == pendingFlip) {
                        if (!cutRetryUsed) {
                            // stop() on the outgoing player runs on its own playback thread, so
                            // this one can reach codec init before the old codec is freed. Try
                            // again shortly, without counting it against the clip.
                            cutRetryUsed = true
                            retryAfter(slot, CUT_RETRY_DELAY_MS)
                            return
                        }
                        if (item.playbackId == trialPlaybackId) {
                            // The other slot is empty and the decoder still won't open, so the
                            // clip was at fault, not the device.
                            fail(slot, message)
                            return
                        }
                    } else if (switchToSingleDecoder(slot)) {
                        return
                    }
                }
                val limit = retryLimit(code)
                if (retryCount[slot] < limit) {
                    scheduleRetry(slot, limit)
                    return
                }
            }
            ErrorAction.FATAL -> Unit
        }
        fail(slot, message)
    }

    /**
     * Handles running out of decoders when both slots hold one. Returns true if that was the cause
     * and it has been dealt with, so the error is not reported.
     */
    private fun switchToSingleDecoder(failedSlot: Int): Boolean {
        val other = 1 - failedSlot
        if (items[other] == null || deferred[other]) return false
        val staged = if (failedSlot == currentSlot) other else failedSlot
        if (staged == failedSlot) {
            // Only a staged clip failing to open next to a playing one says the device can't run
            // two decoders. Its own cut will tell whether the device or the clip was at fault.
            if (!singleDecoderMode) {
                Log.w(TAG, "Second video decoder failed to open; trying hard cuts")
                singleDecoderMode = true
                trialPlaybackId = items[staged]?.playbackId
            }
        } else {
            // The playing clip lost its decoder. Once, that proves nothing about running two (another
            // app may have taken it), so the staged clip is parked for this one cut only. On a
            // second cut in a row, staging is the cause: switch to hard cuts.
            if (!reclaimedSinceCut) {
                reclaimedSinceCut = true
                reclaimStreak++
            }
            if (reclaimStreak >= RECLAIM_STREAK_FOR_HARD_CUTS && !singleDecoderMode) {
                Log.w(TAG, "Playing clip lost its decoder on $reclaimStreak cuts in a row; switching to hard cuts")
                singleDecoderMode = true
                trialPlaybackId = null
            } else {
                Log.w(TAG, "Playing clip lost its decoder; next cut is a hard cut")
            }
        }
        // Its player is idle after the error, or is stopped here.
        park(staged)
        // If the clip on screen was the one that lost out, it can have the decoder back now.
        if (failedSlot == currentSlot) scheduleRetry(failedSlot)
        return true
    }

    /** Uses up one of [limit] retries for [slot]; the last one rebuilds the player. */
    private fun scheduleRetry(slot: Int, limit: Int = MAX_RETRIES) {
        retryCount[slot]++
        lastRetryAt[slot] = SystemClock.elapsedRealtime()
        val attempt = retryCount[slot]
        retryAfter(slot, RETRY_DELAY_MS * attempt, rebuild = attempt >= limit)
    }

    private fun retryAfter(slot: Int, delayMs: Long, rebuild: Boolean = false) {
        val generation = slotGeneration[slot]
        handler.postDelayed({
            if (!released && slotGeneration[slot] == generation) retry(slot, rebuild)
        }, delayMs)
    }

    /** Drops a provisional switch to hard cuts, so the next clip is staged with its own decoder. */
    private fun endTrial(reason: String) {
        Log.w(TAG, "Back to seamless cuts: $reason")
        singleDecoderMode = false
        trialPlaybackId = null
    }

    private fun retry(slot: Int, rebuild: Boolean) {
        val item = items[slot] ?: return
        if (deferred[slot]) return
        setReady(slot, false)
        if (!rebuild) {
            players[slot].prepare()
            return
        }
        // Last attempt: a codec or renderer can be left in a state only a new player clears.
        val old = players[slot]
        val position = old.currentPosition
        val playWhenReady = old.playWhenReady
        val volume = old.volume
        old.release()
        val p = buildPlayer(slot)
        players[slot] = p
        p.attach(slot)
        p.volume = volume
        p.setAudioEnabled(item.volume > 0f)
        p.setMedia(item, position)
        p.playWhenReady = playWhenReady
        p.prepare()
    }

    /** Gives up on [slot]'s item and reports it. A failed current clip stays frozen on screen. */
    private fun fail(slot: Int, message: String) {
        val item = items[slot] ?: return
        val isCurrent = slot == currentSlot
        val visible = renderState.activeSlot
        if (item.playbackId == trialPlaybackId) endTrial("the parked clip failed on its own")
        clearSlot(slot, keepFrame = isCurrent && slot == visible)
        if (isCurrent && slot != visible) {
            // A hard cut to this slot never drew, so the outgoing slot is still on screen with its
            // last frame. Make that slot current again so the frozen frame stays up until the next
            // cut. A clip already staged there (parked, so its decoder is closed) moves to the
            // hidden slot, where the next play() expects it.
            val staged = items[visible]
            if (staged != null) clearSlot(visible, keepFrame = true)
            currentSlot = visible
            resetWatchdog()
            if (staged != null) load(inactiveSlot, staged)
        }
        if (isCurrent) {
            stopWatchdog()
            onErrorCallback?.invoke(message)
        } else {
            onPreloadErrorCallback?.invoke(item.assetId, message)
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
        Log.e(TAG, "Slot $slot (${items[slot]?.assetId}): $message", error)
        val broken = players[slot]
        try {
            broken.clearVideoSurface()
            broken.release()
        } catch (e: Exception) {
            Log.w(TAG, "Slot $slot: releasing the broken player failed: $e")
        }
        crashPending[slot].set(false)
        players[slot] = buildPlayer(slot).also { it.attach(slot) }
        fail(slot, message)
    }

    private fun onTracksChanged(slot: Int, tracks: Tracks) {
        val message = tracks.unsupportedVideoMessage() ?: return
        if (items[slot] == null) return
        Log.w(TAG, "Slot $slot: $message")
        fail(slot, message)
    }

    private fun resetWatchdog() {
        watchedSlot = -1
    }

    private fun checkForStall() {
        val slot = currentSlot
        val p = players[slot]
        val now = SystemClock.elapsedRealtime()
        val active = items[slot] != null && !deferred[slot] && p.playWhenReady &&
            (p.playbackState == Player.STATE_BUFFERING || p.playbackState == Player.STATE_READY)
        if (!active || watchedSlot != slot || watchedGeneration != slotGeneration[slot]) {
            watchedSlot = slot
            watchedGeneration = slotGeneration[slot]
            lastPosition = p.currentPosition
            lastProgressAt = now
            return
        }
        val position = p.currentPosition
        if (position != lastPosition) {
            lastPosition = position
            lastProgressAt = now
            // Playing again for a while: earlier failures no longer count against this item.
            if (retryCount[slot] > 0 && now - lastRetryAt[slot] > RETRY_FORGET_MS) retryCount[slot] = 0
            return
        }
        if (config.stallTimeoutMs <= 0 || now - lastProgressAt < config.stallTimeoutMs) return

        lastProgressAt = now
        val message = "Playback stalled for ${config.stallTimeoutMs / 1000}s"
        Log.w(TAG, "Slot $slot (${items[slot]?.assetId}): $message")
        if (retryCount[slot] < MAX_RETRIES) {
            p.stop() // leaves the media item and position for the retry's prepare()
            scheduleRetry(slot)
        } else {
            fail(slot, message)
        }
    }

    private fun startTimeline(slot: Int) {
        timelineSlot = slot
        lastSeekAt = Long.MIN_VALUE / 2
        timelineTicks = 0
        speedUpBlocked = false
        handler.removeCallbacks(timelineTick)
        handler.postDelayed(timelineTick, TIMELINE_INTERVAL_MS)
    }

    private fun stopTimeline() {
        timelineSlot = -1
        handler.removeCallbacks(timelineTick)
    }

    /** Nudges the current clip's speed, or seeks, to keep it on its timeline. */
    private fun keepTimeline() {
        val slot = timelineSlot
        val item = items[slot]
        val timeline = item?.timeline
        if (timeline == null || slot != currentSlot) {
            stopTimeline()
            return
        }
        // Not until the clip is really moving on screen: during a hard cut, or while its start
        // waits for the audio output, its position says nothing about how late it is.
        if (pendingFlip != -1 || deferred[slot] || item.playbackId == awaitingStart) return
        val p = players[slot]
        if (p.playbackState == Player.STATE_BUFFERING && p.playbackParameters.speed > 1f) {
            // The decoder can't keep up at this speed (or the stream can't): the clip would stall
            // where it should catch up. Normal speed for the rest of it; a seek fixes large errors.
            Log.w(TAG, "Slot $slot (${item.assetId}): stalled while sped up; no more speed-ups for this clip")
            speedUpBlocked = true
            p.setPlaybackSpeed(1f)
            return
        }
        if (p.playbackState != Player.STATE_READY || !p.playWhenReady) return

        val now = SystemClock.elapsedRealtime()
        val position = p.currentPosition
        val expected = timeline.expectedPositionMs()
        val speed = p.playbackParameters.speed
        val canSeek = now - lastSeekAt >= TimelineKeeper.SEEK_COOLDOWN_MS
        val maxSpeedUp = if (speedUpBlocked) 0f else TimelineKeeper.maxSpeedUpFor(p.videoFormat?.frameRate ?: 0f)
        when (val correction = TimelineKeeper.correct(position, expected, p.duration, speed, canSeek, maxSpeedUp)) {
            is TimelineKeeper.Correction.Speed -> p.setPlaybackSpeed(correction.speed)
            is TimelineKeeper.Correction.Seek -> {
                Log.w(TAG, "Slot $slot (${item.assetId}): ${position - expected}ms off its timeline; seeking")
                lastSeekAt = now
                p.seekTo(correction.positionMs)
            }
            TimelineKeeper.Correction.None -> Unit
        }
        // For measuring sync: adb shell setprop log.tag.GaplessTimeline DEBUG
        if (timelineTicks++ % TIMELINE_LOG_EVERY == 0 && Log.isLoggable(TIMELINE_TAG, Log.DEBUG)) {
            Log.d(TIMELINE_TAG, "asset=${item.assetId} clock=${timeline.clock.nowMs()} " +
                "error=${position - expected}ms speed=$speed")
        }
    }

    /**
     * Frees [slot] now that its clip is off the screen. A stopped player's SurfaceView goes black
     * at once, while the window frame that covers it or moves it away is still on its way, so there
     * the clip is only paused, and stopped once that frame is long out. Loading the slot meanwhile
     * replaces the clip and nothing is left to stop.
     */
    private fun releaseSlot(slot: Int) {
        if (!surfaceView) {
            clearSlot(slot, keepFrame = false)
            return
        }
        players[slot].pause()
        watchFrames[slot].set(false)
        if (timelineSlot == slot) stopTimeline()
        // Its decoder stays open a moment longer, but it no longer plays; let others count on it.
        releaseDecoder(slot)
        val generation = slotGeneration[slot]
        handler.postDelayed({
            if (!released && slotGeneration[slot] == generation && (slot != currentSlot || retired)) {
                clearSlot(slot, keepFrame = false)
            }
        }, SURFACE_HOLD_MS)
    }

    // Video has left the screen for an image or a page, and its slots are being released.
    private var retired = false

    /**
     * Video is no longer what the layer shows: an image or a page took over. Like [clear], but on
     * SurfaceViews the picture stays until what replaced it has been drawn. See [releaseSlot].
     */
    fun retire() {
        if (!surfaceView) {
            clear()
            return
        }
        retired = true
        pendingFlip = -1
        awaitingStart = null
        if (trialPlaybackId != null) endTrial("playback was cleared")
        reclaimStreak = 0
        reclaimedSinceCut = false
        stopWatchdog()
        resetWatchdog()
        releaseSlot(0)
        releaseSlot(1)
    }

    fun clear() {
        retired = false
        stopTimeline()
        clearSlot(0, keepFrame = false)
        clearSlot(1, keepFrame = false)
        currentSlot = 0
        pendingFlip = -1
        awaitingStart = null
        if (trialPlaybackId != null) endTrial("playback was cleared")
        reclaimStreak = 0
        reclaimedSinceCut = false
        stopWatchdog()
        resetWatchdog()
        renderState = renderState.copy(activeSlot = 0)
    }

    fun release() {
        released = true
        handler.removeCallbacksAndMessages(null)
        clear()
        players.forEach {
            it.clearVideoSurface()
            it.release()
        }
        playbackThreads.forEach { it.quit() }
    }

    @Composable
    fun Content(modifier: Modifier, visible: Boolean) {
        DualVideoPlayer(state = renderState, modifier = modifier, visible = visible)
    }

    /**
     * Gives the player [item] to load. An RTSP stream asked for over TCP needs a source of its
     * own: the player's default one tries UDP first and only falls back to TCP after a timeout.
     */
    private fun ExoPlayer.setMedia(item: PlaybackItem.Video, position: Long? = null) {
        val mediaItem = buildMediaItem(item)
        if (item.rtspOverTcp && isRtsp(item)) {
            val source = RtspMediaSource.Factory().setForceUseRtpTcp(true).createMediaSource(mediaItem)
            if (position == null) setMediaSource(source) else setMediaSource(source, position)
        } else {
            if (position == null) setMediaItem(mediaItem) else setMediaItem(mediaItem, position)
        }
    }

    private fun ExoPlayer.setAudioEnabled(enabled: Boolean) {
        // A muted clip needs no audio decoder or AudioTrack, and an audio output failure (no
        // device, HDMI switching) can't stop the picture.
        trackSelectionParameters = trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !enabled)
            .build()
    }

    private fun buildPlayer(slot: Int): ExoPlayer =
        createExoPlayer(context, config, { requestHeaders.get(slot) }, playbackThreads[slot].looper)
            .apply {
                videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
                repeatMode = Player.REPEAT_MODE_OFF
                // Runs on the playback thread for every frame; only a watched slot posts anything.
                setVideoFrameMetadataListener { _, _, _, _ ->
                    if (stillNext[slot].compareAndSet(true, false)) return@setVideoFrameMetadataListener
                    if (watchFrames[slot].compareAndSet(true, false)) handler.post { onFrameReleased(slot) }
                }
                if (surfaceView) addAnalyticsListener(object : AnalyticsListener {
                    override fun onVideoDecoderInitialized(
                        eventTime: AnalyticsListener.EventTime,
                        decoderName: String,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long,
                    ) {
                        if (players[slot] !== this@apply) return
                        decoderUp[slot] = true
                        movesFrames[slot] = decoderName.startsWith("OMX.")
                        if (slot == surfaceOwner && surfaceHolder != slot) attachSurface(slot, fresh = true)
                    }

                    override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                        if (players[slot] !== this@apply) return
                        decoderUp[slot] = false
                        movesFrames[slot] = false
                        // So that the decoder that replaces it is not created on the surface.
                        if (surfaceHolder == slot) {
                            (views[slot] as? SurfaceView)?.let(::clearVideoSurfaceView)
                            surfaceHolder = -1
                        }
                    }
                })
                addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() = onFirstFrame(slot)
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        // No decoder reported itself: the player can't open one with no surface.
                        if (playbackState == Player.STATE_READY && slot == surfaceOwner && surfaceHolder != slot) {
                            if (attachSurface(slot)) return
                        }
                        if (playbackState == Player.STATE_ENDED) onPlaybackEnded(slot)
                        // A staged clip has no surface to draw a first frame on until its cut.
                        if (playbackState == Player.STATE_READY && surfaceView && slot != surfaceOwner && !deferred[slot]) {
                            setReady(slot, true)
                        }
                        if (playbackState == Player.STATE_READY && startWhenReady[slot]) {
                            startWhenReady[slot] = false
                            if (slot == currentSlot && awaitingStart == items[slot]?.playbackId) watchFrames[slot].set(true)
                        }
                    }
                    // TextureView stretches frames to its bounds, so the slot has to carry the real ratio.
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (isFrozen(slot)) return
                        videoSize.displaySize()?.let { setSize(slot, it) }
                    }
                    override fun onTracksChanged(tracks: Tracks) = onTracksChanged(slot, tracks)
                    override fun onPlayerError(error: PlaybackException) = onPlayerError(slot, error)
                })
            }

    private companion object {
        const val TAG = "GaplessVideo"
        const val RETRY_DELAY_MS = 1_000L
        const val SURFACE_HOLD_MS = 500L
        // How long a clip waits for its decoder to exist before it takes the surface anyway.
        const val DECODER_WAIT_MS = 1_000L
        const val CUT_RETRY_DELAY_MS = 150L
        const val RECLAIM_STREAK_FOR_HARD_CUTS = 2
        const val RETRY_FORGET_MS = 30_000L
        const val WATCHDOG_INTERVAL_MS = 1_000L
        const val TIMELINE_INTERVAL_MS = 250L
        const val TIMELINE_LOG_EVERY = 4
        const val TIMELINE_TAG = "GaplessTimeline"
    }
}

@OptIn(UnstableApi::class)
private fun defaultExoPlayer(
    context: Context,
    config: GaplessVideoConfig,
    requestHeaders: () -> Map<String, String>,
    playbackLooper: Looper,
): ExoPlayer =
    ExoPlayer.Builder(context)
        .setPlaybackLooper(playbackLooper)
        // Every request the player makes, a progressive file or an HLS or DASH manifest, segment
        // or key, carries the headers of the clip it is loading. Local files ignore them.
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(
                ResolvingDataSource.Factory(DefaultDataSource.Factory(context)) { dataSpec ->
                    val headers = requestHeaders()
                    if (headers.isEmpty()) dataSpec else dataSpec.withAdditionalHeaders(headers)
                }
            )
        )
        .setRenderersFactory(
            DefaultRenderersFactory(context).setEnableDecoderFallback(config.enableDecoderFallback)
        )
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    config.minBufferMs,
                    config.maxBufferMs,
                    config.bufferForPlaybackMs,
                    config.bufferForPlaybackAfterRebufferMs,
                )
                .apply { if (config.targetBufferBytes > 0) setTargetBufferBytes(config.targetBufferBytes) }
                .build()
        )
        .build()
