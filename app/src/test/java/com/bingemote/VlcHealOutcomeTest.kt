package com.bingemote

import org.junit.Assert.*
import org.junit.Test

class VlcHealOutcomeTest {
    @Test fun onlyGoneIsSpent() {
        assertTrue(VlcHealOutcome.grantWasSpent(410))
        for (status in listOf(null, 0, 401, 409, 503)) assertFalse(VlcHealOutcome.grantWasSpent(status))
    }

    @Test fun onlyTheOwnedPasswordAndPairingCanPublish() {
        assertTrue(VlcHealOutcome.owns("pc", "old", null, "pc", "old"))
        assertTrue(VlcHealOutcome.owns("pc", "old", "adopted", "pc", "adopted"))
        assertFalse(VlcHealOutcome.owns("pc", "old", "adopted", "pc", "old"))
        assertFalse(VlcHealOutcome.owns("pc", "old", null, "pc", "new"))
        assertFalse(VlcHealOutcome.owns("pc", "old", "adopted", "another-pc", "adopted"))
        assertFalse(VlcHealOutcome.owns(null, "old", null, null, "old"))
    }
}
