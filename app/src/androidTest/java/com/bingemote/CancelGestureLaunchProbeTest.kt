package com.bingemote

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Test

/** Diagnoses the two preconditions before any gesture or screenshot; not a gesture test. */
class CancelGestureLaunchProbeTest {
    @Test fun demoLaunchShowsSeededTimeAndPause() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(inst)
        val pkg = inst.targetContext.packageName
        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
        // The logs-only runner force-stops the warm-up activity before instrumentation.
        // Match the existing fills demo launch; never forward the shell launch response.
        device.executeShellCommand("am start -n $pkg/com.bingemote.MainActivity --es screen main --es cancelstyle fills --ez demostatus true")
        val seeded = device.wait(Until.hasObject(By.text("25:00")), 15000)
        val pause = seeded && device.wait(Until.hasObject(By.desc("Pause")), 8000)
        if (!seeded || !pause) {
            fun bit(check: () -> Boolean): String = runCatching { if (check()) "1" else "0" }.getOrDefault("x")
            val flags = listOf(if (seeded) "1" else "0", bit { device.hasObject(By.text("25:00")) },
                bit { device.hasObject(By.desc("Play")) }, bit { device.hasObject(By.desc("Pause")) }).joinToString("")
            throw AssertionError("CG_PROBE:$flags")
        }
    }
}
