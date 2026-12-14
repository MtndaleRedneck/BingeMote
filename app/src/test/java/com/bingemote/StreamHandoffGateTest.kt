package com.bingemote

import com.bingemote.stream.StreamHandoffGate
import org.junit.Assert.*
import org.junit.Test

class StreamHandoffGateTest {
    @Test fun pendingAttemptAndThenFirstFetchGraceRejectAnOtherwiseReadyStop() {
        val gate = StreamHandoffGate()
        var pendingFetch: Boolean
        var stops = 0
        assertTrue(gate.admit())
        assertFalse(gate.stopIfIdle({ true }) { stops++ })
        pendingFetch = true
        gate.finish()
        assertFalse(gate.stopIfIdle({ !pendingFetch }) { stops++ })
        pendingFetch = false
        assertTrue(gate.stopIfIdle({ !pendingFetch }) { stops++ })
        assertFalse(gate.admit())
        assertEquals(1, stops)
    }

    @Test fun finalStopRechecksWhetherServiceIsStillIdle() {
        val gate = StreamHandoffGate()
        assertFalse(gate.stopIfIdle({ false }) { fail("stop used an obsolete idle decision") })
        assertTrue(gate.admit())
        gate.finish()
    }
}
