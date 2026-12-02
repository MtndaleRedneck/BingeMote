package com.bingemote

/**
 * The step-3 automatic setup check - the production path, driven once when step 3 opens
 * after a pair that carried the PC-picked password. The PC attests what is actually
 * configured; only then does a VLC probe refine "works now" vs "works when VLC opens".
 * A network or VLC error never becomes a green Done merely because the PC answered.
 */
object AutoSetupCheck {
    enum class Outcome {
        OK,              // VLC answered with the password: remote control works now
        OK_DEFERRED,     // the PC has a vlcrc write still waiting (any reason): control starts once it's applied
        OK_NOT_OPEN,     // the PC attests the settings are written but VLC is closed: control starts when it opens
        REFUSED,         // VERIFIED refusal: the PC probed the running VLC and it rejected the very password the vlcrc holds (a restart loads it)
        INCOMPLETE,      // the PC attests setup never finished (nothing configured, nothing owed) or the phone's half is missing and cannot be healed: retry setup, never a "VLC refused" claim
        BROKEN_PAIRING,  // the PC rejected the pairing token itself: re-pair
        PC_UNREACHABLE,  // the PC itself did not answer: retry
        SETUP_UNKNOWN,   // the PC answered but could not verify VLC settings right now: retry, never re-pair
        UNSUPPORTED,     // the PC is too old to attest VLC setup (no /vlc/setup-status route): the update card, never a retry loop
    }

    fun run(store: Store): Outcome {
        val attest = try {
            // ONE coherent capture for the attestation; null (poisoned store, no host) maps
            // to PC_UNREACHABLE, the same bucket a blank host reaches via a failed call.
            val seq = store.pairingSequence() ?: return Outcome.PC_UNREACHABLE
            HelperClient.vlcSetupStatus(seq.snapshot.host, seq.snapshot.helperPort, seq.snapshot.helperToken)
        } catch (e: HelperClient.BadToken) {
            return Outcome.BROKEN_PAIRING // the pairing itself is broken: re-pair
        } catch (e: HelperClient.PcSetupUnknown) {
            return Outcome.SETUP_UNKNOWN
        } catch (e: HelperClient.MissingRoute) {
            return Outcome.UNSUPPORTED // old helper: no setup-status route - the update card, not a retry loop
        } catch (e: Exception) {
            return Outcome.PC_UNREACHABLE
        }
        // The phone's own half must be whole before ANY green (deferred, probe or relay):
        // a blank stored copy leaves the pairing half-finished (isFullyPaired needs it), and
        // neither the helper's probe nor the relay ever reports what THIS phone holds, so
        // nothing else ever backfills it. Adopt the PC's current copy once, whatever the
        // attestation says. A spent or missing grant means setup never finished - INCOMPLETE.
        if (store.vlcPassword.isBlank() && VlcAuthRepair.tryHealOnce(store) == null) return Outcome.INCOMPLETE
        // A write is still waiting on the PC (VLC open, busy or unreadable file - the reason
        // is not attested). Don't probe VLC: its live settings may predate the pending write,
        // so a refusal there is expected and means nothing yet.
        if (attest.pending) return Outcome.OK_DEFERRED
        // The PC says nothing is set up at all: never call that done, and never call it a
        // refusal - VLC was never asked. Setup did not finish on the PC.
        if (!attest.configured) return Outcome.INCOMPLETE
        // The helper's VERIFIED probe of the running VLC, when it has one: the probe used the
        // very password the vlcrc holds, so "stale" is a proven refusal by a VLC that read its
        // settings before they were written (a restart loads them). Only this may be REFUSED.
        when (attest.vlcAuth) {
            "ok" -> return Outcome.OK
            "closed" -> return Outcome.OK_NOT_OPEN
            "stale" -> return Outcome.REFUSED
        }
        // Older helper without the verified probe: keep the phone-side relay probe below.
        // One coherent target per probe: a heal or re-pair can never mix the host and password.
        // Null (store broke mid-check) lands in INCOMPLETE - the setup state is simply not whole.
        return try {
            val vt = store.vlcTarget() ?: return Outcome.INCOMPLETE
            Vlc.status(vt.host, vt.port, vt.password)
            Outcome.OK
        } catch (e: Vlc.BadAuth) {
            // The one allowed heal: fetch the PC's current copy once (never push ours at a
            // refusal), then re-check once. A failed heal proves nothing about VLC - the grant
            // may be spent or the PC mid-write - so this unverified path is UNKNOWN, never a
            // refusal claim: REFUSED is reserved for where VLC itself was asked and answered
            // no (the verified probe above, or the post-heal re-check below).
            if (VlcAuthRepair.tryHealOnce(store) == null)
                // A SPENT adopt grant (helper answered 410) can never clear by retrying, so
                // this is 5b "setup didn't finish" (a fix exists: re-pair or the wizard),
                // NOT 5c's "try again in a moment" - a retry claim would loop forever here.
                return if (VlcAuthRepair.lastFailReason == VlcAuthRepair.FailReason.GRANT_SPENT) Outcome.INCOMPLETE else Outcome.SETUP_UNKNOWN
            try {
                val vt2 = store.vlcTarget() ?: return Outcome.INCOMPLETE   // re-read: the heal just changed the password
                Vlc.status(vt2.host, vt2.port, vt2.password)
                Outcome.OK
            } catch (e2: Vlc.BadAuth) {
                Outcome.REFUSED
            } catch (e2: Exception) {
                Outcome.OK_NOT_OPEN
            }
        } catch (e: Exception) {
            // VLC is not answering, but the PC attests the settings are written: VLC is
            // simply closed, and control starts when it opens.
            Outcome.OK_NOT_OPEN
        }
    }
}
