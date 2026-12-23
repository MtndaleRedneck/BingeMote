package com.bingemote.stream

import android.app.Instrumentation
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Stock API 34 SystemUI, from the synthetic ordinary CI fixture only. */
internal object OrdinaryShadeNativeWitness {
    private const val MAX_BYTES = 128 * 1024
    private const val STACK = "NotificationStackScrollLayout:"
    private const val LOG = "BUFFER NotifLog:"
    private val dumpEnd = Regex("Dump took [0-9]+ms")
    private val rowState = Regex("visibility: ([0-9]+), alpha: [^,]+, translation: [^,]+, entry dismissable: (true|false), mOnUserInteractionCallback null: (true|false), removed: (true|false), expandAnimationRunning: (true|false), privateShowing: (true|false)")
    private val logEntry = Regex("([0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}) I NotifCollection: (.+)")
    private val syntheticKey = Regex("0\\|com\\.bingemote\\|4101\\|null\\|[0-9]{1,10}")

    enum class Row { VISIBLE_ENTRY_DISMISSIBLE, VISIBLE_ENTRY_NOT_DISMISSIBLE, HIDDEN_OR_REMOVED, NOT_LISTED_IN_COMPLETE_STACK, UNKNOWN }
    enum class Seen { SEEN, UNKNOWN }
    data class Evidence(val row: Row = Row.UNKNOWN, val localDismiss: Seen = Seen.UNKNOWN,
        val reason2Removed: Seen = Seen.UNKNOWN, val postedAfterRemoval: Seen = Seen.UNKNOWN)

    fun read(inst: Instrumentation, key: String?, dispatchedAt: Long, failedAt: Long): Evidence {
        if (Build.VERSION.SDK_INT != 34 || Build.HARDWARE != "ranchu" || Build.SUPPORTED_ABIS.firstOrNull() != "x86_64" ||
            key == null || !syntheticKey.matches(key)) return Evidence()
        return runCatching {
            // Neither the exact key nor any raw payload is an argument, log, or artifact.
            val pfd = inst.uiAutomation.executeShellCommand(
                "timeout 3s dumpsys activity service com.android.systemui/.SystemUIService NotificationStackScrollLayout NotifLog --tail 160"
            )
            val out = ByteArrayOutputStream()
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_BYTES) return Evidence()
                    out.write(buf, 0, n)
                }
            }
            parse(out.toString(Charsets.UTF_8.name()), key, dispatchedAt, failedAt)
        }.getOrDefault(Evidence())
    }

    internal fun parse(text: String, key: String, dispatchedAt: Long, failedAt: Long): Evidence {
        if (text.length > MAX_BYTES || !syntheticKey.matches(key) || dispatchedAt <= 0L ||
            failedAt <= dispatchedAt || failedAt - dispatchedAt > 20_000) return Evidence()
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val end = lines.lastIndex
        if (end < 2 || !dumpEnd.matches(lines[end])) return Evidence()
        val stack = lines.indices.filter { lines[it] == STACK }.singleOrNull()
        val log = lines.indices.filter { lines[it] == LOG }.singleOrNull()
        val row = if (stack != null && (log == null || log > stack)) {
            val block = lines.subList(stack + 1, log ?: end)
            val matches = block.indices.filter { block[it] == "Notification: $key" }
            val contents = block.indexOf("Contents:")
            val children = block.indexOfFirst { it.matches(Regex("Number of children: [0-9]+")) }
            val transientsAt = block.indexOfFirst { it.matches(Regex("Transient Views: [0-9]+")) }
            val noSwipeView = block.indexOf("Swiped view: null")
            // An unlisted key only describes this positively complete stack snapshot.
            // API 34 prints regular, nested and transient row keys before this tail.
            val at = matches.singleOrNull()
            if (at == null) {
                if (matches.isEmpty() && contents >= 0 && contents < children && children < transientsAt && transientsAt < noSwipeView)
                    Row.NOT_LISTED_IN_COMPLETE_STACK else Row.UNKNOWN
            } else {
                val state = block.drop(at + 1).take(3).takeWhile { !it.startsWith("Notification: ") }
                    .mapNotNull(rowState::matchEntire).singleOrNull()
                when {
                    state == null -> Row.UNKNOWN
                    state.groupValues[1] != "0" || state.groupValues[4] == "true" -> Row.HIDDEN_OR_REMOVED
                    state.groupValues[2] == "true" -> Row.VISIBLE_ENTRY_DISMISSIBLE
                    else -> Row.VISIBLE_ENTRY_NOT_DISMISSIBLE
                }
            }
        } else Row.UNKNOWN
        if (log == null || log >= end) return Evidence(row = row)
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
        val start = fmt.format(Date(dispatchedAt))
        val stop = fmt.format(Date(failedAt))
        if (start.take(5) != stop.take(5) || start >= stop) return Evidence(row = row)
        var local = Seen.UNKNOWN
        val removals = mutableListOf<String>()
        val posts = mutableListOf<String>()
        for (line in lines.subList(log + 1, end)) {
            val event = logEntry.matchEntire(line) ?: continue
            val time = event.groupValues[1]
            if (time <= start || time >= stop) continue
            when (event.groupValues[2]) {
                "DISMISSED $key" -> local = Seen.SEEN
                "REMOVED $key reason=2:REASON_CANCEL" -> removals.add(time)
                "POSTED $key" -> posts.add(time)
            }
        }
        return Evidence(row, local, if (removals.isNotEmpty()) Seen.SEEN else Seen.UNKNOWN,
            if (removals.singleOrNull()?.let { removed -> posts.any { it > removed } } == true) Seen.SEEN else Seen.UNKNOWN)
    }
}
