package com.bingemote

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Test

/** Diagnostic-only. A completed comparison does not satisfy either legacy swipe gate. */
class ShadeSwipeCalibrationTest {
    @Test fun compareOrdinaryForegroundAndActualPausedRows() {
        val probe = ShadeSwipeCalibration()
        probe.comparators()
        com.bingemote.stream.HostedShadeWriterLifecycleTest().calibrateActualPausedSwipe(probe::actualPaused)
    }
}

internal class ShadeSwipeCalibration {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private val nm = ctx.getSystemService(NotificationManager::class.java)
    private val token = checkNotNull(InstrumentationRegistry.getArguments().getString("shade_calibration_run"))

    init {
        check(token.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")))
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        check(device.displayWidth == 1080 && device.displayHeight == 2310)
        device.executeShellCommand("wm dismiss-keyguard")
        device.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
    }

    private data class Stroke(val bounds: Rect, val downX: Int, val upX: Int, val y: Int)
    private data class Sample(val start: Long, val finish: Long, val value: String) {
        // Millisecond resolution cannot order equal timestamps. Require an
        // entire read envelope strictly after the completed first MOVE call
        // and strictly before the timestamp of the injected UP.
        fun within(firstMoveAck: Long, up: Long) = start > firstMoveAck && finish < up
    }
    private data class Input(
        val down: Long, val up: Long, val firstMoveAck: Long, val peakOverrunMs: Long, val moveTimes: List<Long>,
    )

    private fun emit(arm: String, state: String) = Log.i("ShadeCalibration", "run=$token arm=$arm $state")
    private fun active(id: Int): StatusBarNotification? = nm.activeNotifications.singleOrNull {
        it.id == id && it.tag == null && it.packageName == ctx.packageName
    }

    fun comparators() {
        val fixture = ShadeCalibrationForeground.Companion
        val foreground = Intent(ctx, ShadeCalibrationForeground::class.java).setAction(fixture.ACTION)
        check(nm.activeNotifications.isEmpty()) { "Calibration requires a clean synthetic notification fixture" }
        try {
            nm.notify(fixture.STOCK_ID, fixture.notification(nm, ctx, fixture.STOCK_TITLE))
            val stock = stockSelector(fixture.STOCK_TITLE)
            runArm("ordinary", fixture.STOCK_ID, stock, false) { row -> stockY(row, fixture.STOCK_TITLE) }
        } finally {
            nm.cancel(fixture.STOCK_ID)
            device.pressBack()
        }
        waitInactive(fixture.STOCK_ID)
        try {
            checkNotNull(ctx.startForegroundService(foreground))
            val fgs = stockSelector(fixture.FGS_TITLE)
            runArm("foreground", fixture.FGS_ID, fgs, true) { row -> stockY(row, fixture.FGS_TITLE) }
        } finally {
            ctx.stopService(foreground)
            device.pressBack()
            // Report observations before removal by test cleanup, never after it.
            waitInactive(fixture.FGS_ID)
        }
    }

    private fun waitInactive(id: Int) {
        val deadline = SystemClock.uptimeMillis() + 4000
        while (active(id) != null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(40)
        check(active(id) == null) { "Synthetic comparator cleanup did not complete" }
    }

    private fun stockSelector(title: String): BySelector = By.res("com.android.systemui", "expandableNotificationRow")
        .hasDescendant(By.text(title))

    private fun stockY(row: UiObject2, title: String): Int = checkNotNull(row.findObject(By.text(title))).visibleCenter.y

    fun actualPaused(id: Int, postAppState: () -> String) {
        try {
            val selector = ShadeFixture.rowSelector("Play", ctx.packageName)
            runArm("paused", id, selector, true, postAppState) { row ->
                val body = ShadeFixture.bodyPoint(row)
                val left = checkNotNull(row.findObject(By.descStartsWith("Back "))).visibleBounds.left
                check(strokeX(row.visibleBounds) in (row.visibleBounds.left + 3)..(left - 3)) {
                    "No equivalent calibrated stroke from verified body padding"
                }
                body.y
            }
        } finally {
            device.pressBack()
        }
    }

    private fun strokeX(bounds: Rect): Int = bounds.left + (bounds.width() * 85) / 1000

    private fun runArm(
        arm: String, id: Int, selector: BySelector, expectedFgs: Boolean,
        postAppState: () -> String = { "appState=n/a" }, selectY: (UiObject2) -> Int,
    ) {
        check(device.openNotification()) { "The actual shade did not open" }
        check(device.wait(Until.hasObject(selector), 4250)) { "No unique calibration row was shown" }
        val row = device.findObjects(selector).single()
        val bounds = row.visibleBounds
        val y = selectY(row)
        val stroke = Stroke(bounds, strokeX(bounds), bounds.right - 3, y)
        check(bounds.left == 48 && bounds.right == 1032 && y in (bounds.top + 12)..(bounds.bottom - 12)) {
            "Calibrated stroke requires the expected full-width CI notification body"
        }
        val before = checkNotNull(active(id))
        val key = before.key
        check(key.matches(Regex("[0-9]+[|]" + Regex.escape(ctx.packageName) + "[|]$id[|]null[|][0-9]+")))
        val mask = Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
        val expectedFlags = if (expectedFgs) Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_NO_CLEAR else 0
        check(before.notification.flags and mask == expectedFlags && before.isClearable != expectedFgs) {
            "The exact row did not have the expected ongoing/foreground/no-clear properties"
        }
        // Flags and trajectories make this a controlled comparison, not a
        // proof of what isolates a cause: the actual row uses custom views and
        // the app's real channel, unlike the stock-style comparator pair.
        val rowBefore = runCatching { rowPolicy(key) }.getOrDefault("unavailable")
        val downsAfter = SystemClock.uptimeMillis() + 100
        // Read-only on dedicated threads. Record call envelopes; a late return
        // cannot be accepted as a captured pre-UP row or touch state.
        val midRow = sampleAt(downsAfter + 120) { rowPolicy(key) }
        val midInput = sampleAt(downsAfter + 120) { touchedWindow() }
        val epochBefore = System.currentTimeMillis()
        val input = inject(stroke, downsAfter)
        val afterDeadline = input.up + 2500L
        val gone = device.wait(Until.gone(selector), 2500L)
        SystemClock.sleep((afterDeadline - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        val epochAfter = System.currentTimeMillis()
        val after = active(id)
        val stillShown = device.hasObject(selector)
        val rowAfter = runCatching { rowPolicy(key) }.getOrDefault("unavailable")
        val captured = midRow.get(3, TimeUnit.SECONDS)
        val dispatch = midInput.get(3, TimeUnit.SECONDS)
        val reasons = reasons(key, epochBefore, epochAfter)
        emit(arm, "phase=stroke flags=${before.notification.flags} clearable=${before.isClearable} " +
            "bounds=${bounds.left},${bounds.top},${bounds.right},${bounds.bottom} path=${stroke.downX},${stroke.y},${stroke.upX} " +
            "downUptimeMs=${input.down} firstMoveAckUptimeMs=${input.firstMoveAck} upUptimeMs=${input.up} ackMoves=${input.moveTimes.size} ackDown=true ackUp=true " +
            "moveOffsetsMs=${input.moveTimes.joinToString(",")} peakOverrunMs=${input.peakOverrunMs} " +
            "timingWithinPlan=${input.peakOverrunMs <= 24L} " +
            "rowBefore=$rowBefore rowMid=${captured.value} rowMidStartMs=${captured.start} rowMidEndMs=${captured.finish} " +
            "rowMidWithinMove=${captured.within(input.firstMoveAck, input.up)} inputMid=${dispatch.value} " +
            "inputMidStartMs=${dispatch.start} inputMidEndMs=${dispatch.finish} inputMidWithinMove=${dispatch.within(input.firstMoveAck, input.up)}")
        emit(arm, "phase=result rowGoneByWait=$gone selectedRowVisibleAfter=$stillShown activeAfter=${after != null} sameKeyAfter=${after?.key == key} " +
            "sameDeleteAfter=${after != null && before.notification.deleteIntent != null && after.notification.deleteIntent == before.notification.deleteIntent} " +
            "reasons=$reasons rowAfter=$rowAfter ${postAppState()}")
    }

    private fun sampleAt(whenMs: Long, value: () -> String): FutureTask<Sample> = FutureTask {
        SystemClock.sleep((whenMs - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        val start = SystemClock.uptimeMillis()
        val result = runCatching(value).getOrDefault("unavailable")
        Sample(start, SystemClock.uptimeMillis(), result)
    }.also { Thread(it, "shade-calibration-sample").apply { isDaemon = true }.start() }

    private fun inject(stroke: Stroke, planDown: Long): Input {
        val automation = inst.uiAutomation
        SystemClock.sleep((planDown - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        var down = SystemClock.uptimeMillis()
        var peak = 0L
        val moves = ArrayList<Long>()
        var firstMoveAck = 0L
        fun send(action: Int, x: Int, at: Long): Long {
            SystemClock.sleep((at - SystemClock.uptimeMillis()).coerceAtLeast(0L))
            val t = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) down = t
            peak = maxOf(peak, t - at)
            val event = MotionEvent.obtain(down, t, action, x.toFloat(), stroke.y.toFloat(), 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(automation.injectInputEvent(event, true)) { "Input dispatcher did not acknowledge action $action" }
            } finally {
                event.recycle()
            }
            return t
        }
        var attemptedDown = false
        var lastX = stroke.downX
        try {
            attemptedDown = true
            send(MotionEvent.ACTION_DOWN, stroke.downX, down)
            for (index in 1..14) {
                lastX = stroke.downX + (stroke.upX - stroke.downX) * index / 15
                val eventTime = send(MotionEvent.ACTION_MOVE, lastX, down + 24L * index)
                if (index == 1) firstMoveAck = SystemClock.uptimeMillis()
                moves += eventTime - down
            }
            val up = send(MotionEvent.ACTION_UP, stroke.upX, down + 360L)
            attemptedDown = false
            return Input(down, up, firstMoveAck, peak, moves)
        } finally {
            if (attemptedDown) runCatching { send(MotionEvent.ACTION_CANCEL, lastX, SystemClock.uptimeMillis()) }
        }
    }

    private fun shell(command: String): String = inst.uiAutomation.executeShellCommand(command).let {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().use { stream -> stream.readText() }
    }

    private fun rowPolicy(key: String): String {
        val dump = shell("dumpsys -t 2 activity service com.android.systemui/.SystemUIService NotificationStackScrollLayout")
        val lines = dump.lineSequence().map(String::trim).toList()
        if (lines.none { it.contains("NotificationStackScrollLayout") }) return "unavailable"
        val anchors = lines.indices.filter { lines[it] == "Notification: $key" }
        if (anchors.isEmpty()) return "not-observed"
        // Android 14 can dump the active swiped view and the same stack child.
        // Only collapse duplicated exact-key samples when every parsed field
        // agrees; divergent or partial samples cannot establish translation.
        if (anchors.size > 2) return "ambiguous"
        val values = anchors.map { anchor ->
            val line = lines.drop(anchor + 1).asSequence().take(4)
                .takeWhile { !it.startsWith("Notification: ") }
                .firstOrNull { it.startsWith("visibility: ") && ", entry dismissable: " in it }
                ?: return "unavailable"
            val dismissable = Regex(", entry dismissable: (true|false)(?:,|$)").find(line)?.groupValues?.get(1)
                ?: return "unavailable"
            val removed = Regex(", removed: (true|false)(?:,|$)").find(line)?.groupValues?.get(1)
                ?: return "unavailable"
            val translation = Regex(", translation: (-?[0-9]{1,5}(?:\\.[0-9]{1,6})?)(?:,|$)").find(line)?.groupValues?.get(1)
                ?: return "unavailable"
            "$dismissable,$removed,$translation"
        }.distinct()
        return values.singleOrNull()?.let { "$it,${anchors.size}" } ?: "ambiguous"
    }

    private fun touchedWindow(): String {
        val dump = shell("dumpsys -t 2 input")
        if (!dump.contains("Input Dispatcher State:")) return "unavailable"
        val touchState = dump.lineSequence().dropWhile { it.trim() != "TouchStatesByDisplay:" }
            .drop(1).takeWhile { it.startsWith("    ") }.take(28).map(String::trim).toList()
        val display0 = touchState.indexOfFirst { it.startsWith("0 : deviceId=") }
        if (display0 < 0) return "not-observed"
        val block = touchState.drop(display0 + 1).takeWhile { !it.contains(" : deviceId=") }
        // This is an in-flight InputDispatcher touch target, not a log of each
        // view callback. Only return typed evidence, never windows or raw dumps.
        return if (block.any { "name='NotificationShade', pointerIds=" in it && "targetFlags=" in it }) "notification-shade" else "not-observed"
    }

    private fun reasons(key: String, first: Long, last: Long): String {
        val mark = Regex("notification_canceled\\s*:\\s*\\[" + Regex.escape(key) + ",([0-9]+),")
        return runCatching {
            shell("logcat -b events -d -v epoch -s notification_canceled:I").lineSequence().mapNotNull { line ->
                val epoch = line.trimStart().substringBefore(' ').toDoubleOrNull() ?: return@mapNotNull null
                if (epoch * 1000.0 !in first.toDouble()..last.toDouble()) return@mapNotNull null
                mark.find(line)?.groupValues?.get(1)
            }.take(8).joinToString(",").ifEmpty { "not-observed" }
        }.getOrDefault("unavailable")
    }
}
