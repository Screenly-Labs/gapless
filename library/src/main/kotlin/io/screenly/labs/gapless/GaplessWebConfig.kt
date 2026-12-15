package io.screenly.labs.gapless

import android.webkit.WebSettings
import android.webkit.WebView

/**
 * Configuration for WebView instances created by the library.
 *
 * @param enableChromeDebugging Enables remote debugging via Chrome DevTools. Off by default; enable during development.
 * @param userAgent User-agent string sent with every request. Null, the default, keeps the WebView's
 * own, which tells sites they are on an Android device; some then serve their mobile layout. Set a
 * desktop browser's string to get the full layout instead.
 * @param allowThirdPartyCookies Whether to accept third-party cookies. Off by default.
 * @param mixedContentMode How to handle HTTPS pages loading HTTP sub-resources.
 * Defaults to [WebSettings.MIXED_CONTENT_NEVER_ALLOW].
 * @param configureWebView Called with each WebView once the library has set it up and before it
 * loads anything, including the fresh WebView that replaces one whose renderer crashed. Use it for
 * settings the library doesn't cover: file access, cookies, a [android.webkit.WebChromeClient] for
 * console messages or permission prompts, or a JavaScript interface of the app's own. A
 * [android.webkit.WebViewClient] set here works too: the library keeps its own client on the
 * WebView and passes every callback on to the app's, except `onRenderProcessGone`, since the
 * library replaces a crashed WebView itself. A WebChromeClient is kept behind the library's in the
 * same way; the library's answers a page's JavaScript dialogs without showing them unless the app's
 * client takes them. The library also needs JavaScript and the `gapless`
 * JavaScript interface, so it turns those back on if the function removes them, with a warning in
 * the log. If the function throws, the error is logged and the WebView is used anyway.
 * @param killHungRenderer On by default, from Android 10. A page that stops painting and stops
 * running scripts has a hung renderer, which otherwise stops painting every page while its memory
 * grows; the library kills it and starts its WebViews on a new one. Android ends the whole app when
 * a renderer is killed under a WebView that doesn't handle losing it (`onRenderProcessGone`), and
 * every WebView in the app shares one renderer: one of the app's own, or of a library it uses (an
 * ad, a consent form, a help page), that is alive while the player runs and doesn't handle it would
 * take the app down with the renderer. Handle it in those, or turn this off; off, a hung renderer
 * is reported with an error that says only restarting the app helps.
 *
 * The player is rebuilt whenever its config changes, and a function is only equal to itself. Create
 * the config once, for example with `remember`, rather than on every recomposition.
 */
public data class GaplessWebConfig(
    val enableChromeDebugging: Boolean = false,
    val userAgent: String? = null,
    val allowThirdPartyCookies: Boolean = false,
    val mixedContentMode: Int = WebSettings.MIXED_CONTENT_NEVER_ALLOW,
    val configureWebView: ((WebView) -> Unit)? = null,
    val killHungRenderer: Boolean = true,
)
