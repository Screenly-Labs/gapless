# HTML and JavaScript apps

A signage CMS often ships content as an archive: an `index.html` with its scripts, styles, images and
data, sometimes calling remote APIs for live data (a news feed, the weather, a menu). This guide covers
how to play such an app in gapless: where to keep its files, how to serve them, and what to do about
CORS when the app calls APIs that don't allow it.

Gapless itself only needs a URL. Everything below is done by the host app through
`GaplessWebConfig.configureWebView` and the asset's `javaScript`, so none of it needs a change in the
library.

## The setup in short

1. Unpack each archive into the app's own storage, one folder per app and version.
2. Serve each folder with androidx `WebViewAssetLoader` under its own https domain, for example
   `https://weather.apps.example.com/`.
3. Play it as a web asset whose `uri` is that address.
4. For remote APIs without CORS headers, run a small proxy on `127.0.0.1` inside the host app and inject
   a script that sends the page's cross-origin requests through it.

## Serving the files

### Unpack into the app's storage

Unpack into `filesDir`, one folder per app and version, for example `filesDir/webapps/weather/42/`. A
new version goes into a new folder, and the app switches to it once it is complete, so a page never
loads half of one version and half of another. Delete the old folder after the page has moved on.

Check every entry's path while unpacking. A zip entry named `../../shared_prefs/settings.xml` would
otherwise write outside the folder:

```kotlin
fun unpack(zip: File, into: File) {
    val root = into.canonicalFile
    ZipFile(zip).use { archive ->
        for (entry in archive.entries()) {
            val out = File(root, entry.name).canonicalFile
            require(out.toPath().startsWith(root.toPath())) { "Entry outside the folder: ${entry.name}" }
            if (entry.isDirectory) {
                out.mkdirs()
                continue
            }
            out.parentFile?.mkdirs()
            archive.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
        }
    }
}
```

### Serve each app at its own https domain

`WebViewAssetLoader` answers requests for a domain of your choosing from a folder, inside the app's
process. Requests never reach the network, so the domain doesn't need to resolve. Use one domain per
app:

```kotlin
class WebApps(private val context: Context) {
    private val loaders = ConcurrentHashMap<String, WebViewAssetLoader>()

    /** Serves [folder], an unpacked app, at https://[host]/. Call again with a new folder to update it. */
    fun serve(host: String, folder: File) {
        loaders[host] = WebViewAssetLoader.Builder()
            .setDomain(host)
            .addPathHandler("/", WebViewAssetLoader.InternalStoragePathHandler(context, folder))
            .build()
    }

    fun intercept(url: Uri): WebResourceResponse? = loaders[url.host]?.shouldInterceptRequest(url)
}
```

A separate domain per app matters because the browser keeps `localStorage`, IndexedDB, cookies and
service workers per origin. With one shared domain, every CMS app could read every other app's data.
Keep an app's domain the same across versions, so its stored data survives an update.

Use a subdomain of a domain you control, such as `<app-id>.apps.example.com`, with the app id reduced to
lowercase letters, digits and hyphens. Don't borrow a real site's domain: while the loader answers for
it, that site is unreachable from the WebView.

### Hand the loader to gapless

Gapless keeps its own `WebViewClient` on each WebView and passes `shouldInterceptRequest` on to the
app's, so set one in `configureWebView`:

```kotlin
val webConfig = remember {
    GaplessWebConfig(
        configureWebView = { view ->
            view.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                    webApps.intercept(request.url)
            }
        },
    )
}

GaplessPlayer(controller = controller, webConfig = webConfig)
```

Create the config once, as above: the player is rebuilt whenever its config changes.

If the apps register service workers, their requests go through the service worker client, not the
WebView's. Set it before the first WebView is created, for example in `Application.onCreate()`. It
takes the place of the empty client the README's "Web Page Support" section sets:

```kotlin
if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) &&
    WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
) {
    ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
        override fun shouldInterceptRequest(request: WebResourceRequest) = webApps.intercept(request.url)
    })
}
```

The loader picks each file's `Content-Type` from its extension. Browsers refuse a module script or a
WebAssembly file served with the wrong one, so check that `.mjs` and `.wasm` files load if the apps use
them.

### Play it

```kotlin
GaplessAsset.Web(
    id = "weather",
    uri = "https://weather.apps.example.com/index.html",
    viewportWidth = 1920, viewportHeight = 1080, // the size the app was designed for, if it has one
    waitForPageReady = true,
)
```

The app is shown once it first paints, which for an app that fetches its data is often an empty frame.
With `waitForPageReady = true` it is shown when it calls `gapless.ready()`, for example after it has
rendered its first data. Apps written for gapless can make the call themselves; for others, a
`javaScript` can make it on `load`. A page that never calls it is shown anyway when `play()` stops
waiting. See "Showing a page only when it is ready" in the README.

The whole app is local, so it loads offline and quickly, and the next app loads while the current asset
plays, as any web asset does.

