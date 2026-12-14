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

/** Shared layout; each app supplies its own pairing state and copy. */
@Composable
internal fun YourPCContent(
    scrollState: ScrollState,
    onBack: () -> Unit,
    onPairAgain: () -> Unit,
    pcName: String,
    connected: Boolean,
    title: String,
    detail: String,
    pairAction: String,
    pairDetail: String,
) {
    Column(Modifier.fillMaxSize().background(Bg).verticalScroll(scrollState).padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        ScreenHeader("Your PC", edge = 0.dp, matchHomeRow = true, onBack = onBack)
        Spacer(Modifier.height(6.dp))
        BackHandler { onBack() }

        SettingsSection("") {
            Text(pcName, color = TextC, fontSize = 18.sp, fontWeight = FontWeight.Bold)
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
                Text(pairAction, color = TextC, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                pairDetail,
                color = Muted, fontSize = 12.sp, lineHeight = 16.sp,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "Phone can't connect?",
                color = Muted, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold,
            )
            Text(
                "Check that your phone and PC are on the same Wi-Fi and that the app is open on the PC.",
                color = Muted, fontSize = 12.sp, lineHeight = 16.sp,
            )
        }
    }
}
