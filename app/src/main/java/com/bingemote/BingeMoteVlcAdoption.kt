package com.bingemote

/** The identity a heal is bound to: the FULL secure record (null for a legacy pairing)
 *  plus the endpoint/token it was captured with and the pending adopt request id - all
 *  from ONE locked section. Every send below uses THIS capture's token, and every local
 *  write re-verifies under pairingLock that the store is still this exact identity: a
 *  re-pair or forget mid-heal makes the heal skip its writes, so the old pairing's
 *  adopted password and request-id effects never land on a new pairing's slot. */
private class HealIdentity(
    val record: String?, val host: String, val port: Int, val token: String, val secure: Boolean, val reqId: String?,
    val vlcPassword: String,
)

/** One locked capture: the pairing load, the endpoint/token fallbacks and the pending
 *  request id in the same section (helperPairing/helperVlcSnapshot re-enter pairingLock
 *  on this thread). Null when there is no usable helper identity (blank host or token,
 *  or a broken store) - the same refusal the old blank checks gave. */
private fun captureHealIdentity(store: Store): HealIdentity? = synchronized(pairingLock) {
    val rec = (store.helperPairing() as? PairedCredential.State.Secure)?.credential?.encode()
    val snap = store.helperVlcSnapshot()
    if (snap == null || snap.helperToken.isBlank()) null
    else HealIdentity(rec, snap.host, snap.helperPort, snap.helperToken, snap.secure, store.vlcAdoptRequestId, snap.vlcPassword)
}

/** True only while the CURRENT record, endpoint/token AND stored password still equal
 *  [expectedPassword] and the capture. The caller holds pairingLock (re-entrant here), so
 *  the whole compare is one section. The password IS bound: a save with an IDENTICAL
 *  encoded credential but a NEWER password (a retried pairing proof) must not be
 *  overwritten by this heal's stale adopted value. [expectedPassword] is the captured
 *  original BEFORE this heal's write, and the heal's own adopted value AFTER it - the
 *  only two states a current heal may ever see. */
private fun isCurrentLocked(store: Store, id: HealIdentity, expectedPassword: String): Boolean {
    val rec = (store.helperPairing() as? PairedCredential.State.Secure)?.credential?.encode()
    if (rec != id.record) return false
    val snap = store.helperVlcSnapshot() ?: return false
    return snap.host == id.host && snap.helperPort == id.port && snap.helperToken == id.token && snap.secure == id.secure &&
        snap.vlcPassword == expectedPassword
}


internal fun prepareVlcAdoption(store: Store, expectedRecord: String?, expectedPassword: String?, expectedToken: String?,
                                expectedGeneration: Long? = null): VlcAuthRepair.Session? = synchronized(pairingLock) {
    if (expectedGeneration != null && store.pairingGeneration != expectedGeneration) return@synchronized null
    val id = captureHealIdentity(store) ?: return@synchronized null
    if ((expectedToken != null && expectedToken != id.token) ||
        (expectedRecord != null && expectedRecord != id.record) ||
        (expectedPassword != null && expectedPassword != id.vlcPassword)) return@synchronized null
    val req = id.reqId ?: java.util.UUID.randomUUID().toString().also {
        // A minted replay id must be durable before the adopt request can consume the one-shot grant.
        store.vlcAdoptRequestId = it
        if (!store.commitPairing()) {
            store.vlcAdoptRequestId = id.reqId
            return@synchronized null
        }
    }
    object : VlcAuthRepair.Session {
        override val host = id.host
        override val port = id.port
        override val token = id.token
        override val requestId = req

        private var committedGeneration: Long? = null
        private fun ownsAdoptLocked() = (expectedGeneration == null || store.pairingGeneration == expectedGeneration) &&
            isCurrentLocked(store, id, id.vlcPassword) && store.vlcAdoptRequestId == requestId
        override fun ownsAdopt(): Boolean = synchronized(pairingLock) { ownsAdoptLocked() }

        override fun persist(password: String) = synchronized(pairingLock) {
            if (!ownsAdoptLocked()) false
            else {
                store.vlcPassword = password
                if (store.commitPairing()) {
                    committedGeneration = store.pairingGeneration
                    true
                } else {
                    // Retain the plain request id for replay; the disk rollback is best effort.
                    store.vlcPassword = id.vlcPassword
                    store.commitPairing()
                    false
                }
            }
        }

        private fun ownsLocked(password: String) =
            (expectedGeneration == null || committedGeneration == store.pairingGeneration) &&
                isCurrentLocked(store, id, password) && store.vlcAdoptRequestId == requestId
        override fun ownsAck(password: String) = synchronized(pairingLock) { ownsLocked(password) }
        override fun clearAck(password: String) {
            synchronized(pairingLock) { if (ownsLocked(password)) store.vlcAdoptRequestId = null }
        }
    }
}
