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
    fun mark(pcId: String) { changed.add(pcId) }
    fun clear(pcId: String) { changed.remove(pcId) }
    fun isChanged(pcId: String?): Boolean = pcId != null && changed.contains(pcId)
    internal fun resetForTests() = changed.clear()
}
