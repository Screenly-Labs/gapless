package io.screenly.labs.gapless.internal.video

/**
 * The decoders the engine's two slots hold from the [DecoderBudget] its layers share. With no
 * budget every slot may open a decoder and nothing is counted.
 */
internal class DecoderLeases(
    private val budget: DecoderBudget?,
    /** Another layer's clip on screen took the decoder [slot]'s staged clip was holding. */
    private val onRevoked: (slot: Int) -> Unit,
    /** [slot]'s clip was given a decoder beyond the budget. */
    private val onOverLimit: (slot: Int) -> Unit,
) {
    private val leases = arrayOfNulls<DecoderBudget.Lease>(2)

    /**
     * Takes a decoder for [slot]. Always true without a budget, and for a [playing] clip unless
     * the budget is strict. False for a staged clip when no decoder is spare: it is then parked
     * and cut to hard, as on a device that can't open a second decoder.
     */
    fun acquire(slot: Int, playing: Boolean): Boolean {
        val budget = budget ?: return true
        leases[slot]?.let {
            if (playing) budget.promote(it)
            return true
        }
        leases[slot] = budget.acquire(playing) {
            leases[slot] = null
            onRevoked(slot)
        } ?: return false
        if (budget.overLimit) onOverLimit(slot)
        return true
    }

    fun release(slot: Int) {
        val lease = leases[slot] ?: return
        leases[slot] = null
        budget?.release(lease)
    }

    /**
     * Whether a clip can be put on screen here within the budget. Always true unless the budget
     * is strict. A decoder already held is enough: the playing clip's is freed for the next one
     * at a hard cut, and a staged clip's is its own.
     */
    fun canPlay(): Boolean {
        val budget = budget ?: return true
        return !budget.strict || leases.any { it != null } || budget.hasRoomToPlay()
    }
}
