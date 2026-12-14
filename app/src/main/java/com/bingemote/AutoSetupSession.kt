package com.bingemote

/** Capture once; the helper adapter checks the whole held pairing before sending. */
internal fun captureAutoSetupSession(store: Store): AutoSetupCheck.Session? {
    val start = store.captureAutoSetupRecord() ?: return null
    return object : AutoSetupCheck.Session {
        override fun current() = store.autoSetupRecordCurrent(start)
        override fun attest() = HelperClient.vlcSetupStatusHeld(start)
        override fun hasPassword() = store.autoSetupHasPassword(start)
        // Keep the reason tied to this exact attempt. The heal itself uses this monitor.
        override fun heal(): AutoSetupCheck.Heal = synchronized(VlcAuthRepair) {
            if (!current()) return@synchronized AutoSetupCheck.Heal.UNAVAILABLE
            val healed = VlcAuthRepair.healAutoSetupRecord(store, start)
            when {
                !current() -> AutoSetupCheck.Heal.UNAVAILABLE
                healed -> AutoSetupCheck.Heal.SAVED
                VlcAuthRepair.lastFailReason == VlcAuthRepair.FailReason.GRANT_SPENT -> AutoSetupCheck.Heal.SPENT
                else -> AutoSetupCheck.Heal.UNAVAILABLE
            }
        }
        override fun probe() {
            if (!current()) throw Vlc.Unreachable("The pairing changed. Try again.")
            HelperClient.vlcStatusHeld(start)
        }
    }
}
