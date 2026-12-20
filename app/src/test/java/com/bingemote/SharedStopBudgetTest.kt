package com.bingemote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedStopBudgetTest {
    @Test fun repeatedPausedPollsAndShedUpdatesDoNotRenewAnUnresolvedEpisode() {
        val b = SharedStopBudget()
        b.observed(true)
        assertTrue(b.start(genuineSwipe = false))
        repeat(6) { b.observed(true); assertFalse(b.start(genuineSwipe = false)) }
        repeat(6) { b.observed(false); assertFalse(b.start(genuineSwipe = false)) }
        b.observed(true)
        assertTrue(b.start(genuineSwipe = false))
        assertFalse(b.start(genuineSwipe = false))
    }

    @Test fun actualClearAndActualInteractionAreIndependentPositiveEvidence() {
        val b = SharedStopBudget()
        assertTrue(b.start(genuineSwipe = false))
        assertFalse(b.start(genuineSwipe = false))
        assertTrue(b.start(genuineSwipe = true))
        assertFalse(b.start(genuineSwipe = false))
        b.interacted()
        assertTrue(b.start(genuineSwipe = false))
        assertFalse(b.start(genuineSwipe = false))
    }
}
