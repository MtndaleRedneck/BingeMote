package com.bingemote

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class HomeStatusPillTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val device = UiDevice.getInstance(inst)

    private fun openHome() {
        ctx.startActivity(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).putExtra("screen", "main"))
    }

    @Test fun pairedHomeStartsCheckingAndWaitsForAuthenticatedReply() {
        val stub = HapticTickTest.StatusStub(AutoSetupCheckTest.HelperTls.context).apply { start() }
        try {
            HapticTickTest.seedPrefs(ctx, false, stub.port)
            HapticTickTest.pairWithHelper(Store(ctx), stub.port, "x")
            // Briefly hold the authenticated helper response, then let the next ping succeed.
            val release = java.util.concurrent.CountDownLatch(1)
            stub.beforePingResponse = { release.await(5, TimeUnit.SECONDS) }
            try {
                openHome()
                assertTrue(device.wait(Until.hasObject(By.text("Checking")), 10000))
                assertFalse(FreshUi.has("Connected"))
                device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "home-status-checking.png"))
                release.countDown()
                assertTrue(device.wait(Until.hasObject(By.text("Connected")), 15000))
                device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "home-status-connected.png"))
            } finally { release.countDown() }
        } finally {
            FixtureTeardown.cleanup(ctx)
            stub.stop()
        }
    }
}
