package com.bingemote.stream

import android.app.Instrumentation
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.uiautomator.UiDevice

/** Exercises the actual SystemUI-to-notification-service user dismissal, not the swipe gesture. */
internal object StockShadeUserDismissal {
    private const val ROW_ID = "com.android.systemui:id/expandableNotificationRow"
    private val event = Regex("^\\s*([0-9]{9,11})\\.([0-9]{6}) +[0-9]+ +[0-9]+ +I +notification_canceled *: \\[(.*)]$")
    private val fields = Regex("^([^,\\[\\]]+),(-?[0-9]+)(?:,-?[0-9]+){5},[^,\\[\\]]*$")

    fun isQualifiedHostedFixture(pkg: String): Boolean = pkg == "com.bingemote" &&
        Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
        Build.SUPPORTED_ABIS.firstOrNull() == "x86_64"

    fun dismissExactPausedRow(inst: Instrumentation, pkg: String, stillExact: () -> Boolean): Long {
        check(isQualifiedHostedFixture(pkg))
        val automation = inst.uiAutomation
        StockPhaseWitness.mark(StockPhaseWitness.Phase.SELECT_LEASE)
        check(stillExact()) { "The selected notification lease changed before the SystemUI lookup" }
        StockPhaseWitness.mark(StockPhaseWitness.Phase.FIND_ROW)
        val roots = linkedSetOf<AccessibilityNodeInfo>()
        automation.rootInActiveWindow?.let { roots.add(it) }
        val windows = automation.windowsOnAllDisplays
        for (index in 0 until windows.size()) {
            windows.valueAt(index).forEach { it.root?.let(roots::add) }
        }
        val controlId = "$pkg:id/btn_play_pause"
        val rows = roots.filter { it.packageName?.toString() == "com.android.systemui" }
            .flatMap { root -> pausedControls(root, controlId).mapNotNull(::notificationRow) }
            .distinct()
        val row = checkNotNull(rows.singleOrNull()) { "No unique visible SystemUI Paused row" }
        StockPhaseWitness.mark(StockPhaseWitness.Phase.REFRESH_ROW)
        check(row.refresh() && row.isVisibleToUser && row.viewIdResourceName == ROW_ID &&
            pausedControls(row, controlId).size == 1) {
            "The exact visible SystemUI row changed before dismissal"
        }
        StockPhaseWitness.mark(StockPhaseWitness.Phase.CHECK_DISMISS_ACTION)
        check(row.actionList.any { it.id == AccessibilityNodeInfo.ACTION_DISMISS }) {
            "The exact visible Paused row does not advertise SystemUI dismissal"
        }
        check(stillExact()) { "The selected notification lease changed before SystemUI dismissal" }
        StockPhaseWitness.mark(StockPhaseWitness.Phase.CHECK_ACTIVE_WINDOW)
        val active = automation.rootInActiveWindow
        check(active != null && active.refresh() && active.windowId == row.windowId &&
            active.packageName?.toString() == "com.android.systemui") {
            "The exact row is not in the refreshed active SystemUI window"
        }
        StockPhaseWitness.mark(StockPhaseWitness.Phase.DISPATCH)
        val requestedAt = System.currentTimeMillis()
        check(row.performAction(AccessibilityNodeInfo.ACTION_DISMISS)) { "SystemUI rejected row dismissal" }
        return requestedAt
    }

    private fun pausedControls(root: AccessibilityNodeInfo, controlId: String): List<AccessibilityNodeInfo> {
        // Foreign RemoteViews ID lookup against a SystemUI root can miss results.
        // Compare the node's own reported ID using a complete bounded traversal.
        val todo = ArrayDeque<AccessibilityNodeInfo>()
        val matches = mutableListOf<AccessibilityNodeInfo>()
        todo.addLast(root)
        var inspected = 0
        while (todo.isNotEmpty()) {
            check(++inspected <= 4096) { "Stock SystemUI node traversal exceeded its bound" }
            val node = todo.removeFirst()
            if (!node.isVisibleToUser) continue
            if (node.viewIdResourceName == controlId && node.contentDescription?.toString() == "Play") {
                matches.add(node)
            }
            repeat(node.childCount) { index -> node.getChild(index)?.let(todo::addLast) }
        }
        return matches
    }

    private fun notificationRow(control: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = control
        repeat(16) {
            val node = current ?: return null
            if (node.windowId != control.windowId) return null
            if (node.viewIdResourceName == ROW_ID && node.isVisibleToUser) return node
            current = node.parent
        }
        return null
    }

    fun sawExactUserRemoval(device: UiDevice, key: String, requestedAt: Long, observedBy: Long): Boolean {
        val result = device.executeShellCommand(
            "timeout 3s logcat -b events -t 1024 -v threadtime -v epoch -v usec -s notification_canceled:I"
        )
        return sawExactUserRemoval(result, key, requestedAt, observedBy)
    }

    internal fun sawExactUserRemoval(result: String, key: String, requestedAt: Long, observedBy: Long): Boolean {
        if (requestedAt <= 0L || observedBy <= requestedAt || result.length > 200_000) return false
        val reasons = result.lineSequence().mapNotNull { line ->
            val match = event.matchEntire(line) ?: return@mapNotNull null
            val time = match.groupValues[1].toLong() * 1_000 + match.groupValues[2].toLong() / 1_000
            if (time <= requestedAt || time >= observedBy) return@mapNotNull null
            val values = fields.matchEntire(match.groupValues[3]) ?: return@mapNotNull null
            if (values.groupValues[1] == key) values.groupValues[2].toIntOrNull() else null
        }.take(2).toList()
        return reasons.singleOrNull() == 2 // NotificationListenerService.REASON_CANCEL
    }
}
