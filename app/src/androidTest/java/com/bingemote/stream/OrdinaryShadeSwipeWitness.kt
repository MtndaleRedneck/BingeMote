package com.bingemote.stream

import android.app.Instrumentation
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.uiautomator.UiDevice

/** Read-only evidence for the synthetic, unheld ordinary swipe. Never makes a test pass. */
internal object OrdinaryShadeSwipeWitness {
    private const val ROW_ID = "com.android.systemui:id/expandableNotificationRow"
    private val epochRow = Regex("^\\s*([0-9]{9,11})\\.([0-9]{6}) +[0-9]+ +[0-9]+ +I +notification_canceled *: \\[(.*)]$")
    private val cancelFields = Regex("^([^,\\[\\]]+),(-?[0-9]+)(?:,-?[0-9]+){5},[^,\\[\\]]*$")

    /** This observes the remaining row, not the SystemUI dispatch decision at finger-up. */
    fun dismissAction(inst: Instrumentation, pkg: String): Boolean? = runCatching {
        val root = inst.uiAutomation.rootInActiveWindow ?: return null
        val controls = root.findAccessibilityNodeInfosByViewId("$pkg:id/btn_play_pause")
            .filter { it.isVisibleToUser && it.contentDescription?.toString() == "Play" }
        var current: AccessibilityNodeInfo? = controls.singleOrNull()
        repeat(16) {
            val node = current ?: return null
            if (node.viewIdResourceName == ROW_ID && node.isVisibleToUser) {
                return node.actionList.any { action -> action.id == AccessibilityNodeInfo.ACTION_DISMISS }
            }
            current = node.parent
        }
        null
    }.getOrNull()

    enum class Reason2 { SEEN, UNKNOWN }

    fun userCancelSeen(device: UiDevice, key: String, dispatchedAt: Long, failedAt: Long): Reason2 = runCatching {
        // Exact key never enters the command line. Only the bounded event buffer is read,
        // without writing a raw artifact or printing a key, time, event, or exception.
        val result = device.executeShellCommand(
            "timeout 3s logcat -b events -t 1024 -v threadtime -v epoch -v usec -s notification_canceled:I"
        )
        parseReason2(result, key, dispatchedAt, failedAt)
    }.getOrDefault(Reason2.UNKNOWN)

    internal fun parseReason2(result: String, key: String, dispatchedAt: Long, failedAt: Long): Reason2 {
        if (dispatchedAt <= 0L || failedAt <= dispatchedAt || result.length > 200_000) return Reason2.UNKNOWN
        val hits = result.lineSequence().mapNotNull { row ->
            val m = epochRow.matchEntire(row) ?: return@mapNotNull null
            val micros = m.groupValues[1].toLong() * 1_000_000 + m.groupValues[2].toLong()
            // Wall-clock samples have millisecond resolution. Exclude both ambiguous edge milliseconds.
            if (micros / 1000 <= dispatchedAt || micros / 1000 >= failedAt) return@mapNotNull null
            val fields = cancelFields.matchEntire(m.groupValues[3]) ?: return@mapNotNull null
            if (fields.groupValues[1] != key) return@mapNotNull null
            fields.groupValues[2].toIntOrNull()
        }.take(2).toList()
        // No match is not proof of absence: the read can be unsupported, incomplete or truncated.
        return if (hits.singleOrNull() == 2) Reason2.SEEN else Reason2.UNKNOWN
    }
}
