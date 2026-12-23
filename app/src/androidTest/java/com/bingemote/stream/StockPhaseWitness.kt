package com.bingemote.stream

import android.util.Log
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
    private fun emit(witness: Witness, result: String) {
        Log.i("BingeStockPhase", "STOCK_PHASE ${witness.case.name} ${witness.phase.name} $result")
    }
    fun mark(phase: Phase) {
        current.get()?.let { it.phase = phase; emit(it, "ENTERED") }
    }
    fun rule() = object : TestWatcher() {
        override fun starting(description: Description) {
            if (InstrumentationRegistry.getArguments().getString("stockPhaseDiagnostics") != "true") return
            val case = when (description.methodName) {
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
        override fun finished(description: Description) { current.remove() }
    }
}
