package com.bingemote

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun LookAndFeelSection(haptics: Boolean, lockControls: Boolean, showVolumeOnPc: Boolean,
    notificationPermission: Boolean, onRequestNotificationPermission: () -> Unit,
    onHaptics: (Boolean) -> Unit, onLockControls: (Boolean) -> Unit, onVolumeOsd: (Boolean) -> Unit) {
    SettingsSection("Look & feel") {
        Text("Accent color", color = TextC, fontSize = 15.sp)
        val accentView = androidx.compose.ui.platform.LocalView.current
        // Saved as a colour, so the order here is free to change. Two rows of four.
        AccentSwatches.withIndex().chunked(4).forEach { row ->
            // Equal-width cells, four per row.
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (row.size < 4) Spacer(Modifier.weight((4 - row.size) / 2f))
                row.forEach { (i, col) ->
                    val on = AccentPrefs.accent == col
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Box(
                            Modifier.size(48.dp).clip(CircleShape)
                                .semantics { contentDescription = "Accent color, ${AccentNames[i]}"; selected = on }
                                .clickable(role = androidx.compose.ui.semantics.Role.RadioButton) { tapHaptic(accentView, haptics); AccentPrefs.choose(col) },
                            contentAlignment = Alignment.Center,
                        ) {
                            // Selected: a white ring on the card with a gap, then a smaller swatch, so the ring never sits on the swatch edge.
                            if (on) Box(Modifier.size(46.dp).border(2.dp, TextC, CircleShape), contentAlignment = Alignment.Center) {
                                Box(Modifier.size(36.dp).clip(CircleShape).background(col))
                            } else Box(Modifier.size(42.dp).clip(CircleShape).background(col))
                        }
                    }
                }
                if (row.size < 4) Spacer(Modifier.weight((4 - row.size) / 2f))
            }
        }
        Spacer(Modifier.height(12.dp))
        ToggleRow("Vibrate on press", haptics, haptics, buzzWhenEnabling = true, onChange = onHaptics)
        Spacer(Modifier.height(9.dp))
        ToggleRow("Notification shade controls", lockControls, haptics, onChange = onLockControls)
        if (lockControls && !notificationPermission) {
            androidx.compose.material3.TextButton(onClick = onRequestNotificationPermission) {
                Text("Allow notifications to show playback controls", color = TextC)
            }
        }
        Spacer(Modifier.height(9.dp))
        ToggleRow("Show volume on PC screen", showVolumeOnPc, haptics, onChange = onVolumeOsd)
    }
}
