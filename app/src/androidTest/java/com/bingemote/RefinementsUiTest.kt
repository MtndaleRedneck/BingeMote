package com.bingemote

import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class RefinementsUiTest {
    @get:Rule val failureDump = FailureDumpRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private fun launch(screen: String, paired: Boolean = false) {
        val i = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("screen", screen).putExtra("pcdemo", "true").putExtra("statuscase", "cur-g")
        if (paired) i.putExtra("demopaired", "true")   // the rig's paired state; a fake token is not a real pairing and is now shown honestly as not connected
        ctx.startActivity(i)
    }
    @Test fun yourPcUnpairedIsHonest() {
        Store(ctx).helperToken = ""
        launch("yourpc")
        assertNotNull("unpaired Your PC must say not connected", device.wait(Until.findObject(By.text("Not connected yet")), 30000))
        assertTrue(!device.hasObject(By.text("Everything is set up. Nothing to do here.")))
    }
    @Test fun yourPcCaptionAndPairButtonFit() {
        // Model an existing paired install, not the prior test's empty token.
        Store(ctx).helperToken = "fixture-paired-token"
        launch("yourpc", paired = true)
        val caption = device.wait(Until.findObject(By.text("Attempting to reconnect in the background")), 30000)
        assertNotNull("caption missing/truncated", caption)
        val button = device.findObject(By.text("Pair again"))
        assertNotNull(button)
        assertTrue(caption.visibleBounds.left >= 0)
        assertTrue(caption.visibleBounds.right <= device.displayWidth)
        assertTrue(button.visibleBounds.top > caption.visibleBounds.bottom)
        assertTrue(device.hasObject(By.text("Only needed for a new phone, or if this phone was removed on the PC.")))
        device.takeScreenshot(File(ctx.getExternalFilesDir(null), "bm-refinements-yourpc.png"))
        button.click()
        assertTrue("Pair again lost action", device.wait(Until.hasObject(By.text("Find your PC")), 30000))
        device.takeScreenshot(File(ctx.getExternalFilesDir(null), "bm-refinements-after-pair-tap.png"))
    }
    @Test fun oldRingPreferenceRemovedAndFlashPreserved() {
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        for (value in listOf("ring", "fills", "unknown")) {
            prefs.edit().putString("cancelStyle", value).putInt("buttonFlash", 0).commit()
            val store = Store(ctx)
            assertFalse(prefs.contains("cancelStyle"))
            assertEquals(0, store.buttonFlash)
        }
        launch("settings")
        // Scan with a deadline instead of a fixed swipe count: a loaded CI emulator
        // can need many seconds just to compose the screen before scrolling helps.
        val deadline = System.currentTimeMillis() + 30000
        while (!FreshUi.has("Button flash") && System.currentTimeMillis() < deadline) {
            device.swipe(device.displayWidth/2, device.displayHeight*4/5, device.displayWidth/2, device.displayHeight/3, 30)
            Thread.sleep(300)
        }
        if (!FreshUi.has("Button flash")) {
            Triage.tree("settings never showed Button flash"); Triage.freshProbe("button flash", "Button flash")
        }
        assertTrue("Button flash removed", FreshUi.has("Button flash"))
        // The label can land at the very bottom edge, so keep scrolling until its options are on screen too.
        val optionsDeadline = System.currentTimeMillis() + 15000
        while (!device.hasObject(By.text("Skip rings only")) && System.currentTimeMillis() < optionsDeadline) {
            device.swipe(device.displayWidth/2, device.displayHeight*4/5, device.displayWidth/2, device.displayHeight*3/5, 20)
            Thread.sleep(300)
        }
        assertFalse("retired selector remains", device.hasObject(By.text("Cancel button style")))
        assertTrue(device.hasObject(By.text("Skip rings only")))
        device.swipe(device.displayWidth/2, device.displayHeight*4/5, device.displayWidth/2, device.displayHeight*3/5, 20)
        Thread.sleep(300)
        device.takeScreenshot(File(ctx.getExternalFilesDir(null), "bm-refinements-settings.png"))
    }
}
