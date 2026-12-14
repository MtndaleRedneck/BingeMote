package com.bingemote

import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal enum class YourPcProbe { CHECKING, LIVE, UNREACHABLE, REFUSED, KEY_CHANGED }

/** A secure pairing alone is never proof. Poll only while the detail screen is visible. */
@Composable
internal fun rememberYourPcProbe(heldKey: Any?, stillHeld: () -> Boolean, probe: () -> YourPcProbe): YourPcProbe {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var status by remember(heldKey, lifecycle) { mutableStateOf(YourPcProbe.CHECKING) }
    LaunchedEffect(heldKey, lifecycle) {
        if (heldKey == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            status = YourPcProbe.CHECKING
            try {
                while (true) {
                    val answer = withContext(Dispatchers.IO) { probe() }
                    if (!stillHeld()) return@repeatOnLifecycle
                    status = answer
                    delay(3000)
                }
            } finally { status = YourPcProbe.CHECKING }
        }
    }
    return status
}

internal data class DisplayedPcConnection(val unpaired: Boolean, val needsRepair: Boolean, val paired: Boolean, val probe: YourPcProbe)

internal enum class HomePcStatus(val label: String) {
    UNPAIRED("Not paired"), CHECKING("Checking"), CONNECTED("Connected"), DISCONNECTED("Disconnected"),
}

internal fun homePcStatus(connection: DisplayedPcConnection): HomePcStatus = when {
    !connection.paired || connection.unpaired || connection.needsRepair -> HomePcStatus.UNPAIRED
    connection.probe == YourPcProbe.CHECKING -> HomePcStatus.CHECKING
    connection.probe == YourPcProbe.LIVE -> HomePcStatus.CONNECTED
    else -> HomePcStatus.DISCONNECTED
}

internal data class YourPcStatus(val connected: Boolean, val title: String, val detail: String)

internal fun yourPcStatus(unpaired: Boolean, repair: Boolean, paired: Boolean, probe: YourPcProbe, product: String): YourPcStatus = when {
    unpaired -> YourPcStatus(false, "Not paired", "This phone isn't paired with a PC yet.")
    repair -> YourPcStatus(false, "Needs re-pairing", "This phone's saved pairing no longer connects. Pair again to fix it.")
    probe == YourPcProbe.REFUSED -> YourPcStatus(false, "Pair this phone again", "Your PC no longer recognizes this phone. Get a fresh code on the PC, then enter it here.")
    probe == YourPcProbe.KEY_CHANGED -> YourPcStatus(false, "This PC's security key changed", "Your PC's security key changed since this phone paired. If you did not reinstall or reset $product on the PC, do not pair again.")
    !paired -> YourPcStatus(false, "Not connected yet", "This phone isn't paired with this PC. Pair it to connect.")
    probe == YourPcProbe.CHECKING -> YourPcStatus(false, "Checking connection", "Checking whether your PC answers.")
    probe == YourPcProbe.UNREACHABLE -> YourPcStatus(false, "Can't reach your PC", "Attempting to reconnect in the background")
    else -> YourPcStatus(true, "Connected", "Everything is set up. Nothing to do here.")
}
