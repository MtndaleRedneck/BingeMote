package com.bingemote

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoSetupSessionTest {
    private class FakeSession : AutoSetupCheck.Session {
        var active = true
        var passwordPresent = true
        var afterAttest: () -> Unit = {}
        var probeAction: () -> Unit = {}
        var healAction: () -> AutoSetupCheck.Heal = { AutoSetupCheck.Heal.SAVED }
        var heals = 0
        var probes = 0
        override fun current() = active
        override fun attest(): HelperClient.VlcSetupStatus {
            afterAttest()
            return HelperClient.VlcSetupStatus(true, false, null)
        }
        override fun hasPassword() = passwordPresent
        override fun heal(): AutoSetupCheck.Heal { heals++; return healAction() }
        override fun probe() { probes++; probeAction() }
    }

    @Test fun oldAttestationCannotTriggerWorkOrReportSuccessForTheNewPairing() {
        val s = FakeSession().apply { afterAttest = { active = false } }
        assertEquals(AutoSetupCheck.Outcome.SETUP_UNKNOWN, AutoSetupCheck.run(s))
        assertEquals(0, s.heals)
        assertEquals(0, s.probes)
    }

    @Test fun oldProbeCannotTriggerReplacementPairingHeal() {
        val s = FakeSession().apply { probeAction = { active = false; throw Vlc.BadAuth("fixture refusal") } }
        assertEquals(AutoSetupCheck.Outcome.SETUP_UNKNOWN, AutoSetupCheck.run(s))
        assertEquals(0, s.heals)
        assertEquals(1, s.probes)
    }

    @Test fun staleAfterFollowupProbeDoesNotReportVlcRefused() {
        val s = FakeSession().apply {
            probeAction = {
                if (probes == 2) active = false
                throw Vlc.BadAuth("fixture refusal")
            }
        }
        assertEquals(AutoSetupCheck.Outcome.SETUP_UNKNOWN, AutoSetupCheck.run(s))
        assertEquals(1, s.heals)
        assertEquals(2, s.probes)
    }

    @Test fun blankPasswordHealIsNotAttemptedAgainAfterAVerifiedProbeRefusal() {
        val s = FakeSession().apply {
            passwordPresent = false
            probeAction = { throw Vlc.BadAuth("fixture refusal") }
        }
        assertEquals(AutoSetupCheck.Outcome.REFUSED, AutoSetupCheck.run(s))
        assertEquals(1, s.heals)
        assertEquals(1, s.probes)
    }
    @Test fun unverifiedRelayAndTransientInitialAdoptionAreNotReady() {
        val relay = FakeSession().apply { probeAction = { throw Vlc.Unreachable("fixture unavailable") } }
        assertEquals(AutoSetupCheck.Outcome.SETUP_UNKNOWN, AutoSetupCheck.run(relay))
        val transient = FakeSession().apply { passwordPresent = false; healAction = { AutoSetupCheck.Heal.UNAVAILABLE } }
        assertEquals(AutoSetupCheck.Outcome.SETUP_UNKNOWN, AutoSetupCheck.run(transient))
        assertEquals(0, transient.probes)
        val spent = FakeSession().apply { passwordPresent = false; healAction = { AutoSetupCheck.Heal.SPENT } }
        assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(spent))
    }

}
