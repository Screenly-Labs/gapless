package io.screenly.labs.gapless.internal.web

import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Build
import android.os.Message
import android.view.KeyEvent
import android.webkit.ClientCertRequest
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * A [WebViewClient] that passes every callback on to [target], so an app's own client keeps working
 * behind the one the library needs. Subclasses override what they handle and call `super` to pass it
 * on. [onRenderProcessGone] is the exception: the library recovers the slot itself, and an app's
 * client answering it would let Android kill the app.
 *
 * The deprecated overloads aren't forwarded; the framework's newer callbacks call them on [target]
 * when it overrides them.
 */
internal open class ForwardingWebViewClient : WebViewClient() {

    /** The app's client. A plain [WebViewClient] when there is none, which behaves as the default. */
    var target: WebViewClient = WebViewClient()

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        appCall("shouldOverrideUrlLoading", { false }) { target.shouldOverrideUrlLoading(view, request) }

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) =
        appCall("onPageStarted", { Unit }) { target.onPageStarted(view, url, favicon) }

    override fun onPageFinished(view: WebView, url: String?) = appCall("onPageFinished", { Unit }) { target.onPageFinished(view, url) }

    override fun onLoadResource(view: WebView, url: String?) = appCall("onLoadResource", { Unit }) { target.onLoadResource(view, url) }

    override fun onPageCommitVisible(view: WebView, url: String) = appCall("onPageCommitVisible", { Unit }) { target.onPageCommitVisible(view, url) }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        appCall("shouldInterceptRequest", { null }) { target.shouldInterceptRequest(view, request) }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) =
        appCall("onReceivedError", { Unit }) { target.onReceivedError(view, request, error) }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) =
        appCall("onReceivedHttpError", { Unit }) { target.onReceivedHttpError(view, request, errorResponse) }

    override fun onFormResubmission(view: WebView, dontResend: Message?, resend: Message?) =
        appCall("onFormResubmission", { Unit }) { target.onFormResubmission(view, dontResend, resend) }

    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) =
        appCall("doUpdateVisitedHistory", { Unit }) { target.doUpdateVisitedHistory(view, url, isReload) }

    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError?) =
        appCall("onReceivedSslError", { handler.cancel() }) { target.onReceivedSslError(view, handler, error) }

    override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) =
        appCall("onReceivedClientCertRequest", { request.cancel() }) { target.onReceivedClientCertRequest(view, request) }

    override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String?, realm: String?) =
        appCall("onReceivedHttpAuthRequest", { handler.cancel() }) { target.onReceivedHttpAuthRequest(view, handler, host, realm) }

    override fun shouldOverrideKeyEvent(view: WebView, event: KeyEvent?): Boolean =
        appCall("shouldOverrideKeyEvent", { false }) { target.shouldOverrideKeyEvent(view, event) }

    override fun onUnhandledKeyEvent(view: WebView, event: KeyEvent?) = appCall("onUnhandledKeyEvent", { Unit }) { target.onUnhandledKeyEvent(view, event) }

    override fun onScaleChanged(view: WebView, oldScale: Float, newScale: Float) =
        appCall("onScaleChanged", { Unit }) { target.onScaleChanged(view, oldScale, newScale) }

    override fun onReceivedLoginRequest(view: WebView, realm: String?, account: String?, args: String?) =
        appCall("onReceivedLoginRequest", { Unit }) { target.onReceivedLoginRequest(view, realm, account, args) }

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    override fun onSafeBrowsingHit(view: WebView, request: WebResourceRequest, threatType: Int, callback: SafeBrowsingResponse) =
        appCall("onSafeBrowsingHit", { callback.backToSafety(true) }) { target.onSafeBrowsingHit(view, request, threatType, callback) }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean = false
}

/**
 * Runs a callback of the app's own client. One that throws would crash the app from inside
 * WebView, so its failure is logged and [fallback] answers in its place: what the default client
 * would do, cancelling a request that waits for an answer.
 */
internal inline fun <T> appCall(name: String, fallback: () -> T, call: () -> T): T =
    try {
        call()
    } catch (e: Exception) {
        Log.e("GaplessWeb", "The app's $name threw; carrying on without it", e)
        fallback()
    }
