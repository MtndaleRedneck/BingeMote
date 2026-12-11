package com.bingemote.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The singleton-ownership invariant behind the stream/controls notification
 * handoff: only the current instance may act, and nothing stale can mutate the
 * active generation - the exact property the cross-service callbacks rely on.
 */
class ServingTokenTest {
    class Inst(val name: String)

    @Test fun `claim makes only the claimant current`() {
        val t = ServingToken<Inst>()
        val a = Inst("a")
        val stamp = t.claim(a)
        assertTrue(t.isCurrent(a, stamp))
        assertEquals(a, t.current())
    }

    @Test fun `a second claim supersedes the first instantly`() {
        val t = ServingToken<Inst>()
        val a = Inst("a"); val b = Inst("b")
        val stampA = t.claim(a)
        val stampB = t.claim(b)
        assertFalse("the superseded instance is no longer current", t.isCurrent(a, stampA))
        assertTrue(t.isCurrent(b, stampB))
        assertEquals(b, t.current())
    }

    @Test fun `release drops the holder and a stale stamp never returns`() {
        val t = ServingToken<Inst>()
        val a = Inst("a")
        val stamp = t.claim(a)
        t.release(a, stamp)
        assertNull(t.current())
        assertFalse("the released stamp is dead even for the same instance", t.isCurrent(a, stamp))
    }

    @Test fun `release with a wrong stamp is a no-op`() {
        val t = ServingToken<Inst>()
        val a = Inst("a")
        val stamp = t.claim(a)
        t.release(a, stamp + 1)
        assertTrue("a mismatched stamp cannot release the live holder", t.isCurrent(a, stamp))
        assertEquals(a, t.current())
    }

    @Test fun `release by a superseded instance cannot drop the new holder`() {
        val t = ServingToken<Inst>()
        val a = Inst("a"); val b = Inst("b")
        val stampA = t.claim(a)
        val stampB = t.claim(b)
        t.release(a, stampA)
        assertTrue("the new holder survives a stale release", t.isCurrent(b, stampB))
        assertEquals(b, t.current())
    }

    @Test fun `stamps never repeat`() {
        val t = ServingToken<Inst>()
        val a = Inst("a"); val b = Inst("b"); val c = Inst("c")
        val s1 = t.claim(a); val s2 = t.claim(b); val s3 = t.claim(c)
        assertTrue(s1 < s2 && s2 < s3)
    }
}
