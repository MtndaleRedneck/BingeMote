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

    fun run(store: Store): Outcome = run(captureAutoSetupSession(store))

    internal enum class Heal { SAVED, SPENT, UNAVAILABLE }
    internal interface Session {
        fun current(): Boolean
        fun attest(): HelperClient.VlcSetupStatus
        fun hasPassword(): Boolean
        fun heal(): Heal
        fun probe()
    }

    /** A check can report or repair only the pairing it started with. */
    internal fun run(session: Session?): Outcome {
        session ?: return Outcome.PC_UNREACHABLE
        fun result(value: Outcome) = if (session.current()) value else Outcome.SETUP_UNKNOWN
        val attest = try { session.attest() }
        catch (e: HelperClient.BadToken) { return result(Outcome.BROKEN_PAIRING) }
        catch (e: HelperClient.PcSetupUnknown) { return result(Outcome.SETUP_UNKNOWN) }
        catch (e: HelperClient.MissingRoute) { return result(Outcome.UNSUPPORTED) }
        catch (e: Exception) { return result(Outcome.PC_UNREACHABLE) }
        if (!session.current()) return Outcome.SETUP_UNKNOWN
        val neededInitialHeal = !session.hasPassword()
        if (neededInitialHeal) {
            when (session.heal()) {
                Heal.SAVED -> Unit
                Heal.SPENT -> return result(Outcome.INCOMPLETE)
                Heal.UNAVAILABLE -> return result(Outcome.SETUP_UNKNOWN)
            }
        }
        AutoSetupDecision.fromAttestation(attest.configured, attest.pending, attest.vlcAuth)?.let { return result(it) }
        return try {
            session.probe()
            result(Outcome.OK)
        } catch (e: Vlc.BadAuth) {
            if (!session.current()) return Outcome.SETUP_UNKNOWN
            // This operation has one heal budget. A failed first probe after a heal is a
            // verified refusal; it never starts a second adoption attempt.
            if (neededInitialHeal) return result(Outcome.REFUSED)
            when (session.heal()) {
                Heal.SPENT -> result(Outcome.INCOMPLETE)
                Heal.UNAVAILABLE -> result(Outcome.SETUP_UNKNOWN)
                Heal.SAVED -> try {
                    session.probe()
                    result(Outcome.OK)
                } catch (e2: Vlc.BadAuth) { result(Outcome.REFUSED) }
                catch (e2: Exception) { result(Outcome.SETUP_UNKNOWN) }
            }
        } catch (e: Exception) { result(Outcome.SETUP_UNKNOWN) }
    }
}
