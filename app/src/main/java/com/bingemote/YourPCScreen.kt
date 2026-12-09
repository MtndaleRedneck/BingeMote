package com.bingemote

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Tapping the PC pill in Settings lands here: the pairing's HONEST status at a glance, and
 * the repair action - pair. Never a green "Connected" on stored state alone: an unpaired
 * phone, a dead pairing and an unreachable PC each say so and lead into pairing. Not a
 * wizard: when everything is set up there is nothing to step through. */
@Composable
fun YourPCScreen(remote: RemoteState, scrollState: ScrollState, onBack: () -> Unit, onPairAgain: () -> Unit) {
    val store = remote.store
    val pairing = store.helperPairing()
    val unpaired = pairing is PairedCredential.State.Unpaired
    val needsRepair = pairing is PairedCredential.State.NeedsRepair || pairing is PairedCredential.State.Blocked
    val keyChanged = remote.keyChanged
    // The PC answering 401 to this phone's token: the pairing exists locally but the PC
    // refuses it (removed on the PC, or knocked out PC-side). Same honesty as state 6.
    val refusedByPc = remote.unpaired
    // Green only when a live pairing actually reaches the PC; every other state says what it is.
    val connected = !unpaired && !needsRepair && !keyChanged && !refusedByPc && remote.pcReachable
    val title = when {
        unpaired -> "Not paired"
        needsRepair -> "Needs re-pairing"
        refusedByPc -> "Pair this phone again"
        keyChanged -> "This PC's security key changed"
        connected -> "Connected"
        else -> "Can't reach your PC"
    }
    val detail = when {
        unpaired -> "This phone isn't paired with a PC yet."
        needsRepair -> "This phone's saved pairing no longer connects. Pair again to fix it."
        refusedByPc -> "Your PC no longer recognizes this phone. Get a fresh code on the PC, then enter it here."
        keyChanged -> "Your PC's security key changed since this phone paired. If you did not reinstall or reset BingeMote on the PC, do not pair again."
        connected -> "Everything is set up. Nothing to do here."
        else -> "Attempting to reconnect in the background"
    }
    Column(Modifier.fillMaxSize().background(Bg).verticalScroll(scrollState).padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        ScreenHeader("Your PC", edge = 0.dp, matchHomeRow = true, onBack = onBack)
        Spacer(Modifier.height(6.dp))
        BackHandler { onBack() }

        SettingsSection("") {
            Text(store.pcName.ifBlank { "Your PC" }, color = TextC, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (connected) OkGreen else ErrorRed),
                )
                Spacer(Modifier.width(8.dp))
                Text(title, color = TextC, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(4.dp))
            Text(detail, color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("") {
            PressTile(
                onTap = onPairAgain,
                background = Brush.verticalGradient(listOf(Color(0xFF36363F), Color(0xFF36363F))),
                modifier = Modifier.fillMaxWidth().height(48.dp)
                    .border(0.7.dp, Orange, RoundedCornerShape(14.dp)),
                corner = 14.dp,
            ) {
                Text(if (unpaired) "Pair with your PC" else "Pair again", color = TextC, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (unpaired) "Pairs this phone with the BingeMote app on your PC."
                else "Only needed for a new phone, or if this phone was removed on the PC.",
                color = Muted, fontSize = 12.sp, lineHeight = 16.sp,
            )
        }
    }
}
