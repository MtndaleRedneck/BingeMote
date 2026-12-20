package com.bingemote

import org.junit.Assert.*
import org.junit.Test

class RenderedCardActionsTest {
    @Test fun oldCardAfterReplacementCannotRunAnyCommand() {
        val gate = RenderedCardActions<String>()
        val sent = mutableListOf<String>()
        fun deliver(token: String?) { gate.resolve(token)?.let { sent += it } }
        val old = gate.prepare("item A: pause")
        gate.commit(old, "item A: pause")
        val current = gate.prepare("item B: seek")
        gate.commit(current, "item B: seek")
        deliver(old)
        deliver(null)
        assertTrue(sent.isEmpty())
        deliver(current)
        deliver(current)
        assertEquals(listOf("item B: seek", "item B: seek"), sent)
        gate.commit(null, null)
        deliver(current)
        assertEquals(2, sent.size)
    }

    @Test fun submittedUpdateDoesNotReplaceEligiblePriorActions() {
        val gate = RenderedCardActions<String>()
        val first = gate.prepare("first")
        val later = gate.prepare("later")
        gate.retain(first, "first")
        gate.retain(later, "later")
        assertEquals("first", gate.resolve(first))
        assertEquals("later", gate.resolve(later))
        gate.commit(null, null)
        assertNull(gate.resolve(first))
        assertNull(gate.resolve(later))
    }
}
