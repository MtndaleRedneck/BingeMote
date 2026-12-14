package com.bingemote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoSetupDecisionTest {
    @Test fun pendingAndUnconfiguredTakePrecedenceOverReportedRefusal() {
        assertEquals(AutoSetupCheck.Outcome.OK_DEFERRED, AutoSetupDecision.fromAttestation(true, true, "stale"))
        assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupDecision.fromAttestation(false, false, "stale"))
    }

    @Test fun knownVerifiedResultsAreDistinguishedFromMissingAttestation() {
        assertEquals(AutoSetupCheck.Outcome.OK, AutoSetupDecision.fromAttestation(true, false, "ok"))
        assertEquals(AutoSetupCheck.Outcome.OK_NOT_OPEN, AutoSetupDecision.fromAttestation(true, false, "closed"))
        assertEquals(AutoSetupCheck.Outcome.REFUSED, AutoSetupDecision.fromAttestation(true, false, "stale"))
        assertNull(AutoSetupDecision.fromAttestation(true, false, null))
        assertNull(AutoSetupDecision.fromAttestation(true, false, "unknown"))
    }
}
