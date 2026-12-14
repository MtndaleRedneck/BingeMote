package com.bingemote

internal data class HelperPollMiss(val misses: Int, val downAt: Long, val down: Boolean, val showNotice: Boolean)

/** One miss keeps the last reading, two allow fallback. A disconnect notice waits five seconds. */
internal fun helperPollMiss(misses: Int, downAt: Long, wasDown: Boolean, unpaired: Boolean, now: Long): HelperPollMiss {
    val next = misses + 1
    val down = wasDown || next >= 2
    val firstDown = if (!wasDown && down) now else downAt
    return HelperPollMiss(next, firstDown, down, down && !unpaired && now - firstDown >= 5000)
}

/** The follow-up liveness check stays on the exact polled record even when it retries once. */
internal fun heldHelperAnswers(record: PairedCredential): Boolean {
    repeat(2) {
        try { HelperClient.pingHeld(record); return true }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { /* No authenticated answer on this try. */ }
    }
    return false
}
