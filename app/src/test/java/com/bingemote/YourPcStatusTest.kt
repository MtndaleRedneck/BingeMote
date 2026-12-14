package com.bingemote

import org.junit.Assert.*
import org.junit.Test

class YourPcStatusTest {
    @Test fun savedPairingIsNeverConnectedWithoutAnAnswer() {
        assertEquals("Checking connection", yourPcStatus(false, false, true, YourPcProbe.CHECKING, "Test PC").title)
        for (state in YourPcProbe.entries) {
            assertEquals(state == YourPcProbe.LIVE, yourPcStatus(false, false, true, state, "Test PC").connected)
            assertFalse(yourPcStatus(false, false, false, state, "Test PC").connected)
            assertFalse(yourPcStatus(false, true, true, state, "Test PC").connected)
            assertFalse(yourPcStatus(true, false, true, state, "Test PC").connected)
        }
    }
    @Test fun homePillUsesLiveProbeRatherThanSavedPairing() {
        fun paired(probe: YourPcProbe) = homePcStatus(DisplayedPcConnection(false, false, true, probe))
        assertEquals(HomePcStatus.CHECKING, paired(YourPcProbe.CHECKING))
        assertEquals(HomePcStatus.CONNECTED, paired(YourPcProbe.LIVE))
        for (probe in listOf(YourPcProbe.UNREACHABLE, YourPcProbe.REFUSED, YourPcProbe.KEY_CHANGED)) {
            assertEquals(HomePcStatus.DISCONNECTED, paired(probe))
        }
        assertEquals(HomePcStatus.UNPAIRED, homePcStatus(DisplayedPcConnection(true, false, false, YourPcProbe.LIVE)))
    }

}
