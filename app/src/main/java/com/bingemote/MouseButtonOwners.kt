package com.bingemote

/** IO-only mutations serialize accepted presses and cleanup; Main only invalidates the epoch. */
internal class MouseButtonOwners {
    private data class Press(val epoch: Long, val send: (String, Boolean) -> Boolean)
    private val generation = java.util.concurrent.atomic.AtomicLong()
    private val held = mutableMapOf<String, Press>()

    fun epoch(): Long = generation.get()
    fun invalidate(): Long = generation.incrementAndGet()

    @Synchronized fun send(epoch: Long, button: String, down: Boolean, capture: () -> ((String, Boolean) -> Boolean)?) {
        if (epoch != generation.get()) return
        if (!down) {
            val old = held[button] ?: return
            if (old.epoch == epoch && old.send(button, false)) held.remove(button)
            return
        }
        // A newer press cannot reuse a still-held button's different owner.
        if (held[button] != null) return
        val send = capture() ?: return
        if (epoch != generation.get()) return
        if (send(button, true)) held[button] = Press(epoch, send)
    }

    @Synchronized fun releaseBefore(epoch: Long) {
        val releases = held.filterValues { it.epoch < epoch }
        for ((button, owner) in releases) {
            held.remove(button)
            runCatching { owner.send(button, false) }
        }
    }
}
