package com.bingemote

/** Owned by one live stream on the main thread. App snapshot presence and
 * attempted notification posts cannot renew an unresolved ordinary episode. */
internal class SharedStopBudget {
    private var spent = false
    data class VerifiedPlayback(val item: List<Any?>, val playing: Boolean)
    private var lastVerifiedPlayback: VerifiedPlayback? = null

    enum class Trigger { RECONCILE, FOREGROUND_EXIT, USER_CLEAR }

    fun allows(trigger: Trigger): Boolean = trigger != Trigger.RECONCILE || !spent

    fun start(trigger: Trigger): Boolean {
        if (!allows(trigger)) return false
        spent = true
        return true
    }

    fun observed(playback: VerifiedPlayback?) {
        // Inconclusive, missing, unowned and superseded reads give no positive
        // evidence. Keep the last actually verified item and playback state.
        if (playback == null) return
        val previous = lastVerifiedPlayback
        if (playback.playing && previous != null && (!previous.playing || playback.item != previous.item)) {
            spent = false // verified resume or changed actively playing item
        }
        lastVerifiedPlayback = playback
    }

    fun interacted() { spent = false }
}
