package com.bingemote.stream

import android.app.NotificationManager
import android.util.Log
import com.bingemote.MediaControlsService
import com.bingemote.PlaybackCardDismissal
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/** Diagnostic-only fixed phases. No notification IDs, exception text, or app data. */
internal object StockPhaseWitness {
    enum class Phase {
        FIXTURE, SHADE_OPEN, SHADE_OPEN_FALSE, READ_LEASE, ROW_READY, SELECT_LEASE,
        FIND_ROW, REFRESH_ROW, CHECK_DISMISS_ACTION, CHECK_ACTIVE_WINDOW, DISPATCH,
        SHADE_GONE, OLD_CONTROLS_ABSENT, OS_REASON_2, HELD_UNCREDITED,
        REPLAY, NATURAL_RECEIPT, RECOVERY, CLEANUP,
    }
    private enum class Case { DELAYED_CLEAR, UNANSWERED_DETACH, UNHELD_LEASE }
    private data class Witness(val case: Case, var phase: Phase = Phase.FIXTURE)
    private val current = ThreadLocal<Witness?>()
    private val currentMethod = ThreadLocal<String?>()
    private fun emit(witness: Witness, result: String) {
        Log.i("BingeStockPhase", "STOCK_PHASE ${witness.case.name} ${witness.phase.name} $result")
    }
    fun mark(phase: Phase) {
        current.get()?.let { it.phase = phase; emit(it, "ENTERED") }
    }
    private val observed = setOf(
        "playingSharedControlsStayOrReturnAfterPhysicalSwipe",
        "delayedClearOfOldPausedCardRestoresOnlyTheStreamStop",
        "newerPausedInteractionWinsAndASeparateClearRepairsWithoutControlsService",
        "genuineSharedClearDeliveredAfterTeardownStillSuppressesSoloPaused",
        "unansweredOrdinaryDetachDoesNotRenewItsAttemptsOnPausedPolls",
        "heldSoloStatusCannotBeCommittedToANewStreamGeneration",
        "realOwnerExitAfterTheFinalAssertionGetsOneFollowUpPhase",
        "heldOldStreamFailuresCannotEnterRepairOrRetargetSuccessor",
        "admittedBadAuthNeverRepairsReplacementPairing",
        "repeatedRecordValuesDoNotCarryAdoptAckOrClearAcrossGenerations",
        "negativePollCannotClearAfterAGenerationOnlyWriter",
        "pairingWriterWaitsUntilFinalNegativeWithdrawalIsFinished",
        "sameItemVisiblePlayingOrPausedRestorationCanLoseControlsAndRestoreStopAgain",
        "stockUserDismissalRetiresTheExactPausedLeaseBeforeAnyLaterNegative",
        "oneCardNoForegroundGapAcrossTheWholeLifecycle",
    )
    private fun observe(method: String, edge: String) {
        // Read only: do not stop, clear, delay, retry, open or refresh the shade.
        // Failure to read diagnostic state is UNKNOWN, never a test failure.
        runCatching {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            val ids = ctx.getSystemService(NotificationManager::class.java).activeNotifications.map { it.id }
            val controller = MediaControlsService.testServiceAlive || MediaControlsService.foregroundUp || MediaControlsService.requestObservedPoll != null
            val stream = StreamService.serving || StreamService.testForegroundActive || StreamService.currentNotificationGeneration() != null
            val recovery = StreamService.controlsReplacementBlocked()
            val hooks = MediaControlsService.disablePeriodicPoll || MediaControlsService.issuedFrameLimitForTest != 96 ||
                MediaControlsService.deleteDispositionForTest != null || StreamService.testDropStopAssertions != 0 ||
                StreamService.testStopFirstSettleMs != 450L
            val credited = PlaybackCardDismissal.dismissedThrough(ctx) > 0
            fun bit(v: Boolean) = if (v) "1" else "0"
            val bits = listOf(controller, stream, 101 in ids, StreamService.NOTIF_ID in ids, recovery, hooks, credited)
                .joinToString("") { bit(it) }
            Log.i("BingeStockPhase", "STOCK_ORDER $method $edge $bits")
        }.onFailure { Log.i("BingeStockPhase", "STOCK_ORDER $method $edge UNKNOWN") }
    }
    fun rule() = object : TestWatcher() {
        override fun starting(description: Description) {
            if (InstrumentationRegistry.getArguments().getString("stockPhaseDiagnostics") != "true") return
            val method = description.methodName ?: return
            if (method !in observed) return
            currentMethod.set(method)
            observe(method, "BEFORE")
            val case = when (method) {
                "delayedClearOfOldPausedCardRestoresOnlyTheStreamStop" -> Case.DELAYED_CLEAR
                "unansweredOrdinaryDetachDoesNotRenewItsAttemptsOnPausedPolls" -> Case.UNANSWERED_DETACH
                "stockUserDismissalRetiresTheExactPausedLeaseBeforeAnyLaterNegative" -> Case.UNHELD_LEASE
                else -> return
            }
            val witness = Witness(case)
            current.set(witness)
            emit(witness, "ENTERED")
        }
        override fun succeeded(description: Description) {
            current.get()?.let { emit(it, "PASS") }
        }
        override fun failed(error: Throwable, description: Description) {
            current.get()?.let { emit(it, "FAIL") }
        }
        override fun finished(description: Description) {
            currentMethod.get()?.let { observe(it, "AFTER") }
            currentMethod.remove()
            current.remove()
        }
    }
}
