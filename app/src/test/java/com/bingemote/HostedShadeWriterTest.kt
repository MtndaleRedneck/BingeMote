package com.bingemote

import com.bingemote.HostedShadeWriter.ClearDisposition.*
import com.bingemote.HostedShadeWriter.SeenRow.*
import org.junit.Assert.*
import org.junit.Test

class HostedShadeWriterTest {
    private val item = HostedShadeWriter.Episode(10, "item-a")
    private data class Sink(val writes: MutableList<String> = mutableListOf(), var reject: Boolean = false) {
        fun writer(generation: String = "stream-1") = HostedShadeWriter<String>(generation) {
            if (reject) false else { writes += it; true }
        }
    }

    @Test fun provisionalReadAndUnprovenAcknowledgementCannotPublish() {
        val s = Sink(); val w = s.writer()
        val before = w.beginPoll()
        assertNull(before)
        assertTrue(w.serving(w.authority()!!, "startup"))
        w.commitHandoff(null)
        assertNull(w.beginPoll())
        assertFalse(w.controls(before, 1, false, MISSING_OR_INCOMPATIBLE, "unproven"))
        w.commitHandoff(item)
        assertFalse(w.controls(before, 1, false, MISSING_OR_INCOMPATIBLE, "pre-commit-cache"))
        assertTrue(w.controls(w.beginPoll(), 1, false, MISSING_OR_INCOMPATIBLE, "fresh"))
        assertEquals(listOf("startup", "fresh"), s.writes)
    }

