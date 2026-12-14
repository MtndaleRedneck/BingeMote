package com.bingemote

import org.junit.Assert.*
import org.junit.Test

class HelperMuteGraceTest {
    @Test fun delayedConfirmationDoesNotFlicker() {
        val tap = HelperMuteGrace.request(true, 7, 10_000)
        val stale = tap.resolve(7, 10_250, false)
        assertTrue(stale.first)
        val acknowledged = stale.second.resolve(7, 11_250, true)
        assertTrue(acknowledged.first)
        assertTrue(acknowledged.second.resolve(7, 12_250, true).first)
    }

    @Test fun readableRejectionWinsAfterGraceInEitherDirection() {
        for (requested in listOf(true, false)) {
            val tap = HelperMuteGrace.request(requested, 7, 10_000)
            val inside = tap.resolve(7, 11_500, !requested)
            assertEquals(requested, inside.first)
            val outside = inside.second.resolve(7, 11_501, !requested)
            assertEquals(!requested, outside.first)
            assertEquals(!requested, outside.second.resolve(7, 12_000, !requested).first)
        }
    }

    @Test fun anotherPairingDoesNotInheritOldMuteIntent() {
        val tap = HelperMuteGrace.request(true, 7, 10_000)
        val afterRepair = tap.resolve(8, 10_250, false)
        assertFalse(afterRepair.first)
        assertFalse(afterRepair.second.resolve(8, 10_300, false).first)
    }
}
