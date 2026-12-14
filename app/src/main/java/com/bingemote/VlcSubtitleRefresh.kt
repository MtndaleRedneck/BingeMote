package com.bingemote

import java.io.IOException
import kotlinx.coroutines.CancellationException

internal data class VlcSubtitleRefresh(val folder: HelperClient.SubtitleFolder?, val error: String?)

internal fun readVlcSubtitleFolder(record: PairedCredential?): VlcSubtitleRefresh {
    if (record == null) return VlcSubtitleRefresh(null, null)
    val unavailable = "Can't check subtitle files right now."
    return try {
        val folder = HelperClient.subtitleFiles(record.host, record.port, record.token, expectedRecord = record)
        VlcSubtitleRefresh(folder, when {
            folder.unavailable -> unavailable
            folder.truncated -> "This folder is large. Only some subtitle files are shown."
            else -> null
        })
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        VlcSubtitleRefresh(null, when (e) {
            is HelperClient.MissingRoute, is HelperClient.BadToken, is HelperClient.NotPairedSecurely, is IOException -> null
            else -> unavailable
        })
    }
}

internal data class SubtitleWarningSummary(val unknown: Boolean, val media: Set<String>,
    val folderMedia: String?, val message: String?)

internal fun subtitleWarningSummary(current: String?, records: List<SubtitleJournal.Entry>,
    degraded: Boolean): SubtitleWarningSummary {
    val relevant = records.filter { current.isNullOrEmpty() || it.media.isEmpty() || it.media == current || it.phase == "pending" }
    val message = when {
        degraded -> "Subtitle safety history couldn't be read. New file loads are paused because their previous outcome cannot be established. Existing controls remain best-effort."
        relevant.isNotEmpty() -> "Couldn't confirm the previous subtitle change. Existing controls are still available."
        else -> null
    }
    return SubtitleWarningSummary(degraded || relevant.isNotEmpty(), relevant.map { it.media }.toSet(),
        relevant.firstOrNull { it.media == current }?.media ?: relevant.firstOrNull()?.media, message)
}

/** Main-thread ownership: an old operation may not clear a newer refresh after a source change. */
internal class VlcSubtitleFlight {
    private var active: Any? = null
    fun begin(): Any? = if (active == null) Any().also { active = it } else null
    fun owns(flight: Any): Boolean = active === flight
    fun invalidate() { active = null }
    fun finish(flight: Any): Boolean {
        if (!owns(flight)) return false
        invalidate()
        return true
    }
}

/** A displayed item must retain its origin. Off and the debug preview use the live capture. */
internal fun subtitleTapGeneration(origin: Long?, current: Long): Long? = when (origin) {
    -1L, current -> current
    else -> null
}

/** Same durable warning key as before, computed from the record held for the operation. */
internal fun subtitleWarningKeyFor(token: String): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest(("subtitle-v1:$token").toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
