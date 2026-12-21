package com.bingemote

import android.app.NotificationManager
import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Assert.assertTrue

/** Device fixture: anchor physical gestures to the actual SystemUI row. */
internal object ShadeFixture {
    fun rowSelector(glyph: String, packageName: String? = null): androidx.test.uiautomator.BySelector {
        // SystemUI hosts the RemoteViews node; its resource ID still names the app.
        val control = if (packageName == null) By.desc(glyph)
            else By.res(packageName, "btn_play_pause").desc(glyph)
        return By.res("com.android.systemui", "expandableNotificationRow").hasDescendant(control)
    }

    fun row(device: UiDevice, glyph: String, timeout: Long = 2500L, packageName: String? = null): UiObject2 {
        return device.wait(Until.findObject(rowSelector(glyph, packageName)), timeout)
            ?: error("No actual notification row with $glyph")
    }

    private fun header(row: UiObject2): UiObject2 = row.findObject(By.res("android", "app_name_text"))
        ?: error("Notification app-name header not found in the actual row")

    fun bodyPoint(row: UiObject2): Point {
        val rowBounds = row.visibleBounds
        val leftAction = checkNotNull(row.findObject(By.descStartsWith("Back "))) {
            "The first visible action is required to locate actual body padding"
        }.visibleBounds
        val x = (rowBounds.left + leftAction.left) / 2
        val y = leftAction.centerY()
        // Same vertical band as the controls, but strictly outside their hit
        // rectangles and below Android's header/expand touch area.
        check(x > rowBounds.left + 2 && x < leftAction.left - 2 &&
            y > header(row).visibleBounds.bottom && y < rowBounds.bottom) {
            "No safe body padding: row=$rowBounds firstAction=$leftAction"
        }
        return Point(x, y)
    }

    fun swipeAcrossBody(device: UiDevice, glyph: String, packageName: String) =
        swipeAcrossBody(device, row(device, glyph, packageName = packageName))

    fun swipeAcrossBody(device: UiDevice, row: UiObject2, observe: ((Rect, Int, Int, Int) -> Unit)? = null) {
        val bounds = row.visibleBounds
        val start = bodyPoint(row)
        val endX = bounds.right - 3
        check(start.x >= device.displayWidth / 12 && endX < device.displayWidth &&
            endX - start.x >= bounds.width() * 3 / 4) {
            "No safe full-row swipe from $start to $endX in $bounds"
        }
        // Start in the same blank body space that is physically tappable. The
        // old start was inside the expand target on Playing, or Forward on Paused.
        observe?.invoke(bounds, start.x, endX, start.y)
        assertTrue("horizontal drag issued across the actual notification body",
            device.swipe(start.x, start.y, endX, start.y, 15))
    }

