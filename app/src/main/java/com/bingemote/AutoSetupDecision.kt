package com.bingemote

/** Shared reading of a helper's verified setup attestation. Null means probe an older PC. */
internal object AutoSetupDecision {
    fun fromAttestation(configured: Boolean, pending: Boolean, verifiedVlcAuth: String?): AutoSetupCheck.Outcome? {
        // A pending write wins: the live VLC settings may predate it.
        if (pending) return AutoSetupCheck.Outcome.OK_DEFERRED
        // The PC never asked VLC if it could not find a configured setup.
        if (!configured) return AutoSetupCheck.Outcome.INCOMPLETE
        return when (verifiedVlcAuth) {
            "ok" -> AutoSetupCheck.Outcome.OK
            "closed" -> AutoSetupCheck.Outcome.OK_NOT_OPEN
            "stale" -> AutoSetupCheck.Outcome.REFUSED
            else -> null
        }
    }
}
