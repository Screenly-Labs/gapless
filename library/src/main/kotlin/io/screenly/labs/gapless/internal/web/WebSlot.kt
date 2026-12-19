package io.screenly.labs.gapless.internal.web

import android.webkit.WebView
import androidx.webkit.ScriptHandler
import io.screenly.labs.gapless.internal.PlaybackItem
import kotlinx.coroutines.CompletableDeferred

/** One of the two WebViews, and the page it is loading or showing. */
internal class WebSlot(val index: Int) {
    val name: String get() = if (index == 0) "Slot A" else "Slot B"

    /** Null until the first page needs it, and where WebView can't be created. */
    var view: WebView? = null

    /** The page the slot is loading or showing, for its script and readiness; null when blank. */
    var item: PlaybackItem.Web? = null
        private set

    // Where the page redirected to on its way: a certificate error on one of these is the page's
    // own, as much as one on its address.
    val redirects = mutableListOf<String>()

    /** The document-start scripts registered for the page, removed when the page goes. */
    val scriptHandlers = mutableListOf<ScriptHandler>()

    /** The page has painted. */
    var painted = false

    /** The page has called `gapless.ready()` since it started loading. */
    var pageReady = false

    /**
     * Completes when the page may be shown, and fails when it can't be. Each load has its own, so
     * whoever waits for one page is never told about the next one in the slot.
     */
    var commit = CompletableDeferred<Unit>()
        private set

    /** The page has painted and, if it asked to be waited for, called `gapless.ready()`. */
    val committed: Boolean
        get() = item != null && painted && (item?.waitForReady != true || pageReady)

    fun holds(item: PlaybackItem.Web): Boolean = this.item?.playbackId == item.playbackId

    /** Starts the slot on [item], or on the blank page. The scripts of the page before are forgotten. */
    fun start(item: PlaybackItem.Web?) {
        this.item = item
        redirects.clear()
        scriptHandlers.clear()
        painted = false
        pageReady = false
        commit = CompletableDeferred()
    }
}
