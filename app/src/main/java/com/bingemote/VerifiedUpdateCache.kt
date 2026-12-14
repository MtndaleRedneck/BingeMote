package com.bingemote

import java.io.File
import kotlinx.coroutines.CancellationException

/** A cached APK must match this offer and pass verification before it may be returned. */
internal fun selectVerifiedUpdate(existing: File, matches: (File) -> Boolean, verify: (File) -> Unit,
                                  fetch: () -> File): File {
    if (existing.exists()) {
        if (matches(existing)) {
            try { verify(existing); return existing }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Discard and fetch this offer. */ }
        }
        existing.delete()
    }
    val fresh = fetch()
    try { verify(fresh) }
    catch (e: Updater.Failure) { fresh.delete(); throw e }
    return fresh
}

/** Only an answered feed check advances the launch interval; a manual offer is separate. */
internal suspend fun checkUpdateOnLaunch(now: () -> Long, lastCheckedAt: Long,
    check: suspend () -> Updater.CheckOutcome, stamp: (Long) -> Unit): UpdateInfo? {
    if (now() - lastCheckedAt < 6L * 60 * 60 * 1000) return null
    return when (val outcome = check()) {
        is Updater.CheckOutcome.Newer -> { stamp(now()); outcome.info }
        Updater.CheckOutcome.UpToDate, Updater.CheckOutcome.NoRelease -> { stamp(now()); null }
        Updater.CheckOutcome.Unavailable -> null
    }
}
