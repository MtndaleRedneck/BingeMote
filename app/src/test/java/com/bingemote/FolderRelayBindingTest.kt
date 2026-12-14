package com.bingemote

import org.junit.Assert.assertThrows
import org.junit.Test

class FolderRelayBindingTest {
    @Test fun folderFallbackRefusesTheNewPairingInsteadOfSendingToIt() {
        val previous = HelperClient.pairingSource
        val previousNeedsRepair = HelperClient.pairingNeedsRepair
        try {
            val current = PairedCredential.of(PairedCredential.newPcId(), "11".repeat(32), "127.0.0.1", 18488, "22".repeat(32))!!
            HelperClient.pairingSource = { current }
            HelperClient.pairingNeedsRepair = { false }
            assertThrows(HelperClient.NotPairedSecurely::class.java) {
                HelperClient.vlcRelayBound(current.host, current.port, "33".repeat(32), "browse.json", "")
            }
        } finally {
            HelperClient.pairingSource = previous
            HelperClient.pairingNeedsRepair = previousNeedsRepair
        }
    }
}
