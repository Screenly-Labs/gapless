package io.screenly.labs.gapless.internal.web

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.ViewGroup
import android.webkit.WebView
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.screenly.labs.gapless.GaplessWebConfig
import io.screenly.labs.gapless.internal.Engine
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.PlaybackItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * A/B web slots. The WebViews are created on the first web asset, not up front: constructing one
 * throws when the device has no usable WebView provider (common on TV boxes while WebView updates),
 * and that must fail only the web asset, not every playlist. A slot whose renderer process dies is
 * destroyed and replaced, since an unhandled renderer death kills the app. A renderer that stops
 * responding (it no longer paints pages or runs scripts, while its memory keeps growing) is killed
 * and replaced the same way; see [rendererAlive].
 *
 * One slot is on screen and the other is hidden. The hidden one is where the staged page loads,
 * and two others borrow it: a refresh of the page on screen, and a cut to a page that hasn't
 * painted yet. [hiddenUse] says which of the three has it.
 *
 * @param respondsToScript Whether the renderer behind a WebView still runs scripts. Replaced in tests.
 * @param killRenderer Kills the renderer behind a WebView; false when it can't be. Replaced in tests.
 */
@MainThread
internal class WebStateMachine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val config: GaplessWebConfig = GaplessWebConfig(),
    private val respondsToScript: suspend (WebView) -> Boolean = ::runsScript,
    private val killRenderer: (WebView) -> Boolean = ::terminateRenderer,
) : Engine<PlaybackItem.Web> {
    var onError: ((String) -> Unit)? = null
    var onPreloadError: ((assetId: String, message: String) -> Unit)? = null

    /** The page passed to [play] has been swapped in, painted (or after the paint timeout). */
    var onShown: ((playbackId: UUID) -> Unit)? = null

    companion object {
        private const val TAG = WEB_TAG
        private const val PAINT_TIMEOUT_MS = 5_000L
        // Kept short so the paint timeout and this check end before the controller's default
        // readyTimeoutMs of 10 seconds, which would report the hung page as started.
        private const val SCRIPT_TIMEOUT_MS = 3_000L

        /** How long a killed renderer gets to report its death before it is replaced anyway. */
        private const val RENDERER_DEATH_TIMEOUT_MS = 2_000L
        internal const val RENDERER_HUNG = "WebView renderer stopped responding"
        internal const val RENDERER_HUNG_FOR_GOOD =
            "WebView renderer stopped responding and can't be restarted on this device; restart the app"

        /** How often the renderer of the page on screen is checked; see watchForHang. */
        private const val HANG_CHECK_INTERVAL_MS = 30_000L

        /** How long a refresh may take to paint before it is given up. */
        private const val REFRESH_PATIENCE_MS = 60_000L
        private const val MAX_REDIRECTS = 20

        /** Runs a trivial script in [view]'s page; false when the renderer doesn't answer in time. */
        private suspend fun runsScript(view: WebView): Boolean {
            val answered = CompletableDeferred<Unit>()
            view.evaluateJavascript("1") { answered.complete(Unit) }
            return withTimeoutOrNull(SCRIPT_TIMEOUT_MS) { answered.await() } != null
        }

        /** False before Android 10, or with WebView running in the app's own process. */
        private fun terminateRenderer(view: WebView): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && view.webViewRenderProcess?.terminate() == true

        /** Tells the page it is on screen now; see [reveal]. */
        internal const val SHOWN_EVENT_SCRIPT = "window.dispatchEvent(new Event('gaplessshown'));"
    }

    /** Who has the hidden slot. */
    private sealed interface HiddenUse {
        /** The staged page, or nobody. */
        object Staging : HiddenUse

        /** A new copy of the page on screen loads in it; the staged page is loaded again after. */
        object Refresh : HiddenUse

        /**
         * A play() waits for its page to paint in it before swapping. One instance for each
         * play(), so one that was cancelled by the next can't end the wait that one began.
         */
        class Cut : HiddenUse
    }

    private val slots = arrayOf(WebSlot(0), WebSlot(1))

    var renderState by mutableStateOf(WebPlayerState())
        private set

    private val active: WebSlot get() = slots[renderState.activeSlot]
    private val hidden: WebSlot get() = slots[1 - renderState.activeSlot]

    private fun slotOf(view: WebView): WebSlot? = slots.firstOrNull { it.view === view }

    private var hiddenUse: HiddenUse = HiddenUse.Staging
    private val isRefreshing: Boolean get() = hiddenUse === HiddenUse.Refresh

    /** True while play() waits for the hidden slot to paint before swapping to it. */
    private val awaitingSwap: Boolean get() = hiddenUse is HiddenUse.Cut

    private fun endRefresh() {
        if (isRefreshing) hiddenUse = HiddenUse.Staging
    }

    /** The staged page. It stays staged while a refresh borrows the hidden slot from it. */
    private var pendingItem: PlaybackItem.Web? = null

    /** The page on screen, for restarting its refresh loop. */
    private var shownItem: PlaybackItem.Web? = null

    // A prepare() that came while play() waited for its page; loaded once the swap is done.
    private var heldPrepare: PlaybackItem.Web? = null

    /** Whether a page is staged or shown. Its WebViews outlive it, blanked, for the next page. */
    val holdsPage: Boolean get() = pendingItem != null || shownItem != null

    /** Whether the staged page is in the hidden slot and may be shown. */
    override val isStagedReady: Boolean
        get() = pendingItem?.let { hidden.holds(it) && hidden.committed } == true

    private var transitionJob: Job? = null
    private var refreshJob: Job? = null

    // Checks the renderer of the page on screen; see watchForHang.
    private var hangWatch: Job? = null

    /** Views of a renderer [restartRenderer] killed, whose death hasn't been reported yet. */
    private val dying = mutableSetOf<WebView>()
    private var rendererDied: CompletableDeferred<Unit>? = null

    // The last hung renderer couldn't be killed; see restartRenderer.
    private var rendererUnkillable = false

    /** The WebView whose page is on screen. Read by `gapless.isShown()` on a WebView thread. */
    @Volatile private var shownView: WebView? = null

    /** The page on screen is only a cover for what replaced it; see [keepAsCover]. */
    private var coverOnly = false

    private var debuggingConfigured = false
    private var scriptFallbackWarned = false

    /**
     * How far the player is turned, in degrees clockwise. Pages loaded from then on are told the
     * screen is turned too; see [screenRotationScript].
     */
    var pageRotation: Int = 0

    private val documentStartScripts: Boolean by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }.getOrDefault(false)
    }

    private val canMuteAudio: Boolean by lazy {
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO) }.getOrDefault(false)
    }

    /** Reports [message] for the page on screen or cut to, unless that page is only a cover now. */
    private fun report(message: String) {
        if (coverOnly) Log.w(TAG, "Not reported, the page is only a cover: $message") else onError?.invoke(message)
    }

    // Commands

    override fun prepare(item: PlaybackItem.Web) {
        if (awaitingSwap) {
            // play() is still waiting for its page to paint, in the slot this page would take.
            // The host already counts that page as cut to, so it is waited out, and this page is
            // loaded once the swap is done, as the controller holds a prepare during its own waits.
            heldPrepare = item
            return
        }
        heldPrepare = null
        transitionJob?.cancel()
        // The page on screen goes on refreshing while the next one is staged. A refresh that is
        // loading right now gives the hidden slot up and waits for its next turn.
        if (isRefreshing) restartRefreshLoop()

        ensureViews()?.let { message ->
            pendingItem = null
            onPreloadError?.invoke(item.assetId, message)
            return
        }

        pendingItem = item
        stage(item)
    }

    /** Loads the page a prepare() asked for while play() waited, now that the wait is over. */
    private fun prepareHeld() {
        val held = heldPrepare ?: return
        heldPrepare = null
        prepare(held)
    }

    /** Loads the staged page into the hidden slot. */
    private fun stage(item: PlaybackItem.Web) {
        logWebDebug("prepare(): Preloading URL into ${hidden.name} -> ${item.url}")
        loadPage(hidden, item)
    }

    override fun play(item: PlaybackItem.Web) {
        transitionJob?.cancel()
        refreshJob?.cancel()
        hangWatch?.cancel()
        // Also from a play() this one replaces: its wait is over, whenever its coroutine ends.
        hiddenUse = HiddenUse.Staging
        coverOnly = false
        heldPrepare = null

        ensureViews()?.let { message ->
            pendingItem = null
            report(message)
            return
        }

        val target = hidden
        // Staged, and still in the hidden slot: a refresh of the page on screen may have borrowed it.
        val staged = pendingItem?.playbackId == item.playbackId && target.holds(item)
        val alreadyCommitted = staged && target.committed

        if (!staged) {
            Log.w(TAG, "play(): Item was NOT pending! Forcing immediate load.")
            loadPage(target, item)
        }

        pendingItem = null

        if (alreadyCommitted) {
            // The preloaded page has already painted, so swap synchronously. Deferring to a
            // coroutine here would let a following prepare() of a non-web asset clear the web
            // slots before the swap applies, leaving a blank slot on screen.
            logWebDebug("play(): Already committed, swapping immediately to ${target.name}.")
            show(item, target)
            transitionJob = scope.launch {
                delay(150)
                if (active === target) loadBlank(hidden)
            }
            return
        }

        // Set now, not when the coroutine first runs: an error for the page that arrives in between
        // has to find play() waiting, or it is dropped and the swap silently never happens. ATOMIC
        // so the finally below runs, and clears it, even if the job is cancelled before it starts.
        val wait = HiddenUse.Cut()
        hiddenUse = wait
        val commit = target.commit
        transitionJob = scope.launch(start = CoroutineStart.ATOMIC) {
            logWebDebug("play(): Waiting for page to visually commit before swapping...")

            val swap = try {
                withTimeout(PAINT_TIMEOUT_MS) { commit.await() }
                logWebDebug("play(): Pixels painted! Swapping instantly to ${target.name}.")
                true
            } catch (_: TimeoutCancellationException) {
                when {
                    !rendererAlive(target) -> false
                    // It failed while the renderer was checked, which was reported then.
                    !target.holds(item) -> false
                    else -> {
                        Log.w(TAG, "play(): Page did not paint in time; swapping anyway.")
                        true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The page failed or its renderer died, and that was already reported. Swapping
                // would put a blank slot on screen and blank the page still showing.
                Log.w(TAG, "play(): Page failed before painting; keeping the current page: ${e.message}")
                false
            } finally {
                if (hiddenUse === wait) hiddenUse = HiddenUse.Staging
            }
            if (!swap) {
                prepareHeld()
                return@launch
            }

            show(item, target)

            delay(150)
            // The slot the old page left takes what was staged meanwhile, or the blank page.
            when {
                heldPrepare != null -> prepareHeld()
                active === target -> loadBlank(hidden)
            }
        }
    }

    /**
     * The page on screen stays up for a moment as a cover while something that isn't a page starts
     * in its place. It is no longer refreshed or checked, a cut to another page that was still
     * waiting to paint is given up, and nothing more is reported for it: the host's current asset
     * is the one that replaced it, which would take the blame.
     */
    fun keepAsCover() {
        coverOnly = true
        transitionJob?.cancel()
        refreshJob?.cancel()
        hangWatch?.cancel()
        hiddenUse = HiddenUse.Staging
    }

    override fun clear() {
        logWebDebug("clear(): Blanking both slots and resetting state.")
        transitionJob?.cancel()
        refreshJob?.cancel()
        hangWatch?.cancel()
        hiddenUse = HiddenUse.Staging
        coverOnly = false
        heldPrepare = null
        pendingItem = null
        shownItem = null
        for (slot in slots) {
            slot.commit.cancel()
            // Only a slot that holds a page. This runs on every cut to a video or an image, and
            // loading the blank page again is a full navigation each time.
            if (slot.item != null) loadBlank(slot)
        }
        shownView = null
        for (slot in slots) setMuted(slot, true)
        renderState = renderState.copy(activeSlot = 0)
    }

    fun release() {
        logWebDebug("release(): Destroying WebViews to free memory.")
        clear()
        for (slot in slots) {
            val view = slot.view ?: continue
            // Destroyed while still in the window, the WebView took down the renderer it shares
            // with the WebViews of the players that replace these ones: their page then failed
            // with "renderer gone" on a TCL TV each time the players were rebuilt.
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
            slot.view = null
        }
        publishViews()
    }

    // Showing a page

    /** Puts [item], loaded in [slot], on screen and starts refreshing it if it asks for that. */
    private fun show(item: PlaybackItem.Web, slot: WebSlot) {
        reveal(slot, item.muted)
        shownItem = item
        onShown?.invoke(item.playbackId)
        // Its own job, not part of the transition: staging the next page cancels that one.
        if (item.refreshIntervalMs > 0L) startSeamlessRefreshLoop(item)
        watchForHang()
    }

    /**
     * Puts [slot] on screen. A page is loaded and running in the hidden slot before it is shown,
     * and nothing in the web platform tells it so: `document.visibilityState` is "visible"
     * throughout. So the hidden slot is kept silent, and the page is told when its turn comes:
     * `gapless.isShown()` turns true and a `gaplessshown` event fires on its window. It gets its
     * sound unless its item is [muted].
     */
    private fun reveal(slot: WebSlot, muted: Boolean) {
        renderState = renderState.copy(activeSlot = slot.index)
        shownView = slot.view
        for (s in slots) setMuted(s, muted || s !== slot)
        slot.view?.evaluateJavascript(SHOWN_EVENT_SCRIPT, null)
    }

    private fun setMuted(slot: WebSlot, muted: Boolean) {
        val view = slot.view ?: return
        if (!canMuteAudio) return
        runCatching { WebViewCompat.setAudioMuted(view, muted) }
            .onFailure { Log.w(TAG, "Can't mute ${slot.name}: ${it.message}") }
    }

    // Refreshing the page on screen

    private fun restartRefreshLoop() {
        refreshJob?.cancel()
        endRefresh()
        shownItem?.takeIf { it.refreshIntervalMs > 0L }?.let { startSeamlessRefreshLoop(it) }
    }

    /**
     * Reloads [item] every [PlaybackItem.Web.refreshIntervalMs] while it is on screen: a new copy
     * loads in the hidden slot and is swapped in once it has painted. There is one hidden slot, so
     * while the next page is staged in it the refresh borrows the slot and the staged page is
     * loaded again afterwards. A play() that arrives in between loads the page itself.
     */
    private fun startSeamlessRefreshLoop(item: PlaybackItem.Web) {
        logWebDebug("Refresh loop started. Interval: ${item.refreshIntervalMs}ms")

        refreshJob?.cancel()
        refreshJob = scope.launch {
            while (true) {
                delay(item.refreshIntervalMs)

                val target = hidden
                if (target.view == null) continue

                logWebDebug("Refresh triggered: Preloading ${item.url} into ${target.name}")
                hiddenUse = HiddenUse.Refresh
                loadPage(target, item)
                val commit = target.commit

                try {
                    withTimeout(PAINT_TIMEOUT_MS) { commit.await() }
                    swapRefreshed(target, item)
                } catch (_: TimeoutCancellationException) {
                    // A hung renderer took the page on screen with it; that ends the refreshing.
                    if (!rendererAlive(target)) break
                    // The renderer is fine and the page is slow, such as a dashboard that waits for
                    // its data before gapless.ready(). The page on screen stays up meanwhile, so
                    // there is no hurry: given the same 5 seconds each time, it would never refresh.
                    val painted = runCatching {
                        withTimeoutOrNull(REFRESH_PATIENCE_MS - PAINT_TIMEOUT_MS) { commit.await() }
                    }.getOrNull() != null
                    // runCatching took the cancellation too: a play() that ended this wait has
                    // loaded its page into the hidden slot, which mustn't be touched from here.
                    ensureActive()
                    if (painted) {
                        swapRefreshed(target, item)
                        continue
                    }
                    endRefresh()
                    Log.w(TAG, "Refresh timed out. Keeping current page visible.")
                    restoreHiddenSlot()
                } catch (e: CancellationException) {
                    // prepare() or play() took the hidden slot for the next page. Touching it here
                    // would wipe that page and its scripts.
                    throw e
                } catch (_: Exception) {
                    endRefresh()
                    Log.w(TAG, "Refresh failed. Keeping current page visible.")
                    restoreHiddenSlot()
                }
            }
        }
    }

    /** Puts the new copy of [item], painted in [target], on screen in place of the old one. */
    private suspend fun swapRefreshed(target: WebSlot, item: PlaybackItem.Web) {
        endRefresh()
        logWebDebug("Refresh ready! Swapping instantly to ${target.name}.")
        reveal(target, item.muted)
        delay(150)
        if (active === target) restoreHiddenSlot()
    }

    /**
     * Gives the hidden slot back after a refresh used it: to the staged page, which is loaded
     * again, or to the blank page when nothing is staged.
     */
    private fun restoreHiddenSlot() {
        val staged = pendingItem
        when {
            staged == null -> loadBlank(hidden)
            hidden.item === staged -> Unit // staged again while the refresh finished
            else -> loadPage(hidden, staged)
        }
    }

    // A renderer that hangs or dies

    /**
     * Checks now and then that the renderer of the page on screen still runs scripts. One that
     * hangs while a page shows would otherwise freeze it with no error for as long as it stays up,
     * and grow until the system kills it.
     */
    private fun watchForHang() {
        hangWatch?.cancel()
        hangWatch = scope.launch {
            while (true) {
                delay(HANG_CHECK_INTERVAL_MS)
                val slot = active
                val view = shownView ?: continue
                if (isRefreshing || slot.view !== view) continue
                if (!rendererAlive(slot)) break
            }
        }
    }

    /**
     * A page in [slot] did not paint within [PAINT_TIMEOUT_MS], or the one on screen didn't answer
     * its check. A slow page still runs scripts, so the caller goes on as before. A renderer that
     * doesn't is hung: on a TV in a soak test one stopped painting every page for hours while it
     * grew past 500 MB, until the system killed it. It is killed, both slots start on a fresh one,
     * and the loss is dealt with here; see [onRendererLost]. Returns whether the renderer answers.
     *
     * A page whose scripts keep the renderer busy, such as a heavy page still loading, misses an
     * answer as a hung one does, and so does the page on screen: the slots share one renderer and
     * its main thread. Killing it would blank the page on screen every time the busy page played,
     * so a renderer gets a second check before it counts as hung.
     */
    private suspend fun rendererAlive(slot: WebSlot): Boolean {
        val view = slot.view ?: return true
        if (respondsToScript(view)) return true
        if (slot.view === view && respondsToScript(view)) return true
        // Checked again: the renderer may have died and been replaced while the script was pending.
        if (slot.view === view) restartRenderer(view)
        onRendererLost()
        return false
    }

    /** Kills the hung renderer behind [view] and replaces both WebViews, which share it. */
    private suspend fun restartRenderer(view: WebView) {
        Log.e(TAG, "$RENDERER_HUNG; restarting it")
        // Both slots share one renderer. Kill it, or the new WebViews could attach to it again, and
        // wait for it to go: views made while it is still dying join it and die with it, taking the
        // next page down. On a TCL TV that next page was reported lost every time.
        // Unless the app said not to: Android ends the app with the renderer when a WebView of its
        // own doesn't handle losing it; see GaplessWebConfig.killHungRenderer.
        val killed = config.killHungRenderer && killRenderer(view)
        // Before Android 10, or with WebView running in the app's own process, it can't be killed,
        // and the new views join it: say only a restart helps.
        rendererUnkillable = !killed
        var cut = false
        try {
            if (killed) {
                val died = CompletableDeferred<Unit>()
                rendererDied = died
                dying.clear()
                slots.mapNotNullTo(dying) { it.view }
                withTimeoutOrNull(RENDERER_DEATH_TIMEOUT_MS) { died.await() }
            }
        } catch (e: CancellationException) {
            cut = true
            throw e
        } finally {
            // Also when the wait is cancelled by a cut: views of the killed renderer left in the
            // slots would take the next page down with them.
            dying.clear()
            rendererDied = null
            for (slot in slots) {
                // A play() that cut in is waiting on this for its page: it is told the page failed,
                // so it keeps what it has and loads a page held for it.
                if (cut) slot.commit.completeExceptionally(Exception(RENDERER_HUNG)) else slot.commit.cancel()
                replaceView(slot)
            }
            publishViews()
            // The wait was cancelled by a cut or a newly staged page, whose page was shown or
            // loading in the views that went. The cancelled caller can't deal with that, so it is
            // done from here. After a clear() nothing is left to load or report.
            if (cut && (holdsPage || awaitingSwap)) onRendererLost()
        }
    }

    /**
     * A hung renderer took both pages with it. The page on screen is no longer refreshed or
     * checked, the staged page is loaded again, and the page on screen or cut to is reported.
     */
    private fun onRendererLost() {
        endRefresh()
        refreshJob?.cancel()
        hangWatch?.cancel()
        pendingItem?.let(::stage)
        report(hungMessage())
    }

    private fun hungMessage(): String = if (rendererUnkillable) RENDERER_HUNG_FOR_GOOD else RENDERER_HUNG

    /**
     * The renderer behind [view] crashed or was killed to reclaim memory. The WebView is replaced,
     * and the loss reported against whatever asset that slot was showing or loading.
     */
    private fun onRendererGone(view: WebView) {
        // A view of a renderer this machine killed: it is replaced once the renderer is gone.
        if (dying.remove(view)) {
            if (dying.isEmpty()) rendererDied?.complete(Unit)
            return
        }
        val slot = slotOf(view) ?: return
        val hadPage = slot.item != null
        val wasActive = slot === active
        val commit = slot.commit
        val message = "WebView renderer gone on ${slot.name}"
        Log.e(TAG, message)

        replaceView(slot)
        publishViews()

        if (!hadPage) return
        if (wasActive) {
            refreshJob?.cancel()
            report(message)
        } else {
            hiddenPageFailed(commit, message)
        }
    }

    /**
     * The main frame of the page in [view] failed to load. Which asset that is depends on the slot:
     * the one on screen, or the hidden one that is being preloaded, refreshed or waited on by play().
     */
    private fun onMainFrameError(view: WebView, message: String) {
        val slot = slotOf(view) ?: return
        // A blank slot has no page to fail: this is a late error from one already cleared.
        if (slot.item == null) return
        if (slot === active) {
            // The page on screen reloaded or navigated itself and that failed.
            refreshJob?.cancel()
            // While play() waits to swap, the host's current asset is already the next page, and
            // that one is about to replace this.
            if (!awaitingSwap) report(message)
        } else {
            hiddenPageFailed(slot.commit, message)
        }
        loadBlank(slot)
    }

    /**
     * The page in the hidden slot, whose load [commit] stands for, can't be shown. Whoever waits
     * for it is told, and it is reported against the asset the slot was being used for.
     */
    private fun hiddenPageFailed(commit: CompletableDeferred<Unit>, message: String) {
        // Read first: the play() or refresh that waits on the load gives the slot up when told.
        val use = hiddenUse
        commit.completeExceptionally(Exception(message))
        when (use) {
            // A failed refresh leaves the current page on screen; nothing for the host to act on.
            // The slot held the refresh, not the staged page, which the refresh loop puts back.
            HiddenUse.Refresh -> Unit
            // The page was cut to, and the host counts it as its current asset.
            is HiddenUse.Cut -> report(message)
            // The staged page, or one already swapped out and about to be blanked.
            HiddenUse.Staging -> pendingItem?.let { pending ->
                pendingItem = null
                onPreloadError?.invoke(pending.assetId, message)
            }
        }
    }

    // The slots and their WebViews

    /** Creates any missing WebView. Returns an error message when WebView can't be created. */
    private fun ensureViews(): String? {
        if (slots.all { it.view != null }) return null
        try {
            if (!debuggingConfigured && config.enableChromeDebugging) {
                WebView.setWebContentsDebuggingEnabled(true)
                logWebDebug("WebView remote debugging enabled via Chrome.")
            }
            debuggingConfigured = true
            for (slot in slots) if (slot.view == null) createView(slot)
        } catch (e: Exception) {
            Log.e(TAG, "WebView is unavailable", e)
            return "WebView is unavailable: ${e.message ?: e.javaClass.simpleName}"
        } catch (e: LinkageError) {
            // Its native library failing to load, as it can while WebView updates.
            Log.e(TAG, "WebView is unavailable", e)
            return "WebView is unavailable: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            publishViews()
        }
        return null
    }

    private fun createView(slot: WebSlot) {
        logWebDebug("Creating the WebView of ${slot.name}")
        slot.view = createSlotWebView(context, config, pageEvents)
        setMuted(slot, true)
    }

    /** Destroys [slot]'s WebView, whose renderer is gone or going, and gives it a new one. */
    private fun replaceView(slot: WebSlot) {
        val view = slot.view ?: return
        // A dead WebView must leave the hierarchy before it is destroyed.
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
        slot.view = null
        // Its scripts went with the destroyed WebView, so they aren't removed one by one.
        slot.start(null)
        setLayout(slot, WebLayout())
        if (shownView === view) shownView = null
        try {
            createView(slot)
        } catch (e: Exception) {
            Log.e(TAG, "Could not replace the WebView of ${slot.name}", e)
        } catch (e: LinkageError) {
            Log.e(TAG, "Could not replace the WebView of ${slot.name}", e)
        }
    }

    private fun publishViews() {
        renderState = renderState.copy(webViewA = slots[0].view, webViewB = slots[1].view)
    }

    private fun setLayout(slot: WebSlot, layout: WebLayout) {
        renderState = if (slot.index == 0) renderState.copy(layoutA = layout) else renderState.copy(layoutB = layout)
    }

    private fun loadPage(slot: WebSlot, item: PlaybackItem.Web) {
        assign(slot, item)
        val view = slot.view ?: return
        view.post {
            // A clear() in the same turn has already blanked the slot. Loading now would leave a
            // page running in a slot the state machine counts as empty.
            if (slot.view !== view || slot.item !== item) return@post
            if (item.requestHeaders.isEmpty()) view.loadUrl(item.url) else view.loadUrl(item.url, item.requestHeaders)
        }
    }

    private fun loadBlank(slot: WebSlot) {
        assign(slot, null)
        slot.view?.loadData(BLANK_PAGE, "text/html", "UTF-8")
    }

    /**
     * Gives [slot] the script and readiness rules of [item], or none for a blank page. A document
     * start script registered for the slot's previous page is removed first, so it can't run in
     * the next one.
     */
    private fun assign(slot: WebSlot, item: PlaybackItem.Web?) {
        slot.scriptHandlers.forEach { it.remove() }
        slot.start(item)
        setLayout(slot, WebLayout(item?.viewport, item?.framing ?: Framing()))
        val view = slot.view ?: return
        val scripts = listOfNotNull(
            pageRotation.takeIf { item != null && it != 0 }?.let { screenRotationScript(it) to setOf("*") },
            item?.viewport?.let { viewportScript(it) to setOf("*") },
            item?.javaScript?.let { it to item.javaScriptOrigins },
        )
        if (scripts.isEmpty()) return
        if (documentStartScripts) {
            for ((script, origins) in scripts) {
                try {
                    slot.scriptHandlers += WebViewCompat.addDocumentStartJavaScript(view, script, origins)
                } catch (e: IllegalArgumentException) {
                    // A malformed origin rule. The page plays without its script rather than not at all.
                    Log.e(TAG, "Can't add the script for ${item?.assetId}: ${e.message}")
                }
            }
        } else if (!scriptFallbackWarned) {
            scriptFallbackWarned = true
            Log.w(TAG, "This WebView can't run scripts at document start; they run once the page paints")
        }
    }

    /** Whether [url] is in one of [origins], as the document start script rules match it. */
    private fun originAllowed(url: String, origins: Set<String>): Boolean {
        if ("*" in origins) return true
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val port = if (uri.port == -1) "" else ":${uri.port}"
        return "${uri.scheme?.lowercase()}://${uri.host?.lowercase()}$port" in origins
    }

    /**
     * [slot]'s page may be shown once it has painted and, if it asked to be waited for, called
     * `gapless.ready()`. Only the hidden slot counts: whoever has it is waiting for this.
     */
    private fun maybeCommit(slot: WebSlot) {
        if (slot === hidden && slot.committed) slot.commit.complete(Unit)
    }

    // What the WebViews report

    private val pageEvents = object : PageEvents {
        override fun slotName(view: WebView): String = if (view === slots[0].view) "Slot A" else "Slot B"

        override fun onRedirect(view: WebView, url: String) {
            val slot = slotOf(view) ?: return
            if (slot.redirects.size < MAX_REDIRECTS) slot.redirects += url
        }

        override fun onPainted(view: WebView, url: String) {
            val slot = slotOf(view) ?: return
            // The library's own blank page is a data: URL on a slot with no page. A data: URL
            // the app gave, such as HTML it generated, paints like any other page.
            val item = slot.item?.takeUnless { url.startsWith("data:") && !it.url.startsWith("data:") } ?: return
            logWebDebug("onPageCommitVisible(): ${slot.name} has successfully painted pixels! -> $url")
            // Without document start scripts, this is the earliest the script can run.
            if (!documentStartScripts) {
                if (pageRotation != 0) view.evaluateJavascript(screenRotationScript(pageRotation), null)
                item.viewport?.let { view.evaluateJavascript(viewportScript(it), null) }
                val script = item.javaScript
                if (script != null && originAllowed(url, item.javaScriptOrigins)) {
                    view.evaluateJavascript(script, null)
                }
            }
            slot.painted = true
            maybeCommit(slot)
        }

        override fun onMainFrameError(view: WebView, message: String) =
            this@WebStateMachine.onMainFrameError(view, message)

        override fun isPageAddress(view: WebView, url: String): Boolean {
            val slot = slotOf(view) ?: return false
            return sameAddress(url, slot.item?.url) || sameAddress(url, view.url) ||
                slot.redirects.any { sameAddress(url, it) }
        }

        override fun isLoading(view: WebView): Boolean = slotOf(view)?.let { it.item != null && !it.painted } == true

        override fun onRendererGone(view: WebView) = this@WebStateMachine.onRendererGone(view)

        override fun onPageReady(view: WebView) {
            val slot = slotOf(view) ?: return
            if (slot.item == null || slot.pageReady) return
            logWebDebug("${slot.name} page called gapless.ready()")
            slot.pageReady = true
            maybeCommit(slot)
        }

        override fun isShown(view: WebView): Boolean = shownView === view
    }
}
