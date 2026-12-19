package io.screenly.labs.gapless.internal.web

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import io.screenly.labs.gapless.GaplessWebConfig

internal const val WEB_TAG = "WebStateMachine"

/** What an empty slot shows. */
internal const val BLANK_PAGE =
    "<html><head><style>body { background-color: black; margin: 0; padding: 0; }</style></head><body></body></html>"

/**
 * Debug logging, off unless enabled with `adb shell setprop log.tag.WebStateMachine DEBUG`.
 * These lines include page URLs, which may carry tokens, so they stay out of release logs.
 */
internal fun logWebDebug(message: String) {
    if (Log.isLoggable(WEB_TAG, Log.DEBUG)) Log.d(WEB_TAG, message)
}

/**
 * What a slot's WebView tells the state machine about its page. On the main thread, all but
 * [isShown].
 */
internal interface PageEvents {
    fun slotName(view: WebView): String

    /** The page's main frame is being sent on to [url]. */
    fun onRedirect(view: WebView, url: String)

    /** The document at [url] has painted. */
    fun onPainted(view: WebView, url: String)

    /** The page's main frame failed to load. */
    fun onMainFrameError(view: WebView, message: String)

    /** Whether [url] is the page's own address, or one it redirected to on its way. */
    fun isPageAddress(view: WebView, url: String): Boolean

    /** Whether the slot holds a page that hasn't painted yet. */
    fun isLoading(view: WebView): Boolean

    /** The renderer behind [view] crashed or was killed. */
    fun onRendererGone(view: WebView)

    /** The page called `gapless.ready()`. */
    fun onPageReady(view: WebView)

    /** Whether [view]'s page is the one on screen. Called on a WebView thread. */
    fun isShown(view: WebView): Boolean
}

/** The `gapless` object pages see. Its calls arrive on a WebView thread. */
private class PageBridge(private val view: WebView, private val events: PageEvents) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun isShown(): Boolean = events.isShown(view)

    @JavascriptInterface
    fun ready() {
        // Not view.post(): that waits until the view is attached to a window.
        main.post { events.onPageReady(view) }
    }
}

/**
 * A WebView for one slot, showing the blank page. It reports its page to [events], and passes what
 * the library doesn't need, and what it only watches, on to the app's own clients.
 */
