package com.bingemote

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class PcSettingsController(
    private val generation: () -> Long,
    private val snapshot: () -> Pair<PairedCredential, Long>?,
    private val read: (PairedCredential) -> JSONObject = HelperClient::configHeld,
    private val write: (PairedCredential, String, Boolean) -> Unit = HelperClient::setConfigFlagHeld,
) {
    enum class Flag(val key: String) { KEEP_AWAKE("keepAwake"), VOLUME_OSD("volumeOsd") }
    data class Read(val generation: Long, val revision: Long)
    data class Write(val generation: Long, val flag: Flag, val value: Boolean)
    // Presentation creates tickets and accepts replies on Main; transport only uses immutable tickets.
    private var revision = 0L

    fun beginRead() = Read(generation(), revision)
    fun beginWrite(flag: Flag, value: Boolean): Write {
        revision++
        return Write(generation(), flag, value)
    }

    fun fetch(ticket: Read): JSONObject? = held(ticket.generation)?.let(read)
    fun shouldApply(ticket: Read) = generation() == ticket.generation && revision == ticket.revision
    fun send(ticket: Write) { held(ticket.generation)?.let { write(it, ticket.flag.key, ticket.value) } }

    private fun held(expected: Long) = snapshot()?.takeIf { it.second == expected }?.first
}

@Composable
internal fun rememberPcSettingsWriter(store: Store, onKeepAwake: (Boolean) -> Unit, onVolumeOsd: (Boolean) -> Unit): (PcSettingsController.Flag, Boolean) -> Unit {
    val scope = rememberCoroutineScope()
    val controller = remember(store) { PcSettingsController({ store.pairingGeneration }, store::folderPickerRecord) }
    LaunchedEffect(controller) {
        val ticket = controller.beginRead()
        try {
            val cfg = withContext(Dispatchers.IO) { controller.fetch(ticket) } ?: return@LaunchedEffect
            if (!controller.shouldApply(ticket)) return@LaunchedEffect
            if (cfg.has("volumeOsd")) onVolumeOsd(cfg.getBoolean("volumeOsd"))
            if (cfg.has("keepAwake")) onKeepAwake(cfg.getBoolean("keepAwake"))
        } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }
    return { flag, value ->
        val ticket = controller.beginWrite(flag, value)
        scope.launch(Dispatchers.IO) {
            try { controller.send(ticket) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }
}
