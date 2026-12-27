package com.bingemote

import kotlin.math.abs
import kotlin.math.hypot

/**
 * The two fingers that started a two-finger gesture, followed by pointer id until one lifts.
 * Nothing is sent while they could still be a tap. The first movement past [slop] picks scroll
 * or pinch for the rest of the gesture (whichever moved further) and releases the held travel.
 */
internal class TwoFingerGesture(private val slop: Float, a: Finger, b: Finger) {
    data class Finger(
        val id: Long, val x: Float, val y: Float,
        val dx: Float = 0f, val dy: Float = 0f, val pressed: Boolean = true,
    )

    /** [scrollY] is finger travel, [zoom] is finger spacing change, both in pixels. */
    data class Out(val scrollY: Float = 0f, val zoom: Float = 0f)

    /** False once this can no longer be a two-finger tap. */
    var tapAllowed = true
        private set

    private val idA = a.id
    private val idB = b.id
    /** Spacing at the last zoom sent (or at the start). */
    private var sentSpan = span(a, b)
    private var pinch: Boolean? = null
    private var stepped = false
    private var travelX = 0f
    private var travelY = 0f
    private var ended = false

    /** Feed every finger of one pointer event, lifted ones included. */
    fun onEvent(fingers: List<Finger>): Out {
        // A third or replacement finger is never part of a tap.
        if (fingers.any { it.pressed && it.id != idA && it.id != idB }) tapAllowed = false
        if (ended) return Out()
        val a = fingers.firstOrNull { it.id == idA }
        val b = fingers.firstOrNull { it.id == idB }
        if (a == null || b == null) {
            ended = true
            return Out()
        }
        val dx = (a.dx + b.dx) / 2f
        val dy = (a.dy + b.dy) / 2f
        val change = span(a, b) - sentSpan
        var scroll = 0f
        var zoom = 0f
        // The same step as always rules out a right click, even under slop.
        if (abs(change) > PINCH_STEP) {
            tapAllowed = false
            stepped = true
        }
        when (pinch) {
            true -> if (abs(change) > PINCH_STEP) zoom = change
            false -> scroll = dy
            null -> {
                travelX += dx
                travelY += dy
                val travel = hypot(travelX, travelY)
                if (travel > slop || abs(change) > slop) {
                    tapAllowed = false
                    val isPinch = abs(change) > travel
                    pinch = isPinch
                    if (isPinch) zoom = change else scroll = travelY
                }
            }
        }
        sentSpan += zoom
        if (!a.pressed || !b.pressed) {
            ended = true
            // What is left of a pinch (or of one too short to pass slop) goes out at lift.
            val rest = span(a, b) - sentSpan
            if (pinch == true || (pinch == null && stepped)) zoom += rest
        }
        return Out(scroll, zoom)
    }

    private fun span(a: Finger, b: Finger) = hypot(a.x - b.x, a.y - b.y)

    companion object {
        /** Finger spacing change, in pixels, that counts as one pinch step. */
        const val PINCH_STEP = 12f
    }
}
