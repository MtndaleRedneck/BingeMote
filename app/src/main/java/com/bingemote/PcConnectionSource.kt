package com.bingemote

import androidx.compose.runtime.Composable
import kotlinx.coroutines.CancellationException

/** App transport adapter used by both connection indicators. */
@Composable
internal fun rememberDisplayedPcConnection(store: Store): DisplayedPcConnection {
    val pairing = store.helperPairing()
    val helper = (pairing as? PairedCredential.State.Secure)?.credential
    val unpaired = pairing is PairedCredential.State.Unpaired
    val needsRepair = pairing is PairedCredential.State.NeedsRepair || pairing is PairedCredential.State.Blocked
    val paired = helper != null
    val probe = rememberYourPcProbe(helper?.encode(),
        stillHeld = { helper?.encode() == (store.helperPairing() as? PairedCredential.State.Secure)?.credential?.encode() },
        probe = {
            try { HelperClient.pingHeld(checkNotNull(helper)); YourPcProbe.LIVE }
            catch (e: CancellationException) { throw e }
            catch (e: HelperClient.BadToken) { YourPcProbe.REFUSED }
            catch (e: HelperClient.KeyChanged) { YourPcProbe.KEY_CHANGED }
            catch (e: Exception) { YourPcProbe.UNREACHABLE }
        })
    return DisplayedPcConnection(unpaired, needsRepair, paired, probe)
}
