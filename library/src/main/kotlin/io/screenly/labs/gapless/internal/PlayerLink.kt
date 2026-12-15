package io.screenly.labs.gapless.internal

import java.util.UUID

/**
 * What a controller needs from the player showing it. Main thread only.
 */
internal interface PlayerLink {
    /** Whether the item with this playback id can be shown. */
    fun isReady(playbackId: UUID): Boolean

    /** The video on screen and how far into it it is, or null when no video is. */
    fun videoPosition(): Pair<UUID, Long>?

    /** Stops taking the controller's commands: another player took over. */
    fun standDown()
}
