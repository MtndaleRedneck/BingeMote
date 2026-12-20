package com.bingemote

/** Owned by one live stream on the main thread. App snapshot presence and
 * attempted notification posts cannot renew an unresolved ordinary episode. */
internal class SharedStopBudget {
    private var spent = false
    private var lastObservedEligible: Boolean? = null

    fun start(genuineSwipe: Boolean): Boolean {
        if (!genuineSwipe && spent) return false
        spent = true
        return true
    }

    fun observed(eligible: Boolean) {
        // A new confirmed eligible playback run can later suffer a distinct
        // loss. Repeated healthy or absent snapshots are not new episodes.
        if (eligible && lastObservedEligible == false) spent = false
        lastObservedEligible = eligible
    }

    fun interacted() { spent = false }
}
