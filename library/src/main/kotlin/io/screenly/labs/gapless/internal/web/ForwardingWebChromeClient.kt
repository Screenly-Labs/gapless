package io.screenly.labs.gapless.internal.web

import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView

/**
 * A [WebChromeClient] that passes every callback on to [target], so an app's own client keeps
 * working behind the one the library needs.
 *
 * The JavaScript dialogs are the exception. WebView shows `alert()`, `confirm()`, `prompt()` and
 * the "leave this page?" question as native dialogs over the player, and the page's renderer,
 * which both slots share, stops until someone answers. On a signage screen nobody does. So when
 * [target] doesn't take a dialog, it is answered here without being shown: `alert()` returns,
 * `confirm()` returns false, `prompt()` returns null and the page may unload.
 *
 * The deprecated callbacks aren't forwarded; the framework's newer ones call them on [target]
 * when it overrides them.
 */
internal class ForwardingWebChromeClient : WebChromeClient() {

    /** The app's client. A plain [WebChromeClient] when there is none, which behaves as the default. */
    var target: WebChromeClient = WebChromeClient()

    override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        if (!appCall("onJsAlert", { false }) { target.onJsAlert(view, url, message, result) }) result.confirm()
        return true
    }

    override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        if (!appCall("onJsConfirm", { false }) { target.onJsConfirm(view, url, message, result) }) result.cancel()
        return true
    }

    override fun onJsPrompt(
        view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult,
    ): Boolean {
        if (!appCall("onJsPrompt", { false }) { target.onJsPrompt(view, url, message, defaultValue, result) }) result.cancel()
        return true
    }

    override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
        if (!appCall("onJsBeforeUnload", { false }) { target.onJsBeforeUnload(view, url, message, result) }) result.confirm()
        return true
    }

    override fun onProgressChanged(view: WebView, newProgress: Int) = appCall("onProgressChanged", { Unit }) { target.onProgressChanged(view, newProgress) }

    override fun onReceivedTitle(view: WebView, title: String?) = appCall("onReceivedTitle", { Unit }) { target.onReceivedTitle(view, title) }

    override fun onReceivedIcon(view: WebView, icon: Bitmap?) = appCall("onReceivedIcon", { Unit }) { target.onReceivedIcon(view, icon) }

    override fun onReceivedTouchIconUrl(view: WebView, url: String?, precomposed: Boolean) =
        appCall("onReceivedTouchIconUrl", { Unit }) { target.onReceivedTouchIconUrl(view, url, precomposed) }

    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) =
        appCall("onShowCustomView", { Unit }) { target.onShowCustomView(view, callback) }

    override fun onHideCustomView() = appCall("onHideCustomView", { Unit }) { target.onHideCustomView() }

    override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean =
        appCall("onCreateWindow", { false }) { target.onCreateWindow(view, isDialog, isUserGesture, resultMsg) }

    override fun onRequestFocus(view: WebView) = appCall("onRequestFocus", { Unit }) { target.onRequestFocus(view) }

    override fun onCloseWindow(window: WebView) = appCall("onCloseWindow", { Unit }) { target.onCloseWindow(window) }

    override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) =
        appCall("onGeolocationPermissionsShowPrompt", { callback?.invoke(origin, false, false); Unit }) { target.onGeolocationPermissionsShowPrompt(origin, callback) }

    override fun onGeolocationPermissionsHidePrompt() = appCall("onGeolocationPermissionsHidePrompt", { Unit }) { target.onGeolocationPermissionsHidePrompt() }

    override fun onPermissionRequest(request: PermissionRequest) = appCall("onPermissionRequest", { request.deny() }) { target.onPermissionRequest(request) }

    override fun onPermissionRequestCanceled(request: PermissionRequest) = appCall("onPermissionRequestCanceled", { Unit }) { target.onPermissionRequestCanceled(request) }

    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = appCall("onConsoleMessage", { false }) { target.onConsoleMessage(consoleMessage) }

    override fun getDefaultVideoPoster(): Bitmap? = appCall("getDefaultVideoPoster", { null }) { target.defaultVideoPoster }

    override fun getVideoLoadingProgressView(): View? = appCall("getVideoLoadingProgressView", { null }) { target.videoLoadingProgressView }

    override fun getVisitedHistory(callback: ValueCallback<Array<String>>?) = appCall("getVisitedHistory", { Unit }) { target.getVisitedHistory(callback) }

    override fun onShowFileChooser(
        webView: WebView, filePathCallback: ValueCallback<Array<Uri>>?, fileChooserParams: FileChooserParams?,
    ): Boolean = appCall("onShowFileChooser", { false }) { target.onShowFileChooser(webView, filePathCallback, fileChooserParams) }
}