@SuppressLint("SetJavaScriptEnabled")
internal fun createSlotWebView(context: Context, config: GaplessWebConfig, events: PageEvents): WebView =
    PlayerWebView(context).apply {
        // What shows behind a page that sets no background, or one only in CSS an older WebView
        // drops: white, as in a browser, until WebPlayer sets it for the slot's asset (see
        // pageBackground). The blank page an empty slot shows sets its own black.
        setBackgroundColor(android.graphics.Color.WHITE)

        // Keys from a remote, a keyboard or CEC would otherwise go into a page: the D-pad moves
        // through its links and Enter follows one. Worse, focus sits in whichever WebView took it
        // first, often the hidden slot, so the page that navigates away is the one being preloaded.
        // Touch still reaches the page on screen. An app with pages that need keys turns this back
        // on in configureWebView.
        isFocusable = false
        isFocusableInTouchMode = false

        val client = object : ForwardingWebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                logWebDebug("${events.slotName(view)} redirecting to: ${request.url}")
                if (request.isForMainFrame) events.onRedirect(view, request.url.toString())
                return super.shouldOverrideUrlLoading(view, request)
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                super.onPageCommitVisible(view, url)
                events.onPainted(view, url)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame) fail(view, "Web Error on ${events.slotName(view)}: ${error.description}")
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request.isForMainFrame) fail(view, "HTTP Error on ${events.slotName(view)}: ${errorResponse.statusCode}")
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError?) {
                // An app's client that handles certificate errors decides for itself, and may go on.
                if (handlesSslErrors(target)) return super.onReceivedSslError(view, handler, error)
                // The default cancels the request and nothing else is reported for it, so the page
                // would stay blank with no error for the host.
                handler.cancel()
                val url = error?.url
                if (url != null && events.isPageAddress(view, url)) {
                    fail(view, "SSL Error on ${events.slotName(view)}: ${sslErrorName(error.primaryError)}")
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // Returning false makes Android kill the app.
                events.onRendererGone(view)
                return true
            }

            private fun fail(view: WebView, message: String) {
                Log.e(WEB_TAG, message)
                events.onMainFrameError(view, message)
            }
        }
        webViewClient = client

        // Answers JavaScript dialogs without showing them; see [ForwardingWebChromeClient].
        val chrome = ForwardingWebChromeClient()
        webChromeClient = chrome

        // An address that turns out to be a file, such as a PDF, is downloaded, not shown, and
        // WebView reports nothing else for it: the slot would stay blank with no error.
        setDownloadListener { url, _, _, mimeType, _ ->
            if (events.isLoading(this)) {
                val message = "Not a web page: $url is a file to download (${mimeType ?: "unknown type"})"
                Log.e(WEB_TAG, message)
                events.onMainFrameError(this, message)
            }
        }

        // gapless.ready(), for pages shown only once they say so (waitForPageReady).
        val bridge = PageBridge(this, events)
        addJavascriptInterface(bridge, "gapless")

        CookieManager.getInstance().setAcceptThirdPartyCookies(this, config.allowThirdPartyCookies)

        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
            mixedContentMode = config.mixedContentMode
            useWideViewPort = true
            loadWithOverviewMode = true
            minimumFontSize = 1
            minimumLogicalFontSize = 1
            if (config.userAgent != null) userAgentString = config.userAgent
        }

        config.configureWebView?.let { configure ->
            try {
                configure(this)
            } catch (e: Exception) {
                Log.e(WEB_TAG, "configureWebView failed; using the WebView as the library set it up", e)
            }
            // Paint detection, page scripts, the viewport, readiness and hang recovery all run
            // through these, so the app's function can't take them away. A client of the app's own
            // goes behind the library's, which passes its callbacks on. The same goes for a
            // WebChromeClient, so a page's dialogs stay off the screen.
            val appClient = webViewClient
            if (appClient !== client) {
                client.target = appClient
                webViewClient = client
            }
            val appChrome = webChromeClient
            if (appChrome !== chrome) {
                if (appChrome != null) chrome.target = appChrome
                webChromeClient = chrome
            }
            if (!settings.javaScriptEnabled) {
                Log.w(WEB_TAG, "configureWebView turned JavaScript off; the library needs it and turned it back on")
                settings.javaScriptEnabled = true
            }
            addJavascriptInterface(bridge, "gapless")
        }

        loadData(BLANK_PAGE, "text/html", "UTF-8")
    }

/** Whether [client] has its own `onReceivedSslError`, and so its own answer to a bad certificate. */
internal fun handlesSslErrors(client: WebViewClient): Boolean = runCatching {
    client.javaClass.getMethod(
        "onReceivedSslError", WebView::class.java, SslErrorHandler::class.java, SslError::class.java,
    ).declaringClass != WebViewClient::class.java
}.getOrDefault(false)

/**
 * Whether two URLs name the same page, leaving out a fragment and a trailing slash, and the
 * differences WebView normalises away: the case of the scheme and host, and a default port.
 */
internal fun sameAddress(a: String?, b: String?): Boolean {
    if (a == null || b == null) return false
    fun bare(url: String): String {
        val plain = url.substringBefore('#').trimEnd('/')
        val uri = runCatching { java.net.URI(plain) }.getOrNull() ?: return plain
        val scheme = uri.scheme?.lowercase() ?: return plain
        val host = uri.host?.lowercase() ?: return plain
        val port = when {
            uri.port == -1 -> ""
            scheme == "http" && uri.port == 80 -> ""
            scheme == "https" && uri.port == 443 -> ""
            else -> ":${uri.port}"
        }
        val rest = plain.substringAfter("://").substringAfter('/', "")
        return "$scheme://$host$port/$rest".trimEnd('/')
    }
    return bare(a) == bare(b)
}

internal fun sslErrorName(primaryError: Int): String = when (primaryError) {
    SslError.SSL_NOTYETVALID -> "certificate is not valid yet"
    SslError.SSL_EXPIRED -> "certificate has expired"
    SslError.SSL_IDMISMATCH -> "certificate is for another host"
    SslError.SSL_UNTRUSTED -> "certificate authority is not trusted"
    SslError.SSL_DATE_INVALID -> "certificate date is invalid"
    else -> "certificate is invalid"
}
