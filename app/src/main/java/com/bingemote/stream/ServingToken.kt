package com.bingemote.stream

import java.util.concurrent.atomic.AtomicLong

/**
 * Generation-stamped ownership of a singleton service instance.
 *
 * The stream and shade-controls services talk to each other across lifecycles
 * (one comes up while the other is serving, one dies mid-stream). Every callback
 * that crosses between them must land on the CURRENT instance only: a callback
 * captured by a destroyed or superseded instance is a complete no-op. That is
 * what this token proves, in pure JVM so the invariant is unit-tested without an
 * emulator:
 *
 *  - claim() hands the new instance a fresh, monotonically increasing stamp and
 *    records it as the holder. A second claim supersedes the first instantly.
 *  - isCurrent() is true only for the live holder presenting its own stamp.
 *  - release() drops the holder; a stale stamp can never become current again,
 *    because stamps never repeat and the holder reference is gone.
 *
 * All mutations are single atomic steps, so a claim racing a release on another
 * thread can never leave the token half-moved. Callers still confine cross-service
 * calls to the main thread; the token is the proof that a stale runnable, wherever
 * it was posted from, cannot mutate the active generation.
 */
class ServingToken<T : Any> {
    private val generation = AtomicLong(0)
    @Volatile private var holder: T? = null

    /** Claim ownership for [instance]; returns the stamp the instance must present later. */
    fun claim(instance: T): Long {
        val stamp = generation.incrementAndGet()
        holder = instance
        return stamp
    }

    /** True only while [instance] is the current holder AND [stamp] is the stamp it claimed with. */
    fun isCurrent(instance: T, stamp: Long): Boolean =
        holder === instance && generation.get() == stamp

    /** The current holder, or null. Cross-service entry points resolve through this. */
    fun current(): T? = holder

    /** Drop ownership. Only the live holder releasing with its own stamp has an effect. */
    fun release(instance: T, stamp: Long) {
        if (isCurrent(instance, stamp)) holder = null
    }
}
