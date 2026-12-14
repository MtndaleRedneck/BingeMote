package com.bingemote.stream

/** Serializes the last automatic-stop decision with admission of a validated outbound handoff. */
internal class StreamHandoffGate {
    private var pending = 0
    private var stopping = false

    @Synchronized fun admit(): Boolean {
        if (stopping) return false
        pending++
        return true
    }

    @Synchronized fun finish() {
        check(pending > 0)
        pending--
    }

    @Synchronized fun stopIfIdle(stillIdle: () -> Boolean, stop: () -> Unit): Boolean {
        if (stopping) return true
        if (pending > 0 || !stillIdle()) return false
        stopping = true
        stop()
        return true
    }
}
