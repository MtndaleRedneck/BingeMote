package com.bingemote

/** Hold a helper mute intent briefly, only for the generation that received the tap. */
internal class HelperMuteGrace private constructor(
    private val pending: Pending?,
) {
    constructor() : this(null)

    private data class Pending(val requested: Boolean, val generation: Long, val atMs: Long)

    fun resolve(generation: Long, nowMs: Long, confirmed: Boolean): Pair<Boolean, HelperMuteGrace> {
        val tap = pending ?: return confirmed to this
        return if (generation == tap.generation && nowMs - tap.atMs <= 1_500L) tap.requested to this
        else confirmed to HelperMuteGrace()
    }

    companion object {
        fun request(requested: Boolean, generation: Long, nowMs: Long) =
            HelperMuteGrace(Pending(requested, generation, nowMs))
    }
}
