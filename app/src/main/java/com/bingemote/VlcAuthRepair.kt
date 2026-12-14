package com.bingemote

/** Automatic repair only adopts from the held PC; it never pushes the phone's password. */
object VlcAuthRepair {
    private var healing = false
    enum class FailReason { GRANT_SPENT, UNAVAILABLE }
    @Volatile internal var lastFailReason: FailReason? = null
    internal data class HealEvidence(val ownWrite: String?, val committed: Boolean)

    internal interface Session {
        val host: String
        val port: Int
        val token: String
        val requestId: String
        fun persist(password: String): Boolean
        fun ownsAck(password: String): Boolean
        fun clearAck(password: String)
    }

    internal fun healAutoSetupRecord(store: Store, record: PairedCredential): Boolean =
        tryHealWithEvidence(store, expectedRecord = record.encode(), expectedToken = record.token).committed

    fun tryHealOnce(store: Store, expectedToken: String, expectedRecord: String? = null,
                    adopt: (String, Int, String, String) -> String? = HelperClient::adoptVlcPassword,
                    ack: (String, Int, String, String) -> Boolean = HelperClient::ackVlcAdoption): Boolean =
        tryHealWithEvidence(store, adopt, ack, expectedRecord, expectedToken = expectedToken).committed

    @Synchronized
    internal fun tryHealWithEvidence(
        store: Store,
        adopt: (String, Int, String, String) -> String? = HelperClient::adoptVlcPassword,
        ack: (String, Int, String, String) -> Boolean = HelperClient::ackVlcAdoption,
        expectedRecord: String? = null,
        expectedPassword: String? = null,
        expectedToken: String? = null,
    ): HealEvidence {
        if (healing) return HealEvidence(null, false)
        healing = true
        lastFailReason = null
        fun refused(reason: FailReason = FailReason.UNAVAILABLE): HealEvidence {
            lastFailReason = reason
            return HealEvidence(null, false)
        }
        try {
            val session = prepareVlcAdoption(store, expectedRecord, expectedPassword, expectedToken) ?: return refused()
            val password = adopt(session.host, session.port, session.token, session.requestId)
                ?: return refused(if (VlcHealOutcome.grantWasSpent(HelperClient.lastAdoptNoPasswordStatus))
                    FailReason.GRANT_SPENT else FailReason.UNAVAILABLE)
            if (!session.persist(password)) return refused()

            // The verified local commit survives any lost ACK. Only this attempt's own
            // current pairing and replay slot can be ACKed or cleared.
            try {
                if (session.ownsAck(password) && ack(session.host, session.port, session.token, session.requestId)) {
                    session.clearAck(password)
                }
            } catch (_: Exception) { /* Keep the committed value and slot. */ }
            return HealEvidence(password, true)
        } catch (_: Exception) {
            return refused()
        } finally {
            healing = false
        }
    }

    internal fun postHealOwnershipOk(
        originalEncode: String?, originalPassword: String, healWrote: String?,
        currentEncode: String?, currentPassword: String?,
    ): Boolean = VlcHealOutcome.owns(originalEncode, originalPassword, healWrote, currentEncode, currentPassword)
}
