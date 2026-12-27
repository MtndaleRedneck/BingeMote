package com.bingemote

import android.content.Intent
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AutomaticOnlySetupTest {
    private companion object {
        // Selector anchors, copied verbatim from SetupScreen.kt (L214 title, L292
        // pair-code placeholder, L280 pair-card body, L48 demo helper row "MY-PC").
        // One definition shared by the control and the primary below: the two tests
        // can never drift onto different selectors for the same element.
        const val SETUP_TITLE = "Find your PC"
        const val SCROLL_VIEW_CLASS = "android.widget.ScrollView"
        const val PAIR_CODE_LABEL = "Code from your PC"
        const val PAIR_CARD_BODY = "Enter the code ${FixtureTeardown.pcHelperName} is showing on your PC"
        const val DEMO_PC_ROW = "MY-PC  ("
    }
    // Failure evidence: registered like the sibling UI test classes. failed()
    // writes bm-dump-<method>.{png,uix,txt} + the paired bm-dump2-* recurrence
    // capture to getExternalFilesDir on ANY failure - including the hide asserts
    // below, which have no capture of their own (the *-fail files cover only the
    // reveal asserts). Both CI scripts clear and pull exactly these names.
    @get:Rule val failureDump = FailureDumpRule()
    // FailureDumpRule handles only the identified launcher dialog. Never click an arbitrary Wait.
    @org.junit.Before fun waitForIdle() {
        UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).waitForIdle()
    }

    @Test fun updateSuccessSharesVersionRowAndExpires() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        ctx.startActivity(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("screen", "settings").putExtra("updateResult", "You're up to date."))
        // Rig intentionally starts at bottom, so the Settings header is offscreen.
        assertTrue(device.wait(Until.hasObject(By.text("Version " + BuildConfig.VERSION_NAME)), 4000))
        val version = device.findObject(By.text("Version " + BuildConfig.VERSION_NAME))
        val success = device.findObject(By.text("You're up to date."))
        assertFalse(device.hasObject(By.text("Updates")))
        assertNotNull(version)
        assertNotNull(success)
        assertEquals(version.visibleBounds.centerY(), success.visibleBounds.centerY())
        assertTrue(success.visibleBounds.left > version.visibleBounds.right)
        device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "bm-updates-success.png"))
        // Expiry proven on PIXELS, not the a11y tree: the framework tree can keep a
        // visible-to-user ghost node long after the message leaves composition
        // (run 46097348603: pixels empty at failure time, the uix dump at failure AND
        // the later recurrence dump still listed the node). The message region's ink
        // must vanish within the same 7s, same meaning: it must actually leave the
        // screen. Ink is self-calibrating - background = 5th-percentile luminance of
        // the region, ink = pixels more than 40 above it. Real frames from that run:
        // success 2138 ink pixels, expired 0.
        val msgBounds = Rect(success.visibleBounds)
        val probe = java.io.File(ctx.cacheDir, "expiry-probe.png")
        // Positive baseline, measured at runtime - never assumed from prior
        // calibration: the painted message must put real ink in its own region, so a
        // blank or mis-located bounds can never pass the zero-ink expiry check
        // vacuously. Floor 500 ink pixels: the real painted frame measures 2138 in
        // this region (run 46097348603), a blank region measures 0.
        val baselineInk = regionInk(device, probe, msgBounds)
        assertNotNull("success frame unreadable for the baseline ink measure", baselineInk)
        assertTrue("painted message region must contain text ink (real frame 2138, floor 500)",
            baselineInk!! >= 500)
        val goneBy = System.currentTimeMillis() + 7000
        var gone = false
        while (System.currentTimeMillis() < goneBy) {
            device.waitForIdle()
            val ink = regionInk(device, probe, msgBounds)
            if (ink != null && ink == 0) { gone = true; break }
            Thread.sleep(250)
        }
        // The expired baseline is painted BEFORE the proof asserts: on a failure the
        // frame is exactly the evidence needed, so it must exist either way.
        device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "bm-updates-expired.png"))
        assertTrue(device.hasObject(By.text("Version " + BuildConfig.VERSION_NAME)))
        assertTrue("'You're up to date.' must expire from the screen within 7s", gone)
    }

    @Test fun cancelReturnsToSettingsAndBottomBackIsAbsent() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        Store(ctx).setupDone = true
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        ctx.startActivity(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("screen", "setup").putExtra("pairdemo", "true"))
        assertTrue(device.wait(Until.hasObject(By.desc("Back")), 10000))
        assertFalse(device.hasObject(By.text("Cancel")))
        device.findObject(By.desc("Back")).click()
        assertTrue(device.wait(Until.hasObject(By.text("Settings")), 5000))
        device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-cancel-settings.png"))
    }

    /**
     * Positive presence/selector control for the hide-transition poll in
     * pairEntryNeedsSelectedPcOrConfirmedAddress. Same screen, same reveal-with-scroll
     * loop, same By.text target, and the SAME Until.gone poll mechanism as the primary
     * assert: absent before selection, present with the pair card after it, and the
     * gone poll must not report gone while the selection stands. If the selector or
     * the gone poll were vacuous, the primary test's assertFalse could pass without
     * proving the hide, and this control fails.
     */
    @Test fun pairCodeEntryPresenceTracksSelection() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        ctx.startActivity(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("screen", "setup").putExtra("pairdemo", "true"))
        assertTrue(device.wait(Until.hasObject(By.text(SETUP_TITLE)), 10000))
        assertFalse("pair-code entry visible before any selection",
            device.hasObject(By.text(PAIR_CODE_LABEL)))
        val row = device.findObject(By.textContains(DEMO_PC_ROW))
        assertNotNull("demo PC row not found", row)
        row.click()
        // Identical reveal-with-scroll to the primary test: the card can render below the
        // fold, so a presence assert without the scroll fails on layout, not on behavior.
        val revealBy = System.currentTimeMillis() + 10000
        while (!device.hasObject(By.text(PAIR_CODE_LABEL)) && System.currentTimeMillis() < revealBy) {
            device.wait(Until.hasObject(By.text(PAIR_CODE_LABEL)), 700)
            if (!device.hasObject(By.text(PAIR_CODE_LABEL))) {
                device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5,
                    device.displayWidth / 2, device.displayHeight / 2, 20)
            }
        }
        assertTrue("pair-code entry never appeared after selection", device.hasObject(By.text(PAIR_CODE_LABEL)))
        // Selected-state proof: the pair card renders only while chosen != null.
        assertTrue("pair card body missing - selection state not established",
            device.hasObject(By.textContains(PAIR_CARD_BODY)))
        // Non-vacuity of the gone poll itself: while the selection stands, Until.gone on the
        // same selector must keep timing out (return false) for a bounded window.
        assertFalse("gone poll reported gone while the selection still stood",
            device.wait(Until.gone(By.text(PAIR_CODE_LABEL)), 2000))
        assertTrue("pair-code entry vanished while the selection still stood",
            device.hasObject(By.text(PAIR_CODE_LABEL)))
    }

    @Test fun pairEntryNeedsSelectedPcOrConfirmedAddress() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        ctx.startActivity(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("screen", "setup").putExtra("pairdemo", "true"))
        assertTrue(device.wait(Until.hasObject(By.text(SETUP_TITLE)), 10000))
        assertFalse(device.hasObject(By.text(PAIR_CODE_LABEL)))
        device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-before-selection.png"))
        val pcRow = device.findObject(By.textContains(DEMO_PC_ROW))
        assertNotNull("demo PC row not found", pcRow)
        pcRow.click()
        // Condition-driven reveal (review-driven): the pair-code section can render
        // without any scroll on large screens and can need a scroll on others, so
        // alternate a bounded render wait with a conditional scroll instead of fixed
        // swipes/sleeps. Run 45435505970 failed this assert with all four captures
        // absent (adb "No such file" stubs in the artifact), so on failure also
        // capture the actual screen state and hierarchy as evidence.
        val revealBy = System.currentTimeMillis() + 10000
        while (!device.hasObject(By.text(PAIR_CODE_LABEL)) && System.currentTimeMillis() < revealBy) {
            device.wait(Until.hasObject(By.text(PAIR_CODE_LABEL)), 700)
            if (!device.hasObject(By.text(PAIR_CODE_LABEL))) {
                device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5,
                    device.displayWidth / 2, device.displayHeight / 2, 20)
            }
        }
        if (!device.hasObject(By.text(PAIR_CODE_LABEL))) {
            device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-selected-pc-fail.png"))
            device.dumpWindowHierarchy(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-selected-pc-fail.xml"))
        }
        assertTrue(device.hasObject(By.text(PAIR_CODE_LABEL)))
        device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-selected-pc.png"))
        device.swipe(device.displayWidth / 2, device.displayHeight / 3,
            device.displayWidth / 2, device.displayHeight * 4 / 5, 25)
        Thread.sleep(400)
        repeat(4) {
            if (!device.hasObject(By.text("Or type the PC's address:"))) {
                device.swipe(device.displayWidth / 2, device.displayHeight / 3,
                    device.displayWidth / 2, device.displayHeight * 4 / 5, 20)
                Thread.sleep(200)
            }
        }
        assertTrue(device.hasObject(By.text("Or type the PC's address:")))
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val preWindowId = run {
            val root = requireNotNull(automation.rootInActiveWindow) { "setup app window unreadable before the Pair proof" }
            try {
                assertEquals("setup app window required before the Pair proof", ctx.packageName, root.packageName?.toString())
                root.windowId
            } finally {
                @Suppress("DEPRECATION")
                if (android.os.Build.VERSION.SDK_INT < 33) root.recycle()
            }
        }
        // Pre-typing only. A hot suite can expose the Pair heading while the
        // actual editor is clipped at the bottom (run 50722271567). Verify
        // the exact placeholder and its editor together in the effective viewport.
        val pinTrace = StringBuilder()
        val pinDeadline = android.os.SystemClock.elapsedRealtime() + 12000L
        var pinPass = 0
        var pairPin: SetupView? = null
        while (pinPass <= 12 && android.os.SystemClock.elapsedRealtime() < pinDeadline) {
            val sample = readSetup(expectedWindowId = preWindowId, maxWalkAttempts = 1, deadlineElapsed = pinDeadline)
            val why = sample?.pairEditorProblem() ?: if (sample == null) "no snapshot" else null
            pinTrace.append("pass#").append(pinPass).append(": ").append(why ?: "full Pair editor visible").append('\n')
            if (sample?.complete == true && why == null && android.os.SystemClock.elapsedRealtime() < pinDeadline) {
                pairPin = sample
                break
            }
            if (pinPass == 12 || android.os.SystemClock.elapsedRealtime() >= pinDeadline) break
            val viewport = sample?.ve
            if (sample?.complete == true && viewport != null && !viewport.isEmpty) {
                val editor = sample.pairEditorBounds()
                val amount = viewport.height() / 8
                // Normally move toward the fields below; recover upward on an
                // observed top clip or every third unlocated editor sample.
                val up = editor?.top?.let { it <= viewport.top + 1 } ?: (pinPass % 3 == 2)
                val x = viewport.centerX()
                val y0 = viewport.centerY() + if (up) -amount else amount
                val y1 = viewport.centerY() + if (up) amount else -amount
                if (amount > 0 && android.os.SystemClock.elapsedRealtime() < pinDeadline) {
                    val injected = device.swipe(x, y0, x, y1, 45)
                    pinTrace.append("swipe y=").append(y0).append("->").append(y1)
                        .append(" injected=").append(injected).append('\n')
                }
            }
            val pause = (pinDeadline - android.os.SystemClock.elapsedRealtime()).coerceAtMost(250L)
            if (pause > 0L) Thread.sleep(pause)
            pinPass++
        }
        if (pairPin == null) {
            device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-pin-fail.png"))
            device.dumpWindowHierarchy(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-pin-fail.xml"))
            try { java.io.File(ctx.getExternalFilesDir(null), "bm-setup-pin-fail.trace.txt").writeText(pinTrace.toString()) } catch (e: Exception) {}
        }
        assertNotNull("pair-code entry not fully visible immediately before the address clears the selection: ${pinTrace.toString().takeLast(1800)}", pairPin)
        assertTrue("pair card body missing - selection not standing before the clear",
            device.hasObject(By.textContains(PAIR_CARD_BODY)))
        // Same-viewport precondition (test-proof strategy, no scrolling proof needed). ONE accessibility
        // tree read (readSetup) must show the address label, the "Use this address" button (label AND its
        // 48dp tile) and the pair-code label, all fully inside the effective viewport Ve, where V is the one container
        // (scrollable, or the Compose ScrollView class) shared by the address label and the button label (two nested common
        // containers are ambiguous and fail) and Ve is V's rect intersected with the window and every ancestor's bounds. Small
        // swipes may only be used to REACH that state; nothing after typing scrolls. If it cannot be established, fail closed.
        val typed = "192.0.2.20"
        var before: SetupView? = null
        var nudges = 0
        // Bounds-aware reach (run 46148367239: the read showed the address label and button inside Ve but the pair-code label
        // below the fold, and eight fixed 15% swipes never reached it). Each pass reads the tree, derives the distance from the
        // real bounds and the one permitted direction, and records what it saw and did, so a failure message carries the
        // trace (which swipe changed what). A swipe that would push the address label or button tile out of Ve is refused:
        // that is reported as a layout fact (the two cannot share the viewport), never swiped anyway.
        val trace = StringBuilder()
        val dp = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        // Uniqueness cannot be proven from a partial walk (an unreadable subtree could hold a duplicate), so the three texts are
        // also counted through UiAutomator's own query, an independent traversal: each must match exactly one node.
        fun uniqueTexts(): Boolean = try {
            listOf("Or type the PC's address:", "Use this address", PAIR_CODE_LABEL).all { device.findObjects(By.text(it)).size == 1 }
        } catch (e: Exception) { false }
        val viewportDeadline = android.os.SystemClock.elapsedRealtime() + 18000L
        fun viewportTimeLeft() = viewportDeadline - android.os.SystemClock.elapsedRealtime()
        fun pauseViewport(millis: Long) {
            val time = viewportTimeLeft().coerceAtMost(millis)
            if (time > 0L) Thread.sleep(time)
        }
        fun readPreViewport() = readSetup(expectedWindowId = preWindowId, deadlineElapsed = viewportDeadline)
        var acceptedStable: SetupView? = null
        var finalRead: SetupView? = null
        while (nudges <= 10 && viewportTimeLeft() > 0L) {
            before = readPreViewport()
            trace.append("read#").append(nudges).append(": ")
                .append(if (before == null) "no snapshot" else before.describe()).append(" problem=")
                .append(if (before == null) "n/a" else before.preconditionProblem()?.substringBefore(": complete=")).append('\n')
            if (before != null && before.preconditionProblem() == null && (before.complete || uniqueTexts())) {
                // Run 46154390375: read#0 satisfied the precondition, then the very next read (the final gate) found the
                // pair-code label gone, and the saved hierarchy mixed scrolled and unscrolled positions, so the page
                // was still moving or the tree was mid-update (cause not observed).
                val b0: SetupView = before
                // Four fresh samples spaced apart must keep the whole
                // geometry. A fifth, final read must independently agree.
                device.waitForIdle(viewportTimeLeft().coerceAtLeast(0L))
                var stable = true
                val samples = StringBuilder()
                for (k in 0 until 4) {
                    if (viewportTimeLeft() < 250L) { stable = false; break }
                    pauseViewport(250L)
                    val again = readPreViewport()
                    val same = again != null && again.preconditionProblem() == null &&
                        again.samePreGeometry(b0) && viewportTimeLeft() > 0L
                    samples.append(" s").append(k).append("=").append(same)
                    if (!same) { stable = false; break }
                }
                trace.append("settle-check#").append(nudges).append(": stable=").append(stable).append(samples).append('\n')
                if (stable && viewportTimeLeft() > 0L) {
                    val finalCandidate = readPreViewport()
                    val finalProblem = when {
                        finalCandidate == null -> "no pinned final snapshot"
                        finalCandidate.preconditionProblem() != null -> finalCandidate.preconditionProblem()
                        !finalCandidate.complete && !uniqueTexts() -> "partial final tree and independent uniqueness not established"
                        !finalCandidate.samePreGeometry(b0) -> "final viewport/field geometry changed"
                        viewportTimeLeft() <= 0L -> "final snapshot finished after deadline"
                        else -> null
                    }
                    trace.append(" final=").append(finalProblem ?: "matches stable snapshot").append('\n')
                    if (finalCandidate != null && finalProblem == null) {
                        acceptedStable = b0
                        finalRead = finalCandidate
                        break
                    }
                }
                nudges++; continue
            }
            // Run 46156779127: read#0 came ~0.5 s after the swipe back to the top; the Compose tree was mid-update
            // (logcat "Null child 10/11", saved hierarchy mixes two scroll positions), so complete=false. With no usable
            // viewport the read cannot steer, so re-read (bounded by the same 10-pass budget); an incomplete walk that still
            // shows the viewport may steer the swipes (navigation only), and acceptance still needs the precondition (all three
            // nodes present inside Ve), the 4-sample check and the unchanged final gate.
            if (before == null || before.ve == null || before.ve.isEmpty) {
                device.waitForIdle(viewportTimeLeft().coerceAtLeast(0L)); pauseViewport(300L); nudges++; continue
            }
            val vr = before.ve
            val margin = Math.round(48 * dp)
            val f0 = before.f; val t0 = before.tile
            val pairBounds = before.pairEditorBounds() ?: before.l.firstOrNull()?.rect
            var dy = 0   // positive = scroll content UP (finger moves up, reveals what is below)
            if (f0 == null && pairBounds != null) dy = -Math.round(vr.height() * 0.25f)       // label below visible, address above: go up
            else if (f0 == null) dy = -Math.round(vr.height() * 0.25f)                  // address not visible: go up toward the top
            else if (pairBounds == null) dy = Math.round(vr.height() * 0.2f)                    // label below the fold: go down
            else if (pairBounds.bottom >= vr.bottom - 1) dy = pairBounds.bottom - vr.bottom + margin
            else if (pairBounds.top <= vr.top + 1) dy = pairBounds.top - vr.top - margin
            else if (t0 != null && t0.bottom > vr.bottom) dy = t0.bottom - vr.bottom + margin
            else if (f0.rect.top <= vr.top + 1) dy = f0.rect.top - vr.top - margin
            // Headroom: scrolling down by dy moves the address label up by dy; keep it strictly inside with a margin.
            if (dy > 0 && f0 != null) {
                val room = f0.rect.top - vr.top - margin
                if (room <= 0) { trace.append("REFUSED: no headroom to scroll down (address label top=").append(f0.rect.top)
                    .append(" Ve top=").append(vr.top).append(")\n"); break }
                if (dy > room) dy = room
            }
            if (dy == 0) { trace.append("no direction derived from bounds\n"); break }
            val x = device.displayWidth / 2
            val y0 = if (dy > 0) vr.bottom - margin * 2 else vr.top + margin * 2
            val y1 = y0 - dy
            val steps = Math.max(40, Math.abs(dy) / 6)
            trace.append("swipe#").append(nudges).append(": dy=").append(dy).append(" y ").append(y0).append("->").append(y1)
                .append(" steps=").append(steps).append('\n')
            if (viewportTimeLeft() <= 0L) break
            device.swipe(x, y0, x, y1, steps)
            device.waitForIdle(viewportTimeLeft().coerceAtLeast(0L))
            pauseViewport(500L)
            nudges++
        }
        val preWhy = if (acceptedStable == null || finalRead == null)
            "no accepted stable pinned snapshot with matching fresh final geometry" else null
        if (preWhy != null) {
            run {
                try { device.dumpWindowHierarchy(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-viewport-trace.xml")) } catch (e: Exception) {}
                try { java.io.File(ctx.getExternalFilesDir(null), "bm-setup-viewport-trace.txt").writeText(trace.toString()) } catch (e: Exception) {}
                device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-viewport-fail.png"))
            }
            fail("same-viewport precondition not established before typing (fail closed): $preWhy | trace: ${trace.toString().take(3500)}")
        }
        val pre = requireNotNull(finalRead)
        // Resolve the manual field by its position between its own label and button
        // in one current accessibility tree. Do not keep UiObject2s across updates
        // or identify it as the first EditText (the PIN is another EditText).
        val setupWindowId: Int? = preWindowId
        var addressStage = "not queried"
        fun <T> withManualAddress(use: (AccessibilityNodeInfo, AccessibilityNodeInfo) -> T): T? {
            val nodes = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AccessibilityNodeInfo, Boolean>())
            fun track(node: AccessibilityNodeInfo?) = node?.also { nodes.add(it) }
            try {
                addressStage = "setup window unavailable"
                val active = track(automation.rootInActiveWindow)
                val pinned = setupWindowId
                val root = if (active != null && active.packageName?.toString() == ctx.packageName &&
                    (pinned == null || active.windowId == pinned)) {
                    active
                } else if (pinned != null) {
                    // Focusing the editor can hand the active-window role to the IME.
                    // Use only the application window already pinned by the anchored field.
                    val windows = automation.windows
                    try {
                        track(windows.singleOrNull { it.id == pinned &&
                            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }?.root)
                    } finally {
                        @Suppress("DEPRECATION")
                        if (android.os.Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
                    }
                } else null
                if (root == null || root.packageName?.toString() != ctx.packageName ||
                    (pinned != null && root.windowId != pinned)) return null
                // Native by-text lookup returned zero for both anchors on this
                // app root while direct enumeration found both on the emulator.
                // Walk the same loaned root; never certify uniqueness from a
                // partial tree. Match only exact visible text from this app.
                addressStage = "manual address anchor tree incomplete"
                val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
                pending.add(root)
                var edges = 0
                val labels = mutableListOf<AccessibilityNodeInfo>()
                val buttons = mutableListOf<AccessibilityNodeInfo>()
                while (pending.isNotEmpty()) {
                    val node = pending.removeFirst()
                    if (node.packageName?.toString() == ctx.packageName && node.isVisibleToUser) {
                        when (node.text?.toString()) {
                            "Or type the PC's address:" -> labels.add(node)
                            "Use this address" -> buttons.add(node)
                        }
                    }
                    for (i in 0 until node.childCount) {
                        if (edges == 256) return null
                        edges++
                        val child = track(node.getChild(i)) ?: return null
                        pending.add(child)
                    }
                }
                addressStage = "manual label or confirmation not uniquely visible (label=${labels.size}, confirmation=${buttons.size})"
                val label = labels.singleOrNull() ?: return null
                val button = buttons.singleOrNull() ?: return null
                addressStage = "manual label and confirmation do not share a section"
                val section = track(label.parent) ?: return null
                // The button text is wrapped by Compose. Require its ancestry to
                // reach the label's actual section, not just fall below it on screen.
                val sameSection = generateSequence(track(button.parent)) { track(it.parent) }
                    .take(12).any { it == section }
                if (!sameSection) return null
                addressStage = "manual field not uniquely editable between its anchors"
                val labelBounds = Rect().also(label::getBoundsInScreen)
                val buttonBounds = Rect().also(button::getBoundsInScreen)
                if (labelBounds.isEmpty || buttonBounds.isEmpty) return null
                val matches = (0 until section.childCount).mapNotNull { track(section.getChild(it)) }.filter { node ->
                    val box = Rect().also(node::getBoundsInScreen)
                    node.packageName?.toString() == ctx.packageName && node.isVisibleToUser &&
                        node.className?.toString() == "android.widget.EditText" && node.isEditable && node.isEnabled &&
                        !box.isEmpty && box.top >= labelBounds.bottom && box.bottom <= buttonBounds.top &&
                        box.left < labelBounds.right && labelBounds.left < box.right &&
                        box.left <= buttonBounds.centerX() && buttonBounds.centerX() < box.right
                }
                val field = matches.singleOrNull() ?: return null
                return use(field, button)
            } finally {
                // API 33 removed AccessibilityNodeInfo pooling; release only on older devices.
                @Suppress("DEPRECATION")
                if (android.os.Build.VERSION.SDK_INT < 33) nodes.forEach { it.recycle() }
            }
        }
        // Tap only the center of the currently anchored manual field. The tap can
        // recreate the tree and open the keyboard, so never reuse that node to
        // check focus or edit. Do not tap the PIN or click "Use this address" here.
        val focusDeadline = android.os.SystemClock.elapsedRealtime() + 4000L
        var tapped = false
        var focused = false
        do {
            focused = withManualAddress { field, _ ->
                addressStage = "manual field did not gain input focus"
                if (field.isFocused) true else {
                    if (!tapped) {
                        val box = Rect().also(field::getBoundsInScreen)
                        tapped = device.click(box.centerX(), box.centerY())
                        if (!tapped) addressStage = "manual field center tap was not injected"
                    }
                    false
                }
            } == true
            if (!focused) Thread.sleep(100)
        } while (!focused && android.os.SystemClock.elapsedRealtime() < focusDeadline)
        assertTrue("manual address field gained input focus in a fresh anchored read: $addressStage", focused)
        val setText = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, typed)
        }
        val writeDeadline = android.os.SystemClock.elapsedRealtime() + 4000L
        var written = false
        do {
            written = withManualAddress { field, _ ->
                addressStage = "anchored manual field refresh failed"
                if (!field.refresh()) false else {
                    addressStage = "refreshed manual field was not visible, editable, enabled and focused"
                    if (!field.isVisibleToUser || !field.isEditable || !field.isEnabled || !field.isFocused) false else {
                        addressStage = "focused manual field ACTION_SET_TEXT returned false"
                        field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setText)
                    }
                }
            } == true
            if (!written) Thread.sleep(100)
        } while (!written && android.os.SystemClock.elapsedRealtime() < writeDeadline)
        assertTrue("manual address field accepted text before the pair-gate assertions: $addressStage", written)
        // Read the same anchored field from a new tree on every attempt, since
        // setting text removes the selected-PC section and can recreate the node.
        fun imeWindowState(): Boolean? {
            val pinned = setupWindowId ?: return null
            val windows = automation.windows
            try {
                if (windows.count {
                    it.id == pinned && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION
                } != 1) return null
                return windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            } finally {
                @Suppress("DEPRECATION")
                if (android.os.Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
            }
        }
        fun imeShown(stage: String): Boolean = checkNotNull(imeWindowState()) {
            "$stage: pinned app window not uniquely readable"
        }
        fun elapsed() = android.os.SystemClock.elapsedRealtime()
        fun pauseWithin(deadline: Long, maxMillis: Long) {
            val left = (deadline - elapsed()).coerceAtMost(maxMillis)
            if (left > 0L) Thread.sleep(left)
        }
        fun pinnedRead(deadline: Long): SetupView? {
            if (elapsed() >= deadline) return null
            val id = requireNotNull(setupWindowId)
            val view = readSetup(expectedWindowId = id, maxWalkAttempts = 1, deadlineElapsed = deadline)
            return view?.takeIf { elapsed() < deadline }
        }
        class ImePhase(val deadline: Long) { var hideRequested = false }
        fun requestAppImeHide(deadline: Long): Boolean {
            val done = java.util.concurrent.CountDownLatch(1)
            val requested = java.util.concurrent.atomic.AtomicBoolean(false)
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            if (!main.post {
                try {
                    if (elapsed() >= deadline) return@post
                    val resumed = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                        .filterIsInstance<MainActivity>().singleOrNull() ?: return@post
                    if (resumed.packageName != ctx.packageName || resumed.isFinishing ||
                        resumed.isDestroyed || !resumed.hasWindowFocus()) return@post
                    val view = resumed.window.decorView
                    val ime = android.view.WindowInsets.Type.ime()
                    if (!view.isAttachedToWindow || view.windowToken == null ||
                        view.rootWindowInsets?.isVisible(ime) != true) return@post
                    val controller = view.windowInsetsController ?: return@post
                    if (elapsed() < deadline) {
                        controller.hide(ime)
                        requested.set(true)
                    }
                } finally { done.countDown() }
            }) return false
            val remaining = deadline - elapsed()
            return remaining > 0L && done.await(remaining, java.util.concurrent.TimeUnit.MILLISECONDS) && requested.get()
        }
        // One app-window-scoped hide per logical phase, never global Back.
        // Polling and settling use that phase's existing monotonic deadline.
        fun settleWithoutIme(stage: String, phase: ImePhase) {
            var quietSamples = 0
            while (quietSamples < 3 && elapsed() < phase.deadline) {
                if (imeShown(stage)) {
                    quietSamples = 0
                    if (!phase.hideRequested) phase.hideRequested = requestAppImeHide(phase.deadline)
                } else quietSamples++
                if (quietSamples < 3) {
                    val remaining = phase.deadline - elapsed()
                    if (remaining < 120L) break
                    Thread.sleep(120)
                }
            }
            assertTrue("$stage: keyboard did not remain absent (quietSamples=$quietSamples, appHide=${phase.hideRequested})",
                quietSamples == 3 && !imeShown(stage) && elapsed() < phase.deadline)
        }
        val readbackPhase = ImePhase(elapsed() + 3000L)
        settleWithoutIme("before exact address readback", readbackPhase)
        var readBack: String? = null
        while (readBack != typed && elapsed() < readbackPhase.deadline) {
            if (imeShown("exact address readback")) {
                settleWithoutIme("keyboard returned before exact readback", readbackPhase)
            }
            val candidate = withManualAddress { field, _ -> field.text?.toString() }
            val unobscured = !imeShown("after exact address readback")
            if (elapsed() >= readbackPhase.deadline) break
            readBack = if (unobscured) candidate else null
            if (readBack != typed) pauseWithin(readbackPhase.deadline, 100L)
        }
        assertEquals("192.0.2.20", readBack)
        // Same async timing class as the setText read-back above: typing the address
        // clears the selection, which removes the pair card, but the accessibility
        // SetText -> onValueChange -> recomposition chain is several asynchronous hops
        // and a one-shot gone-window can land inside them on a loaded emulator
        // (run 45424136265 on the old tree; runs 45547260244 / 45549797139 on the new
        // one - the identical class passes in the lighter focused-ui job and fails only
        // here, last suite on a hot device). The 10s figure is a worst-case CI wait
        // budget for the condition (matching this file's other transition budgets),
        // not a product-latency measurement; a healthy transition converges in the
        // first slices. The positive control (pairCodeEntryPresenceTracksSelection)
        // pins the same selector and gone poll from the presence side.
        // Keyboard absence is checked again around each proof sample, without
        // scrolling. A clipped viewport cannot satisfy the absence proof.
        val proofPhase = ImePhase(elapsed() + 10000L)
        settleWithoutIme("before no-scroll selection proof", proofPhase)
        // Verdict, from fresh single-tree reads only, no scrolling. The bug (typing does not clear the
        // selection) keeps chosen set, which (SetupScreen L267-269 and L273) shows a "Selected: host:port" row
        // 8dp under the button tile AND the pair card. Both absent is required. Absence only counts when
        // the region where the row would start is observably inside the viewport in the SAME tree:
        // tile and address label fully inside Ve (top included), the same container (class, path, rect) and window as before
        // typing (its scrollable flag may differ: the page can fit once the card is gone), the typed text present in the field, and
        // the full first line of the row (address-label height as the same-13sp-style stand-in, +4 px for rounding) between Ve's
        // top and bottom. A missing scrollable flag is never read as "fits": the arithmetic is.
        // Geometry is re-read on every tick; a missing node or violated condition is an invalid tick,
        // never a pass, and a timeout fails. Two consecutive equal reads are required. This is a
        // conservative visibility HEURISTIC: Compose/UiAutomator exposure of clipped nodes is unproven,
        // so nothing here claims a false PASS is impossible; the clamp case may fail RED by design.
        var verdict: SetupView? = null
        var lastWhy = "no accessibility snapshot"
        var prevKey: String? = null
        while (verdict == null && elapsed() < proofPhase.deadline) {
            if (imeShown("before no-scroll proof sample")) {
                prevKey = null
                settleWithoutIme("keyboard returned during no-scroll proof", proofPhase)
                continue
            }
            val now = pinnedRead(proofPhase.deadline)
            if (now == null || imeShown("after no-scroll proof sample") || elapsed() >= proofPhase.deadline) {
                prevKey = null; pauseWithin(proofPhase.deadline, 250L); continue
            }
            val why = now.postProblem(typed, pre)
            if (why != null) { lastWhy = why; prevKey = null; pauseWithin(proofPhase.deadline, 250L); continue }
            if (now.selected.isNotEmpty() || now.l.isNotEmpty()) {
                lastWhy = "still shown after typing: Selected rows=${now.selected.size}, pair-code labels=${now.l.size}; ${now.describe()}"
                prevKey = null; pauseWithin(proofPhase.deadline, 250L); continue
            }
            val key = now.describe()
            if (key == prevKey && elapsed() < proofPhase.deadline) verdict = now
            else { prevKey = key; pauseWithin(proofPhase.deadline, 250L) }
        }
        assertNotNull("address typing did not clear the selection, or the absence was not observable: $lastWhy", verdict)
        fun foregroundWithoutIme(x: Float, y: Float): Boolean {
            val id = requireNotNull(setupWindowId)
            val windows = automation.windows
            try {
                val app = windows.singleOrNull { it.id == id &&
                    it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                val bounds = app?.let { Rect().also(it::getBoundsInScreen) }
                return app?.isActive == true && app.isFocused && bounds?.contains(x.toInt(), y.toInt()) == true &&
                    windows.none { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            } finally {
                @Suppress("DEPRECATION")
                if (android.os.Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() }
            }
        }
        // sendPointerSync targets the instrumented app UID on Android 14; it
        // can wait for window sync and its void return cannot prove delivery.
        // Require matching receipt on the specific resumed app window as well.
        fun appGesture(stage: String, phase: ImePhase, x: Float, fromY: Float, toY: Float, steps: Int) {
            val inst = InstrumentationRegistry.getInstrumentation()
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val installDone = java.util.concurrent.CountDownLatch(1)
            val restore = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
            val mask = java.util.concurrent.atomic.AtomicInteger(0)
            val eventDownAt = java.util.concurrent.atomic.AtomicLong(-1L)
            assertTrue("$stage: could not queue app-window input observer", main.post {
                try {
                    if (elapsed() >= phase.deadline) return@post
                    val resumed = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                        .filterIsInstance<MainActivity>().singleOrNull() ?: return@post
                    if (resumed.packageName != ctx.packageName || resumed.isFinishing ||
                        resumed.isDestroyed || !resumed.hasWindowFocus()) return@post
                    val window = resumed.window
                    if (!window.decorView.isAttachedToWindow || window.decorView.windowToken == null) return@post
                    val delegated = window.callback ?: return@post
                    val observer = object : android.view.Window.Callback by delegated {
                        override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
                            val expectedDown = eventDownAt.get()
                            val bit = if (expectedDown < 0 || event.downTime != expectedDown) 0
                                else when (event.actionMasked) {
                                    android.view.MotionEvent.ACTION_DOWN ->
                                        if (kotlin.math.abs(event.rawX - x) < 2f && kotlin.math.abs(event.rawY - fromY) < 2f) 1 else 0
                                    android.view.MotionEvent.ACTION_UP ->
                                        if (kotlin.math.abs(event.rawX - x) < 2f && kotlin.math.abs(event.rawY - toY) < 2f) 2 else 0
                                    android.view.MotionEvent.ACTION_CANCEL -> 4
                                    else -> 0
                                }
                            val handled = delegated.dispatchTouchEvent(event)
                            if (bit != 0) mask.getAndUpdate { it or bit }
                            return handled
                        }
                    }
                    window.callback = observer
                    restore.set { if (window.callback === observer) window.callback = delegated }
                } finally { installDone.countDown() }
            })
            fun send(action: Int, y: Float) {
                val event = android.view.MotionEvent.obtain(eventDownAt.get(), android.os.SystemClock.uptimeMillis(), action, x, y, 0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                try { inst.sendPointerSync(event) } finally { event.recycle() }
            }
            var touched = false
            var finished = false
            var lastY = fromY
            try {
                val remaining = phase.deadline - elapsed()
                assertTrue("$stage: focused app-window input observer unavailable",
                    remaining > 0L && installDone.await(remaining, java.util.concurrent.TimeUnit.MILLISECONDS) && restore.get() != null)
                assertTrue("$stage: pinned app window not focused or keyboard present", foregroundWithoutIme(x, fromY))
                assertTrue("$stage: deadline reached before input", elapsed() < phase.deadline)
                eventDownAt.set(android.os.SystemClock.uptimeMillis())
                touched = true
                send(android.view.MotionEvent.ACTION_DOWN, fromY)
                assertEquals("$stage: exact DOWN did not reach the observed app window", 1, mask.get())
                for (i in 1 until steps) {
                    assertTrue("$stage: deadline reached during input", elapsed() < phase.deadline)
                    lastY = fromY + (toY - fromY) * i / steps
                    send(android.view.MotionEvent.ACTION_MOVE, lastY)
                    pauseWithin(phase.deadline, 5L)
                }
                assertTrue("$stage: deadline reached before UP", elapsed() < phase.deadline)
                send(android.view.MotionEvent.ACTION_UP, toY)
                finished = mask.get() == 3
                assertTrue("$stage: exact uncanceled DOWN and UP did not reach the observed app window (mask=${mask.get()})", finished)
                assertTrue("$stage: app-window touch receipt arrived after the phase deadline", elapsed() < phase.deadline)
            } finally {
                try {
                    if (touched && !finished) runCatching { send(android.view.MotionEvent.ACTION_CANCEL, lastY) }
                } finally {
                    // FIFO on the same main handler also covers a timed-out install.
                    main.post { restore.get()?.invoke() }
                }
            }
        }
        fun isVisibleTarget(view: SetupView?, target: String): Boolean {
            if (view?.complete != true) return false
            return if (target == PAIR_CODE_LABEL) view.l.any { it.visible && !it.rect.isEmpty }
                else view.bt?.let { it.visible && !it.rect.isEmpty } == true
        }
        fun guardedRevealSwipe(stage: String, target: String, divisor: Int, phase: ImePhase) {
            settleWithoutIme(stage, phase)
            if (isVisibleTarget(pinnedRead(phase.deadline), target)) return
            val width = device.displayWidth
            val height = device.displayHeight
            appGesture(stage, phase, width / 2f, height * 4f / 5f, height.toFloat() / divisor, 20)
            val unobscured = !imeShown(stage)
            assertTrue("$stage: keyboard present or deadline reached after reveal", unobscured && elapsed() < phase.deadline)
        }
        val confirmationPhase = ImePhase(elapsed() + 6000L)
        var revealAttempts = 0
        while (revealAttempts < 3 && elapsed() < confirmationPhase.deadline &&
            !isVisibleTarget(pinnedRead(confirmationPhase.deadline), "Use this address")) {
            guardedRevealSwipe("reveal confirmation", "Use this address", 3, confirmationPhase)
            revealAttempts++
            pauseWithin(confirmationPhase.deadline, 250L)
        }
        settleWithoutIme("before confirmation tap", confirmationPhase)
        // Full same-section address anchor, exact editor text, real physical tap.
        var tapBounds: Rect? = null
        while (tapBounds == null && elapsed() < confirmationPhase.deadline) {
            if (imeShown("confirmation lookup")) settleWithoutIme("confirmation lookup", confirmationPhase)
            val candidate = withManualAddress { field, button ->
                if (field.text?.toString() == typed && button.isEnabled)
                    Rect().also(button::getBoundsInScreen).takeUnless { it.isEmpty } else null
            }
            if (elapsed() >= confirmationPhase.deadline) break
            tapBounds = candidate
            if (tapBounds == null) pauseWithin(confirmationPhase.deadline, 100L)
        }
        val tap = requireNotNull(tapBounds) { "exact-address confirmation not visible on the pinned app window" }
        appGesture("confirmation tap", confirmationPhase, tap.centerX().toFloat(), tap.centerY().toFloat(), tap.centerY().toFloat(), 1)
        // This is observation only. An offscreen Selected row can be temporarily
        // absent from accessibility, so the existing positive control still rules.
        val expectedSelected = "Selected: $typed:${HelperClient.DEFAULT_PORT}"
        fun noteConfirmation(stage: String, deadline: Long) {
            // Single pinned-root snapshot, with no UiDevice idle wait or retry.
            runCatching {
                val now = pinnedRead(deadline)
                if (now?.complete != true) android.util.Log.i("BMAddressSetup", "$stage: snapshot unavailable")
                else android.util.Log.i("BMAddressSetup", "$stage: selectedVisible=" +
                    now.selected.any { it.text == expectedSelected } + " pairVisible=" +
                    now.l.isNotEmpty() + " ime=" + (imeWindowState()?.toString() ?: "unreadable"))
            }.onFailure { android.util.Log.i("BMAddressSetup", "$stage: snapshot unavailable") }
        }
        val pairPhase = ImePhase(elapsed() + 10000L)
        noteConfirmation("immediately after confirmation tap", pairPhase.deadline)
        var pairShown = false
        while (!pairShown && elapsed() < pairPhase.deadline) {
            pauseWithin(pairPhase.deadline, 700L)
            pairShown = isVisibleTarget(pinnedRead(pairPhase.deadline), PAIR_CODE_LABEL) && elapsed() < pairPhase.deadline
            if (!pairShown && elapsed() < pairPhase.deadline) {
                guardedRevealSwipe("reveal Pair card", PAIR_CODE_LABEL, 2, pairPhase)
                noteConfirmation("after Pair reveal attempt", pairPhase.deadline)
            }
        }
        if (!pairShown) {
            device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-confirmed-address-fail.png"))
            device.dumpWindowHierarchy(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-confirmed-address-fail.xml"))
        }
        assertTrue("Pair code label not observed on the pinned app window before the reveal deadline", pairShown)
        // Positive control for the verdict above, through the SAME routine and the SAME containment
        // rules (readSetup / SetupView): in the confirmed-address state exactly one non-empty
        // "Selected:" row and the pair-code label are observed inside V with the typed text in the
        // field. Without this, the absence read above would not show that it can see the row at all.
        var control: SetupView? = null
        var controlWhy = "no accessibility snapshot"
        val controlPhase = ImePhase(elapsed() + 6000L)
        settleWithoutIme("before positive control", controlPhase)
        while (control == null && elapsed() < controlPhase.deadline) {
            if (imeShown("before positive control sample")) settleWithoutIme("positive control", controlPhase)
            val now = pinnedRead(controlPhase.deadline)
            val unobscured = !imeShown("after positive control sample")
            controlWhy = now?.controlProblem(typed, expectedSelected, pre) ?: "no accessibility snapshot"
            if (now != null && unobscured && controlWhy == "ok" && elapsed() < controlPhase.deadline) control = now
            else pauseWithin(controlPhase.deadline, 300L)
        }
        assertNotNull("positive control failed: $controlWhy", control)
        device.takeScreenshot(java.io.File(ctx.getExternalFilesDir(null), "bm-setup-selected-address.png"))
    }

    @Test fun pendingAutomaticSetupHasDoneAndNoManualVlcFields() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        ctx.startActivity(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .putExtra("screen", "setup").putExtra("vlcpending", "true"))
        // Pairing-fix design: once the paired card is up, the Find/address cards are gone
        // (success replaces them). A clean automatic setup auto-closes now, but the
        // VLC-pending demo keeps its card and Done because the note matters.
        assertTrue(device.wait(Until.hasObject(By.text("\u2713 Paired with MY-PC")), 10000))
        assertTrue(device.hasObject(By.text("VLC remote control is set up")))
        assertFalse(device.hasObject(By.text(SETUP_TITLE)))
        assertFalse(device.hasObject(By.text("Or type the PC's address:")))
        // Done sits at the very bottom of the scroll (paired card below the pair
        // section). Run 46097348603 proved the flow correct and the budget short:
        // Done entered the tree one settle after the 7th swipe (failure pixels show
        // it on screen; the recurrence dump lists it). Check again after each
        // settle, and allow up to 12 nudges on a hot emulator - same worst-case CI
        // budget style as this file's other transition waits, all negative asserts
        // still run every iteration.
        var foundDone = false
        var doneNudges = 0
        while (!foundDone && doneNudges < 12) {
            assertFalse(device.hasObject(By.text("VLC password")))
            assertFalse(device.hasObject(By.text("Turn on VLC's web remote")))
            assertFalse(device.hasObject(By.text("Set the password by hand instead")))
            assertFalse(device.hasObject(By.text("Hide the manual setup")))
            if (device.hasObject(By.text("Done"))) { foundDone = true; break }
            device.swipe(device.displayWidth / 2, device.displayHeight * 4 / 5,
                device.displayWidth / 2, device.displayHeight / 4, 25)
            device.waitForIdle()
            // Run 46159588834: after 12 back-to-back swipes the failure-time hierarchy still showed the top of the page
            // (no Done) while the same-moment screenshot showed Done on screen, and the paired capture 4177 ms later
            // listed Done. The tree lags a scroll and converges once input stops, so poll for it (returns as soon as
            // it is present) instead of one 300 ms look followed by the next swipe. Still fails if Done never appears.
            if (device.wait(Until.hasObject(By.text("Done")), 5000)) foundDone = true
            doneNudges++
        }
        assertTrue("Automatic deferred setup still needs a Done action", foundDone)
        // The loop ends as soon as Done is found, so when Done is reached by swiping, the negatives above last ran on a page
        // without Done. Re-assert them now, on the page where Done is present (the tree has just shown it, so it has caught up).
        device.waitForIdle()
        assertFalse(device.hasObject(By.text("VLC password")))
        assertFalse(device.hasObject(By.text("Turn on VLC's web remote")))
        assertFalse(device.hasObject(By.text("Set the password by hand instead")))
        assertFalse(device.hasObject(By.text("Hide the manual setup")))
    }

    /** Text ink in a screen region, self-calibrating: background = 5th-percentile
     *  luminance of the region, ink = pixels more than 40 above the background.
     *  Null when the frame cannot be captured, decoded, or the bounds fall outside
     *  the frame - the caller fails loud, never vacuously. */
    private fun regionInk(device: UiDevice, probe: java.io.File, bounds: Rect): Int? {
        if (!device.takeScreenshot(probe)) return null
        val bmp = android.graphics.BitmapFactory.decodeFile(probe.absolutePath) ?: return null
        val w = bounds.width(); val h = bounds.height()
        if (w <= 0 || h <= 0 || bounds.left < 0 || bounds.top < 0 ||
            bounds.right > bmp.width || bounds.bottom > bmp.height) { bmp.recycle(); return null }
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, bounds.left, bounds.top, w, h)
        bmp.recycle()
        val lums = IntArray(px.size) { i ->
            val c = px[i]
            (299 * (c shr 16 and 0xFF) + 587 * (c shr 8 and 0xFF) + 114 * (c and 0xFF)) / 1000
        }
        val bg = lums.sorted()[lums.size / 20]
        return lums.count { it > bg + 40 }
    }

    // ---- single-tree reads (one getRootInActiveWindow walk per call; nothing is cached between calls) ----

    private class N(val info: AccessibilityNodeInfo, val parent: N?, val idx: Int) {
        val rect = Rect().also { info.getBoundsInScreen(it) }
        val text: String? = info.text?.toString()
        val cls: String? = info.className?.toString()
        val scrollable = info.isScrollable
        val visible = info.isVisibleToUser
        fun ancestors(): List<N> { val out = ArrayList<N>(); var p = parent; while (p != null) { out.add(p); p = p.parent }; return out }
        /** Viewport container candidates: a node that reports scrollable, OR the Compose scroll container class (a verticalScroll
         *  Column whose content fits reports scrollable=false but is still the clip box; seen in BingeMote run 45570170741's dump). */
        fun containerAncestors(): List<N> = ancestors().filter { it.scrollable || it.cls == SCROLL_VIEW_CLASS }
        /** Child-index path from the root (root = empty), identical for the same container in another walk of the same screen. */
        fun path(): List<Int> { val out = ArrayList<Int>(); var n: N? = this; while (n?.parent != null) { out.add(0, n.idx); n = n.parent }; return out }
    }

    /** Walks the whole tree. Returns false if ANY node could not be read (a null child or the depth cap),
     *  because an absence read from an incomplete walk proves nothing; callers must treat that tick as invalid. */
    private fun walk(info: AccessibilityNodeInfo, parent: N?, out: MutableList<N>, depth: Int, idx: Int,
                     deadlineElapsed: Long = Long.MAX_VALUE): Boolean {
        if (android.os.SystemClock.elapsedRealtime() >= deadlineElapsed) return false
        val n = N(info, parent, idx); out.add(n)
        if (depth > 60) return info.childCount == 0
        var complete = true
        for (i in 0 until info.childCount) {
            if (android.os.SystemClock.elapsedRealtime() >= deadlineElapsed) return false
            val c = info.getChild(i)
            if (c == null) { complete = false; continue }
            if (!walk(c, n, out, depth + 1, i, deadlineElapsed)) complete = false
        }
        return complete
    }

    private class SetupView(
        val window: Rect, val f: N?, val bt: N?, val l: List<N>, val selected: List<N>,
        val fieldText: String?, val v: N?, val vProblem: String?, val tile: Rect?, val tileSource: String,
        val density: Float, val complete: Boolean,
        /** Effective viewport: V's rect intersected with the window and EVERY ancestor's bounds up to the root (what can be seen). */
        val ve: Rect?,
        /** Stable container identity: class, root-to-V child-index path, rect. Deliberately NOT the scrollable flag (it may flip
         *  when the content shrinks or grows, a healthy transition); each snapshot's own flag is read truthfully. */
        val vId: String?,
        /** Full fingerprint for "two consecutive equal reads": identity + this snapshot's scrollable flag + window + all ancestor rects + Ve. */
        val vFp: String?,
    ) {
        fun describe() = "complete=$complete window=${rs(window)} V=${rs(v?.rect)} Ve=${rs(ve)} Vfp=${vFp} F=${rs(f?.rect)} tile=${rs(tile)}($tileSource) " +
            "L=${rs(l.firstOrNull()?.rect)} sel=${selected.size} field='${fieldText}'"
        private fun inside(r: Rect, v: Rect) = r.left >= v.left && r.right <= v.right && r.top >= v.top && r.bottom <= v.bottom && r.height() > 0
        // Text nodes sit inside layout padding, so a node that is only partly visible (its reported
        // bounds, if the framework clips them to the viewport, then lie ON the viewport edge) must not
        // count as fully inside: strict on every side. Used for the address label, the button label
        // and the card label, whose heights or centres the clearance arithmetic is derived from.
        private fun insideStrict(r: Rect, v: Rect) = r.left > v.left && r.right < v.right && r.top > v.top && r.bottom < v.bottom && r.height() > 0

        /** Common viewport checks (every tick, every state): complete walk (except before typing, see preconditionProblem), one unambiguous container, non-empty effective viewport. */
        private fun viewportProblem(requireComplete: Boolean = true): String? {
            if (requireComplete && !complete) return "accessibility tree walk incomplete (unreadable child or depth cap): ${describe()}"
            if (window.isEmpty) return "window bounds empty"
            if (v == null || ve == null) return "viewport not established ($vProblem): ${describe()}"
            if (ve.isEmpty) return "effective viewport empty (a failed check, not evidence that the row is absent): ${describe()}"
            return null
        }

        /** Before typing: label, button label and tile fully inside the effective viewport; the pair-code label present and inside it. */
        private fun pairEditor(): N? = l.singleOrNull()?.ancestors()?.firstOrNull { it.cls == "android.widget.EditText" }
        fun pairEditorBounds(): Rect? = pairEditor()?.rect
        fun samePreGeometry(other: SetupView): Boolean =
            window == other.window && vId == other.vId && vFp == other.vFp && ve == other.ve &&
                f?.rect == other.f?.rect && bt?.rect == other.bt?.rect && tile == other.tile && tileSource == other.tileSource &&
                l.singleOrNull()?.rect == other.l.singleOrNull()?.rect && pairEditorBounds() == other.pairEditorBounds()
        fun pairEditorProblem(): String? {
            val viewport = ve ?: return "Pair editor effective viewport unavailable"
            if (viewport.isEmpty) return "Pair editor effective viewport empty"
            val label = l.singleOrNull() ?: return "unique exact Pair-code placeholder not exposed"
            val editor = pairEditor() ?: return "Pair-code placeholder is not inside an EditText"
            if (!label.visible || !editor.visible) return "Pair placeholder or editor is not visible"
            val clip = Rect(viewport)
            for (ancestor in editor.ancestors()) {
                if (!clip.intersect(ancestor.rect)) return "Pair editor ancestors do not intersect the viewport"
            }
            val minHeight = Math.round(androidx.compose.material3.OutlinedTextFieldDefaults.MinHeight.value * density)
            // Newer Compose exposes the card's content column as its own node, exactly as wide as
            // the field: strict against the viewport, inclusive against the ancestors' bounds.
            if (editor.rect.height() < minHeight || !insideStrict(editor.rect, viewport) || !clip.contains(editor.rect) ||
                !insideStrict(label.rect, editor.rect)) {
                return "Pair editor clipped: field=${rs(editor.rect)} label=${rs(label.rect)} clip=${rs(clip)} minHeight=$minHeight"
            }
            return null
        }

        fun preconditionProblem(): String? {
            // CI publish runs #720-#722: the walk stayed complete=false across all passes while the address label, the button
            // label/tile and the pair-code label were all present with sane bounds (the tree has an unreadable child that is
            // not part of the checked rows). An incomplete walk cannot prove ABSENCE, but this precondition only asserts the
            // PRESENCE and bounds of three nodes, which a partial walk proves just as well: each is found exactly once
            // (duplicates make singleOrNull null, which fails closed below), its ancestor chain was read, and the 4-sample
            // stability check and the final gate still apply. Post-typing and control checks (absence claims) keep requiring
            // a complete walk.
            viewportProblem(requireComplete = false)?.let { return it }
            if (f == null) return "address label not found: ${describe()}"
            if (bt == null || tile == null) return "button label not found: ${describe()}"
            if (l.isEmpty()) return "pair-code label not found: ${describe()}"
            val vr = ve!!
            if (!insideStrict(f.rect, vr)) return "address label not strictly inside Ve (clipped or on the edge): ${describe()}"
            if (!insideStrict(bt.rect, vr)) return "button label not strictly inside Ve (clipped or on the edge): ${describe()}"
            if (!inside(tile, vr)) return "button tile not fully inside Ve: ${describe()}"
            if (!insideStrict(l[0].rect, vr)) return "pair-code label not strictly inside Ve (clipped or on the edge): ${describe()}"
            return pairEditorProblem()
        }

        /** After typing: the region where a still-present Selected row would start must be observable inside Ve. */
        fun postProblem(typed: String, pre: SetupView): String? {
            viewportProblem()?.let { return it }
            if (window != pre.window) return "window bounds changed: before=${rs(pre.window)} now=${rs(window)}"
            if (f == null || bt == null || tile == null) return "address label or button missing: ${describe()}"
            // Same container as before typing (class, child-index path, rect). The scrollable flag is NOT compared: typing removes the
            // pair card and the Selected row, so a page that scrolled before may legitimately fit now.
            if (vId != pre.vId) return "viewport container changed: before=${pre.vId} now=$vId"
            if (fieldText != typed) return "typed text not in the field in this tree (field='$fieldText')"
            val vr = ve!!
            if (!insideStrict(f.rect, vr)) return "address label not strictly inside Ve (clipped or on the edge): ${describe()}"
            if (!insideStrict(bt.rect, vr)) return "button label not strictly inside Ve (clipped or on the edge): ${describe()}"
            if (!inside(tile, vr)) return "button tile not fully inside Ve (top included): ${describe()}"
            // Row first-line height: the larger of the label heights read before and after typing, so a
            // label that read short in one tree cannot understate the clearance. Must be positive.
            val lineH = Math.max(f.rect.height(), pre.f!!.rect.height())
            if (lineH <= 0) return "address label height not positive: ${describe()}"
            val rowTop = tile.bottom + Math.round(8 * density)
            val rowBottom = rowTop + lineH + 4
            if (rowTop < vr.top || rowBottom > vr.bottom) return "first line of a would-be Selected row not observable inside Ve: rowTop=$rowTop rowBottom=$rowBottom Ve=${rs(vr)} scrollable=${v!!.scrollable} (button moved, clamp or scroll): ${describe()}"
            return null
        }

        /** Confirmed-address state: exactly one non-empty Selected row and the card label, inside Ve, in the SAME container as the verdict
         *  read. The control runs in its own truthful branch (the flag may differ: more content). It proves the routine finds the row with
         *  the same query inside Ve; it does not prove the verdict's no-scroll branch. */
        fun controlProblem(typed: String, expectedRow: String, pre: SetupView): String {
            viewportProblem()?.let { return it }
            if (window != pre.window) return "window bounds changed: before=${rs(pre.window)} now=${rs(window)}"
            if (vId != pre.vId) return "viewport container changed: before=${pre.vId} now=$vId"
            if (fieldText != typed) return "typed text not in the field (field='$fieldText')"
            if (selected.size != 1) return "Selected rows=${selected.size}: ${describe()}"
            val row = selected[0]
            if (row.text != expectedRow) return "Selected text '${row.text}' != '$expectedRow'"
            val vr = ve!!
            if (!inside(row.rect, vr)) return "Selected row not inside Ve: row=${rs(row.rect)} ${describe()}"
            if (l.isEmpty() || !insideStrict(l[0].rect, vr)) return "pair-code label not strictly inside Ve: ${describe()}"
            // Same containment the verdict relies on, so the control proves the routine can see the row
            // under the same rules (not at the verdict's scroll position, which it does not claim).
            if (f == null || bt == null || tile == null) return "address label or button missing: ${describe()}"
            if (!insideStrict(f.rect, vr) || !insideStrict(bt.rect, vr) || !inside(tile, vr))
                return "address label, button label or tile not inside Ve: ${describe()}"
            if (!insideStrict(row.rect, vr)) return "Selected row not strictly inside Ve: row=${rs(row.rect)} ${describe()}"
            return "ok"
        }
    }

    private fun readSetup(expectedWindowId: Int? = null, maxWalkAttempts: Int = 8,
                          deadlineElapsed: Long = Long.MAX_VALUE): SetupView? {
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        // A full-tree walk takes long enough on a loaded emulator to race Compose recomposition: a
        // child vanishes mid-walk ("Null child 10/11") and the tick would be invalid even though the
        // screen is fine. Re-walk from a FRESH root a bounded number of times so one transient race
        // no longer voids the pass; a walk that stays incomplete still fails closed below.
        var root: AccessibilityNodeInfo? = null
        var nodes = ArrayList<N>()
        var complete = false
        var walkAttempts = 0
        while (walkAttempts < maxWalkAttempts && !complete) {
            if (walkAttempts > 0) Thread.sleep(150)
            if (android.os.SystemClock.elapsedRealtime() >= deadlineElapsed) return null
            val r = ui.rootInActiveWindow ?: return null
            if (expectedWindowId != null && (r.windowId != expectedWindowId ||
                r.packageName?.toString() != InstrumentationRegistry.getInstrumentation().targetContext.packageName)) return null
            val ns = ArrayList<N>()
            complete = walk(r, null, ns, 0, 0, deadlineElapsed)
            root = r
            nodes = ns
            walkAttempts++
        }
        val window = Rect().also { root!!.getBoundsInScreen(it) }
        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        val f = nodes.filter { it.text == "Or type the PC's address:" }.singleOrNull()
        val bt = nodes.filter { it.text == "Use this address" }.singleOrNull()
        val l = nodes.filter { it.text == PAIR_CODE_LABEL }.sortedBy { it.rect.top }
        val selected = nodes.filter { it.text?.startsWith("Selected:") == true }
        val field = nodes.filter { it.cls == "android.widget.EditText" }.minByOrNull { it.rect.top }
        var v: N? = null
        var vProblem: String? = null
        var ve: Rect? = null
        var vId: String? = null
        var vFp: String? = null
        // V is resolved from the two nodes that are PRESENT in every state (address label and the button label); the pair-code label is
        // absent in the bug case and must not anchor anything. Exactly one container may be a common ancestor of the two (nested ones are
        // ambiguous and fail closed). There is never a window fallback.
        if (f == null || bt == null) vProblem = "address label or button not unique/present"
        else {
            val cf = f.containerAncestors(); val cb = bt.containerAncestors()
            val common = cf.filter { c -> cb.any { it === c } }
            if (common.isEmpty()) vProblem = "no container (scrollable or ScrollView) shared by the address label and the button label"
            else if (common.size > 1) vProblem = "ambiguous viewport: ${common.size} nested containers are common ancestors (${common.joinToString { rs(it.rect) }})"
            else {
                val c = common[0]
                val ancestorRects = c.ancestors().map { it.rect }
                val e = Rect(c.rect)
                var ok = e.intersect(window)
                for (r in ancestorRects) ok = ok && e.intersect(r)
                v = c
                ve = if (ok) e else Rect()
                vId = "${c.cls}|path=${c.path()}|rect=${rs(c.rect)}"
                vFp = "$vId|scrollable=${c.scrollable}|window=${rs(window)}|anc=${ancestorRects.joinToString(",") { rs(it) }}|ve=${rs(ve)}"
            }
        }
        var tile: Rect? = null
        var tileSource = "none"
        if (bt != null) {
            val half = Math.round(24 * density)
            val parent = bt.parent
            if (parent != null && parent.cls == "android.widget.Button" &&
                Math.abs(parent.rect.height() - 2 * half) <= 3) { tile = parent.rect; tileSource = "button-parent" }
            else {
                tile = Rect(bt.rect.left, bt.rect.centerY() - half, bt.rect.right, bt.rect.centerY() + half)
                tileSource = "label-center+24dp"
            }
        }
        return SetupView(window, f, bt, l, selected, field?.text?.toString(), v, vProblem, tile, tileSource, density, complete, ve, vId, vFp)
    }
}

private fun rs(r: Rect?) = if (r == null) "none" else "[${r.left},${r.top}][${r.right},${r.bottom}]"
