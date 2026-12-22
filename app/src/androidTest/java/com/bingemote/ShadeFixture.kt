package com.bingemote

import android.graphics.Point
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until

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

    fun swipeAcrossBody(device: UiDevice, row: UiObject2) {
        val bounds = row.visibleBounds
        val start = bodyPoint(row)
        val endX = bounds.right - 3
        check(start.x >= device.displayWidth / 12 && endX < device.displayWidth &&
            endX - start.x >= bounds.width() * 3 / 4) {
            "No safe full-row swipe from $start to $endX in $bounds"
        }
        // Start in the same blank body space that is physically tappable. The
        // old start was inside the expand target on Playing, or Forward on Paused.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val configuredToolType = Configurator.getInstance().toolType
        AcknowledgedShadeSwipe.perform(start.x, start.y, endX, SystemClock::uptimeMillis, SystemClock::sleep) {
                action, down, stamp, x, y ->
            val platformAction = when (action) {
                AcknowledgedShadeSwipe.Action.DOWN -> MotionEvent.ACTION_DOWN
                AcknowledgedShadeSwipe.Action.MOVE -> MotionEvent.ACTION_MOVE
                AcknowledgedShadeSwipe.Action.UP -> MotionEvent.ACTION_UP
                AcknowledgedShadeSwipe.Action.CANCEL -> MotionEvent.ACTION_CANCEL
            }
            val properties = MotionEvent.PointerProperties().apply {
                id = 0
                toolType = configuredToolType
            }
            val coordinates = MotionEvent.PointerCoords().apply {
                this.x = x.toFloat()
                this.y = y.toFloat()
                pressure = 1f
                size = 1f
            }
            val event = MotionEvent.obtain(down, stamp, platformAction, 1, arrayOf(properties),
                arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                // WAIT_FOR_FINISH before issuing the next input prevents multiple
                // outstanding injections. It does not trace SwipeHelper or row dismissal.
                automation.injectInputEvent(event, true)
            } finally {
                event.recycle()
            }
        }
    }
}
