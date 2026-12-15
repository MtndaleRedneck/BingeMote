package com.bingemote

import java.util.concurrent.atomic.AtomicLong

/**
 * Local-only diagnostic counters for testing the mouse transport: they live in
 * memory, are never uploaded, and nothing in the UI reads them.
 */
object Diag {
    /** Frames queued on the live WebSocket. */
    val wsSends = AtomicLong()
    /** Frames dropped because the WebSocket queue was full (never re-sent over HTTP). */
    val wsDrops = AtomicLong()
    /** Mouse/scroll/zoom/button calls that went over plain HTTP (socket not live). */
    val httpFallbacks = AtomicLong()
    /** Queued playback commands that expired before they could be sent. */
    val cmdsExpired = AtomicLong()
    /** Volume steps folded into a newer step. */
    val volumeCoalesced = AtomicLong()
    /** Commands (or the rest of a sequence) dropped because the pairing changed mid-flight. */
    val cmdsPairingDropped = AtomicLong()
    /** Transport taps dropped because another app owns what VLC is playing. */
    val cmdsForeignDropped = AtomicLong()

    fun snapshot(): String =
        "ws=${wsSends.get()} wsDrops=${wsDrops.get()} httpFallback=${httpFallbacks.get()} expired=${cmdsExpired.get()} volCoalesced=${volumeCoalesced.get()} pairingDropped=${cmdsPairingDropped.get()} foreignDropped=${cmdsForeignDropped.get()}"
}