## CORS

An app served from `https://weather.apps.example.com` that calls `fetch('https://api.weather.example/today')`
makes a cross-origin request. The browser only hands the response to the page if the API answers with
an `Access-Control-Allow-Origin` header that allows the app's origin. Many APIs and most RSS feeds
don't, because they never expected to be called from a browser, so the call fails in the WebView even
though the same URL opens fine on its own.

WebView has no setting that turns CORS off for http and https pages, and the app's code can't be
changed: it came from the CMS. What the host app can do is make those requests itself, where CORS
doesn't apply, and give the page a response that allows it.

### Recommended: a local proxy and a script that routes requests to it

The host app runs a small HTTP server on `127.0.0.1`. The page's cross-origin requests go to it as
`http://127.0.0.1:<port>/proxy?token=<token>&url=<the real URL>`. It makes the request with the app's
own HTTP client and returns the response with the CORS headers the page needs.

The page doesn't know about the proxy. A script, passed as the asset's `javaScript`, runs before the
app's own scripts and wraps `fetch` and `XMLHttpRequest` so cross-origin requests go to the proxy.
Requests for the app's own files are left alone.

```kotlin
fun corsShim(port: Int, token: String): String = """
    (function () {
      var proxy = 'http://127.0.0.1:$port/proxy?token=$token&url=';
      function proxied(url) {
        var u;
        try { u = new URL(String(url), location.href); } catch (e) { return null; }
        if (u.protocol !== 'http:' && u.protocol !== 'https:') return null;
        if (u.origin === location.origin || u.href.indexOf(proxy) === 0) return null;
        return proxy + encodeURIComponent(u.href);
      }

      var realFetch = window.fetch;
      window.fetch = async function (input, init) {
        var target = proxied(input instanceof Request ? input.url : input);
        if (!target) return realFetch.call(this, input, init);
        var request = new Request(input, init);
        var hasBody = request.method !== 'GET' && request.method !== 'HEAD';
        return realFetch.call(this, target, {
          method: request.method,
          headers: request.headers,
          body: hasBody ? await request.arrayBuffer() : undefined,
          signal: request.signal,
          redirect: request.redirect,
          cache: request.cache,
        });
      };

      var open = XMLHttpRequest.prototype.open;
      XMLHttpRequest.prototype.open = function (method, url) {
        var target = proxied(url);
        if (target) arguments[1] = target;
        return open.apply(this, arguments);
      };
    })();
""".trimIndent()

GaplessAsset.Web(
    id = "weather",
    uri = "https://weather.apps.example.com/index.html",
    javaScript = corsShim(proxy.port, proxy.token),
    javaScriptOrigins = setOf("https://weather.apps.example.com"),
)
```

`javaScriptOrigins` keeps the script, and the token in it, to the app's own origin. Without it, the
script would also run in any site the app navigates to. If an asset already has a script of its own,
put the shim first and join them.

The proxy is the host app's code. It can be built on any small HTTP server library and the app's HTTP
client. What it has to do:

- Listen on `127.0.0.1` only, never on all interfaces, on a port the system picks.
- Make a random token at startup, and refuse any request that doesn't carry it. Every app on the device
  can reach a loopback port; only pages that got the shim know the token.
- Refuse requests whose `Origin` header isn't one of your app domains. If the CMS says which hosts an
  app may call, refuse the others too.
- Forward the method, the body and the page's headers, without `Host`, `Origin`, `Cookie` and the
  hop-by-hop headers (`Connection`, `Keep-Alive`, `Transfer-Encoding`, `TE`, `Upgrade`, `Proxy-*`).
- Follow redirects itself. A redirect passed back to the page would send it to the remote host directly,
  past the proxy.
- Return the status, the body and the response headers, without `Set-Cookie`, the hop-by-hop headers and
  any `Access-Control-*` headers the server sent. Add `Access-Control-Allow-Origin` with the request's
  origin, `Vary: Origin` and `Access-Control-Expose-Headers: *`.
- Answer an `OPTIONS` preflight itself with status 204, `Access-Control-Allow-Origin`, the method and
  headers the page asked for as `Access-Control-Allow-Methods` and `Access-Control-Allow-Headers`,
  `Access-Control-Allow-Private-Network: true` and an `Access-Control-Max-Age`. A request with a JSON
  body or custom headers sends a preflight first.
- Stream bodies rather than holding them in memory, and set timeouts.

The page is https and the proxy is plain http, but browsers treat `127.0.0.1` as secure, so this isn't
blocked as mixed content. If requests to the proxy fail with `net::ERR_CLEARTEXT_NOT_PERMITTED`, allow
cleartext to `127.0.0.1` alone in the app's network security config.

The proxy can also keep the last good response of each URL and serve it while the network is down, so a
feed shows its last headlines instead of an error. That is often worth more on a screen than CORS.

What the shim doesn't cover:

