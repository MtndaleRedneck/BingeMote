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
import org.junit.Test

/** Diagnostic-only. A completed comparison does not satisfy either legacy swipe gate. */
class ShadeSwipeCalibrationTest {
    @Test fun compareOrdinaryForegroundAndActualPausedRows() {
        val probe = ShadeSwipeCalibration()
        if (!probe.qualifyOrdinary()) return
        probe.foreground()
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
    // Two bounded, predeclared ordinary profiles; no retries of either profile.
    // Relative geometry is identical. The second probe changes cadence only.
    private enum class Plan(val code: String, val durationMs: Long, val moves: Int, val ordinaryId: Int) {
        STANDARD("p360", 360L, 14, 6410), SHORT("p180", 180L, 8, 6412);
        val stepMs get() = durationMs / (moves + 1)
    }

    private data class Input(
        val down: Long, val downReturn: Long, val up: Long, val upReturn: Long,
        val epochBefore: Long, val peakOverrunMs: Long, val moveTimes: List<Long>,
    ) {
        fun timingWithin(plan: Plan): Boolean {
            val offsets = listOf(0L) + moveTimes + (up - down)
            return moveTimes.size == plan.moves && (up - down) in plan.durationMs..(plan.durationMs + plan.stepMs) &&
                peakOverrunMs <= plan.stepMs && offsets.zipWithNext().all { (left, right) -> right - left >= plan.stepMs / 2 }
        }
    }

    private data class ArmResult(
        val timingWithinPlan: Boolean, val goneByWait: Boolean, val shownAfter: Boolean,
        val exactKeyActiveAfter: Boolean, val activeSlotCount: Int, val reasons: String,
    ) {
        // Require all independent observations on the ordinary notification.
        // Exactly one native user-clear reason 2, not app cancellation/teardown.
        val ordinaryQualified: Boolean get() =
            timingWithinPlan && goneByWait && !shownAfter && !exactKeyActiveAfter && activeSlotCount == 0 && reasons == "2"
    }

    private var qualifiedPlan: Plan? = null

    private fun emit(arm: String, state: String) = Log.i("ShadeCalibration", "run=$token arm=$arm $state")
    private fun activeSlot(id: Int, snapshot: Array<StatusBarNotification> = nm.activeNotifications): List<StatusBarNotification> =
        snapshot.filter { it.id == id && it.tag == null && it.packageName == ctx.packageName }

    fun qualifyOrdinary(): Boolean {
        val fixture = ShadeCalibrationForeground.Companion
        check(nm.activeNotifications.isEmpty()) { "Calibration requires a clean synthetic notification fixture" }
        for (plan in Plan.entries) {
            // Different IDs keep delayed cleanup of one trial out of the next
            // trial's exact-key reason window. No comparator may start here.
            val result = try {
                nm.notify(plan.ordinaryId, fixture.notification(nm, ctx, fixture.STOCK_TITLE))
                val stock = stockSelector(fixture.STOCK_TITLE)
                runArm("ordinary", plan, plan.ordinaryId, stock, false) { row -> stockY(row, fixture.STOCK_TITLE) }
            } finally {
                nm.cancel(plan.ordinaryId)
                device.pressBack()
                waitInactive(plan.ordinaryId)
            }
            if (result.ordinaryQualified) {
                qualifiedPlan = plan
                emit("ordinary", "plan=${plan.code} phase=gate verdict=qualified")
                return true
            }
        }
        emit("ordinary", "plan=none phase=gate verdict=not-qualified")
        return false
    }

    fun foreground() {
        val plan = checkNotNull(qualifiedPlan)
        val fixture = ShadeCalibrationForeground.Companion
        val foreground = Intent(ctx, ShadeCalibrationForeground::class.java).setAction(fixture.ACTION)
        try {
            checkNotNull(ctx.startForegroundService(foreground))
            val fgs = stockSelector(fixture.FGS_TITLE)
            runArm("foreground", plan, fixture.FGS_ID, fgs, true) { row -> stockY(row, fixture.FGS_TITLE) }
        } finally {
            ctx.stopService(foreground)
            device.pressBack()
            // Report observations before removal by test cleanup, never after it.
            waitInactive(fixture.FGS_ID)
        }
    }

    private fun waitInactive(id: Int) {
        val deadline = SystemClock.uptimeMillis() + 4000
        while (activeSlot(id).isNotEmpty() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(40)
        check(activeSlot(id).isEmpty()) { "Synthetic comparator cleanup did not complete" }
    }

    private fun stockSelector(title: String): BySelector = By.res("com.android.systemui", "expandableNotificationRow")
        .hasDescendant(By.text(title))

    private fun stockY(row: UiObject2, title: String): Int = checkNotNull(row.findObject(By.text(title))).visibleCenter.y

    fun actualPaused(id: Int, postAppState: () -> String) {
        try {
            val selector = ShadeFixture.rowSelector("Play", ctx.packageName)
            runArm("paused", checkNotNull(qualifiedPlan), id, selector, true, postAppState) { row ->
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
        arm: String, plan: Plan, id: Int, selector: BySelector, expectedFgs: Boolean,
        postAppState: () -> String = { "appState=n/a" }, selectY: (UiObject2) -> Int,
    ): ArmResult {
        check(device.openNotification()) { "The actual shade did not open" }
        check(device.wait(Until.hasObject(selector), 4250)) { "No unique calibration row was shown" }
        val row = device.findObjects(selector).single()
        val bounds = row.visibleBounds
        val y = selectY(row)
        val stroke = Stroke(bounds, strokeX(bounds), bounds.right - 3, y)
        check(bounds.left == 48 && bounds.right == 1032 && y in (bounds.top + 12)..(bounds.bottom - 12)) {
            "Calibrated stroke requires the expected full-width CI notification body"
        }
        val before = activeSlot(id).single()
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
        // No dumps, window inspection, shell actions or event-log reads between
        // DOWN and UP. Those observations cannot perturb the input cadence.
        val input = inject(stroke, plan)
        val afterDeadline = input.up + 2500L
        val gone = device.wait(Until.gone(selector), 2500L)
        SystemClock.sleep((afterDeadline - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        val after = nm.activeNotifications
        val exactKeyActive = after.any { it.key == key }
        val sameSlot = activeSlot(id, after)
        val sameKeyRecord = sameSlot.singleOrNull { it.key == key }
        val stillShown = device.hasObject(selector)
        val epochAfter = System.currentTimeMillis()
        val rowAfter = runCatching { rowPolicy(key) }.getOrDefault("unavailable")
        val reasons = reasons(key, input.epochBefore, epochAfter)
        val timing = input.timingWithin(plan)
        emit(arm, "plan=${plan.code} phase=stroke flags=${before.notification.flags} clearable=${before.isClearable} " +
            "bounds=${bounds.left},${bounds.top},${bounds.right},${bounds.bottom} path=${stroke.downX},${stroke.y},${stroke.upX} " +
            "downUptimeMs=${input.down} upUptimeMs=${input.up} downCallMs=${input.downReturn - input.down} " +
            "upCallMs=${input.upReturn - input.up} queuedMoves=${input.moveTimes.size} " +
            "moveOffsetsMs=${input.moveTimes.joinToString(",")} peakOverrunMs=${input.peakOverrunMs} " +
            "timingWithinPlan=$timing rowBefore=$rowBefore")
        emit(arm, "plan=${plan.code} phase=result timingWithinPlan=$timing rowGoneByWait=$gone " +
            "selectedRowVisibleAfter=$stillShown exactKeyActiveAfter=$exactKeyActive activeSlotCount=${sameSlot.size} " +
            "sameDeleteAfter=${sameKeyRecord != null && before.notification.deleteIntent != null && sameKeyRecord.notification.deleteIntent == before.notification.deleteIntent} " +
            "reasons=$reasons rowAfter=$rowAfter ${postAppState()}")
        return ArmResult(timing, gone, stillShown, exactKeyActive, sameSlot.size, reasons)
    }

    private fun inject(stroke: Stroke, plan: Plan): Input {
        val automation = inst.uiAutomation
        var down = SystemClock.uptimeMillis()
        var peak = 0L
        val moves = ArrayList<Long>()
        val epochBefore = System.currentTimeMillis()
        fun send(action: Int, x: Int, at: Long, sync: Boolean): Pair<Long, Long> {
            SystemClock.sleep((at - SystemClock.uptimeMillis()).coerceAtLeast(0L))
            val t = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) down = t else peak = maxOf(peak, t - at)
            val event = MotionEvent.obtain(down, t, action, x.toFloat(), stroke.y.toFloat(), 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(automation.injectInputEvent(event, sync)) { "Input injection call failed for action $action" }
                return t to SystemClock.uptimeMillis()
            } finally {
                event.recycle()
            }
        }
        var attemptedDown = false
        var lastX = stroke.downX
        try {
            attemptedDown = true
            val (_, downReturn) = send(MotionEvent.ACTION_DOWN, stroke.downX, down, sync = true)
            for (index in 1..plan.moves) {
                lastX = stroke.downX + (stroke.upX - stroke.downX) * index / (plan.moves + 1)
                // Async MOVE submit means queued by input system, not per-view
                // delivery acknowledgement. Native removal supplies the control.
                val (eventTime, _) = send(MotionEvent.ACTION_MOVE, lastX, down + plan.stepMs * index, sync = false)
                moves += eventTime - down
            }
            val (up, upReturn) = send(MotionEvent.ACTION_UP, stroke.upX, down + plan.durationMs, sync = true)
            attemptedDown = false
            return Input(down, downReturn, up, upReturn, epochBefore, peak, moves)
        } finally {
            if (attemptedDown) runCatching { send(MotionEvent.ACTION_CANCEL, lastX, SystemClock.uptimeMillis(), sync = true) }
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
