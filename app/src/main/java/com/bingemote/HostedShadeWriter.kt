package com.bingemote

/** Default-off, app-side policy. A successful platform submission is not a shade-visible receipt. */
internal class HostedShadeWriter<N : Any>(
    private val generation: String,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val publish: (N) -> Boolean,
) {
    data class Authority(val generation: String, val epoch: Long)
    data class Episode(val pairingGeneration: Long, val itemStamp: String, val receiver: StreamTarget.Target? = null) {
        // A null receiver is admitted only by the debug fixture entry point, not by a real acknowledgement.
        fun matches(store: Store): Boolean = store.pairingGeneration == pairingGeneration &&
            (receiver == null || receiver == runCatching { StreamTarget.capture(store) }.getOrNull())
    }
    data class PollTicket(val authority: Authority, val episode: Episode)
    enum class SeenRow { SAME_FRAME, COMPATIBLE_OLDER_FRAME, MISSING_OR_INCOMPATIBLE }
    enum class ClearDisposition { REJECTED, RECORD_ONLY, SUPPRESS_PAUSED }

    private var live = true
    private var episode: Episode? = null
    private var epoch = 0L
    private var lastSerial = 0L
    private var verifiedPhase: Boolean? = null
    private var exactRetrySpent = false
    private var recoveryStarted = false
    private var restorationSpent = false
    private var fallbackCycles = 0
    private var lastFrame: N? = null
    private var latestConfirmedInteraction = 0L
    private var clearedThrough = 0L
    private var suppressedPaused = false
    private var currentKind: Boolean? = null
    private var verifiedPlayingAt: Long? = null
    private var reopenRequestedAt: Long? = null
    private val issued = LinkedHashMap<Long, Boolean>()
    private val recordedOnly = mutableSetOf<Long>()

    @Synchronized fun authority(): Authority? = if (live) Authority(generation, epoch) else null

    /** A distinct handoff always retires the previous episode, even on the same server/key. Null
     * means the protocol did not prove which item became current; the only valid picture is Serving. */
    @Synchronized fun commitHandoff(next: Episode?): Authority? {
        if (!live) return null
        epoch++
        episode = next
        lastSerial = 0L
        lastFrame = null
        latestConfirmedInteraction = 0L
        clearedThrough = 0L
        verifiedPhase = null
        resetRecovery()
        suppressedPaused = false
        currentKind = null
        verifiedPlayingAt = null
        reopenRequestedAt = null
        issued.clear()
        recordedOnly.clear()
        return Authority(generation, epoch)
    }

    @Synchronized fun beginPoll(): PollTicket? = episode?.takeIf { live }?.let { PollTicket(Authority(generation, epoch), it) }

    @Synchronized fun accepts(ticket: PollTicket?): Boolean =
        ticket != null && live && ticket.episode == episode && current(ticket.authority)

    @Synchronized fun end() {
        live = false
        episode = null
        reopenRequestedAt = null
        lastFrame = null
        epoch++
        issued.clear()
        recordedOnly.clear()
    }

    private fun current(authority: Authority) = live && authority.generation == generation && authority.epoch == epoch

    private fun resetRecovery() {
        exactRetrySpent = false
        recoveryStarted = false
        restorationSpent = false
        fallbackCycles = 0
    }

    @Synchronized fun observedPlayback(ticket: PollTicket, playing: Boolean) {
        if (!accepts(ticket)) return
        if (verifiedPhase != null && verifiedPhase != playing) resetRecovery()
        verifiedPhase = playing
        verifiedPlayingAt = if (playing) elapsedMillis() else null
    }

    private fun freshPlaying(): Boolean = verifiedPlayingAt?.let { elapsedMillis() - it in 0..5000L } == true

    @Synchronized fun requestVisibleReopen(): Boolean {
        if (!live || episode == null || !suppressedPaused || currentKind != null) return false
        epoch++ // no read that began before the actual open can consume it
        reopenRequestedAt = elapsedMillis()
        resetRecovery()
        return true
    }

    @Synchronized fun quietPausedAuthority(): Authority? =
        if (live && episode != null && suppressedPaused && currentKind == null) Authority(generation, epoch) else null

    @Synchronized fun cancelVisibleReopen() {
        if (reopenRequestedAt != null) { reopenRequestedAt = null; epoch++ }
    }

    @Synchronized fun mayRestorePaused(ticket: PollTicket): Boolean = accepts(ticket) && suppressedPaused &&
        reopenRequestedAt?.let { elapsedMillis() - it in 0..6000L } == true

    // An exact matching app snapshot may avoid redundant writes. It is neither a display
    // receipt nor a Controls interaction, so it cannot undo durable Paused suppression.
    @Synchronized fun keepsPausedRestore(ticket: PollTicket, serial: Long): Boolean =
        accepts(ticket) && suppressedPaused && currentKind == false && lastSerial == serial

    /** A fresh read has to start after the latest handoff/clear/withdrawal. A retry is the already
     * issued immutable frame, at most once, and never bounces a possibly cleared Paused row. */
    @Synchronized fun controls(ticket: PollTicket?, serial: Long, playing: Boolean, seen: SeenRow, frame: N,
                               visiblyReopening: Boolean = false): Boolean {
        if (!accepts(ticket) || serial <= 0 || serial <= clearedThrough || serial < lastSerial) return false
        // The ticket comes from a verified read of the bound episode, not the row snapshot.
        observedPlayback(checkNotNull(ticket), playing)
        val reopening = !playing && visiblyReopening && mayRestorePaused(ticket)
        if (suppressedPaused && !playing && !reopening) return false
        val repeated = serial == lastSerial
        if (repeated) {
            if (frame !== lastFrame || exactRetrySpent || currentKind != playing || seen == SeenRow.SAME_FRAME ||
                (!playing && seen != SeenRow.COMPATIBLE_OLDER_FRAME)) return false
            exactRetrySpent = true // once per episode/state, even across render serials
        } else if (issued.size >= MAX_RETAINED) {
            // Prune only under bounded pressure, and only behind affirmative later evidence.
            issued.entries.removeAll { it.key < latestConfirmedInteraction }
            recordedOnly.removeAll { it !in issued }
            if (issued.size >= MAX_RETAINED) return false
        }
        if (!repeated && currentKind == null && recoveryStarted) {
            if (restorationSpent || fallbackCycles >= MAX_FALLBACK_CYCLES) return false
            restorationSpent = true // spend before dispatch, which may fail or never reach SystemUI
        }
        // Spend one attempt BEFORE entering the sink. A synchronous refusal is not
        // permission to retry, and a shed submission does not undo the original clear.
        if (reopening) reopenRequestedAt = null
        if (!publish(frame)) {
            if (!repeated && currentKind == null) recoveryStarted = true
            return false
        }
        if (playing) {
            suppressedPaused = false
            reopenRequestedAt = null
        }
        currentKind = playing
        verifiedPlayingAt = if (playing) elapsedMillis() else null
        lastSerial = serial
        lastFrame = frame
        issued[serial] = playing
        return true
    }

    /** Strong receipt for the cleared old row, not proof about the visibility of a successor.
     * Preserve a later validated interaction or current verified Playing; otherwise favor the
     * authenticated clear over a merely submitted Paused successor. Absence never calls this. */
    private fun classify(frameGeneration: String, serial: Long): ClearDisposition {
        if (!live || episode == null || generation != frameGeneration || serial !in issued ||
            serial <= clearedThrough || serial in recordedOnly) return ClearDisposition.REJECTED
        return if (serial < latestConfirmedInteraction || (serial < lastSerial && currentKind == true && freshPlaying()))
            ClearDisposition.RECORD_ONLY else ClearDisposition.SUPPRESS_PAUSED
    }

    @Synchronized fun considerDelete(frameGeneration: String, serial: Long): ClearDisposition =
        classify(frameGeneration, serial).also { if (it == ClearDisposition.RECORD_ONLY) recordedOnly += serial }

    @Synchronized fun cleared(frameGeneration: String, serial: Long): Authority? {
        if (classify(frameGeneration, serial) != ClearDisposition.SUPPRESS_PAUSED) return null
        // Fence the whole submitted Paused sequence, while persistence records the real serial only.
        clearedThrough = lastSerial
        resetRecovery()
        recoveryStarted = true
        fallbackCycles = 1 // explicit clear owns the first quiet fallback
        lastFrame = null
        suppressedPaused = true
        currentKind = null
        verifiedPlayingAt = null
        reopenRequestedAt = null
        issued.clear()
        recordedOnly.clear()
        epoch++
        return Authority(generation, epoch)
    }

    @Synchronized fun interacted(serial: Long): Boolean {
        if (!live || serial <= clearedThrough || serial !in issued || serial <= latestConfirmedInteraction) return false
        val resolvesReopen = suppressedPaused && currentKind == false && serial == lastSerial
        if (resolvesReopen) suppressedPaused = false
        latestConfirmedInteraction = serial
        resetRecovery()
        // Earlier valid receipts can still be recorded, but cannot override this evidence.
        epoch++
        return resolvesReopen
    }

    /** No durable clear on disappearance, and retain the issued delete evidence until it arrives. */
    @Synchronized fun withdrew(): Authority? {
        if (!live || episode == null || fallbackCycles >= MAX_FALLBACK_CYCLES ||
            (currentKind == null && recoveryStarted)) return null
        recoveryStarted = true
        fallbackCycles++
        epoch++
        currentKind = null
        verifiedPlayingAt = null
        return Authority(generation, epoch)
    }

    @Synchronized fun serving(authority: Authority, fallback: N): Boolean =
        current(authority) && currentKind == null && publish(fallback)

    @Synchronized fun isShowingControls(): Boolean = live && currentKind != null

    private companion object {
        const val MAX_RETAINED = 96
        // First quiet fallback plus a terminal return to Serving after one failed restoration.
        const val MAX_FALLBACK_CYCLES = 2
    }
}

/** Exact delete identities issued by one live solo owner. Losing or reformatting the app's
 * snapshot is not a transfer. The service retires this ledger before a shared-key handoff. */
internal class PrototypeSoloReceipts {
    data class Owner(val pairingGeneration: Long, val source: String)
    private var owner: Owner? = null
    private val issued = LinkedHashSet<Long>()

    fun issued(current: Owner, serial: Long) {
        if (serial <= 0) return
        if (owner != current) {
            issued.clear()
            owner = current
        }
        if (issued.add(serial) && issued.size > 96) issued.remove(issued.first())
    }

    fun accepts(current: Owner, serial: Long): Boolean = owner == current && serial in issued

    fun retire() { issued.clear(); owner = null }
}
