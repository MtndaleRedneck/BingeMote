package com.bingemote

import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 *  back from a Settings subpage keeps the scroll position; leaving Settings
 * and re-entering from Home starts at the top. Real MainActivity, real taps.
 * On-screen checks use bounds, since scrolled-off Compose nodes can still be in the tree.
 */
class SettingsScrollNavTest {
    @get:Rule val failureDump = FailureDumpRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val device = UiDevice.getInstance(inst)

    private fun onScreen(text: String): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 2_000
        var sawStale = false
        do {
            try {
                val o = device.findObject(By.text(text))
                if (o != null) {
                    val b = o.visibleBounds
                    return b.top >= 0 && b.bottom <= device.displayHeight && b.height() > 0
                }
                if (!sawStale) return false
            } catch (_: androidx.test.uiautomator.StaleObjectException) {
                sawStale = true
                // Re-find after giving the accessibility tree time to settle. Immediate
                // repeats can all see the same invalid handle after returning from a subpage.
            }
            if (SystemClock.elapsedRealtime() >= deadline) break
            SystemClock.sleep(100)
        } while (true)
        // An unreadable node remains a test failure, not an absent row.
        throw AssertionError("node for '$text' stayed stale after 2 seconds; on-screen state unknown")
    }
    private fun shot(name: String) =
        device.takeScreenshot(File(ctx.getExternalFilesDir(null), "bm-$name.png"))
    private fun scrollToFeedback() {
        var n = 0
        while (!onScreen("Send feedback, report a bug, or suggest a feature") && n++ < 12)
            device.swipe(540, 1700, 540, 600, 12)
        assertTrue("feedback row reachable", onScreen("Send feedback, report a bug, or suggest a feature"))
    }
    private fun openSettingsFromHome() {
        val gear = device.wait(Until.findObject(By.desc("Settings")), 20000)
        assertNotNull("Home gear", gear)
        gear.click()
        assertTrue(device.wait(Until.hasObject(By.text("Your PC")), 10000))
    }

    @Test fun backFromSubpageKeepsPositionAndReentryResetsToTop() {
        val stub = HapticTickTest.StatusStub(); stub.start()
        try {
            HapticTickTest.seedPrefs(ctx, false, stub.port)
            ctx.startActivity(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            openSettingsFromHome()
            assertTrue(onScreen("Your PC"))
            scrollToFeedback()
            assertFalse("scrolled away from top", onScreen("Your PC"))
            device.findObject(By.text("Send feedback, report a bug, or suggest a feature")).click()
            assertTrue(device.wait(Until.gone(By.text("Skip buttons")), 10000))
            device.pressBack() // system back from the subpage
            assertTrue(device.wait(Until.hasObject(By.text("Feedback & bugs")), 10000))
            device.waitForIdle()
            assertTrue("position kept after back", onScreen("Send feedback, report a bug, or suggest a feature"))
            assertFalse("did not jump to top", onScreen("Your PC"))
            shot("settings-nav-kept")
            // leave Settings entirely (back to Home), then re-enter: starts at top
            device.pressBack()
            val gear = device.wait(Until.findObject(By.desc("Settings")), 10000)
            assertNotNull("back on Home", gear)
            gear.click()
            assertTrue(device.wait(Until.hasObject(By.text("Your PC")), 10000))
            device.waitForIdle()
            assertTrue("re-entry starts at top", onScreen("Your PC"))
            shot("settings-nav-top")
        } finally { stub.stop() }
    }
}
