package io.screenly.labs.gapless.internal

import io.screenly.labs.gapless.GaplessAsset

private val STREAMING_MIMES = setOf(
    "application/x-mpegurl",
    "application/vnd.apple.mpegurl",
    "application/dash+xml",
    "application/vnd.ms-sstr+xml",
    "application/x-rtsp",
)

/**
 * Whether [mimeType] is a `video/` type or an HLS, DASH, SmoothStreaming or RTSP stream type.
 * Matching ignores case and parameters such as `; codecs=...`.
 */
internal fun isVideoMimeType(mimeType: String): Boolean {
    val base = mimeType.substringBefore(';').trim().lowercase()
    return base.startsWith("video/") || base in STREAMING_MIMES
}

/**
 * Checks request headers that [owner] (such as `Asset "intro"`) carries. A line break would let a
 * value add headers or a body of its own to the request.
 */
internal fun requireValidHeaders(owner: String, headers: Map<String, String>) {
    for ((name, value) in headers) {
        // What HTTP allows, and what OkHttp and HttpURLConnection check at the request, too late
        // to tell the app which header was wrong.
        require(name.isNotEmpty() && name.all { it in '!'..'~' && it != ':' }) {
            "$owner has an invalid request header name \"$name\""
        }
        require(value.none { it == '\r' || it == '\n' }) {
            "$owner request header \"$name\" has a line break in its value"
        }
        require(value.all { it == '\t' || it in ' '..'~' }) {
            "$owner request header \"$name\" has a character outside printable ASCII in its value"
        }
    }
}

/** About 31 years: above it Media3's conversion to microseconds overflows. */
private const val MAX_TIME_MS = 1_000_000_000_000L

/** A refresh needs time to load and paint before the next one replaces it. */
private const val MIN_REFRESH_INTERVAL_MS = 1_000L

private val HTTP_AUTHORITY = Regex("^[A-Za-z][A-Za-z0-9+.-]*://([^/?#]*)")
private val SCRIPT_ORIGIN = Regex("^[A-Za-z][A-Za-z0-9+.-]*://(\\*\\.)?[^/?#:*\\s]+(:[0-9]{1,5})?$")

/** An origin rule WebView accepts: `*`, or a scheme and host with no path. */
private fun isScriptOrigin(origin: String): Boolean = origin == "*" || SCRIPT_ORIGIN.matches(origin)

/**
 * Throws IllegalArgumentException for an asset the players couldn't play as asked, naming the
 * asset and the field, so the app hears it from the call that gave the asset.
 */
internal fun validateAsset(asset: GaplessAsset) {
    val id = asset.id
    require(id.isNotBlank()) { "Asset of type ${asset::class.simpleName} has a blank id" }
    fun requireAddress(uri: String, headers: Map<String, String>) {
        require(uri.isNotBlank()) { "Asset \"$id\" has a blank uri" }
        requireValidHeaders("Asset \"$id\"", headers)
    }
    when (asset) {
        is GaplessAsset.Video -> {
            requireAddress(asset.uri, asset.requestHeaders)
            asset.mimeType?.let { mimeType ->
                require(isVideoMimeType(mimeType)) {
                    "Video \"$id\" has mimeType \"$mimeType\", which isn't a video or stream type"
                }
            }
            require(asset.volume in 0f..1f) { "Video \"$id\" volume ${asset.volume} is outside 0.0..1.0" }
            asset.durationMs?.let {
                require(it in 1..MAX_TIME_MS) { "Video \"$id\" durationMs must be between 1 and $MAX_TIME_MS, was $it" }
            }
            asset.startPositionMs?.let {
                require(it <= MAX_TIME_MS) { "Video \"$id\" startPositionMs must be at most $MAX_TIME_MS, was $it" }
            }
        }
        is GaplessAsset.Image -> {
            requireAddress(asset.uri, asset.requestHeaders)
            asset.animationLoops?.let { require(it > 0) { "Image \"$id\" animationLoops must be positive" } }
        }
        is GaplessAsset.Content -> Unit
        is GaplessAsset.Input -> {
            require(asset.inputId.isNotBlank()) { "Input \"$id\" has a blank inputId" }
            require(asset.volume in 0f..1f) { "Input \"$id\" volume ${asset.volume} is outside 0.0..1.0" }
        }
        is GaplessAsset.Web -> {
            requireAddress(asset.uri, asset.requestHeaders)
            asset.refreshIntervalMs?.let {
                require(it >= MIN_REFRESH_INTERVAL_MS) {
                    "Web page \"$id\" refreshIntervalMs must be at least $MIN_REFRESH_INTERVAL_MS, was $it"
                }
            }
            asset.javaScriptOrigins?.let { origins ->
                require(origins.isNotEmpty() && origins.none { it.isBlank() }) {
                    "Web page \"$id\" javaScriptOrigins must name at least one origin, or be null"
                }
                origins.firstOrNull { !isScriptOrigin(it) }?.let {
                    throw IllegalArgumentException(
                        "Web page \"$id\" javaScriptOrigins has \"$it\", which isn't an origin such as " +
                            "https://example.com or https://*.example.com (scheme and host, no path), or *"
                    )
                }
            }
            if (asset.javaScript != null && asset.javaScriptOrigins == null) {
                require(defaultScriptOrigins(asset.uri) != null) {
                    "Web page \"$id\" has a script, but its own origin can't be read from \"${asset.uri}\"; " +
                        "give javaScriptOrigins"
                }
            }
        }
    }
}

/**
 * The page's own origin for http and https pages, every origin for anything else, and null for
 * an http or https address whose host can't be read: never wider than the page's own.
 */
internal fun defaultScriptOrigins(uri: String): Set<String>? {
    val scheme = uri.substringBefore(':', "").lowercase()
    if (scheme != "http" && scheme != "https") return setOf("*")
    // Read by hand: java.net.URI gives up on a space, braces or an underscore in the host.
    val authority = HTTP_AUTHORITY.find(uri.trim())?.groupValues?.get(1) ?: return null
    val hostPort = authority.substringAfterLast('@')
    val host = if (hostPort.startsWith("[")) hostPort.substringBefore(']') + "]" else hostPort.substringBefore(':')
    if (host.isEmpty() || host == "[]") return null
    val port = hostPort.removePrefix(host).removePrefix(":").takeIf { it.isNotEmpty() }
    if (port != null && port.any { !it.isDigit() }) return null
    val defaultPort = if (scheme == "http") "80" else "443"
    return setOf("$scheme://${host.lowercase()}" + if (port == null || port == defaultPort) "" else ":$port")
}
