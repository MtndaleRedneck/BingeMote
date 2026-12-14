package com.bingemote

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable

@Composable
fun YourPCScreen(remote: RemoteState, scrollState: ScrollState, onBack: () -> Unit, onPairAgain: () -> Unit) {
    val store = remote.store
    val (unpaired, needsRepair, paired, probe) = rememberDisplayedPcConnection(store)
    val status = yourPcStatus(unpaired, needsRepair, paired, probe, "BingeMote")
    YourPCContent(scrollState, onBack, onPairAgain,
        store.pcName.ifBlank { "Your PC" },
        status.connected, status.title, status.detail, if (unpaired) "Pair with your PC" else "Pair again",
        if (unpaired) "Pairs this phone with the BingeMote app on your PC."
        else "Only needed for a new phone, or if this phone was removed on the PC.",
    )
}