- WebSockets and `EventSource`. They can be wrapped the same way, with a proxy that supports them.
- Requests made inside Web Workers and service workers. The script runs in pages, not in workers.
- Cookies. The proxy's requests don't carry the WebView's cookies, so an API that signs in with cookies
  needs the host app to supply the session itself.
- `response.url` and `xhr.responseURL`, which show the proxy's address instead of the real one.
- WebView before version 87, which can't run scripts before the page's own. The shim then runs after the
  first paint, too late for requests the app makes while loading.

Images, scripts, styles and media loaded by tags don't need CORS, so they go to their servers directly.
The exception is an `<img crossorigin>` that the app draws into a canvas and reads back.

### Lighter: CORS headers for GET requests only

If the apps only ever make GET requests, the host app can skip the server and the script.
`shouldInterceptRequest`, the same callback that serves the files, sees every request the page makes,
including `fetch('https://api.weather.example/today')`. For requests from an app domain to a host it
allows, the host app makes the request itself and returns it as a `WebResourceResponse` with
`Access-Control-Allow-Origin` added. For `OPTIONS` preflights it returns the preflight headers listed
above.

`WebResourceRequest` has no body, so this can't carry POST, PUT or PATCH requests, and WebSockets never
reach `shouldInterceptRequest`. An app that posts to an API works for some calls and not others, which
is harder to explain to app authors than a rule that always holds. Use it when you know the apps only
read.

### Simplest: no proxy

The apps then work as they would on a website: an API they call must allow their origin, or they go
through a proxy of their own, or one the CMS provides at a known address. This is the most predictable
rule for app authors, and an app behaves the same in a desktop browser while it is being built. It
fails only for apps that expect the player to take care of CORS.

## Ways that aren't recommended

### Loading the app from `file://`

Turning on `allowFileAccess` and loading `file:///data/.../index.html` does work, for simple apps.
But a `file://` page has an opaque origin, so:

- it can't `fetch()` its own JSON or other files unless `allowFileAccessFromFileURLs` is also on, and that
  setting is deprecated
- `localStorage`, IndexedDB and cookies behave differently, or not at all, across WebView versions
- service workers and ES modules don't work
- every app shares that origin, so nothing keeps one app's data from another's
- `allowFileAccess` lets any page in the WebView that reaches a `file://` URL read the app's private
  files

It doesn't help with CORS either: a remote API sees `Origin: null`, which almost none allow.

### Turning CORS off

- `allowUniversalAccessFromFileURLs = true` makes a `file://` page skip CORS entirely. It applies only to
  `file://` pages, with all the problems above, is deprecated, and lets that page read any URL with the
  device's network access.
- Chromium's `--disable-web-security` flag isn't available to a production app. WebView reads
  command-line flags only for debuggable apps or on userdebug builds of Android, so it is for local
  debugging only.

### Serving the app from a local HTTP server

The same server that runs the proxy could serve the app's files too, at `http://127.0.0.1:<port>/`.
That works, but it gives up what the asset loader does in process:

- Every app served from it shares one origin, and so its storage, unless each gets its own port.
- The origin includes the port. If the port changes after a restart, the app's stored data is gone.
- It is plain http, so it relies on loopback counting as secure for service workers and other secure
  context features.

### Sending whole websites through the proxy

Loading a website as `http://127.0.0.1:<port>/proxy?url=https://site.example/` breaks the site. Its
origin becomes the proxy's, so its cookies, logins and storage mix with every other site loaded that way.
Absolute links, redirects, sign-ins, service workers and content security policies all expect the real
origin, and fixing that means rewriting HTML, JavaScript and CSS as they pass through. Websites should
be loaded at their own address. To add headers to a website's requests, cache it for offline use or
block hosts, use `shouldInterceptRequest`, which keeps the site at its own origin.

### Routing the WebView through a proxy

androidx.webkit's `ProxyController.setProxyOverride` can send all WebView traffic through a proxy on
`127.0.0.1`, with sites kept at their own origins. But https traffic passes through it as an encrypted
tunnel, so the proxy can't add CORS headers. Seeing inside the tunnel means decrypting it with a
certificate authority of your own that the app trusts: a lot to run, and it breaks sites that pin their
certificates. The override also applies to every WebView in the app. It is for routing traffic through a
network's proxy or allowlisting hosts, not for changing responses.

### Serving the app at the API's domain

If an app calls one API, the loader could serve the app at that API's domain, for example
`https://api.weather.example/__app/index.html`. The app's calls to the API are then same-origin and need
no CORS. This works for exactly one API per app, the app's stored data mixes with that site's, and the
loader has to leave the API's real paths to the network. It is a trick for one app, not a setup for a
CMS.

### A JavaScript interface

The host app can add a `@JavascriptInterface` object whose method fetches a URL natively. The app has to
call it instead of `fetch`, so it only works for apps written for this player. It passes strings only,
blocks while it runs unless you build callbacks, and any page in the WebView can call it.
