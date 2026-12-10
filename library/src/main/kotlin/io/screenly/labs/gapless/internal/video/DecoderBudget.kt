package io.screenly.labs.gapless.internal.video

import android.util.Log
import androidx.annotation.MainThread

/**
 * How many video decoders the zones of a [io.screenly.labs.gapless.GaplessScreen] may use between
 * them; every zone's video engine is given the same instance.
 *
 * A player alone uses up to two decoders: one for the clip on screen and one for the next clip, which
 * is what makes its cuts seamless. Two zones would use four, and most TV and signage chips have
 * fewer. Without a budget each player finds that out by failing: a decoder doesn't open, or the clip
 * playing in one zone loses its decoder to a clip another zone is staging.
 *
 * With a budget:
 * - The clip on screen in each zone always gets a decoder. If the others are all in use, it takes
 *   one from a clip that is only staged, in whichever zone.
 * - A next clip gets a decoder only while one is spare. Otherwise it is staged without one and its
 *   cut is a hard cut. That is decided clip by clip, so a zone goes back to seamless cuts when a
 *   decoder is spare.
 *
 * If more zones show video than [maxVideoDecoders], the clips on screen still all get a decoder,
 * over the budget, and the device decides what happens. With [strict] they don't: a clip that
 * would go over is refused. Main thread only.
 */
internal class DecoderBudget(val maxVideoDecoders: Int, val strict: Boolean = false) {

    init {
        require(maxVideoDecoders >= 1) { "maxVideoDecoders must be at least 1, was $maxVideoDecoders" }
    }

    /** One decoder held by a clip. [onRevoke] takes it back from a staged clip. */
    class Lease(var playing: Boolean, val onRevoke: () -> Unit)

    private val leases = mutableListOf<Lease>()
    private var warnedOverBudget = false

    /** Decoders in use right now. */
    val inUse: Int get() = leases.size

    /** More decoders are in use than the budget, which only happens when it is not [strict]. */
    val overLimit: Boolean get() = leases.size > maxVideoDecoders

    /** Whether a clip that is about to play can have a decoder without going over the budget. */
    fun hasRoomToPlay(): Boolean = leases.size < maxVideoDecoders || leases.any { !it.playing }

    /**
     * Asks for a decoder. For a clip that is [playing], or about to with nothing else on screen in
     * its player, this succeeds, taking a staged clip's decoder if none is spare; when every
     * decoder is held by a clip on screen it goes over the budget, or returns null if the budget
     * is [strict]. For a staged clip it returns null when none is spare. [onRevoke] is called if the decoder is taken
     * back while the clip is still staged; the lease is already released by then.
     */
    @MainThread
    fun acquire(playing: Boolean, onRevoke: () -> Unit): Lease? {
        if (leases.size >= maxVideoDecoders) {
            if (!playing) return null
            // The most recently staged clip is the furthest from its cut.
            val staged = leases.lastOrNull { !it.playing }
            if (staged != null) {
                leases.remove(staged)
                staged.onRevoke()
            } else if (strict) {
                return null
            } else if (!warnedOverBudget) {
                warnedOverBudget = true
                Log.w(TAG, "More players are showing video than the budget of $maxVideoDecoders decoders")
            }
        }
        return Lease(playing, onRevoke).also { leases += it }
    }

    /** The staged clip holding [lease] is now the one on screen, so its decoder can't be taken. */
    @MainThread
    fun promote(lease: Lease) {
        lease.playing = true
    }

    @MainThread
    fun release(lease: Lease) {
        leases.remove(lease)
    }

    private companion object {
        const val TAG = "GaplessVideo"
    }
}