    /** API-34 emulator evidence only, before the surrounding test cleanup. Same swipe and verdict. */
    fun pausedClearWithEvidence(
        device: UiDevice, context: Context, stage: String, id: Int, timeout: Long, selected: UiObject2? = null,
    ): Boolean {
        val glyph = "Play"
        val run = InstrumentationRegistry.getArguments().getString("paused_shade_proof_run")
        if (Build.VERSION.SDK_INT != 34 || Build.HARDWARE != "ranchu" || run == null || !run.matches(Regex("[0-9a-f-]{36}"))) {
            if (selected == null) swipeAcrossBody(device, glyph, context.packageName) else swipeAcrossBody(device, selected)
            return device.wait(Until.gone(rowSelector(glyph, context.packageName)), timeout)
        }
        val target = selected ?: row(device, glyph, packageName = context.packageName)
        val selector = rowSelector(glyph, context.packageName)
        fun current() = runCatching {
            context.getSystemService(NotificationManager::class.java)?.activeNotifications?.singleOrNull {
                it.id == id && it.tag == null && it.packageName == context.packageName
            }
        }.getOrNull()
        var before: android.service.notification.StatusBarNotification? = null
        var key: String? = null
        var start = 0L
        swipeAcrossBody(device, target) { bounds, from, to, pathY ->
            before = current()
            // The selected node matched the app's synthetic Pause controls. The
            // key independently identifies this fixture's notification record.
            key = before?.key?.takeIf { it.matches(Regex("[0-9]+[|]" + Regex.escape(context.packageName) + "[|]$id[|]null[|][0-9]+")) }
            Log.i("PausedShadeProof", "run=$run stage=$stage phase=before fixtureId=$id keyMatched=${key != null} flags=${before?.notification?.flags} " +
                "ongoing=${before?.isOngoing} clearable=${before?.isClearable} selected=true bounds=$bounds swipe=$from,$pathY->$to,$pathY")
            start = System.currentTimeMillis()
        }
        val immediate = current()
        val gone = device.wait(Until.gone(selector), timeout)
        val finish = System.currentTimeMillis()
        val after = current()
        val exactKey = key
        val beforeFrame = before?.notification?.deleteIntent
        fun sameLease(candidate: android.service.notification.StatusBarNotification?): String =
            if (exactKey == null || beforeFrame == null || candidate == null) "unverified"
            else (candidate.key == exactKey && candidate.notification.deleteIntent == beforeFrame).toString()
        val events = runCatching {
            device.executeShellCommand("logcat -b events -d -v epoch -s notification_canceled:I jank_cuj_events_begin_request:I jank_cuj_events_end_request:I jank_cuj_events_cancel_request:I")
                .lineSequence().filter { line ->
                    val epochSec = line.trimStart().substringBefore(' ').toDoubleOrNull() ?: return@filter false
                    epochSec * 1000.0 in start.toDouble()..finish.toDouble()
                }.toList()
        }.getOrNull()
        val eventReasons = if (exactKey == null) "unverified-key" else if (events == null) "unavailable" else {
            val mark = Regex("notification_canceled\\s*:\\s*\\[" + Regex.escape(exactKey) + ",([0-9]+),")
            events.asSequence().mapNotNull { mark.find(it)?.groupValues?.get(1) }
                .take(8).joinToString(",").ifEmpty { "not-observed" }
        }
        // Android 14 labels CUJ 4 as a notification-shade row swipe. It is a
        // framework-wide interaction signal, not a decision about this key.
        val cujEvents = events?.let { lines ->
            val marker = Regex("jank_cuj_events_(begin|end|cancel)_request\\s*:\\s*\\[4,[0-9]+,[0-9]+,([0-9]+)(?:,|\\])")
            lines.asSequence().mapNotNull { line ->
                val match = marker.find(line) ?: return@mapNotNull null
                val uptimeNs = match.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                match.groupValues[1] to uptimeNs
            }.toList()
        }
        val swipeCuj = cujEvents?.take(8)?.joinToString(",") { it.first }?.ifEmpty { "not-observed" } ?: "unavailable"
        // The window uses log-write time, not the payload request time; async
        // logging can move requests across its edges. No PID or session is
        // paired. Report observed record spacing only, not verified duration,
        // input timing, notification-key attribution, or causality.
        val cujObservedSpanMs = if (cujEvents?.size == 2 && cujEvents[0].first == "begin" && cujEvents[1].first != "begin") {
            (cujEvents[1].second - cujEvents[0].second).takeIf { it in 0L..60_000_000_000L }
                ?.let { (it / 1_000_000L).toString() } ?: "unverified"
        } else "unverified"
        // Query only a failed case, after the original verdict and before cleanup.
        // Match the exact synthetic row in memory; never record its raw dump or key.
        val rowPolicy = if (!gone && exactKey != null) runCatching { retainedRowPolicy(device, exactKey) }
            .getOrDefault("unavailable") else "not-sampled"
        Log.i("PausedShadeProof", "run=$run stage=$stage phase=result recordObservedImmediately=${immediate != null} sameLeaseImmediately=${sameLease(immediate)} seenAfterWait=${!gone} " +
            "recordObservedAfterWait=${after != null} sameLeaseAfterWait=${sameLease(after)} " +
            "afterFlags=${after?.notification?.flags} reasons=$eventReasons swipeCuj=$swipeCuj swipeCujCount=${cujEvents?.size} cujObservedSpanMs=$cujObservedSpanMs rowPolicyAfterWait=$rowPolicy")
        return gone
    }

    private fun retainedRowPolicy(device: UiDevice, key: String): String {
        val rows = device.executeShellCommand(
            "dumpsys -t 2 activity service com.android.systemui/.SystemUIService NotificationStackScrollLayout",
        ).lineSequence().map(String::trim).toList()
        val anchors = rows.indices.filter { rows[it] == "Notification: $key" }
        if (anchors.isEmpty()) return "not-observed"
        if (anchors.size != 1) return "ambiguous"
        val metadata = rows.drop(anchors.single() + 1).asSequence().take(4)
            .takeWhile { !it.startsWith("Notification: ") }
            .firstOrNull { it.startsWith("visibility: ") && ", entry dismissable: " in it } ?: return "unavailable"
        fun boolean(name: String) = Regex(", " + Regex.escape(name) + ": (true|false)(?:,|$)")
            .find(metadata)?.groupValues?.get(1) ?: "unverified"
        val translation = Regex(", translation: (-?[0-9]{1,5}(?:\\.[0-9]{1,6})?)(?:,|$)")
            .find(metadata)?.groupValues?.get(1) ?: "unverified"
        return "dismissable:${boolean("entry dismissable")},removed:${boolean("removed")},translation:$translation"
    }

}
