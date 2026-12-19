package io.screenly.labs.gapless.internal

import io.screenly.labs.gapless.ExperimentalGaplessApi
import io.screenly.labs.gapless.GaplessAsset
import io.screenly.labs.gapless.GaplessClock
import io.screenly.labs.gapless.GaplessFit
import io.screenly.labs.gapless.GaplessRtspTransport

/**
 * What the players are given for [asset]: a new item, with a playback id of its own. A video with
 * a timeline of its own follows it on [clock].
 */
@OptIn(ExperimentalGaplessApi::class)
internal fun toPlaybackItem(asset: GaplessAsset, clock: GaplessClock): PlaybackItem {
    val fit = when (asset) {
        is GaplessAsset.Video -> asset.fit
        is GaplessAsset.Image -> asset.fit
        is GaplessAsset.Web -> asset.fit
        is GaplessAsset.Input -> asset.fit
        is GaplessAsset.Content -> GaplessFit.Contain
    }
    val framing = Framing(fit, asset.backgroundColor, asset.placement)
    val item = when (asset) {
        is GaplessAsset.Video -> PlaybackItem.Video(
            uri = asset.uri,
            mimeType = asset.mimeType,
            sizeHint = ContentSize.of(asset.width, asset.height),
            volume = asset.volume,
            durationMs = asset.durationMs,
            framing = framing,
            requestHeaders = asset.requestHeaders,
            rtspOverTcp = asset.rtspTransport == GaplessRtspTransport.Tcp,
        ).also { item ->
            asset.startPositionMs?.takeIf { it > 0 }?.let { item.startPositionMs = it }
            item.followTimelineOf(asset, clock)
        }
        is GaplessAsset.Image -> PlaybackItem.Image(
            model = asset.uri,
            framing = framing,
            animationLoops = asset.animationLoops,
            requestHeaders = asset.requestHeaders,
        )
        is GaplessAsset.Web -> PlaybackItem.Web(
            url = asset.uri,
            refreshIntervalMs = asset.refreshIntervalMs ?: 0L,
            javaScript = asset.javaScript?.takeIf { it.isNotBlank() },
            javaScriptOrigins = asset.javaScriptOrigins ?: defaultScriptOrigins(asset.uri) ?: emptySet(),
            waitForReady = asset.waitForPageReady,
            muted = asset.muted,
            viewport = ContentSize.of(asset.viewportWidth, asset.viewportHeight),
            framing = framing,
            requestHeaders = asset.requestHeaders,
        )
        is GaplessAsset.Content -> PlaybackItem.Content(content = asset.content, framing = framing)
        is GaplessAsset.Input -> PlaybackItem.Input(
            inputId = asset.inputId,
            volume = asset.volume,
            framing = framing,
        )
    }
    item.assetId = asset.id
    return item
}

/**
 * Gives a video item [asset]'s own timeline, if it has one, and starts it where that timeline
 * will be once the clip is ready to show: a screen that joins late starts mid-clip.
 */
@OptIn(ExperimentalGaplessApi::class)
private fun PlaybackItem.Video.followTimelineOf(asset: GaplessAsset.Video, clock: GaplessClock) {
    val own = asset.timeline ?: return
    timeline = VideoTimeline(clock, own.startAtMs, own.loop)
    hasAssetTimeline = true
    val position = timeline!!.expectedPositionAt(clock.nowMs() + JOIN_AHEAD_MS, asset.durationMs ?: 0L)
    if (position > 0) startPositionMs = position
}

/**
 * A video joining its timeline late is prepared where the timeline will be this long from
 * now, about what preparing and cutting to it takes; the timeline closes what's left.
 */
private const val JOIN_AHEAD_MS = 300L
