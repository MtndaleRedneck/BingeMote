package com.bingemote

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.File

/** Evidence before the fixture's cleanup. Never incorporates raw account or network data. */
internal object ShadeFailureEvidence {
    fun record(tag: String, pixels: Boolean = true) {
        require(tag.matches(Regex("[a-z-]+")))
        val inst = InstrumentationRegistry.getInstrumentation()
        val dir = inst.targetContext.getExternalFilesDir(null) ?: return
        val rows = ShadeFixtureTrace.snapshot()
        val out = File(dir, "bm-dump-pre-$tag.trace")
        out.writeText("events=${rows.size}\n" + rows.joinToString("\n", postfix = "\n"))
        if (pixels) {
            val device = UiDevice.getInstance(inst)
            runCatching { device.takeScreenshot(File(dir, "bm-dump-pre-$tag.png")) }
            runCatching { device.dumpWindowHierarchy(File(dir, "bm-dump-pre-$tag.uix")) }
        }
    }
}
