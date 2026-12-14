package com.bingemote

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal const val FEEDBACK_MAX_TEXT = 3000

@Composable
fun FeedbackScreen(remote: RemoteState, scrollState: ScrollState, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    val c = remember { feedbackContext(ctx, remote) }
    fun open(url: String) = ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    Column(Modifier.fillMaxSize().background(Bg).verticalScroll(scrollState).padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        ScreenHeader("Feedback", edge = 0.dp, matchHomeRow = true, onBack = onBack)
        Spacer(Modifier.height(10.dp))
        BackHandler { onBack() }

        SettingsSection("") {
            Text("Tell us what is on your mind: a bug, an idea, or general feedback. Reports may become public issues on GitHub, so leave out personal details, passwords, pairing codes and other secrets.", color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                text, { text = it.take(FEEDBACK_MAX_TEXT) },
                shape = RoundedCornerShape(14.dp),
                label = { Text("Your message") },
                minLines = 4,
                modifier = Modifier.fillMaxWidth(),
                colors = fieldColors(),
            )
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("What will be sent") {
            Text(Feedback.preview(text, c), color = Muted, fontSize = 13.sp, lineHeight = 19.sp)
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("GitHub issue") {
            Text("Public and easiest to follow up.", color = Muted, fontSize = 12.sp)
            Spacer(Modifier.height(10.dp))
            FeedbackButton("Open GitHub issue") {
                if (text.isBlank()) Toast.makeText(ctx, "Write your message first.", Toast.LENGTH_SHORT).show()
                else open(Feedback.githubUrl(text, c))
            }
        }
        Spacer(Modifier.height(14.dp))

        SettingsSection("Private form") {
            Text("No name needed. A reply email is optional.", color = Muted, fontSize = 12.sp)
            Spacer(Modifier.height(10.dp))
            FeedbackButton("Open private form") {
                if (text.isBlank()) Toast.makeText(ctx, "Write your message first.", Toast.LENGTH_SHORT).show()
                else open(Feedback.formUrl(text, c))
            }
        }
    }
}

/** The filled orange action button, app-wide style. */
@Composable
private fun FeedbackButton(label: String, onClick: () -> Unit) {
    PressTile(
        onTap = onClick,
        background = OrangeGradient,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        corner = 14.dp,
    ) {
        Text(label, color = OnAccent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}
