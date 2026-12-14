package com.bingemote

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** One-slot hand-off from the Settings update button to the offer dialog. */
object ManualUpdate {
    var offer by mutableStateOf<UpdateInfo?>(null)
}

private sealed interface UpdateUi {
    data class Offer(val info: UpdateInfo) : UpdateUi
    data class Downloading(val info: UpdateInfo, val progress: Float) : UpdateUi
    data class Failed(val message: String) : UpdateUi
}

/**
 * The always-on update check: asks GitHub once per open, offers the update,
 * and stays quiet when the network or GitHub is unavailable. Adapted from Listen Later.
 */
@Composable
internal fun UpdateHost(store: Store, productName: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var updateUi by remember { mutableStateOf<UpdateUi?>(null) }
    var updateJob by remember { mutableStateOf<Job?>(null) }

    fun launchInstaller(f: File) {
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", f)
            context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        } catch (e: Exception) {
            updateUi = UpdateUi.Failed("Could not open the installer.")
        }
    }

    fun startUpdate(info: UpdateInfo) {
        updateUi = UpdateUi.Downloading(info, 0f)
        updateJob = scope.launch {
            try {
                val f = withContext(Dispatchers.IO) {
                    val existing = Updater.cachedUpdate(context)
                    selectVerifiedUpdate(existing,
                        matches = { Updater.cachedMatchesOffer(it, info) },
                        verify = { Updater.verify(context, it) },
                        fetch = {
                            Updater.download(context, info,
                                { pr -> updateUi = UpdateUi.Downloading(info, pr.coerceIn(0f, 1f)) },
                                { !isActive })
                        },
                    )
                }
                updateUi = null
                if (context.packageManager.canRequestPackageInstalls()) {
                    launchInstaller(f)
                } else {
                    updateUi = UpdateUi.Failed("Allow $productName to install updates, then check for updates again in Settings.")
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
                    )
                }
            } catch (e: Updater.Failure) {
                updateUi = if (e.msg == "cancelled") null else UpdateUi.Failed(e.msg)
            } catch (e: CancellationException) {
                Updater.clean(context)
                updateUi = null
            } catch (e: Exception) {
                Updater.clean(context)
                updateUi = UpdateUi.Failed("The update could not be installed.")
            }
        }
    }

    LaunchedEffect(Unit) {
        checkUpdateOnLaunch(
            now = System::currentTimeMillis,
            lastCheckedAt = store.lastUpdateCheckAt,
            check = {
                withContext(Dispatchers.IO) {
                    val cached = Updater.cachedUpdate(context)
                    if (cached.exists()) {
                        try { Updater.verify(context, cached) } catch (e: Exception) { cached.delete() }
                    }
                    Updater.checkDetailed(BuildConfig.VERSION_NAME)
                }
            },
            stamp = { store.lastUpdateCheckAt = it },
        )?.let { updateUi = UpdateUi.Offer(it) }
    }

    // The Settings "Check for updates" button drops its find here.
    LaunchedEffect(ManualUpdate.offer) {
        ManualUpdate.offer?.let {
            updateUi = UpdateUi.Offer(it)
            ManualUpdate.offer = null
        }
    }

    updateUi?.let { u ->
        when (u) {
            is UpdateUi.Offer -> AlertDialog(
                onDismissRequest = { updateUi = null },
                containerColor = Card,
                shape = RoundedCornerShape(20.dp),
                title = { Text("$productName ${u.info.versionName} is available", color = TextC) },
                text = {
                    Column {
                        Text("You have ${BuildConfig.VERSION_NAME}.", color = Muted)
                        if (u.info.notes.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            val maxNotes = (LocalConfiguration.current.screenHeightDp * 0.38f).dp
                            Column(Modifier.heightIn(max = maxNotes).verticalScroll(rememberScrollState())) {
                                u.info.notes.forEach {
                                    if (it.startsWith("## ")) {
                                        Spacer(Modifier.height(4.dp))
                                        Text(it.drop(3), fontWeight = FontWeight.Bold, color = TextC)
                                    } else {
                                        Text("\u2022 $it", color = TextC)
                                    }
                                    Spacer(Modifier.height(4.dp))
                                }
                            }
                        }
                    }
                },
                confirmButton = { DialogConfirm("Update") { startUpdate(u.info) } },
                dismissButton = { DialogDismiss("Later") { updateUi = null } },
            )
            is UpdateUi.Downloading -> AlertDialog(
                onDismissRequest = {},
                containerColor = Card,
                shape = RoundedCornerShape(20.dp),
                title = { Text("Downloading ${u.info.versionName}", color = TextC) },
                text = {
                    Column {
                        LinearProgressIndicator(
                            progress = { u.progress },
                            modifier = Modifier.fillMaxWidth(),
                            color = Orange,
                            trackColor = Card,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text("${(u.progress * 100).toInt()}%", color = Muted)
                    }
                },
                confirmButton = { DialogDismiss("Cancel") { updateJob?.cancel() } },
            )
            is UpdateUi.Failed -> AlertDialog(
                onDismissRequest = { updateUi = null },
                containerColor = Card,
                shape = RoundedCornerShape(20.dp),
                title = { Text("Update not installed", color = TextC) },
                text = { Text(u.message, color = Muted) },
                confirmButton = { DialogConfirm("OK") { updateUi = null } },
            )
        }
    }
}
