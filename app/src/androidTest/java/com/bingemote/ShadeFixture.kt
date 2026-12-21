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
        val eventReasons = if (exactKey == null) "unverified-key" else runCatching {
            val mark = Regex("notification_canceled\\s*:\\s*\\[" + Regex.escape(exactKey) + ",([0-9]+),")
            device.executeShellCommand("logcat -b events -d -v epoch -s notification_canceled:I")
                .lineSequence().mapNotNull { line ->
                    val epochSec = line.trimStart().substringBefore(' ').toDoubleOrNull() ?: return@mapNotNull null
                    if (epochSec * 1000.0 !in start.toDouble()..finish.toDouble()) return@mapNotNull null
                    mark.find(line)?.groupValues?.get(1)
                }.take(8).joinToString(",").ifEmpty { "not-observed" }
        }.getOrDefault("unavailable")
        Log.i("PausedShadeProof", "run=$run stage=$stage phase=result recordObservedImmediately=${immediate != null} sameLeaseImmediately=${sameLease(immediate)} seenAfterWait=${!gone} " +
            "recordObservedAfterWait=${after != null} sameLeaseAfterWait=${sameLease(after)} " +
            "afterFlags=${after?.notification?.flags} reasons=$eventReasons")
        return gone
    }
}
