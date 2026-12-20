package com.bingemote

import android.graphics.Point
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Assert.assertTrue

/** Device fixture: anchor physical gestures to the actual SystemUI row. */
internal object ShadeFixture {
    fun row(device: UiDevice, glyph: String, timeout: Long = 2500L): UiObject2 {
        val selector = By.res("com.android.systemui", "expandableNotificationRow")
            .hasDescendant(By.desc(glyph))
        return device.wait(Until.findObject(selector), timeout)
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

    fun swipeLeft(device: UiDevice, glyph: String) {
        val row = row(device, glyph)
        val bounds = row.visibleBounds
        val y = header(row).visibleCenter.y
        check(y in bounds.top until bounds.bottom && bounds.width() > 24)
        // Start inside the card's text/header band, away from media buttons.
        // Carry it across the row, outside the left card edge.
        val start = bounds.right - (bounds.width() / 8).coerceAtLeast(12)
        val end = (bounds.left - bounds.width() / 20).coerceAtLeast(2)
        assertTrue("horizontal drag issued on the actual notification row", device.swipe(start, y, end, y, 15))
    }
}