    @Test fun laterHandoffFencesEvenIdenticalPairAndItem() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        val before = w.beginPoll()
        assertTrue(w.controls(before, 1, false, MISSING_OR_INCOMPATIBLE, "old"))
        w.commitHandoff(item)
        assertFalse(w.controls(before, 2, true, MISSING_OR_INCOMPATIBLE, "old in flight"))
        assertEquals(REJECTED, w.considerDelete("stream-1", 1))
        assertTrue(w.controls(w.beginPoll(), 3, true, MISSING_OR_INCOMPATIBLE, "new"))
    }

    @Test fun wrongItemOrReceiverCannotUseTheCurrentAuthority() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        val p = w.beginPoll()!!
        assertFalse(w.controls(p.copy(episode = item.copy(itemStamp = "other")), 1, true, MISSING_OR_INCOMPATIBLE, "other item"))
        assertFalse(w.controls(p.copy(episode = item.copy(pairingGeneration = 11)), 1, true, MISSING_OR_INCOMPATIBLE, "repaired"))
        assertTrue(s.writes.isEmpty())
    }

    @Test fun exactClearFencesOldPollAndPausingUntilVerifiedPlaying() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item); val old = w.beginPoll()
        assertTrue(w.controls(old, 10, false, MISSING_OR_INCOMPATIBLE, "paused"))
        val clear = w.cleared("stream-1", 10)!!
        assertFalse(w.controls(old, 11, true, MISSING_OR_INCOMPATIBLE, "stale"))
        assertTrue(w.serving(clear, "serving"))
        assertFalse(w.controls(w.beginPoll(), 12, false, MISSING_OR_INCOMPATIBLE, "repeat-pause"))
        assertTrue(w.controls(w.beginPoll(), 13, true, MISSING_OR_INCOMPATIBLE, "fresh PC resume"))
        assertFalse(w.serving(clear, "late serving retry"))
        assertEquals(listOf("paused", "serving", "fresh PC resume"), s.writes)
    }

    @Test fun genuineAReceiptWinsOverMerelySubmittedPausedB() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 10, false, MISSING_OR_INCOMPATIBLE, "A"))
        assertTrue(w.controls(w.beginPoll(), 11, false, COMPATIBLE_OLDER_FRAME, "B submitted, not confirmed"))
        assertEquals(SUPPRESS_PAUSED, w.considerDelete("stream-1", 10))
        val permit = w.cleared("stream-1", 10)!!
        assertEquals(REJECTED, w.considerDelete("stream-1", 11))
        assertTrue(w.serving(permit, "quiet"))
        assertFalse(w.controls(w.beginPoll(), 12, false, MISSING_OR_INCOMPATIBLE, "rebound"))
        assertEquals(listOf("A", "B submitted, not confirmed", "quiet"), s.writes)
    }

    @Test fun newerVerifiedPlayingDoesNotLoseToAnOlderReceipt() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 10, false, MISSING_OR_INCOMPATIBLE, "paused"))
        assertTrue(w.controls(w.beginPoll(), 11, true, COMPATIBLE_OLDER_FRAME, "playing"))
        assertEquals(RECORD_ONLY, w.considerDelete("stream-1", 10))
        assertEquals(REJECTED, w.considerDelete("stream-1", 10))
        assertNull(w.cleared("stream-1", 10))
        assertTrue(w.isShowingControls())
        assertEquals(listOf("paused", "playing"), s.writes)
    }

    @Test fun stalePlayingDoesNotOverrideRealClearWithoutANewerInteraction() {
        var now = 1L
        val w = HostedShadeWriter<String>("stream-1", { now }) { true }
        w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 10, false, MISSING_OR_INCOMPATIBLE, "paused"))
        assertTrue(w.controls(w.beginPoll(), 11, true, COMPATIBLE_OLDER_FRAME, "playing"))
        now += 5001L
        assertEquals(SUPPRESS_PAUSED, w.considerDelete("stream-1", 10))
    }

    @Test fun verifiedNewerInteractionProtectsItsPausedSuccessor() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 10, false, MISSING_OR_INCOMPATIBLE, "A"))
        assertTrue(w.controls(w.beginPoll(), 11, false, COMPATIBLE_OLDER_FRAME, "B"))
        w.interacted(11)
        assertEquals(RECORD_ONLY, w.considerDelete("stream-1", 10))
        assertTrue(w.isShowingControls())
        assertEquals(SUPPRESS_PAUSED, w.considerDelete("stream-1", 11))
    }

    @Test fun lifecycleWithdrawalPreservesPendingReceiptButDoesNotInventOne() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 1, false, MISSING_OR_INCOMPATIBLE, "paused"))
        val ordinary = w.withdrew()!!
        assertTrue(w.serving(ordinary, "ordinary fallback"))
        assertEquals(SUPPRESS_PAUSED, w.considerDelete("stream-1", 1))
        assertTrue(w.controls(w.beginPoll(), 2, false, MISSING_OR_INCOMPATIBLE, "fresh paused"))
    }

    @Test fun playingRetriesExactlyOnceEvenWithMissingOrIncompatibleSnapshot() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 1, true, MISSING_OR_INCOMPATIBLE, "playing"))
        assertFalse(w.controls(w.beginPoll(), 1, true, SAME_FRAME, "playing"))
        assertFalse(w.controls(w.beginPoll(), 1, true, MISSING_OR_INCOMPATIBLE, String("playing".toCharArray())))
        assertTrue(w.controls(w.beginPoll(), 1, true, MISSING_OR_INCOMPATIBLE, "playing"))
        assertFalse(w.controls(w.beginPoll(), 1, true, COMPATIBLE_OLDER_FRAME, "playing"))
        assertEquals(listOf("playing", "playing"), s.writes)
    }

    @Test fun pausedDoesNotRetryOnAmbiguityButCompatibleOlderSnapshotCanPermitOne() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 1, false, MISSING_OR_INCOMPATIBLE, "paused"))
        assertFalse(w.controls(w.beginPoll(), 1, false, MISSING_OR_INCOMPATIBLE, "paused"))
        assertTrue(w.controls(w.beginPoll(), 1, false, COMPATIBLE_OLDER_FRAME, "paused"))
        assertFalse(w.controls(w.beginPoll(), 1, false, COMPATIBLE_OLDER_FRAME, "paused"))
        assertEquals(listOf("paused", "paused"), s.writes)
    }

    @Test fun rejectedDispatchIsNotIssuedButFailedRetryStillSpendsItsOneAttempt() {
        val s = Sink(); val w = s.writer("next"); w.commitHandoff(item)
        s.reject = true
        assertFalse(w.controls(w.beginPoll(), 7, true, MISSING_OR_INCOMPATIBLE, "rejected"))
        assertEquals(REJECTED, w.considerDelete("next", 7))
        s.reject = false
        assertTrue(w.controls(w.beginPoll(), 7, true, MISSING_OR_INCOMPATIBLE, "playing"))
        s.reject = true
        assertFalse(w.controls(w.beginPoll(), 7, true, MISSING_OR_INCOMPATIBLE, "playing"))
        s.reject = false
        assertFalse(w.controls(w.beginPoll(), 7, true, MISSING_OR_INCOMPATIBLE, "playing"))
        assertEquals(REJECTED, w.considerDelete("old", 7))
    }

    @Test fun deadServerCannotRenderOrRetainOldReceipt() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item); val p = w.beginPoll()
        assertTrue(w.controls(p, 1, true, MISSING_OR_INCOMPATIBLE, "playing"))
        w.end()
        assertNull(w.beginPoll())
        assertFalse(w.controls(p, 2, true, MISSING_OR_INCOMPATIBLE, "dead"))
        assertEquals(REJECTED, w.considerDelete("stream-1", 1))
    }

    @Test fun sustainedPlayingAbsenceCannotRearmAcrossSerials() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        val a = "first playing"
        val b = "one rebuild"
        assertTrue(w.controls(w.beginPoll(), 10, true, MISSING_OR_INCOMPATIBLE, a))
        assertTrue(w.controls(w.beginPoll(), 10, true, MISSING_OR_INCOMPATIBLE, a))
        assertFalse(w.controls(w.beginPoll(), 10, true, MISSING_OR_INCOMPATIBLE, a))
        val stalePoll = w.beginPoll()!!
        val quiet = w.withdrew()!!
        assertTrue(w.serving(quiet, "quiet"))
        assertNull(w.withdrew())
        assertTrue(w.controls(w.beginPoll(), 11, true, MISSING_OR_INCOMPATIBLE, b))
        assertFalse(w.controls(w.beginPoll(), 11, true, MISSING_OR_INCOMPATIBLE, b))
        val terminal = w.withdrew()!!
        assertTrue(w.serving(terminal, "terminal quiet"))
        repeat(100) { offset ->
            w.observedPlayback(stalePoll, false) // delayed read cannot manufacture a phase change
            assertFalse(w.controls(w.beginPoll(), 12L + offset, true, MISSING_OR_INCOMPATIBLE, "new serial"))
            assertNull(w.withdrew())
        }
        assertEquals(listOf(a, a, "quiet", b, "terminal quiet"), s.writes)
        assertFalse(w.serving(quiet, "obsolete fallback"))
    }

    @Test fun verifiedPhaseChangeCanRearmAfterTerminalQuiet() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 1, true, MISSING_OR_INCOMPATIBLE, "playing"))
        assertNotNull(w.withdrew())
        assertTrue(w.controls(w.beginPoll(), 2, true, MISSING_OR_INCOMPATIBLE, "rebuilt"))
        assertNotNull(w.withdrew())
        assertFalse(w.controls(w.beginPoll(), 3, true, MISSING_OR_INCOMPATIBLE, "not a new phase"))
        w.observedPlayback(w.beginPoll()!!, false)
        assertTrue(w.controls(w.beginPoll(), 4, false, MISSING_OR_INCOMPATIBLE, "new pause"))
        assertTrue(w.controls(w.beginPoll(), 5, true, MISSING_OR_INCOMPATIBLE, "verified resume"))
    }

    @Test fun rejectedRestoreDoesNotGetANewAttemptOnANewerSerial() {
        val s = Sink(); val w = s.writer(); w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 1, true, MISSING_OR_INCOMPATIBLE, "playing"))
        assertNotNull(w.withdrew())
        s.reject = true
        assertFalse(w.controls(w.beginPoll(), 2, true, MISSING_OR_INCOMPATIBLE, "rejected restore"))
        s.reject = false
        assertFalse(w.controls(w.beginPoll(), 3, true, MISSING_OR_INCOMPATIBLE, "second restoration would be unbounded"))
    }

    @Test fun soloKeepsBothIssuedDeletesUntilOwnershipIsRetired() {
        val old = PrototypeSoloReceipts.Owner(1, "VLC")
        val rePaired = old.copy(pairingGeneration = 2)
        val ledger = PrototypeSoloReceipts()
        ledger.issued(old, 10)
        ledger.issued(old, 11)
        assertTrue(ledger.accepts(old, 10))
        assertTrue(ledger.accepts(old, 11))
        assertFalse(ledger.accepts(old, 12))
        assertFalse(ledger.accepts(rePaired, 10))
        assertFalse(ledger.accepts(old.copy(source = "ZEPHYR"), 10))
        ledger.retire()
        ledger.issued(old, 20) // a new solo tenure after the shared one ended
        assertFalse(ledger.accepts(old, 10))
        assertTrue(ledger.accepts(old, 20))
    }


    @Test fun visibleReopenRequiresANewBoundPollAndDoesNotTransport() {
        val sink = Sink(); val w = sink.writer(); w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 1, false, MISSING_OR_INCOMPATIBLE, "pause"))
        val quiet = w.cleared("stream-1", 1)!!
        assertTrue(w.serving(quiet, "serving"))
        val beforeOpen = w.beginPoll()!!
        assertTrue(w.requestVisibleReopen())
        assertFalse(w.controls(beforeOpen, 2, false, MISSING_OR_INCOMPATIBLE, "old poll", visiblyReopening = true))
        val afterOpen = w.beginPoll()!!
        assertFalse(w.controls(afterOpen, 2, false, MISSING_OR_INCOMPATIBLE, "not visible"))
        assertTrue(w.controls(afterOpen, 2, false, MISSING_OR_INCOMPATIBLE, "restore", visiblyReopening = true))
        assertFalse(w.mayRestorePaused(afterOpen))
        assertEquals(listOf("pause", "serving", "restore"), sink.writes)
    }

    @Test fun shedPausedRestoreKeepsTheClearAndAllowsOnlyAnotherVisibleOpen() {
        val sink = Sink(); val w = sink.writer(); w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 1, false, MISSING_OR_INCOMPATIBLE, "pause"))
        assertTrue(w.serving(w.cleared("stream-1", 1)!!, "serving"))
        assertTrue(w.requestVisibleReopen())
        val first = w.beginPoll()!!
        assertTrue(w.controls(first, 2, false, MISSING_OR_INCOMPATIBLE, "shed", visiblyReopening = true))
        assertTrue(w.keepsPausedRestore(first, 2))
        assertFalse(w.requestVisibleReopen())
        assertTrue(w.serving(w.withdrew()!!, "serving again"))
        val quiet = w.beginPoll()!!
        assertFalse(w.keepsPausedRestore(quiet, 2))
        assertFalse(w.controls(quiet, 3, false, MISSING_OR_INCOMPATIBLE, "no tap", visiblyReopening = true))
        assertTrue(w.requestVisibleReopen())
        assertFalse(w.controls(quiet, 3, false, MISSING_OR_INCOMPATIBLE, "stale poll", visiblyReopening = true))
        val second = w.beginPoll()!!
        assertTrue(w.controls(second, 3, false, MISSING_OR_INCOMPATIBLE, "restored", visiblyReopening = true))
        assertTrue(w.interacted(3)) // a real Controls touch, distinct from either Serving tap
        assertFalse(w.keepsPausedRestore(w.beginPoll()!!, 3))
        assertEquals(listOf("pause", "serving", "shed", "serving again", "restored"), sink.writes)
    }

    @Test fun synchronousRefusalSpendsOnlyThisTapAndLeavesNextTapUsable() {
        val attempted = mutableListOf<String>()
        val w = HostedShadeWriter<String>("stream-1") { attempted.add(it); it != "refused" }
        w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 1, false, MISSING_OR_INCOMPATIBLE, "pause"))
        assertTrue(w.serving(w.cleared("stream-1", 1)!!, "serving"))
        assertTrue(w.requestVisibleReopen())
        val first = w.beginPoll()!!
        assertFalse(w.controls(first, 2, false, MISSING_OR_INCOMPATIBLE, "refused", visiblyReopening = true))
        assertFalse(w.mayRestorePaused(first))
        val noNewTap = w.beginPoll()!!
        assertFalse(w.controls(noNewTap, 3, false, MISSING_OR_INCOMPATIBLE, "retry", visiblyReopening = true))
        assertTrue(w.serving(w.quietPausedAuthority()!!, "next serving grant"))
        assertTrue(w.requestVisibleReopen())
        assertFalse(w.controls(noNewTap, 3, false, MISSING_OR_INCOMPATIBLE, "stale", visiblyReopening = true))
        assertTrue(w.controls(w.beginPoll(), 3, false, MISSING_OR_INCOMPATIBLE, "next tap", visiblyReopening = true))
        assertEquals(listOf("pause", "serving", "refused", "next serving grant", "next tap"), attempted)
    }

    @Test fun backgroundAndEpisodeReplacementRevokeVisibleReopen() {
        var now = 1L
        val w = HostedShadeWriter<String>("stream-1", { now }) { true }
        w.commitHandoff(item)
        assertTrue(w.controls(w.beginPoll(), 1, false, MISSING_OR_INCOMPATIBLE, "pause"))
        assertNotNull(w.cleared("stream-1", 1))
        assertTrue(w.requestVisibleReopen())
        val first = w.beginPoll()!!
        w.cancelVisibleReopen()
        assertFalse(w.mayRestorePaused(first))
        assertTrue(w.requestVisibleReopen())
        val second = w.beginPoll()!!
        now += 6001
        assertFalse(w.mayRestorePaused(second))
        w.commitHandoff(item.copy(itemStamp = "other"))
        assertFalse(w.mayRestorePaused(second))
        assertFalse(w.mayRestorePaused(w.beginPoll()!!))
    }

    @Test fun parseOpaqueWireIdsWithoutTreatingLegacyOrMalformedValuesAsProof() {
        assertEquals("a".repeat(64), HostedPlaybackIds.vlc("a".repeat(64)))
        assertEquals("b".repeat(32), HostedPlaybackIds.native("b".repeat(32)))
        assertNull(HostedPlaybackIds.native("a".repeat(64)))
        assertNull(HostedPlaybackIds.vlc("a".repeat(32)))
        assertNull(HostedPlaybackIds.vlc("A".repeat(64)))
        assertNull(HostedPlaybackIds.native(null))
    }

}
