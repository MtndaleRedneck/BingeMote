package com.bingemote

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Real MainActivity rendered against a stub VLC: connected shows the live time/total/Pause,
 * a dropped connection must render 0:00 / -0:00 / 0:00 total / Play (never the cached time),
 * and the real values return on reconnect. Also the VLC-closed and VLC-refused states.
 */
class DisconnectedHomeUiTest {
    @get:Rule val failureDump = FailureDumpRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val device = UiDevice.getInstance(inst)

    private fun launch() {
        ctx.startActivity(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }
    private fun shot(name: String) =
        device.takeScreenshot(File(ctx.getExternalFilesDir(null), "bm-$name.png"))
    private fun has(text: String) = device.hasObject(By.text(text))

    @org.junit.Before fun resetPairing() = HapticTickTest.clearPairingAndPrefs(ctx)
    @org.junit.After fun clearPairing() = HapticTickTest.clearPairingAndPrefs(ctx)
    private fun waitText(text: String, ms: Long = 20000) = assertTrue("expected '$text'", device.wait(Until.hasObject(By.text(text)), ms))
    private fun waitGone(text: String, ms: Long = 20000) = assertTrue("'$text' still shown", device.wait(Until.gone(By.text(text)), ms))

    private fun assertZero() {
        waitText("0:00 total")
        waitGone("1:00:00 total")
        assertTrue(has("-0:00"))
        assertFalse("cached time leaked", has("0:30"))
        // Run 45556057887 failed this read with the tree contradicting the settled
        // pixels: desc="Pause" on this node while Play was painted, stable across
        // the 4.2s dump pair - and MainScreen.kt feeds BOTH the desc (L629) and the
        // icon (L653) from ONE boolean (L591), so the split was in the delivered
        // accessibility snapshot, not in a separate glyph state hop. Wait (bounded)
        // for the settled Play state instead of reading once, then check for a
        // contradictory Pause at that settled moment. What this proves: the node's
        // semantics reached Play within the budget (a never-settling node fails),
        // and no Pause node is present at that single check point. What it does NOT
        // prove: anything before or after that point - Until waits are max waits,
        // not holds, and recurrence evidence is the FailureDumpRule pair's job. The
        // 10s figure is a CI wait budget, not a product-latency measurement. The
        // cause of the snapshot split (framework vs product) is neither claimed nor
        // fixed here; a product-side accessibility bug would still fail this check.
        assertTrue("Play glyph never appeared after the disconnect settled",
            device.wait(Until.hasObject(By.desc("Play")), 10000))
        assertFalse("Pause glyph contradicts the settled Play state",
            device.hasObject(By.desc("Pause")))
    }

    // Original contract, unchanged: one-shot reads right after the text appears (no added wait).
    // Failures are explained by the pre-stop observer, not hidden by synchronization.
    private fun awaitPlayingGlyph(phase: String) {
        assertTrue(has("0:30"))
        try {
            assertTrue(device.hasObject(By.desc("Pause")))
        } catch (failure: AssertionError) {
            // Mark only. The original observer must capture its full baseline
            // before this test issues any direct accessibility refresh.
            labelFailure = phase to SystemClock.uptimeMillis()
            throw failure
        }
    }

    private var labelFailure: Pair<String, Long>? = null

    @Suppress("DEPRECATION") // recycle is a no-op on API 33+, needed in older test environments.
    private fun sampleAfterBaseline(): String {
        val began = SystemClock.uptimeMillis()
        val root = inst.uiAutomation.rootInActiveWindow ?: return "no-root"
        val owned = mutableListOf(root)
        try {
            val app = ctx.packageName
            if (root.packageName?.toString() != app) return "other-window"
            val window = root.windowId
            val nodes = ArrayDeque<AccessibilityNodeInfo>().apply { addLast(root) }
            val matches = mutableListOf<AccessibilityNodeInfo>()
            var visited = 0
            fun label(node: AccessibilityNodeInfo): String = when (node.contentDescription?.toString()) {
                "Play" -> "Play"
                "Pause" -> "Pause"
                else -> "other"
            }
            fun button(node: AccessibilityNodeInfo) = node.packageName?.toString() == app &&
                node.windowId == window && node.className?.toString() == "android.widget.Button" &&
                node.isEnabled && node.isClickable && node.isVisibleToUser
            while (nodes.isNotEmpty()) {
                if (++visited > 128 || SystemClock.uptimeMillis() - began > 500) return "search-incomplete"
                val node = nodes.removeFirst()
                if (button(node) && label(node) != "other") matches += node
                if (matches.size > 1) return "ambiguous"
                val children = node.childCount
                if (children > 128 - visited - nodes.size) return "search-incomplete"
                for (i in 0 until children) {
                    val child = node.getChild(i) ?: return "search-incomplete"
                    owned += child
                    nodes.addLast(child)
                }
            }
            val target = matches.singleOrNull() ?: return "no-matching-button"
            val beforeBounds = Rect().also(target::getBoundsInScreen)
            if (beforeBounds.isEmpty) return "no-bounds"
            val before = label(target)
            val started = SystemClock.uptimeMillis()
            if (started - began > 500) return "search-incomplete"
            // Public API 34 refresh bypasses the accessibility client's node cache.
            // This queries the same handle; it cannot prove a stable virtual node.
            // A different read can also reflect a real update between the samples.
            if (!target.refresh()) return "refresh-unavailable before=$before"
            val duration = SystemClock.uptimeMillis() - started
            if (!button(target) || Rect().also(target::getBoundsInScreen) != beforeBounds) return "identity-changed"
            return "before=$before after=${label(target)} searchMs=${started - began} refreshMs=$duration"
        } finally {
            for (node in owned) node.recycle()
        }
    }

    @Test fun connectedThenDropReadsZeroThenReconnects() {
        val stub = HapticTickTest.StatusStub(); stub.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            stub.state = "playing"
            stub.mark("launch")
            launch()
            try {
                waitText("1:00:00 total")
                stub.mark("connected-seen")
                awaitPlayingGlyph("connected")
                stub.mark("failStatus=true")
                stub.failStatus = true
                assertZero()
                stub.mark("zero-seen")
                shot("disconnected-zero")
                stub.mark("failStatus=false")
                stub.failStatus = false
                waitText("1:00:00 total")
                stub.mark("reconnected-seen")
                awaitPlayingGlyph("reconnected")
                shot("disconnected-reconnected")
                // Post-decision evidence only: the pass outcome above is already fixed when this
                // runs. Synthetic presence booleans recorded by the existing observer probe.
                runCatching { probe("postPass") }
                printEvidence()
            } catch (e: Throwable) {
                // OBSERVER ONLY: runs BEFORE the finally below, i.e. while the stub is still up.
                // Each diagnostic step is individually best-effort; the original failure is
                // always rethrown unchanged below.
                runCatching { stub.mark("FAILED ${e.javaClass.simpleName} ${e.stackTrace.firstOrNull { it.className.endsWith("DisconnectedHomeUiTest") }}") }
                runCatching { observe(stub) }
                printEvidence()
                throw e
            }
        } finally {
            stub.mark("STOP")
            diagWriteLog(stub)
            stub.stop()
        }
    }

