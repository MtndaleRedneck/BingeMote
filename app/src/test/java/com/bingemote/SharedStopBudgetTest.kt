package com.bingemote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedStopBudgetTest {
    @Test fun samePausedItemAfterInconclusivePollDoesNotRenewTheEpisode() {
        val b = SharedStopBudget()
        val paused = SharedStopBudget.VerifiedPlayback(listOf("same item"), false)
        b.observed(paused)
        assertTrue(b.start(SharedStopBudget.Trigger.RECONCILE))
        repeat(6) {
            b.observed(null)
            b.observed(paused)
            assertFalse(b.start(SharedStopBudget.Trigger.RECONCILE))
        }
        val playing = paused.copy(playing = true)
        b.observed(playing)
        assertTrue(b.start(SharedStopBudget.Trigger.RECONCILE))
        b.observed(null)
        b.observed(playing)
        assertFalse(b.start(SharedStopBudget.Trigger.RECONCILE))
        b.observed(playing.copy(item = listOf("new verified item")))
        assertTrue(b.start(SharedStopBudget.Trigger.RECONCILE))
    }

    @Test fun actualClearAndActualInteractionAreIndependentPositiveEvidence() {
        val b = SharedStopBudget()
        assertTrue(b.start(SharedStopBudget.Trigger.RECONCILE))
        assertFalse(b.start(SharedStopBudget.Trigger.RECONCILE))
        assertTrue(b.start(SharedStopBudget.Trigger.USER_CLEAR))
        assertFalse(b.start(SharedStopBudget.Trigger.RECONCILE))
        b.interacted()
        assertTrue(b.start(SharedStopBudget.Trigger.RECONCILE))
        assertFalse(b.start(SharedStopBudget.Trigger.RECONCILE))
    }
    @Test fun distinctForegroundExitIsNotAnUnprovedSnapshotRetry() {
        val b = SharedStopBudget()
        val same = SharedStopBudget.VerifiedPlayback(listOf("same item"), true)
        b.observed(same)
        assertTrue(b.start(SharedStopBudget.Trigger.FOREGROUND_EXIT))
        b.observed(same)
        assertFalse(b.start(SharedStopBudget.Trigger.RECONCILE))
        assertTrue(b.start(SharedStopBudget.Trigger.FOREGROUND_EXIT))
        assertFalse(b.start(SharedStopBudget.Trigger.RECONCILE))
    }
}
