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
    private fun capture(name: String) {
        // Logs-only diagnostic runs pass -e allowCaptures false: no on-device captures at all.
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("allowCaptures") == "false") return
        device.takeScreenshot(File(ctx.getExternalFilesDir(null), name))
    }
    private fun launch(screen: String, paired: Boolean = false) {
        val i = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("screen", screen).putExtra("pcdemo", "true").putExtra("statuscase", "cur-g")
        if (paired) FixtureTeardown.setupPairedPcFixture(i)
        ctx.startActivity(i)
    }
    @Test fun yourPcUnpairedIsHonest() {
        Store(ctx).helperToken = ""
        launch("yourpc")
        assertNotNull("unpaired Your PC must say not paired", device.wait(Until.findObject(By.text("Not paired")), 30000))
        assertNotNull(device.findObject(By.text("This phone isn't paired with a PC yet.")))
        assertTrue(!device.hasObject(By.text("Everything is set up. Nothing to do here.")))
    }
    @Test fun yourPcCaptionAndPairButtonFit() {
        // Model an existing install with an old plain token, not the prior test's empty token.
        Store(ctx).helperToken = "fixture-paired-token"
        launch("yourpc", paired = true)
        // A fake plain token is an old-style pairing: the honest state is "Needs re-pairing" with this caption (never a green Connected).
        val caption = device.wait(Until.findObject(By.text("This phone's saved pairing no longer connects. Pair again to fix it.")), 30000)
        assertNotNull("caption missing/truncated", caption)
        val button = device.findObject(By.text("Pair again"))
        assertNotNull(button)
        assertTrue(caption.visibleBounds.left >= 0)
        assertTrue(caption.visibleBounds.right <= device.displayWidth)
        assertTrue(button.visibleBounds.top > caption.visibleBounds.bottom)
        assertTrue(device.hasObject(By.text("Only needed for a new phone, or if this phone was removed on the PC.")))
        val reminder = device.findObject(By.text("Phone can't connect?"))
        assertNotNull("missing connection reminder", reminder)
        assertTrue("connection reminder belongs below the action", reminder.visibleBounds.top > button.visibleBounds.bottom)
        assertNotNull(device.findObject(By.text("Check that your phone and PC are on the same Wi-Fi and that the app is open on the PC.")))
        capture("bm-refinements-yourpc.png")
        button.click()
        assertTrue("Pair again lost action", device.wait(Until.hasObject(By.text("Find your PC")), 30000))
        capture("bm-refinements-after-pair-tap.png")
    }
    @Test fun lookAndFeelCombinesAccentAndSwitchesWithoutFlashSelector() {
        val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        prefs.edit().putString("cancelStyle", "ring").putInt("buttonFlash", 0).commit()
        Store(ctx)
        assertFalse("old ring preference was not retired", prefs.contains("cancelStyle"))
        assertFalse("old flash preference was not retired", prefs.contains("buttonFlash"))
        val prefix = InstrumentationRegistry.getArguments().getString("refinementsScope") == "prefix"
        val initial = if (prefix) runCatching {
            listOf(prefs.getBoolean("lockScreenControls", true), MediaControls.allowed(ctx))
                .joinToString("") { if (it) "1" else "0" }
        }.getOrNull() else null
        val samples = mutableListOf<String>()
        launch("settings")
        val deadline = System.currentTimeMillis() + 30000
        val expected = listOf("Look & feel", "Accent color", "Vibrate on press",
            "Notification shade controls", "Show volume on PC screen")
        val order = LookAndFeelViewportOrder(expected)
        while (System.currentTimeMillis() < deadline) {
            for (retired in listOf("Feel", "Button flash", "All buttons", "Skip rings only", "Cancel button style")) {
                assertFalse("Retired control still visible: $retired", FreshUi.has(retired))
            }
            val viewport = expected.mapNotNull { label -> device.findObject(By.text(label))?.let { label to it.visibleBounds.top } }
                .sortedBy { it.second }
            order.observe(viewport)
            if (prefix && samples.size < 24) {
                // Reuse the exact assertion's viewport scan, with no extra accessibility reads.
                samples += expected.joinToString("") { label ->
                    viewport.indexOfFirst { it.first == label }.let { if (it < 0) "x" else it.toString() }
                }
            }
            if (order.allSeen && FreshUi.has("Phone can't connect?") &&
                (order.proven || order.inverted)) break
            device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5,
                device.displayWidth / 2, device.displayHeight * 3 / 5, 20)
            Thread.sleep(300)
        }
        if (!order.proven) {
            // Allowlisted evidence only: the fixed synthetic labels and their real bounds (or
            // "absent"). No hierarchy, no extra captures; a diagnostics failure degrades to a
            // fixed marker and never masks the assertion itself.
            val bounds = try {
                expected.mapIndexed { index, label ->
                    val rect = device.findObject(By.text(label))?.visibleBounds
                    "$index=" + (rect?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "absent") + ";"
                }.joinToString("")
            } catch (_: Exception) { "unavailable" }
            val prefixNote = if (initial != null && samples.isNotEmpty())
                "; LF_PREFIX: $initial/${samples.joinToString("/")}" else ""
            val outcome = if (order.inverted) "inverted" else "unproved"
            fail("Accent controls should precede the three switches; expected $expected but was [order=$outcome, seen=${order.labelsSeen}]; LF_BOUNDS: $bounds$prefixNote")
        }
        capture("bm-refinements-settings.png")
    }
}

/** Compare positions only within one viewport; an adjacent-pair chain can span overlapping viewports. */
internal class LookAndFeelViewportOrder(private val expected: List<String>) {
    private val seen = mutableSetOf<String>()
    private val adjacent = BooleanArray(expected.size - 1)
    val labelsSeen: List<String> get() = expected.filter { it in seen }
    val allSeen: Boolean get() = expected.all { it in seen }
    var inverted: Boolean = false
        private set
    val proven: Boolean get() = allSeen && !inverted && adjacent.all { it }

    fun observe(viewport: List<Pair<String, Int>>) {
        val tops = viewport.toMap()
        seen.addAll(tops.keys)
        for (i in expected.indices) {
            val above = tops[expected[i]] ?: continue
            for (j in i + 1 until expected.size) {
                val below = tops[expected[j]] ?: continue
                if (above > below) inverted = true
                if (j == i + 1 && above < below) adjacent[i] = true
            }
        }
    }
}
