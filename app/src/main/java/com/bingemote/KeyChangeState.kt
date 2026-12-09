package com.bingemote

import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide, credential-scoped "this PC presented a different key" state. Set by the trust manager itself the
 * moment a mismatch is seen, so no caller (HTTP, websocket, subtitles, swallowed-error paths) can hide or skip it.
 * Checked before every request. It is keyed by the local PC identity of the stored record: only an explicit re-pair
 * (a new record with a new local identity) leaves it behind. A successful poll or an ordinary retry never clears it.
 * The one exception is [clear], used only after a handshake-only probe of the stored address has just presented the
 * stored key again (see HelperClient.healKeyChange): that proves the wrong key was a passing LAN impostor, not a
 * changed PC. A PC that really changed its key never presents the stored key, so its latch stays.
 */
internal object KeyChangeState {
    private val changed: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val generations = ConcurrentHashMap<String, Long>()
    private val lock = Any()
    /** Every mismatch bumps the PC's generation, even when the latch is already set, so a probe can tell a newer mismatch from the one it started with. */
    fun mark(pcId: String) { synchronized(lock) { generations.merge(pcId, 1L) { a, b -> a + b }; changed.add(pcId) } }
    fun clear(pcId: String) { changed.remove(pcId) }
    fun generation(pcId: String): Long = generations[pcId] ?: 0L
    /** Lifts the latch only if no mismatch was recorded since [expectedGeneration] was read (atomic with [mark]). */
    fun clearIfUnchanged(pcId: String, expectedGeneration: Long): Boolean = synchronized(lock) {
        if ((generations[pcId] ?: 0L) != expectedGeneration) false else { changed.remove(pcId); true }
    }
    fun isChanged(pcId: String?): Boolean = pcId != null && changed.contains(pcId)
    internal fun resetForTests() { changed.clear(); generations.clear() }
}
