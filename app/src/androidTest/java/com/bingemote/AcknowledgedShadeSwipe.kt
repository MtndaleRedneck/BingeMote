package com.bingemote

/** One stroke, with a framework finish acknowledgment for every event. */
internal object AcknowledgedShadeSwipe {
    private const val DOWN_ACK_LIMIT_MS = 100L
    private const val DOWN_ACK_LEAD_MS = 64L
    private const val MOVE_GAP_MS = 28L
    private const val MOVE_COUNT = 8
    private const val LATE_LIMIT_MS = 12L
    private const val MIN_EVENT_GAP_MS = 16L
    private const val MOVE_ACK_LIMIT_MS = 24L
    private const val UP_ACK_LIMIT_MS = 80L
    private const val STROKE_LIMIT_MS = 480L

    enum class Action { DOWN, MOVE, UP, CANCEL }
    class InvalidStroke(detail: String, cause: Throwable? = null) :
        IllegalStateException("Invalid shade stroke (input fixture, not a lease verdict): $detail", cause)

    fun perform(
        startX: Int,
        y: Int,
        endX: Int,
        now: () -> Long,
        sleep: (Long) -> Unit,
        injectAndAwaitFinish: (Action, downTime: Long, eventTime: Long, x: Int, y: Int) -> Boolean,
    ) {
        val width = endX - startX
        require(width >= 16) { "A full left-to-right notification body drag is required" }
        val down = now()
        var previousStart = down
        var lastX = startX
        var downAttempted = false
        var upAcknowledged = false

        fun send(action: Action, stamp: Long, x: Int, timeLimit: Long, label: String): Long {
            lastX = x // A failed or throwing call may still have delivered the event.
            val accepted = try {
                injectAndAwaitFinish(action, down, stamp, x, y)
            } catch (error: Exception) {
                throw InvalidStroke("$label finish call threw", error)
            }
            val returned = now()
            if (!accepted) throw InvalidStroke("$label finish not acknowledged")
            if (action == Action.UP) upAcknowledged = true
            if (returned - stamp !in 0L..timeLimit) {
                throw InvalidStroke("$label finish took ${returned - stamp} ms (limit $timeLimit ms)")
            }
            if (returned - down > STROKE_LIMIT_MS) {
                throw InvalidStroke("$label exceeded $STROKE_LIMIT_MS ms total")
            }
            return returned
        }

        fun issue(action: Action, due: Long, x: Int, limit: Long, label: String) {
            val remaining = due - now()
            if (remaining > 0) sleep(remaining)
            val stamp = now()
            if (stamp !in due..(due + LATE_LIMIT_MS) || stamp - down > STROKE_LIMIT_MS) {
                throw InvalidStroke("$label missed cadence by ${stamp - due} ms")
            }
            if (stamp - previousStart < MIN_EVENT_GAP_MS) {
                throw InvalidStroke("$label would start ${stamp - previousStart} ms after prior event")
            }
            previousStart = stamp
            send(action, stamp, x, limit, label)
        }

        try {
            downAttempted = true
            val downAck = send(Action.DOWN, down, startX, DOWN_ACK_LIMIT_MS, "DOWN")
            val firstMove = downAck + DOWN_ACK_LEAD_MS
            for (i in 1..MOVE_COUNT) {
                // Small initial moves leave room after SystemUI crosses touch slop.
                // Issue and finish the full endpoint MOVE before requesting UP.
                val sixteenths = if (i <= 2) i else 2 + (16 - 2) * (i - 2) / (MOVE_COUNT - 2)
                val x = startX + width * sixteenths / 16
                issue(Action.MOVE, firstMove + (i - 1) * MOVE_GAP_MS, x, MOVE_ACK_LIMIT_MS, "MOVE $i")
            }
            issue(Action.UP, firstMove + MOVE_COUNT * MOVE_GAP_MS, endX, UP_ACK_LIMIT_MS, "UP")
        } catch (failure: Throwable) {
            if (downAttempted && !upAcknowledged) {
                try {
                    if (!injectAndAwaitFinish(Action.CANCEL, down, now(), lastX, y)) {
                        throw InvalidStroke("CANCEL finish not acknowledged")
                    }
                } catch (cleanup: Throwable) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }
    }
}
