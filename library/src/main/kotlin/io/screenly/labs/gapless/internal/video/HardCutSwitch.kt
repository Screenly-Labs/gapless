package io.screenly.labs.gapless.internal.video

import android.util.Log
import java.util.UUID

/**
 * Decides whether cuts between videos are hard cuts, where the next clip opens its decoder only
 * once the outgoing one has let go of its own.
 *
 * That is so from the start when the config asks for it, and nothing then turns it off. Otherwise
 * it is switched on by what the device does:
 * - A staged clip whose decoder fails to open beside a playing one. The switch is on trial until
 *   that clip draws at its cut. If its decoder still fails with the other slot empty, the clip
 *   was at fault and seamless cuts resume.
 * - The playing clip losing its decoder while the next is staged, on two cuts in a row. Once is
 *   noise: another app may have taken the codec.
 */
internal class HardCutSwitch(private var always: Boolean) {
    /** Cuts are hard cuts. */
    var on = always
        private set

    /**
     * The config asks for hard cuts, or no longer does. Switched off, cuts are seamless again
     * until the device turns the switch on itself.
     */
    fun setAlways(always: Boolean) {
        if (always == this.always) return
        this.always = always
        on = always
        trialPlaybackId = null
        reclaimStreak = 0
        reclaimedSinceCut = false
    }

    // The parked clip whose decoder error turned the switch on, while that is still on trial.
    private var trialPlaybackId: UUID? = null

    // Cuts in a row whose playing clip lost its decoder while the next clip was staged.
    private var reclaimStreak = 0

    // Whether the playing clip lost its decoder to a staged one since the last cut.
    private var reclaimedSinceCut = false

    /** A clip was cut to. */
    fun onCut() {
        if (!reclaimedSinceCut) reclaimStreak = 0
        reclaimedSinceCut = false
    }

    /**
     * The staged clip [playbackId] failed to open its decoder next to a playing one. Only that
     * says the device can't run two decoders; the clip's own cut will tell whether the device or
     * the clip was at fault.
     */
    fun onStagedDecoderFailed(playbackId: UUID?) {
        if (on) return
        Log.w(VIDEO_TAG, "Second video decoder failed to open; trying hard cuts")
        on = true
        trialPlaybackId = playbackId
    }

    /**
     * The playing clip lost its decoder while the next was staged. The caller parks the staged
     * clip for this one cut; a second cut in a row means staging is the cause.
     */
    fun onPlayingDecoderLost() {
        if (!reclaimedSinceCut) {
            reclaimedSinceCut = true
            reclaimStreak++
        }
        if (reclaimStreak >= RECLAIM_STREAK_FOR_HARD_CUTS && !on) {
            Log.w(VIDEO_TAG, "Playing clip lost its decoder on $reclaimStreak cuts in a row; switching to hard cuts")
            on = true
            trialPlaybackId = null
        } else {
            Log.w(VIDEO_TAG, "Playing clip lost its decoder; next cut is a hard cut")
        }
    }

    /** Whether [playbackId] is the parked clip the switch is on trial with. */
    fun isOnTrial(playbackId: UUID?) = playbackId != null && playbackId == trialPlaybackId

    /**
     * The parked clip [playbackId] drew at its cut. If it is the one on trial, it opened its
     * decoder once the other was released, so the device really can't run two at once.
     */
    fun onParkedClipDrew(playbackId: UUID?) {
        if (!isOnTrial(playbackId)) return
        Log.w(VIDEO_TAG, "Confirmed: device can't run two video decoders at once; keeping hard cuts")
        trialPlaybackId = null
    }

    /** Drops a switch that is on trial, so the next clip is staged with its own decoder. */
    fun endTrial(reason: String) {
        Log.w(VIDEO_TAG, "Back to seamless cuts: $reason")
        on = false
        trialPlaybackId = null
    }

    /** Playback was cleared. A confirmed switch stays; one on trial is dropped. */
    fun reset() {
        if (trialPlaybackId != null) endTrial("playback was cleared")
        reclaimStreak = 0
        reclaimedSinceCut = false
    }

    private companion object {
        const val RECLAIM_STREAK_FOR_HARD_CUTS = 2
    }
}
