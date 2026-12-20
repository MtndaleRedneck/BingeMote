package com.bingemote

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.File

/** Evidence before the fixture's cleanup. Never incorporates raw account or network data. */
internal object ShadeFailureEvidence {
    fun record(tag: String) {
        ShadeFixtureTrace.snapshot().forEach { println("SHADE_DIAG $tag $it") }
        runCatching {
            val inst = InstrumentationRegistry.getInstrumentation()
            val device = UiDevice.getInstance(inst)
            val dir = inst.targetContext.getExternalFilesDir(null) ?: return
            device.takeScreenshot(File(dir, "bm-dump-pre-$tag.png"))
            device.dumpWindowHierarchy(File(dir, "bm-dump-pre-$tag.uix"))
        }
    }
}
