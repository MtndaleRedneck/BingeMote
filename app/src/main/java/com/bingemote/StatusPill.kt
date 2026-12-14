package com.bingemote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A quiet dot and label, not tappable. */
@Composable
internal fun StatusPill(status: HomePcStatus, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(24.dp)).background(HeaderBtn)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val dot = when (status) {
            HomePcStatus.CONNECTED -> OkGreen
            HomePcStatus.DISCONNECTED -> ErrorRed
            HomePcStatus.CHECKING, HomePcStatus.UNPAIRED -> Dimmed
        }
        Box(Modifier.size(9.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(8.dp))
        Text(status.label, color = TextC, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
