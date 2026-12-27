package com.bingemote

import com.bingemote.TwoFingerGesture.Finger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drives whole gestures and checks what would be sent: total scroll, total zoom, tap or not. */
class TwoFingerGestureTest {
    private val slop = 24f

    /** Two fingers 100px apart; each step is (move of finger 1, move of finger 2). */
    private inner class Rig {
        var ax = 0f; var ay = 0f; var bx = 100f; var by = 0f
        val g = TwoFingerGesture(slop, Finger(1, ax, ay), Finger(2, bx, by))
        var scroll = 0f
        var zoom = 0f
        fun step(adx: Float, ady: Float, bdx: Float, bdy: Float, aUp: Boolean = false, extra: Finger? = null) {
            ax += adx; ay += ady; bx += bdx; by += bdy
            val out = g.onEvent(
                listOfNotNull(Finger(1, ax, ay, adx, ady, !aUp), Finger(2, bx, by, bdx, bdy), extra),
            )
            scroll += out.scrollY
            zoom += out.zoom
        }
        fun lift() = step(0f, 0f, 0f, 0f, aUp = true)
        fun assertSent(scrollY: Float, spanChange: Float, tap: Boolean) {
            assertEquals(scrollY, scroll, 0.01f)
            assertEquals(spanChange, zoom, 0.01f)
            assertEquals(tap, g.tapAllowed)
        }
    }

    @Test
    fun wobblyTapSendsNothing() = Rig().run {
        step(1f, 9f, -1f, 7f)
        step(0f, -4f, 0f, -3f)
        lift()
        assertSent(0f, 0f, tap = true)
    }

    @Test
    fun slowScrollSendsAllItsTravel() = Rig().run {
        repeat(20) { step(0f, 3f, 0f, 3f) }
        lift()
        assertSent(60f, 0f, tap = false)
    }

    @Test
    fun flickOnTheLiftEventIsNotATapAndKeepsItsTravel() = Rig().run {
        step(0f, 40f, 0f, 40f, aUp = true)
        assertSent(40f, 0f, tap = false)
    }

    @Test
    fun smallPinchUnderSlopIsZoomNotRightClick() = Rig().run {
        step(-10f, 0f, 10f, 0f)
        lift()
        assertSent(0f, 20f, tap = false)
    }

    @Test
    fun smallPinchThatEasesBackSendsItsNetChange() = Rig().run {
        step(-9f, 0f, 9f, 0f)
        step(4f, 0f, -4f, 0f)
        lift()
        assertSent(0f, 10f, tap = false)
    }

    @Test
    fun pinchSendsItsWholeChangeIncludingTheTail() = Rig().run {
        step(-20f, 0f, 20f, 0f)
        step(-10f, 0f, 10f, 0f)
        step(-3f, 0f, 3f, 0f)
        lift()
        assertSent(0f, 66f, tap = false)
    }

    @Test
    fun dragWithDriftingSpacingStaysAScroll() = Rig().run {
        step(0f, 30f, 18f, 30f)
        step(0f, 30f, 40f, 30f)
        lift()
        assertSent(60f, 0f, tap = false)
    }

    @Test
    fun sidewaysDragIsNotATap() = Rig().run {
        step(40f, 0f, 40f, 0f)
        lift()
        assertSent(0f, 0f, tap = false)
    }

    @Test
    fun movementOnTheEventThatStartsTheGestureCounts() = Rig().run {
        // The first finger is still moving in the event where the second one lands.
        step(0f, 20f, 0f, 0f)
        step(0f, 20f, 0f, 20f)
        lift()
        assertEquals(30f, scroll, 0.01f)
    }

    @Test
    fun thirdFingerIsNotATap() = Rig().run {
        step(0f, 0f, 0f, 0f, extra = Finger(3, 50f, 50f))
        lift()
        assertSent(0f, 0f, tap = false)
    }

    @Test
    fun replacedFingerIsNeitherATapNorAJump() = Rig().run {
        lift()
        val out = g.onEvent(listOf(Finger(2, 100f, 0f), Finger(3, 600f, 0f)))
        assertEquals(TwoFingerGesture.Out(), out)
        assertFalse(g.tapAllowed)
    }

    @Test
    fun liftingAlonePreservesATap() = Rig().run {
        lift()
        assertTrue(g.tapAllowed)
    }
}
