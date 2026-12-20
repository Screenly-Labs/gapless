package io.screenly.labs.gapless.internal.web

import androidx.test.core.app.ApplicationProvider
import io.screenly.labs.gapless.GaplessFit
import io.screenly.labs.gapless.GaplessWebConfig
import io.screenly.labs.gapless.internal.ContentSize
import io.screenly.labs.gapless.internal.Framing
import io.screenly.labs.gapless.internal.PlaybackItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.After
import android.os.Looper
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebViewClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import android.app.Activity
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Robolectric's WebView never paints, so every play() here runs into the paint timeout. Whether
 * the renderer still runs scripts is scripted through [rendererResponds].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebStateMachineTest {

    private val scope = TestScope(StandardTestDispatcher())
    private val errors = mutableListOf<String>()
    private val shown = mutableListOf<UUID>()
    private val probed = mutableListOf<Any>()
    private var rendererResponds = true
    private var onProbe: suspend () -> Unit = {}
    private var rendererKillable = false

    private val machine = WebStateMachine(
        context = ApplicationProvider.getApplicationContext(),
        scope = scope,
        respondsToScript = { view -> probed += view; onProbe(); rendererResponds },
        // Robolectric's WebView has no renderer to kill.
        killRenderer = { rendererKillable },
    ).also { m ->
        m.onError = { errors += it }
        m.onShown = { shown += it }
    }

    @After
    fun tearDown() = machine.release()

    private fun page(url: String) = PlaybackItem.Web(url).also { it.assetId = url }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    /** The page in [view] finished painting, as the WebView reports it. */
    private fun painted(view: WebView, url: String) {
        idleMain() // the load is posted
        shadowOf(view).webViewClient.onPageCommitVisible(view, url)
    }

    /** The page in [view] calls gapless.ready(). */
    private fun callReady(view: WebView) {
        val bridge = shadowOf(view).getJavascriptInterface("gapless")
        bridge.javaClass.getMethod("ready").apply { isAccessible = true }.invoke(bridge)
        idleMain()
    }

    private fun advancePastPaintTimeout() {
        scope.testScheduler.advanceTimeBy(5_001)
        scope.testScheduler.runCurrent()
    }

    // Pages that say when they are ready

    @Test
    fun `a page that waits for ready isn't ready when it paints, only once it calls ready`() {
        val item = PlaybackItem.Web("https://example.com/dash", waitForReady = true).also { it.assetId = "dash" }
        machine.prepare(item)
        val view = machine.renderState.webViewB!!

        painted(view, item.url)
        assertFalse(machine.isStagedReady)

        callReady(view)
        assertTrue(machine.isStagedReady)
    }

    @Test
    fun `a ready call before the paint counts once the page paints`() {
        val item = PlaybackItem.Web("https://example.com/dash", waitForReady = true).also { it.assetId = "dash" }
        machine.prepare(item)
        val view = machine.renderState.webViewB!!

        callReady(view)
        assertFalse(machine.isStagedReady)
        painted(view, item.url)
        assertTrue(machine.isStagedReady)
    }

    @Test
    fun `an app's own data URL page counts as painted, the library's blank page doesn't`() {
        val item = page("data:text/html,<h1>Closed</h1>")
        machine.prepare(item)
        val view = machine.renderState.webViewB!!

        painted(view, item.url)
        assertTrue(machine.isStagedReady)
    }

    @Test
    fun `the library's blank page painting on a page's slot doesn't count as the page`() {
        val item = page("https://example.com/plain")
        machine.prepare(item)
        val view = machine.renderState.webViewB!!

        painted(view, "data:text/html;charset=utf-8;base64,PGh0bWw+")
        assertFalse(machine.isStagedReady)
    }

    @Test
    fun `a page that doesn't wait is ready when it paints`() {
        val item = page("https://example.com/plain")
        machine.prepare(item)

        painted(machine.renderState.webViewB!!, item.url)

        assertTrue(machine.isStagedReady)
    }

    @Test
    fun `a waiting page that never calls ready is swapped in after the paint timeout`() {
        val item = PlaybackItem.Web("https://example.com/dash", waitForReady = true).also { it.assetId = "dash" }
        machine.prepare(item)
        painted(machine.renderState.webViewB!!, item.url)

        machine.play(item)
        advancePastPaintTimeout()

        assertEquals(listOf(item.playbackId), shown)
        assertEquals(1, machine.renderState.activeSlot)
    }

    // Scripts

    @Test
    fun `without document start scripts, the script runs when the page paints, in its origins only`() {
        val script = "document.body.style.background = 'red'"
        val item = PlaybackItem.Web(
            "https://example.com/news",
            javaScript = script,
            javaScriptOrigins = setOf("https://example.com"),
        ).also { it.assetId = "news" }
        machine.prepare(item)
        val view = machine.renderState.webViewB!!

        painted(view, "https://login.other.com/")
        assertNull(shadowOf(view).lastEvaluatedJavascript)

        painted(view, item.url)
        assertEquals(script, shadowOf(view).lastEvaluatedJavascript)
    }

    // Pages laid out at their own size

    @Test
    fun `a page with a size is laid out at it and framed, and a blanked slot fills the player again`() {
        val viewport = ContentSize(1920f, 1080f)
        val framing = Framing(GaplessFit.Cover, 0xFFFFFFFF.toInt())
        val item = PlaybackItem.Web("https://example.com/board", viewport = viewport, framing = framing)
            .also { it.assetId = "board" }
        machine.prepare(item)
        assertEquals(WebLayout(viewport, framing), machine.renderState.layoutB)
        assertEquals(WebLayout(), machine.renderState.layoutA)

        machine.clear()
        assertEquals(WebLayout(), machine.renderState.layoutB)
    }

    @Test
    fun `without document start scripts, the viewport is set when the page paints, in any origin`() {
        val viewport = ContentSize(1920f, 1080f)
        val script = "document.body.style.background = 'red'"
        val item = PlaybackItem.Web(
            "https://example.com/board",
            javaScript = script,
            javaScriptOrigins = setOf("https://example.com"),
            viewport = viewport,
        ).also { it.assetId = "board" }
        machine.prepare(item)
        val view = machine.renderState.webViewB!!

        painted(view, "https://login.other.com/")
        assertEquals(viewportScript(viewport), shadowOf(view).lastEvaluatedJavascript)

        painted(view, item.url)
        assertEquals("the page's own script runs after it", script, shadowOf(view).lastEvaluatedJavascript)
    }

    @Test
    fun `a page in a turned player is told the screen is turned, in any origin`() {
        machine.pageRotation = 90
        val item = PlaybackItem.Web("https://example.com/board").also { it.assetId = "board" }
        machine.prepare(item)
        val view = machine.renderState.webViewB!!

        painted(view, "https://login.other.com/")
        assertEquals(screenRotationScript(90), shadowOf(view).lastEvaluatedJavascript)
    }

    @Test
    fun `a page in an unturned player gets no screen script`() {
        val item = PlaybackItem.Web("https://example.com/board").also { it.assetId = "board" }
        machine.prepare(item)
        val view = machine.renderState.webViewB!!

        painted(view, item.url)
        assertNull(shadowOf(view).lastEvaluatedJavascript)
    }

    @Test
    fun `the screen script turns by quarter turns, either way`() {
        assertTrue(screenRotationScript(90).contains("var turn = 1;"))
        assertTrue(screenRotationScript(180).contains("var turn = 2;"))
        assertTrue(screenRotationScript(270).contains("var turn = 3;"))
        assertTrue(screenRotationScript(-90).contains("var turn = 3;"))
        assertTrue(screenRotationScript(360).contains("var turn = 0;"))
    }

    @Test
    fun `the viewport script sets the page's width in CSS pixels`() {
        val script = viewportScript(ContentSize(1920f, 1080f))
        assertTrue(script.contains("'width=1920'"))
        assertTrue("it leaves frames alone", script.contains("window !== window.top"))
    }

    @Test
    fun `a page's request headers go with its own request`() {
        val headers = mapOf("Authorization" to "Bearer abc")
        val item = PlaybackItem.Web("https://example.com/board", requestHeaders = headers).also { it.assetId = "board" }
        machine.prepare(item)
        val view = machine.renderState.webViewB!!
        // The load is posted to the view, which runs it only once the view is attached.
        Robolectric.buildActivity(Activity::class.java).setup().get().setContentView(view)
        idleMain()
        assertEquals(item.url, shadowOf(view).lastLoadedUrl)
        assertEquals(headers, shadowOf(view).lastAdditionalHttpHeaders)
    }

    // The app's own WebView settings

    private fun machineWith(configure: (WebView) -> Unit) = WebStateMachine(
        context = ApplicationProvider.getApplicationContext(),
        scope = scope,
        config = GaplessWebConfig(configureWebView = configure),
        respondsToScript = { rendererResponds },
    ).also { m -> m.onError = { errors += it } }

    @Test
    fun `the app's function sets up each WebView, and its own chrome client gets the callbacks`() {
        val configured = mutableListOf<WebView>()
        val titles = mutableListOf<String?>()
        val chrome = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) { titles += title }
        }
        val m = machineWith { view ->
            configured += view
            view.settings.allowFileAccess = true
            view.webChromeClient = chrome
        }
        m.prepare(page("https://example.com/a"))
        val views = listOf(m.renderState.webViewA!!, m.renderState.webViewB!!)

        assertEquals(views, configured)
        for (view in views) {
            assertTrue(view.settings.allowFileAccess)
            view.webChromeClient!!.onReceivedTitle(view, "Menu")
        }
        assertEquals(listOf<String?>("Menu", "Menu"), titles)
        m.release()
    }

    @Test
    fun `pages don't take key focus unless the app's function says so`() {
        machine.prepare(page("https://example.com/a"))
        for (view in listOf(machine.renderState.webViewA!!, machine.renderState.webViewB!!)) {
            assertFalse(view.isFocusable)
            assertFalse(view.isFocusableInTouchMode)
        }

        val m = machineWith { it.isFocusable = true }
        m.prepare(page("https://example.com/a"))
        assertTrue(m.renderState.webViewB!!.isFocusable)
        m.release()
    }

    // Refreshing the page on screen

    /** Prepares, paints and plays a page that reloads every [intervalMs]; it ends up in slot B. */
    private fun playRefreshing(intervalMs: Long): PlaybackItem.Web {
        val item = PlaybackItem.Web("https://example.com/board", refreshIntervalMs = intervalMs).also { it.assetId = "board" }
        machine.prepare(item)
        painted(machine.renderState.webViewB!!, item.url)
        machine.play(item)
        scope.testScheduler.advanceTimeBy(151) // the old slot is blanked, then the refresh loop starts
        scope.testScheduler.runCurrent()
        return item
    }

    @Test
    fun `a refresh that is under way doesn't wipe the next page staged over it`() {
        playRefreshing(intervalMs = 1_000)
        scope.testScheduler.advanceTimeBy(1_001) // the refresh starts loading into slot A
        scope.testScheduler.runCurrent()
        val next = PlaybackItem.Web("https://example.com/next", waitForReady = true).also { it.assetId = "next" }

        machine.prepare(next)
        scope.testScheduler.runCurrent() // the cancelled refresh unwinds
        val view = machine.renderState.webViewA!!
        painted(view, next.url)

        assertFalse("the staged page still waits for its ready call", machine.isStagedReady)
        callReady(view)
        assertTrue(machine.isStagedReady)
    }

    /** A refreshing page on screen in slot B with [next] staged straight after it started, in slot A. */
    private fun refreshingWithNextStaged(next: PlaybackItem.Web): PlaybackItem.Web {
        val board = PlaybackItem.Web("https://example.com/board", refreshIntervalMs = 1_000).also { it.assetId = "board" }
        machine.prepare(board)
        // Loads are posted to the views, which run them only once attached.
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setContentView(android.widget.FrameLayout(activity).apply {
            addView(machine.renderState.webViewA!!)
            addView(machine.renderState.webViewB!!)
        })
        painted(machine.renderState.webViewB!!, board.url)
        machine.play(board)
        machine.prepare(next) // as a host does on Started
        painted(machine.renderState.webViewA!!, next.url)
        assertTrue(machine.isStagedReady)
        return board
    }

    /** Puts the current views in a window, so the loads posted to them run. */
    private fun attachViews() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setContentView(android.widget.FrameLayout(activity).apply {
            addView(machine.renderState.webViewA!!)
            addView(machine.renderState.webViewB!!)
        })
        idleMain()
    }

    private fun advance(ms: Long) {
        scope.testScheduler.advanceTimeBy(ms)
        scope.testScheduler.runCurrent()
        idleMain()
    }

    @Test
    fun `a page goes on refreshing while the next web page is staged, which is loaded again afterwards`() {
        val next = page("https://example.com/next")
        val board = refreshingWithNextStaged(next)
        val a = machine.renderState.webViewA!!
        val b = machine.renderState.webViewB!!

        advance(1_001) // the refresh borrows the hidden slot
        assertEquals(board.url, shadowOf(a).lastLoadedUrl)
        assertFalse("the staged page isn't in its slot", machine.isStagedReady)

        painted(a, board.url)
        assertFalse("the refreshed copy painting doesn't make the staged page ready", machine.isStagedReady)
        scope.testScheduler.runCurrent()
        assertEquals("the refreshed copy is on screen", 0, machine.renderState.activeSlot)

        advance(151) // the staged page goes back into the slot now hidden
        assertEquals(next.url, shadowOf(b).lastLoadedUrl)
        painted(b, next.url)
        assertTrue(machine.isStagedReady)

        machine.play(next)
        assertEquals(1, machine.renderState.activeSlot)
        assertEquals(listOf(board.playbackId, next.playbackId), shown)
    }

    @Test
    fun `a cut that arrives while a refresh has the hidden slot loads the page itself`() {
        val next = page("https://example.com/next")
        val board = refreshingWithNextStaged(next)
        val a = machine.renderState.webViewA!!
        advance(1_001)
        assertEquals(board.url, shadowOf(a).lastLoadedUrl)

        machine.play(next)
        idleMain()
        assertEquals(next.url, shadowOf(a).lastLoadedUrl)
        assertEquals("the old page stays up until the new one paints", 1, machine.renderState.activeSlot)

        painted(a, next.url)
        scope.testScheduler.runCurrent()
        assertEquals(0, machine.renderState.activeSlot)
        assertEquals(listOf(board.playbackId, next.playbackId), shown)
    }

    @Test
    fun `a refresh that fails puts the staged page back`() {
        val preloadErrors = mutableListOf<String>()
        machine.onPreloadError = { assetId, _ -> preloadErrors += assetId }
        val next = page("https://example.com/next")
        val board = refreshingWithNextStaged(next)
        val a = machine.renderState.webViewA!!
        advance(1_001)

        httpError(a, board.url)
        advance(0)

        assertTrue("neither page is reported", errors.isEmpty() && preloadErrors.isEmpty())
        assertEquals(1, machine.renderState.activeSlot)
        assertEquals(next.url, shadowOf(a).lastLoadedUrl)
        painted(a, next.url)
        assertTrue(machine.isStagedReady)
    }

    // Telling a page it is on screen

    private fun isShown(view: WebView): Boolean {
        val bridge = shadowOf(view).getJavascriptInterface("gapless")
        return bridge.javaClass.getMethod("isShown").apply { isAccessible = true }.invoke(bridge) as Boolean
    }

    @Test
    fun `a page is told when it is put on screen, not while it preloads`() {
        val item = page("https://example.com/a")
        machine.prepare(item)
        val view = machine.renderState.webViewB!!
        painted(view, item.url)

        assertFalse(isShown(view))
        assertNull(shadowOf(view).lastEvaluatedJavascript)

        machine.play(item)

        assertTrue(isShown(view))
        assertFalse(isShown(machine.renderState.webViewA!!))
        assertEquals(WebStateMachine.SHOWN_EVENT_SCRIPT, shadowOf(view).lastEvaluatedJavascript)
    }

    @Test
    fun `no page is on screen once the slots are cleared`() {
        show("https://example.com/a")
        machine.clear()

        assertFalse(isShown(machine.renderState.webViewA!!))
        assertFalse(isShown(machine.renderState.webViewB!!))
    }

    // Which page an error belongs to

    private fun httpError(view: WebView, url: String, status: Int = 502) {
        val request = object : WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(url)
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }
        val response = WebResourceResponse("text/html", "utf-8", status, "Error", emptyMap(), "".byteInputStream())
        shadowOf(view).webViewClient.onReceivedHttpError(view, request, response)
    }

    /** Puts [url] on screen in slot B, staged and painted first. */
    private fun show(url: String): PlaybackItem.Web {
        val item = page(url)
        machine.prepare(item)
        painted(machine.renderState.webViewB!!, item.url)
        machine.play(item)
        scope.testScheduler.advanceTimeBy(151)
        scope.testScheduler.runCurrent()
        return item
    }

    @Test
    fun `an error on the page on screen isn't blamed on the page being preloaded`() {
        val preloadErrors = mutableListOf<String>()
        machine.onPreloadError = { assetId, _ -> preloadErrors += assetId }
        val current = show("https://example.com/a")
        val next = page("https://example.com/b")
        machine.prepare(next)
        val hidden = machine.renderState.webViewA!!

        httpError(machine.renderState.webViewB!!, current.url)

        assertEquals(listOf("HTTP Error on Slot B: 502"), errors)
        assertTrue(preloadErrors.isEmpty())
        painted(hidden, next.url)
        assertTrue("the preloaded page is still good", machine.isStagedReady)
    }

    @Test
    fun `a failed preload is reported once, and a later error on the page on screen as its own`() {
        val preloadErrors = mutableListOf<String>()
        machine.onPreloadError = { assetId, _ -> preloadErrors += assetId }
        val current = show("https://example.com/a")
        val next = page("https://example.com/b")
        machine.prepare(next)

        httpError(machine.renderState.webViewA!!, next.url)
        assertEquals(listOf(next.assetId), preloadErrors)
        assertTrue(errors.isEmpty())

        httpError(machine.renderState.webViewB!!, current.url)
        assertEquals(listOf(next.assetId), preloadErrors)
        assertEquals(listOf("HTTP Error on Slot B: 502"), errors)
    }

    @Test
    fun `an error from a slot that was already cleared is ignored`() {
        val preloadErrors = mutableListOf<String>()
        machine.onPreloadError = { assetId, _ -> preloadErrors += assetId }
        show("https://example.com/a")

        httpError(machine.renderState.webViewA!!, "https://example.com/old")

        assertTrue(errors.isEmpty())
        assertTrue(preloadErrors.isEmpty())
    }

    // Certificate errors

    private fun sslHandler(): android.webkit.SslErrorHandler =
        android.webkit.SslErrorHandler::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun sslError(url: String, error: Int = android.net.http.SslError.SSL_EXPIRED) = android.net.http.SslError(
        error, @Suppress("DEPRECATION") android.net.http.SslCertificate("a", "b", java.util.Date(), java.util.Date()), url,
    )

    @Test
    fun `a page with a bad certificate is reported and its load cancelled`() {
        val preloadErrors = mutableListOf<String>()
        machine.onPreloadError = { assetId, message -> preloadErrors += "$assetId: $message" }
        val item = page("https://example.com/a")
        machine.prepare(item)
        val view = machine.renderState.webViewB!!
        val handler = sslHandler()

        shadowOf(view).webViewClient.onReceivedSslError(view, handler, sslError("https://example.com/a"))

        assertTrue(shadowOf(handler).wasCancelCalled())
        assertEquals(listOf("https://example.com/a: SSL Error on Slot B: certificate has expired"), preloadErrors)
        assertFalse(machine.isStagedReady)
    }

    @Test
    fun `a bad certificate on something the page loads is cancelled without failing the page`() {
        val preloadErrors = mutableListOf<String>()
        machine.onPreloadError = { assetId, message -> preloadErrors += "$assetId: $message" }
        machine.prepare(page("https://example.com/a"))
        val view = machine.renderState.webViewB!!
        val handler = sslHandler()

        shadowOf(view).webViewClient.onReceivedSslError(view, handler, sslError("https://cdn.example.net/logo.png"))

        assertTrue(shadowOf(handler).wasCancelCalled())
        assertTrue(preloadErrors.isEmpty())
    }

    @Test
    fun `an app's client that handles certificate errors decides for itself`() {
        val preloadErrors = mutableListOf<String>()
        val m = machineWith { view ->
            view.webViewClient = object : WebViewClient() {
                override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError?) {
                    handler.proceed()
                }
            }
        }
        m.onPreloadError = { assetId, message -> preloadErrors += "$assetId: $message" }
        m.prepare(page("https://example.com/a"))
        val view = m.renderState.webViewB!!
        val handler = sslHandler()

        shadowOf(view).webViewClient.onReceivedSslError(view, handler, sslError("https://example.com/a"))

        assertTrue(shadowOf(handler).wasProceedCalled())
        assertTrue(preloadErrors.isEmpty())
        m.release()
    }

    // JavaScript dialogs

    private val confirmed = mutableListOf<android.webkit.JsResult>()

    /** A dialog result that records being confirmed. Its constructor is hidden, so it's built by reflection. */
    private fun dialogResult(): android.webkit.JsPromptResult {
        val receiver = Class.forName("android.webkit.JsResult\$ResultReceiver")
        val proxy = java.lang.reflect.Proxy.newProxyInstance(receiver.classLoader, arrayOf(receiver)) { _, _, args ->
            confirmed += args[0] as android.webkit.JsResult
            null
        }
        return android.webkit.JsPromptResult::class.java.getDeclaredConstructor(receiver)
            .apply { isAccessible = true }.newInstance(proxy)
    }

    private fun wasCancelled(result: android.webkit.JsResult) = shadowOf(result).wasCancelled()

    @Test
    fun `a page's dialogs are answered without being shown`() {
        machine.prepare(page("https://example.com/a"))
        val view = machine.renderState.webViewB!!
        val chrome = view.webChromeClient!!
        val (alert, confirm, prompt, unload) = List(4) { dialogResult() }

        assertTrue(chrome.onJsAlert(view, "https://example.com/a", "hi", alert))
        assertTrue(chrome.onJsConfirm(view, "https://example.com/a", "sure?", confirm))
        assertTrue(chrome.onJsPrompt(view, "https://example.com/a", "name?", "x", prompt))
        assertTrue(chrome.onJsBeforeUnload(view, "https://example.com/a", "leave?", unload))

        assertEquals(listOf<android.webkit.JsResult>(alert, unload), confirmed)
        assertTrue(wasCancelled(confirm))
        assertTrue(wasCancelled(prompt))
    }

    @Test
    fun `an app's chrome client that takes a dialog answers it itself`() {
        val m = machineWith { view ->
            view.webChromeClient = object : WebChromeClient() {
                override fun onJsConfirm(view: WebView, url: String?, message: String?, result: android.webkit.JsResult): Boolean {
                    result.confirm()
                    return true
                }
            }
        }
        m.prepare(page("https://example.com/a"))
        val view = m.renderState.webViewB!!
        val chrome = view.webChromeClient!!

        val (confirm, alert) = List(2) { dialogResult() }
        assertTrue(chrome.onJsConfirm(view, "https://example.com/a", "sure?", confirm))
        assertTrue("one it leaves alone is still kept off the screen", chrome.onJsAlert(view, "https://example.com/a", "hi", alert))

        assertEquals(listOf<android.webkit.JsResult>(confirm, alert), confirmed)
        m.release()
    }

    @Test
    fun `a page without a background of its own shows on white`() {
        machine.prepare(page("https://example.com/a"))

        for (view in listOf(machine.renderState.webViewA!!, machine.renderState.webViewB!!)) {
            assertEquals(android.graphics.Color.WHITE, shadowOf(view).backgroundColor)
        }
    }

    @Test
    fun `the app's function can give pages another background`() {
        val m = machineWith { it.setBackgroundColor(android.graphics.Color.BLACK) }
        m.prepare(page("https://example.com/a"))

        assertEquals(android.graphics.Color.BLACK, shadowOf(m.renderState.webViewB!!).backgroundColor)
        m.release()
    }

    @Test
    fun `what the library depends on is put back if the app's function takes it away`() {
        var original: WebViewClient? = null
        val m = machineWith { view ->
            original = view.webViewClient
            view.webViewClient = WebViewClient()
            view.settings.javaScriptEnabled = false
            view.removeJavascriptInterface("gapless")
        }
        m.prepare(page("https://example.com/a"))
        val view = m.renderState.webViewB!!

        assertSame(original, view.webViewClient)
        assertTrue(view.settings.javaScriptEnabled)
        assertNotNull(shadowOf(view).getJavascriptInterface("gapless"))
        m.release()
    }

    @Test
    fun `the app's own client gets the callbacks the library passes on`() {
        val served = WebResourceResponse("text/html", "utf-8", "<p>offline</p>".byteInputStream())
        val calls = mutableListOf<String>()
        val appClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = served
            override fun onPageCommitVisible(view: WebView, url: String) { calls += "commit $url" }
            override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String?, realm: String?) {
                calls += "auth $host"
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                calls += "gone"
                return false
            }
        }
        val m = machineWith { it.webViewClient = appClient }
        val item = page("https://example.com/a")
        m.prepare(item)
        val view = m.renderState.webViewB!!
        val client = shadowOf(view).webViewClient
        val request = object : WebResourceRequest {
            override fun getUrl() = android.net.Uri.parse(item.url)
            override fun isForMainFrame() = true
            override fun isRedirect() = false
            override fun hasGesture() = false
            override fun getMethod() = "GET"
            override fun getRequestHeaders() = emptyMap<String, String>()
        }

        assertNotSame("the library keeps its own client in place", appClient, client)
        assertSame(served, client.shouldInterceptRequest(view, request))
        client.onReceivedHttpAuthRequest(view, HttpAuthHandler::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance(), "example.com", "dash")
        painted(view, item.url)
        assertTrue("the library still sees the paint", m.isStagedReady)
        client.onRenderProcessGone(view, object : RenderProcessGoneDetail() {
            override fun didCrash() = true
            override fun rendererPriorityAtExit() = 0
        })
        idleMain()

        assertEquals(listOf("auth example.com", "commit ${item.url}"), calls)
        m.release()
    }

    @Test
    fun `a function that throws doesn't stop the page from playing`() {
        val m = machineWith { throw IllegalStateException("app bug") }
        m.prepare(page("https://example.com/a"))

        assertNotNull(m.renderState.webViewA)
        assertNotNull(m.renderState.webViewB)
        assertTrue(errors.isEmpty())
        m.release()
    }

    @Test
    fun `a WebView that replaces a hung one is set up by the app's function too`() {
        val configured = mutableListOf<WebView>()
        val m = machineWith { configured += it }
        rendererResponds = false
        val item = page("https://example.com/hung")
        m.prepare(item)
        m.play(item)
        advancePastPaintTimeout()

        assertEquals(4, configured.size)
        assertTrue(m.renderState.webViewA in configured && m.renderState.webViewB in configured)
        m.release()
    }

    @Test
    fun `a page without a script gets none`() {
        val item = page("https://example.com/plain")
        machine.prepare(item)
        val view = machine.renderState.webViewB!!

        painted(view, item.url)

        assertNull(shadowOf(view).lastEvaluatedJavascript)
    }

    @Test
    fun `a slow page on a responsive renderer is swapped in after the paint timeout`() {
        val item = page("https://example.com/slow")
        machine.prepare(item)
        val before = machine.renderState

        machine.play(item)
        advancePastPaintTimeout()

        assertEquals(listOf<Any>(before.webViewB!!), probed)
        assertEquals(1, machine.renderState.activeSlot)
        assertEquals(listOf(item.playbackId), shown)
        assertTrue(errors.isEmpty())
        assertSame(before.webViewA, machine.renderState.webViewA)
        assertSame(before.webViewB, machine.renderState.webViewB)
    }

    @Test
    fun `a hung renderer is replaced and the page is reported instead of shown`() {
        rendererResponds = false
        val item = page("https://example.com/hung")
        machine.prepare(item)
        val before = machine.renderState

        machine.play(item)
        advancePastPaintTimeout()

        // Robolectric's WebView can't kill its renderer, so the message says only a restart helps.
        assertEquals(1, errors.size)
        assertTrue(errors.single().startsWith(WebStateMachine.RENDERER_HUNG))
        assertTrue(shown.isEmpty())
        assertEquals(0, machine.renderState.activeSlot)
        // Both slots shared the hung renderer, so both are new.
        assertNotNull(machine.renderState.webViewA)
        assertNotNull(machine.renderState.webViewB)
        assertNotSame(before.webViewA, machine.renderState.webViewA)
        assertNotSame(before.webViewB, machine.renderState.webViewB)
    }

    @Test
    fun `a hung renderer counts as hung only after two missed checks`() {
        rendererResponds = false
        val item = page("https://example.com/hung")
        machine.prepare(item)
        val before = machine.renderState

        machine.play(item)
        advancePastPaintTimeout()

        assertEquals(listOf<Any>(before.webViewB!!, before.webViewB!!), probed)
        assertEquals(1, errors.size)
    }

    @Test
    fun `a page busy loading that misses one check and answers the next is swapped in, not killed`() {
        val item = page("https://example.com/busy-load")
        machine.prepare(item)
        val before = machine.renderState
        onProbe = { rendererResponds = probed.size != 1 }

        machine.play(item)
        advancePastPaintTimeout()

        assertEquals(2, probed.size)
        assertTrue(errors.isEmpty())
        assertEquals(listOf(item.playbackId), shown)
        assertSame(before.webViewA, machine.renderState.webViewA)
        assertSame(before.webViewB, machine.renderState.webViewB)
    }

    @Test
    fun `a renderer that hangs while its page is on screen is replaced and the page reported`() {
        val item = show("https://example.com/hangs-later")
        val before = machine.renderState
        advance(30_000)
        assertEquals("a page that answers is left alone", listOf<Any>(before.webViewB!!), probed)
        assertTrue(errors.isEmpty())

        rendererResponds = false
        advance(30_000)

        assertEquals(1, errors.size)
        assertTrue(errors.single().startsWith(WebStateMachine.RENDERER_HUNG))
        assertEquals(listOf(item.playbackId), shown)
        assertNotSame(before.webViewA, machine.renderState.webViewA)
        assertNotSame(before.webViewB, machine.renderState.webViewB)
        // Reported once: nothing is left on screen to check.
        advance(60_000)
        assertEquals(1, errors.size)
    }

    @Test
    fun `a page on screen that misses one check and answers the next is left alone`() {
        show("https://example.com/busy")
        val before = machine.renderState
        onProbe = { rendererResponds = probed.size != 1 }
        advance(30_000)

        assertEquals(2, probed.size)
        assertTrue(errors.isEmpty())
        assertSame(before.webViewB, machine.renderState.webViewB)
    }

    @Test
    fun `a page staged behind one that hangs on screen is staged again on the new renderer`() {
        show("https://example.com/hangs-later")
        val next = page("https://example.com/next")
        machine.prepare(next)
        painted(machine.renderState.webViewA!!, next.url)
        assertTrue(machine.isStagedReady)

        rendererResponds = false
        advance(30_000)
        assertEquals(1, errors.size)
        assertFalse("its WebView went with the renderer", machine.isStagedReady)
        attachViews()
        val hidden = if (machine.renderState.activeSlot == 0) machine.renderState.webViewB!! else machine.renderState.webViewA!!
        assertEquals(next.url, shadowOf(hidden).lastLoadedUrl)
        painted(hidden, next.url)
        assertTrue(machine.isStagedReady)

        machine.play(next)
        assertEquals("cut to at once", next.playbackId, shown.last())
        assertEquals(1, errors.size)
    }

    @Test
    fun `a page staged behind one whose refresh hangs is staged again on the new renderer`() {
        val next = page("https://example.com/next")
        refreshingWithNextStaged(next)
        rendererResponds = false
        advance(1_001) // the refresh borrows the hidden slot
        advance(5_001) // and doesn't paint
        assertEquals(1, errors.size)

        attachViews()
        val hidden = if (machine.renderState.activeSlot == 0) machine.renderState.webViewB!! else machine.renderState.webViewA!!
        assertEquals(next.url, shadowOf(hidden).lastLoadedUrl)
    }

    @Test
    fun `a refresh busy loading that misses one check and answers the next keeps the renderer`() {
        val next = page("https://example.com/next")
        refreshingWithNextStaged(next)
        val before = machine.renderState
        onProbe = { rendererResponds = probed.size != 1 }
        advance(1_001) // the refresh borrows the hidden slot
        advance(5_001) // and doesn't paint

        assertEquals(2, probed.size)
        assertTrue(errors.isEmpty())
        assertSame(before.webViewA, machine.renderState.webViewA)
        assertSame(before.webViewB, machine.renderState.webViewB)
    }

    @Test
    fun `a page staged behind one that hangs as its refresh starts is ready once it paints again`() {
        val board = PlaybackItem.Web("https://example.com/board", refreshIntervalMs = 32_000).also { it.assetId = "board" }
        machine.prepare(board)
        attachViews()
        painted(machine.renderState.webViewB!!, board.url)
        machine.play(board)
        val next = page("https://example.com/next")
        machine.prepare(next)
        painted(machine.renderState.webViewA!!, next.url)

        // Each check takes 3 s to go unanswered: 30 to 33 s and 33 to 36 s, with the refresh
        // starting in between, at 32 s.
        rendererResponds = false
        onProbe = { delay(3_000) }
        advance(36_001)
        assertEquals(1, errors.size)

        attachViews()
        val hidden = if (machine.renderState.activeSlot == 0) machine.renderState.webViewB!! else machine.renderState.webViewA!!
        assertEquals(next.url, shadowOf(hidden).lastLoadedUrl)
        painted(hidden, next.url)
        assertTrue("the refresh that was cut short no longer has the slot", machine.isStagedReady)
    }

    @Test
    fun `a cut that arrives while a slow refresh has the hidden slot keeps the page it loaded`() {
        val next = page("https://example.com/next")
        val board = refreshingWithNextStaged(next)
        val a = machine.renderState.webViewA!!
        advance(1_001) // the refresh borrows the hidden slot
        advance(5_001) // doesn't paint in time, and is given longer as the renderer answers
        assertTrue(errors.isEmpty())

        machine.play(next)
        advance(0) // the cancelled refresh unwinds
        assertEquals(next.url, shadowOf(a).lastLoadedUrl)

        painted(a, next.url)
        scope.testScheduler.runCurrent()
        assertEquals(0, machine.renderState.activeSlot)
        assertEquals(listOf(board.playbackId, next.playbackId), shown)
    }

    @Test
    fun `a cut to a staged page while a killed renderer dies reports that page, whose view went too`() {
        show("https://example.com/hangs-later")
        val next = page("https://example.com/next")
        machine.prepare(next)
        painted(machine.renderState.webViewA!!, next.url)
        val before = machine.renderState
        rendererResponds = false
        rendererKillable = true
        advance(30_000) // killed, and given 2 s to go
        assertTrue(errors.isEmpty())

        machine.play(next)
        assertEquals(next.playbackId, shown.last())
        advance(0)

        assertEquals(listOf(WebStateMachine.RENDERER_HUNG), errors)
        assertNotSame(before.webViewA, machine.renderState.webViewA)
        assertNotSame(before.webViewB, machine.renderState.webViewB)
        // Once: its hang check went with it.
        advance(60_000)
        assertEquals(1, errors.size)
    }

    @Test
    fun `a cut to an unstaged page while a killed renderer dies reports that page once`() {
        show("https://example.com/hangs-later")
        rendererResponds = false
        rendererKillable = true
        advance(30_000)
        assertTrue(errors.isEmpty())

        val other = page("https://example.com/other")
        machine.play(other)
        advance(0)

        assertEquals(listOf(WebStateMachine.RENDERER_HUNG), errors)
        assertFalse(other.playbackId in shown)
        advance(60_000)
        assertEquals(1, errors.size)
        assertFalse(other.playbackId in shown)
    }

    @Test
    fun `clearing the slots while a killed renderer dies reports nothing`() {
        show("https://example.com/hangs-later")
        rendererResponds = false
        rendererKillable = true
        advance(30_000)

        machine.clear()
        advance(60_000)

        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a page kept as a cover is no longer checked or refreshed, and reports nothing`() {
        playRefreshing(intervalMs = 1_000)
        val before = machine.renderState
        rendererResponds = false

        machine.keepAsCover()
        advance(60_000)

        assertTrue(probed.isEmpty())
        assertTrue(errors.isEmpty())
        assertSame(before.webViewA, machine.renderState.webViewA)
        assertSame(before.webViewB, machine.renderState.webViewB)
    }

    @Test
    fun `a page kept as a cover while its killed renderer dies reports nothing`() {
        show("https://example.com/hangs-later")
        rendererResponds = false
        rendererKillable = true
        advance(30_000)

        machine.keepAsCover()
        advance(60_000)

        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a page staged while a hung page waits to paint waits for the swap, then goes on a new renderer`() {
        rendererResponds = false
        val hung = page("https://example.com/hung")
        machine.prepare(hung)
        val before = machine.renderState
        machine.play(hung)
        scope.testScheduler.advanceTimeBy(2_000)
        scope.testScheduler.runCurrent()

        val next = page("https://example.com/next")
        machine.prepare(next)
        scope.testScheduler.runCurrent()
        // Held while play() waits: the host already counts the hung page as cut to.
        assertTrue(errors.isEmpty())
        assertSame(before.webViewB, machine.renderState.webViewB)

        advancePastPaintTimeout()
        attachViews()
        assertEquals(1, errors.size)
        assertTrue(errors.single().startsWith(WebStateMachine.RENDERER_HUNG))
        assertTrue(shown.isEmpty())
        assertNotSame(before.webViewB, machine.renderState.webViewB)
        assertEquals(next.url, shadowOf(machine.renderState.webViewB).lastLoadedUrl)

        rendererResponds = true
        machine.play(next)
        advancePastPaintTimeout()
        assertEquals(listOf(next.playbackId), shown)
    }

    @Test
    fun `a page staged while a slow page waits to paint is loaded once the slow page is shown`() {
        val slow = page("https://example.com/slow")
        machine.prepare(slow)
        val before = machine.renderState
        machine.play(slow)
        scope.testScheduler.advanceTimeBy(2_000)
        scope.testScheduler.runCurrent()

        val next = page("https://example.com/next")
        machine.prepare(next)
        scope.testScheduler.runCurrent()
        attachViews()
        // Not loaded over the page play() waits for, which the host already counts as cut to.
        assertEquals(slow.url, shadowOf(machine.renderState.webViewB).lastLoadedUrl)

        advancePastPaintTimeout()
        scope.testScheduler.advanceTimeBy(200) // the old slot is freed 150 ms after the swap
        scope.testScheduler.runCurrent()
        idleMain()
        assertTrue(errors.isEmpty())
        assertEquals(listOf(slow.playbackId), shown)
        assertEquals(1, machine.renderState.activeSlot)
        // The slot the slow page left takes the next page.
        assertSame(before.webViewA, machine.renderState.webViewA)
        assertEquals(next.url, shadowOf(machine.renderState.webViewA).lastLoadedUrl)
    }

    @Test
    fun `a page staged while a second cut waits to paint is held for that cut too`() {
        val slow = page("https://example.com/slow")
        machine.prepare(slow)
        machine.play(slow)
        advance(2_000)
        val other = page("https://example.com/other")
        machine.play(other) // cancels the first wait and starts its own
        advance(0)

        machine.prepare(page("https://example.com/next"))
        attachViews()

        assertEquals("not loaded over the page the cut waits for", other.url, shadowOf(machine.renderState.webViewB).lastLoadedUrl)
        advancePastPaintTimeout()
        assertEquals(listOf(other.playbackId), shown)
    }

    @Test
    fun `the next page plays on the replacement WebViews`() {
        rendererResponds = false
        val hung = page("https://example.com/hung")
        machine.prepare(hung)
        machine.play(hung)
        advancePastPaintTimeout()

        rendererResponds = true
        val next = page("https://example.com/next")
        machine.prepare(next)
        val replacements = machine.renderState
        machine.play(next)
        advancePastPaintTimeout()

        assertEquals(listOf(next.playbackId), shown)
        assertEquals(1, machine.renderState.activeSlot)
        assertSame(replacements.webViewB, machine.renderState.webViewB)
    }

    @Test
    fun `a page staged straight after the slots are cleared under a waiting cut is loaded`() {
        machine.play(page("https://example.com/slow"))
        advance(2_000)

        machine.clear() // something that isn't a page was cut to
        val next = page("https://example.com/next")
        machine.prepare(next) // before the cancelled wait has unwound
        attachViews()
        advance(0)

        assertEquals(next.url, shadowOf(machine.renderState.webViewB).lastLoadedUrl)
        painted(machine.renderState.webViewB!!, next.url)
        assertTrue(machine.isStagedReady)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun `a cut that was still waiting to paint is given up when the page before it becomes a cover`() {
        val first = show("https://example.com/first")
        val slow = page("https://example.com/slow")
        machine.play(slow)
        advance(2_000)

        machine.keepAsCover() // a video was cut to; the first page covers it
        painted(machine.renderState.webViewA!!, slow.url)
        advance(60_000)

        assertEquals("the cover isn't swapped for a page nobody asked for any more", listOf(first.playbackId), shown)
        assertEquals(1, machine.renderState.activeSlot)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `a page that fails while its renderer is checked isn't swapped in`() {
        val first = show("https://example.com/first")
        val broken = page("https://example.com/broken")
        machine.play(broken)
        // It hasn't painted in 5 s; its renderer takes a second to answer, and the page fails meanwhile.
        onProbe = { delay(1_000) }
        advance(5_500)
        httpError(machine.renderState.webViewA!!, broken.url)
        advance(60_000)

        assertEquals("the page on screen stays", listOf(first.playbackId), shown)
        assertEquals(1, machine.renderState.activeSlot)
        assertEquals(1, errors.size)
    }

    @Test
    fun `a staged page that fails is no longer ready`() {
        val item = page("https://example.com/breaks")
        machine.prepare(item)
        val view = machine.renderState.webViewB!!
        painted(view, item.url)
        assertTrue(machine.isStagedReady)

        httpError(view, item.url) // it reloaded itself, and that failed
        assertFalse(machine.isStagedReady)
    }
}