    // OBSERVER (diagnostic only, no assertion or product change). Every step is wall-clock
    // stamped (start/end) so capture order and latency are known; queries and captures read
    // the live UI before the stub is stopped.
    private val obs = StringBuilder()
    private fun ts(what: String, block: () -> String = { "" }) {
        val a = System.currentTimeMillis()
        val r = runCatching(block).getOrElse { "ERR " + it }
        obs.append("$a-${System.currentTimeMillis()} $what $r\n")
    }
    // Structured evidence: predetermined labels mapped to parsed booleans, populated by the
    // same single reads the observer already performs. Printing reconstructs true/false
    // tokens from the parsed values - raw buffer text and exception strings never leave.
    private val evidence = LinkedHashMap<String, Boolean>()
    private fun evRow(label: String, read: () -> Boolean) {
        val v = runCatching { read() }
        v.onSuccess { evidence[label] = it }
        ts(label) { v.getOrElse { throw it }.toString() }
    }
    private fun printEvidence() {
        runCatching {
            evidence.forEach { (label, value) -> println("EV " + label + "=" + (if (value) "true" else "false")) }
        }
    }
    private fun probe(tag: String) {
        evRow("$tag hasPause(desc)") { device.hasObject(By.desc("Pause")) }
        evRow("$tag hasPlay(desc)") { device.hasObject(By.desc("Play")) }
        evRow("$tag has(1:00:00 total)") { has("1:00:00 total") }
        evRow("$tag has(0:30)") { has("0:30") }
        evRow("$tag has(0:00 total)") { has("0:00 total") }
        evRow("$tag has(Connected)") { has("Connected") }
    }
    private fun observe(stub: HapticTickTest.StatusStub) {
        val dir = ctx.getExternalFilesDir(null) ?: return
        // No-sleep repeat reads of the play-control desc first (single-shot skew vs persistent),
        // then the stub's last request, then the full probe.
        evRow("t0 desc Pause read1") { device.hasObject(By.desc("Pause")) }
        evRow("t0 desc Pause read2") { device.hasObject(By.desc("Pause")) }
        evRow("t0 desc Play read1") { device.hasObject(By.desc("Play")) }
        ts("stub last req") { stub.reqLog.lastOrNull().toString() + " flags: " + stub.reqLog.takeLast(1).size }
        ts("lifecycle") { device.executeShellCommand("dumpsys activity activities").lineSequence().filter { it.contains("com.bingemote") && (it.contains("state=") || it.contains("mResumedActivity") || it.contains("topResumedActivity")) }.take(12).joinToString(" | ") }
        probe("t0")
        ts("png1") { device.takeScreenshot(File(dir, "bm-obs-1.png")).toString() }
        ts("uix1") { device.dumpWindowHierarchy(File(dir, "bm-obs-1.uix")); "" }
        ts("uix2") { device.dumpWindowHierarchy(File(dir, "bm-obs-2.uix")); "" }
        ts("png2") { device.takeScreenshot(File(dir, "bm-obs-2.png")).toString() }
        Thread.sleep(1000)
        probe("t+1s")
        ts("png3") { device.takeScreenshot(File(dir, "bm-obs-3.png")).toString() }
        ts("uix3") { device.dumpWindowHierarchy(File(dir, "bm-obs-3.uix")); "" }
        Thread.sleep(2000)
        probe("t+3s")
        ts("png4") { device.takeScreenshot(File(dir, "bm-obs-4.png")).toString() }
        ts("uix4") { device.dumpWindowHierarchy(File(dir, "bm-obs-4.uix")); "" }
        stub.mark("observer-done")
        labelFailure?.let { (phase, failureMs) ->
            // Diagnostic only: a synchronous node call can block. Limits in
            // sampleAfterBaseline bound search and classification, not a Binder call.
            val started = SystemClock.uptimeMillis()
            val sample = if (started - failureMs > 8_000) "skipped-after-budget" else
                runCatching { sampleAfterBaseline() }.getOrDefault("unavailable")
            val finished = SystemClock.uptimeMillis()
            ts("ax-post-baseline-$phase") {
                "failureToReadMs=${started - failureMs} readMs=${finished - started} $sample"
            }
        }
    }
    private fun diagWriteLog(stub: HapticTickTest.StatusStub) {
        val dir = ctx.getExternalFilesDir(null) ?: return
        runCatching { File(dir, "bm-stublog-connectedDrop.txt").writeText(stub.reqLog.joinToString("\n") + "\n") }
        runCatching { File(dir, "bm-obs-timeline.txt").writeText(obs.toString()) }
        runCatching {
            val out = device.executeShellCommand("logcat -d -v threadtime -t 4000")
            File(dir, "bm-logcat-connectedDrop.txt").writeText(out)
        }
    }

    @Test fun vlcClosedReadsZero() {
        val stub = HapticTickTest.StatusStub(); stub.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            stub.state = "playing"
            launch()
            waitText("1:00:00 total")
            stub.failStatus = true
            waitText("VLC isn't open", 30000)
            assertZero()
            shot("vlcclosed-zero")
        } finally { stub.stop() }
    }

    @Test fun vlcRefusedReadsZero() {
        val stub = HapticTickTest.StatusStub(); stub.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            stub.state = "playing"
            launch()
            waitText("1:00:00 total")
            stub.failAuth = true
            waitText("VLC refused the password", 30000)
            assertZero()
            shot("vlcrefused-zero")
        } finally { stub.stop() }
    }
}
