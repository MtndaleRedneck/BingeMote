package com.bingemote.stream

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import com.bingemote.FailureDumpRule
import com.bingemote.HapticTickTest
import com.bingemote.MediaControlsService
import com.bingemote.Store
import com.bingemote.ShadeFixture
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The one-card / no-foreground-gap contract between the stream service and the
 * shade controls, exercised against the REAL services and the real notification
 * manager (stub VLC stands in for the PC):
 *
 *  1. Stream alone: the stream's MIN card sits on the shared id.
 *  2. Controls attach while streaming: EXACTLY ONE card, on the shared id,
 *     carrying the controls row; no solo bar card, and the stream card is gone
 *     from the shade but the stream service never left foreground (it re-asserts
 *     the same id, never promotes from the background).
 *  3. Controls detach mid-stream: the stream's card is re-asserted on the shared
 *     id, still exactly one card, and serving + the server continue untouched.
 *  4. Stream stops while controls run: the controls card migrates back to its
 *     solo id; the shared id is gone.
 *
 * Together these prove the redesign's two invariants on device: foreground
 * protection is never dropped while serving, and the shade never shows a
 * duplicate card nor loses the controls.
 */
@RunWith(AndroidJUnit4::class)
class StreamControlsCardTest {
    @get:org.junit.Rule val failureDump = FailureDumpRule()
    @get:org.junit.Rule val stockPhaseWitness = StockPhaseWitness.rule()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** Every real bar post, via the service's own probe; read in failure diags. */
    private val posts = java.util.concurrent.CopyOnWriteArrayList<Boolean>()

    @Before fun notificationPermission() {
        val inst = InstrumentationRegistry.getInstrumentation()
        androidx.test.uiautomator.UiDevice.getInstance(inst)
            .executeShellCommand("pm grant com.bingemote android.permission.POST_NOTIFICATIONS")
        posts.clear()
        StreamService.testForegroundActive = false
        MediaControlsService.postProbe = { playing -> posts += playing }
    }

    @org.junit.After fun clearProbe() {
        MediaControlsService.postProbe = null
    }

    private fun barDiag(): String =
        "ids=${ids()} posts=${posts.size} fgUp=${MediaControlsService.foregroundUp} serving=${StreamService.serving}"

    private fun waitFor(what: String, timeoutMs: Long, diag: () -> String = { "" }, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(250)
        }
        fail("timeout waiting for: $what | ${diag()}")
    }

    private fun nm() = ctx.getSystemService(NotificationManager::class.java)
    private fun ids() = nm().activeNotifications.map { it.id }
    private fun card(id: Int) = nm().activeNotifications.firstOrNull { it.id == id }?.notification
    /** The CONTROLS row (5 button intents, custom view), never the stream's minimal card. */
    private fun controlsCardOn(id: Int): Boolean {
        val n = card(id) ?: return false
        return n.contentView != null || (n.actions?.size ?: 0) >= 5
    }

    private data class SharedSwipeFrame(val serial: Long, val generation: String,
        val delete: android.app.PendingIntent, val ongoing: Boolean)
    private data class SharedClear(val serial: Long, val generation: String?)

    private fun sharedSwipeFrame(): SharedSwipeFrame? {
        val generation = StreamService.currentNotificationGeneration() ?: return null
        val n = card(StreamService.NOTIF_ID) ?: return null
        val serial = n.extras.getLong("com.bingemote.playback_shade.RENDER_SERIAL", 0L)
        val delete = n.deleteIntent ?: return null
        if (serial <= 0L || n.contentView == null || StreamService.currentNotificationGeneration() != generation) return null
        return SharedSwipeFrame(serial, generation, delete, n.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
    }

    // The receiver invokes the probe on Main after accepting the URI and updating
    // the strictly increasing persisted serial. Record the receipt in that turn;
    // checking only Boolean later could credit a different render's clear.
    private fun acceptedSharedClear() = SharedClear(com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx),
        StreamService.currentNotificationGeneration())

    private data class StockDismissAttempt(val key: String, val requestedAt: Long) {
        fun requireUserRemoval(device: androidx.test.uiautomator.UiDevice, observedBy: Long) {
            StockPhaseWitness.mark(StockPhaseWitness.Phase.OS_REASON_2)
            assertTrue("Android recorded reason-2 removal of the exact selected Paused key",
                StockShadeUserDismissal.sawExactUserRemoval(device, key, requestedAt, observedBy))
        }
    }

    private fun dismissPausedForAcceptance(
        inst: android.app.Instrumentation,
        device: androidx.test.uiautomator.UiDevice,
        lease: SharedSwipeFrame,
        uncredited: () -> Boolean
    ): StockDismissAttempt? {
        StockPhaseWitness.mark(StockPhaseWitness.Phase.ROW_READY)
        val shadeRow = ShadeFixture.row(device, "Play", packageName = ctx.packageName)
        if (InstrumentationRegistry.getArguments().getString("stockShadeQualification") != "true") {
            ShadeFixture.swipeAcrossBody(device, shadeRow)
            return null
        }
        check(StockShadeUserDismissal.isQualifiedHostedFixture(ctx.packageName)) {
            "Stock user-dismissal qualification requires the exact synthetic API 34 emulator"
        }
        val selected = nm().activeNotifications.single { it.id == StreamService.NOTIF_ID && it.tag == null }
        org.junit.Assert.assertEquals(ctx.packageName, selected.packageName)
        org.junit.Assert.assertEquals(lease.delete, selected.notification.deleteIntent)
        assertFalse("the exact Paused row is not ongoing", lease.ongoing)
        val priorCredit = com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx)
        assertTrue("the exact lease has not already been credited", priorCredit < lease.serial)
        val requestedAt = StockShadeUserDismissal.dismissExactPausedRow(inst, ctx.packageName) {
            sharedSwipeFrame() == lease && nm().activeNotifications.singleOrNull { it.key == selected.key }
                ?.notification?.deleteIntent == lease.delete && uncredited() &&
                com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx) == priorCredit
        }
        return StockDismissAttempt(selected.key, requestedAt)
    }

    @Test fun playingSharedControlsStayOrReturnAfterPhysicalSwipe() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = androidx.test.uiautomator.UiDevice.getInstance(inst)
        val cfg = androidx.test.uiautomator.Configurator.getInstance()
        val idle = cfg.waitForIdleTimeout
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        val accepted = java.util.concurrent.CopyOnWriteArrayList<SharedClear>()
        var bound: StreamCoordinator.Bound? = null
        val selector = ShadeFixture.rowSelector("Pause", ctx.packageName)
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = false // the actual fresh Playing recovery path
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            ctx.startService(bar)
            waitFor("one ongoing shared Playing row", 5000, { barDiag() }) {
                ids() == listOf(StreamService.NOTIF_ID) && sharedSwipeFrame()?.ongoing == true
            }
            device.openNotification()
            cfg.setWaitForIdleTimeout(250L)
            val selected = ShadeFixture.row(device, "Pause", packageName = ctx.packageName)
            val original = checkNotNull(sharedSwipeFrame())
            assertTrue(original.ongoing && ids() == listOf(StreamService.NOTIF_ID))
            val expected = SharedClear(original.serial, original.generation)
            MediaControlsService.deleteDispositionForTest = { if (it) accepted += acceptedSharedClear() }
            ShadeFixture.swipeAcrossBody(device, selected)
            val start = android.os.SystemClock.elapsedRealtime()
            val deadline = start + 9000L
            var consecutiveMatches = 0
            do {
                val receipts = accepted.toList()
                assertTrue("accepted swipe receipt must name the exact selected render and live stream", receipts.all { it == expected })
                val candidate = sharedSwipeFrame()
                val appMatch = candidate != null && candidate.ongoing && candidate.generation == original.generation &&
                    candidate.serial >= original.serial &&
                    (receipts.isEmpty() || (candidate.serial > original.serial && candidate.delete != original.delete)) &&
                    ids() == listOf(StreamService.NOTIF_ID) && StreamService.serving
                val realCount = if (appMatch) device.findObjects(selector).size else 0
                // A callback racing the shade sample invalidates even a matching
                // survivor snapshot. Require two coherent samples after allowing
                // asynchronous system delivery, without demanding disappearance.
                var sameSnapshot = false
                if (appMatch && realCount == 1) inst.runOnMainSync {
                    sameSnapshot = receipts == accepted.toList() && candidate == sharedSwipeFrame() &&
                        ids() == listOf(StreamService.NOTIF_ID) && StreamService.serving
                }
                if (sameSnapshot) {
                    consecutiveMatches++
                    if (android.os.SystemClock.elapsedRealtime() >= start + 3000L && consecutiveMatches >= 2) return
                } else consecutiveMatches = 0
                Thread.sleep(100L)
            } while (android.os.SystemClock.elapsedRealtime() < deadline)
            fail("one actual ongoing shared row did not stay or return after swipe | $expected receipts=$accepted ${barDiag()}")
        } finally {
            cfg.setWaitForIdleTimeout(idle)
            device.pressHome()
            MediaControlsService.deleteDispositionForTest = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            runCatching { bound?.let { StreamCoordinator.release(ctx, it) } }
            ctx.stopService(stream)
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun delayedClearOfOldPausedCardRestoresOnlyTheStreamStop() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "paused"; start() }
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = androidx.test.uiautomator.UiDevice.getInstance(inst)
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        var bound: StreamCoordinator.Bound? = null
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            ctx.startService(bar)
            waitFor("controls ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            fun poll() {
                val done = java.util.concurrent.CountDownLatch(1)
                val committed = java.util.concurrent.CountDownLatch(1)
                MediaControlsService.pollCommitted = { committed.countDown() }
                try {
                    MediaControlsService.requestObservedPoll!! { done.countDown() }
                    assertTrue("poll finishes", done.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    assertTrue("successful status reaches the renderer", committed.await(1, java.util.concurrent.TimeUnit.SECONDS))
                } finally { MediaControlsService.pollCommitted = null }
            }
            poll()
            waitFor("initial Paused controls on shared ID", 5000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
            StockPhaseWitness.mark(StockPhaseWitness.Phase.SHADE_OPEN)
            val shadeOpenedForWitness = device.openNotification()
            if (!shadeOpenedForWitness) StockPhaseWitness.mark(StockPhaseWitness.Phase.SHADE_OPEN_FALSE)
            poll() // keep the intentionally Paused starting row fresh through the real strike
            val beforeClear = com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx)
            StockPhaseWitness.mark(StockPhaseWitness.Phase.READ_LEASE)
            val preDismissLease = checkNotNull(sharedSwipeFrame())
            val priorDelete = preDismissLease.delete
            val replayPrior = com.bingemote.PlaybackCardDismissal.holdNaturalForTest(ctx, priorDelete)
            val dismissal = dismissPausedForAcceptance(inst, device, preDismissLease) {
                com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx) == beforeClear
            }
            StockPhaseWitness.mark(StockPhaseWitness.Phase.SHADE_GONE)
            assertTrue("old Paused controls disappear from the real shade", device.wait(
                androidx.test.uiautomator.Until.gone(ShadeFixture.rowSelector("Play", ctx.packageName)), 2500))
            StockPhaseWitness.mark(StockPhaseWitness.Phase.OLD_CONTROLS_ABSENT)
            waitFor("original controls are absent", 5000, { barDiag() }) { !controlsCardOn(StreamService.NOTIF_ID) }
            StockPhaseWitness.mark(StockPhaseWitness.Phase.HELD_UNCREDITED)
            org.junit.Assert.assertEquals("no clear credited before explicit replay or recovery", beforeClear,
                com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx))

            val observedBy = System.currentTimeMillis()

            // Recreate immediately, with no old-instance Playing repair poll and no
            // accepted user delete yet. A new Playing row does not prove the old callback ran.
            StockPhaseWitness.mark(StockPhaseWitness.Phase.RECOVERY)
            ctx.stopService(bar)
            waitFor("old controls ended", 5000, { barDiag() }) { !MediaControlsService.testServiceAlive }
            waitFor("ordinary detach phase ends", 5000, { barDiag() }) { !StreamService.controlsReplacementBlocked() }
            assertFalse(com.bingemote.PlaybackCardDismissal.isDismissed(ctx))
            stub.state = "playing"
            ctx.startService(bar)
            waitFor("replacement controls ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            poll()
            waitFor("new shared controls on Playing", 5000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
            assertTrue("new card has a distinct delete intent", priorDelete != card(StreamService.NOTIF_ID)!!.deleteIntent)
            val disposition = java.util.concurrent.atomic.AtomicReference<Boolean>()
            val received = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.deleteDispositionForTest = { disposition.set(it); received.countDown() }
            val retainedNewerView = card(StreamService.NOTIF_ID)!!.contentView
            StreamService.testEvents.removeAll { it == "stop-first-attempt" }
            StreamService.testDropStopAssertions = 2
            MediaControlsService.includeQueuedControlsForTest = true
            org.junit.Assert.assertEquals("the originally held natural delete stayed uncredited through teardown",
                beforeClear, com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx))
            dismissal?.requireUserRemoval(device, observedBy)
            org.junit.Assert.assertEquals("the natural delete stayed held after native removal was confirmed",
                beforeClear, com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx))
            StockPhaseWitness.mark(StockPhaseWitness.Phase.REPLAY)
            replayPrior.send()
            assertTrue("old delete was delivered to the receiver", received.await(5, java.util.concurrent.TimeUnit.SECONDS))
            org.junit.Assert.assertEquals("old delete remains evidence about only the older card", true, disposition.get())
            assertTrue("the actual older swipe remains recorded until newer interaction", com.bingemote.PlaybackCardDismissal.isDismissed(ctx))
            MediaControlsService.deleteDispositionForTest = null
            poll()
            assertTrue("early fresh Playing cannot replace Stop during the bounded phase", StreamService.controlsReplacementBlocked())
            waitFor("both retries run independently of merged presence", 5000, { barDiag() }) {
                StreamService.testEvents.count { it == "stop-first-attempt" } == 3
            }
            MediaControlsService.includeQueuedControlsForTest = false
            waitFor("shared Stop is asserted even with a queued-looking row", 8000, { barDiag() }) {
                card(StreamService.NOTIF_ID)?.actions?.any { it.title.toString() == "Stop" } == true
            }
            val cardView = retainedNewerView
            val actionPoll = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.pollCommitted = { actionPoll.countDown() }
            inst.runOnMainSync {
                val row = cardView.apply(ctx, android.widget.FrameLayout(ctx))
                assertTrue(row.findViewById<android.view.View>(com.bingemote.R.id.btn_forward).performClick())
            }
            waitFor("new button works before a repair poll", 5000, { barDiag() }) {
                stub.commands.any { it.contains("command=seek") }
            }
            assertTrue("real action's follow-up poll completes", actionPoll.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("newer real action supersedes the older swipe", com.bingemote.PlaybackCardDismissal.isDismissed(ctx))
            MediaControlsService.pollCommitted = null
            waitFor("bounded Stop-first phase ends before controls restore", 5000, { barDiag() }) {
                !StreamService.controlsReplacementBlocked()
            }
            poll()
            waitFor("post-phase fresh Playing restores", 5000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
            // An app query may still see the current row when a changed renderer
            // update never posts. Exercise the receiver deterministically on the
            // real retained token, not by requiring a Playing row to be dismissible.
            device.openNotification()
            poll()
            val retained = checkNotNull(sharedSwipeFrame())
            val oldSkip = Store(ctx).skipMainSec
            val renderAttempts = posts.size
            MediaControlsService.suppressPlayingSubmissionForTest = true
            Store(ctx).skipMainSec = 20
            assertTrue("skip key changed before the controlled poll", oldSkip != Store(ctx).skipMainSec)
            poll()
            assertTrue("the fresh changed Playing render reached the submission attempt",
                posts.drop(renderAttempts).any { it })
            assertTrue("Android snapshot still holds the earlier shared row", retained == sharedSwipeFrame())
            val oldShadeRow = ShadeFixture.row(device, "Pause", packageName = ctx.packageName)
            assertTrue("the earlier controls really remain visible before receiver delivery", oldShadeRow.hasObject(
                androidx.test.uiautomator.By.res(ctx.packageName, "btn_forward").desc("Forward $oldSkip seconds")))
            val retainedClear = java.util.concurrent.LinkedBlockingQueue<SharedClear>()
            MediaControlsService.deleteDispositionForTest = { if (it) retainedClear.add(acceptedSharedClear()) }
            retained.delete.send()
            org.junit.Assert.assertEquals("the receiver accepts the real, retained row's exact delete token",
                SharedClear(retained.serial, retained.generation), retainedClear.poll(3, java.util.concurrent.TimeUnit.SECONDS))
            MediaControlsService.deleteDispositionForTest = null
            waitFor("active stream Stop is restored before any repair poll", 8000, { barDiag() }) {
                card(StreamService.NOTIF_ID)?.actions?.any { it.title.toString() == "Stop" } == true && !controlsCardOn(StreamService.NOTIF_ID)
            }
            assertTrue("Stop recovery removed the old transport controls from the real shade", device.wait(
                androidx.test.uiautomator.Until.gone(ShadeFixture.rowSelector("Pause", ctx.packageName)), 2500))
            MediaControlsService.suppressPlayingSubmissionForTest = false
            waitFor("documented delete delivery", 5000, { barDiag() }) { com.bingemote.PlaybackCardDismissal.isDismissed(ctx) }
            stub.state = "paused"
            repeat(2) { i ->
                poll()
                waitFor("real Stop after paused result ${i + 1}", 8000, { barDiag() }) {
                    val n = card(StreamService.NOTIF_ID)
                    n != null && n.contentView == null && n.actions?.any { it.title.toString() == "Stop" } == true && !ids().contains(101)
                }
                assertTrue("paused polls cannot strand the stream", StreamService.serving && StreamService.testForegroundActive)
            }
            device.openNotification()
            val stop = device.findObject(androidx.test.uiautomator.UiSelector().text("Stop"))
            if (!stop.waitForExists(1500)) {
                val name = ctx.applicationInfo.loadLabel(ctx.packageManager).toString()
                val title = device.findObject(androidx.test.uiautomator.UiSelector().text(name))
                assertTrue("foreground stream card appears in SystemUI", title.waitForExists(5000))
                val b = title.bounds
                assertTrue(device.swipe(b.centerX(), b.centerY(), b.centerX(), b.centerY() + 250, 12))
            }
            assertTrue("visible SystemUI Stop button", stop.waitForExists(5000))
            bound?.let { StreamCoordinator.release(ctx, it) }
            bound = null
            stop.click()
            waitFor("visible Stop ends the actual stream", 5000, { barDiag() }) { !StreamService.serving }
            StockPhaseWitness.mark(StockPhaseWitness.Phase.CLEANUP)
        } finally {
            device.pressHome()
            MediaControlsService.includeQueuedControlsForTest = false
            StreamService.testDropStopAssertions = 0
            MediaControlsService.suppressPlayingSubmissionForTest = false
            MediaControlsService.deleteDispositionForTest = null
            MediaControlsService.pollCommitted = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            runCatching { bound?.let { StreamCoordinator.release(ctx, it) } }
            ctx.stopService(stream)
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun newerPausedInteractionWinsAndASeparateClearRepairsWithoutControlsService() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = androidx.test.uiautomator.UiDevice.getInstance(inst)
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        var bound: StreamCoordinator.Bound? = null
        fun poll() {
            val done = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.requestObservedPoll!! { done.countDown() }
            assertTrue("fresh poll completed", done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        fun shown(label: String): androidx.test.uiautomator.UiObject {
            device.openNotification()
            val control = device.findObject(androidx.test.uiautomator.UiSelector().description(label))
            assertTrue("visible notification control $label", control.waitForExists(5000))
            return control
        }
        fun swipeWithoutDelivery(label: String): android.app.PendingIntent {
            val intent = card(StreamService.NOTIF_ID)!!.deleteIntent
            val beforeClear = com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx)
            val replay = com.bingemote.PlaybackCardDismissal.holdNaturalForTest(ctx, intent)
            val y = shown(label).bounds.centerY()
            assertTrue(device.swipe(device.displayWidth * 8 / 10, y, device.displayWidth / 20, y, 10))
            assertTrue("the swiped control is no longer visible in the shade", device.wait(
                androidx.test.uiautomator.Until.gone(androidx.test.uiautomator.By.desc(label)), 5000))
            waitFor("swiped controls are gone", 5000, { barDiag() }) { !controlsCardOn(StreamService.NOTIF_ID) }
            org.junit.Assert.assertEquals("no clear credited before explicit replay or recovery", beforeClear,
                com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx))

            return replay
        }
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            ctx.startService(bar)
            waitFor("controls ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            poll()
            waitFor("original shared Playing row", 5000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
            val older = swipeWithoutDelivery("Pause")
            poll() // samples the disappearance, not an authoritative user clear yet
            waitFor("ordinary detach has finished before new Playing", 5000, { barDiag() }) { !StreamService.controlsReplacementBlocked() }
            poll() // fresh Playing can restore
            waitFor("newer shared Playing row", 5000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
            stub.state = "paused"
            poll()
            shown("Play")
            val newer = card(StreamService.NOTIF_ID)!!.deleteIntent
            shown("Forward ${Store(ctx).skipMainSec} seconds").click()
            waitFor("newer real Paused interaction", 5000, { barDiag() }) { stub.commands.any { it.contains("command=seek") } }
            val observed = java.util.concurrent.atomic.AtomicReference<Boolean>()
            val delivered = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.deleteDispositionForTest = { observed.set(it); delivered.countDown() }
            older.send()
            assertTrue("older authentic callback processed", delivered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            org.junit.Assert.assertEquals(true, observed.get())
            MediaControlsService.deleteDispositionForTest = null
            assertFalse("newer input resolves Paused suppression", com.bingemote.PlaybackCardDismissal.isDismissed(ctx))
            assertFalse("older clear must not arm Stop over interacted Paused", StreamService.controlsReplacementBlocked())
            assertTrue("same Paused row survives", newer == card(StreamService.NOTIF_ID)!!.deleteIntent)
            shown("Play")

            val raceDelete = swipeWithoutDelivery("Play")
            stub.state = "playing"
            poll()
            waitFor("ordinary detach has finished before later tap fixture", 5000, { barDiag() }) { !StreamService.controlsReplacementBlocked() }
            poll()
            shown("Pause")
            val precedingPlaying = card(StreamService.NOTIF_ID)!!.deleteIntent
            stub.state = "paused"
            poll()
            val actualPaused = ShadeFixture.row(device, "Play")
            waitFor("Paused row has its own issued delete action", 2500, { barDiag() }) {
                card(StreamService.NOTIF_ID)?.let { it.contentView != null && it.deleteIntent != precedingPlaying } == true
            }
            val seekButton = actualPaused.findObject(androidx.test.uiautomator.By.desc("Forward ${Store(ctx).skipMainSec} seconds"))
                ?: error("Paused row does not contain its Forward button")
            val ready = seekButton.visibleCenter
            val beforeSeek = stub.commands.count { it.contains("command=seek") }
            val raceAccepted = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.deleteDispositionForTest = { if (it) raceAccepted.countDown() }
            StreamService.testDropStopAssertions = 2 // a later visible action can beat the retries
            StreamService.testEvents.removeAll { it == "stop-first-attempt" }
            raceDelete.send()
            assertTrue("older clear starts a phase", raceAccepted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Stop retry is armed before the later tap", StreamService.controlsReplacementBlocked())
            assertTrue("physical Forward tap on the previously identified Paused row", device.click(ready.x, ready.y))
            waitFor("newer visible tap reaches the exact item and cancels pending Stop", 5000, { barDiag() }) {
                stub.commands.count { it.contains("command=seek") } > beforeSeek && !StreamService.controlsReplacementBlocked()
            }
            val total = StreamService.testEvents.count { it == "stop-first-attempt" }
            assertTrue("the final attempt did not beat the later tap", total < 3)
            Thread.sleep(2050) // elapsed assertion schedule, not SystemUI proof
            org.junit.Assert.assertEquals("no pending retry overwrites the interacted row", total,
                StreamService.testEvents.count { it == "stop-first-attempt" })
            StreamService.testDropStopAssertions = 0
            MediaControlsService.deleteDispositionForTest = null

            val clearWithoutControls = swipeWithoutDelivery("Play")
            ctx.stopService(bar)
            waitFor("controls service stopped", 5000, { barDiag() }) { !MediaControlsService.testServiceAlive }
            waitFor("ordinary detach's three assertions finish", 8000, { barDiag() }) { !StreamService.controlsReplacementBlocked() }
            StreamService.testEvents.removeAll { it == "stop-first-attempt" }
            clearWithoutControls.send()
            waitFor("shared clear reaches owning stream without controls service", 8000, { barDiag() }) {
                StreamService.testEvents.count { it == "stop-first-attempt" } == 3 &&
                    card(StreamService.NOTIF_ID)?.actions?.any { it.title.toString() == "Stop" } == true
            }
            assertFalse(ids().contains(101))
        } finally {
            device.pressHome()
            StreamService.testDropStopAssertions = 0
            MediaControlsService.deleteDispositionForTest = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(stream)
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun genuineSharedClearDeliveredAfterTeardownStillSuppressesSoloPaused() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = androidx.test.uiautomator.UiDevice.getInstance(inst)
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        var bound: StreamCoordinator.Bound? = null
        fun poll() {
            val done = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.requestObservedPoll!! { done.countDown() }
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            ctx.startService(bar)
            waitFor("controls ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            poll()
            waitFor("shared row exists", 5000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
            val old = com.bingemote.PlaybackCardDismissal.holdNaturalForTest(ctx, card(StreamService.NOTIF_ID)!!.deleteIntent)
            val beforeClear = com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx)
            device.openNotification()
            val pause = device.findObject(androidx.test.uiautomator.UiSelector().description("Pause"))
            assertTrue(pause.waitForExists(5000))
            val y = pause.bounds.centerY()
            assertTrue(device.swipe(device.displayWidth * 8 / 10, y, device.displayWidth / 20, y, 10))
            assertTrue("the swiped control is no longer visible in the shade", device.wait(
                androidx.test.uiautomator.Until.gone(androidx.test.uiautomator.By.desc("Pause")), 5000))
            waitFor("genuine shared row removed by SystemUI", 5000, { barDiag() }) { !controlsCardOn(StreamService.NOTIF_ID) }
            org.junit.Assert.assertEquals("no clear credited before explicit replay or recovery", beforeClear,
                com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx))

            StreamCoordinator.release(ctx, bound)
            bound = null
            ctx.stopService(stream)
            waitFor("ended stream has no Stop or cached controls, allows only the approved check", 4000, { barDiag() }) {
                !StreamService.serving && card(StreamService.NOTIF_ID)?.let { n ->
                    n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE) == "Checking PC playback" && n.actions.isNullOrEmpty()
                } != false
            }
            inst.runOnMainSync { MediaControlsService.renderActionlessForTest() }
            assertFalse("cached Playing cannot migrate after stream stop", ids().contains(101))
            old.send()
            waitFor("durable shared clear recorded with no live stream", 5000, { barDiag() }) {
                com.bingemote.PlaybackCardDismissal.isDismissed(ctx)
            }
            stub.state = "paused"
            poll()
            assertFalse("solo Paused cannot resurrect the genuinely cleared row", ids().contains(101))
            stub.state = "playing"
            poll()
            waitFor("only new Playing restores solo controls", 5000, { barDiag() }) { controlsCardOn(101) }
        } finally {
            device.pressHome()
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(stream)
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun unansweredOrdinaryDetachDoesNotRenewItsAttemptsOnPausedPolls() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "paused"; start() }
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = androidx.test.uiautomator.UiDevice.getInstance(inst)
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        var bound: StreamCoordinator.Bound? = null
        fun poll() {
            val done = java.util.concurrent.CountDownLatch(1)
            val committed = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.pollCommitted = { committed.countDown() }
            try {
                MediaControlsService.requestObservedPoll!! { done.countDown() }
                assertTrue("poll finished", done.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue("successful sample reached the renderer", committed.await(1, java.util.concurrent.TimeUnit.SECONDS))
            } finally { MediaControlsService.pollCommitted = null }
        }
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            ctx.startService(bar)
            waitFor("controls ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            poll()
            waitFor("Paused controls on shared ID", 5000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
            StockPhaseWitness.mark(StockPhaseWitness.Phase.SHADE_OPEN)
            val shadeOpenedForWitness = device.openNotification()
            if (!shadeOpenedForWitness) StockPhaseWitness.mark(StockPhaseWitness.Phase.SHADE_OPEN_FALSE)
            poll() // do not confuse fixture aging during shade setup with user dismissal
            val beforeClear = com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx)
            StockPhaseWitness.mark(StockPhaseWitness.Phase.READ_LEASE)
            val preDismissLease = checkNotNull(sharedSwipeFrame())
            com.bingemote.PlaybackCardDismissal.holdNaturalForTest(ctx, preDismissLease.delete)
            // Disappearance (including expiry during the UI wait) can spend
            // attempt 1 before any test-triggered follow-up poll starts.
            StreamService.testEvents.removeAll { it == "stop-first-attempt" }
            StreamService.testDropStopAssertions = 12
            val dismissal = dismissPausedForAcceptance(inst, device, preDismissLease) {
                com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx) == beforeClear
            }
            StockPhaseWitness.mark(StockPhaseWitness.Phase.SHADE_GONE)
            assertTrue("the dismissed control is no longer visible in the shade", device.wait(
                androidx.test.uiautomator.Until.gone(ShadeFixture.rowSelector("Play", ctx.packageName)), 5000))
            StockPhaseWitness.mark(StockPhaseWitness.Phase.OLD_CONTROLS_ABSENT)
            waitFor("row absent", 5000, { barDiag() }) { !controlsCardOn(StreamService.NOTIF_ID) }
            StockPhaseWitness.mark(StockPhaseWitness.Phase.HELD_UNCREDITED)
            org.junit.Assert.assertEquals("no clear credited before explicit replay or recovery", beforeClear,
                com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx))
            val observedBy = System.currentTimeMillis()
            poll()
            StockPhaseWitness.mark(StockPhaseWitness.Phase.RECOVERY)
            waitFor("ordinary unanswered phase finished", 8000, { barDiag() }) {
                !StreamService.controlsReplacementBlocked() && StreamService.testEvents.count { it == "stop-first-attempt" } == 3
            }
            repeat(2) {
                stub.playlistInconclusive = true
                poll()
                stub.playlistInconclusive = false
                poll()
            }
            assertFalse("inconclusive and the same committed Paused item cannot renew ordinary retries", StreamService.controlsReplacementBlocked())
            org.junit.Assert.assertEquals(3, StreamService.testEvents.count { it == "stop-first-attempt" })
            assertFalse(com.bingemote.PlaybackCardDismissal.isDismissed(ctx))
            dismissal?.requireUserRemoval(device, observedBy)
            org.junit.Assert.assertEquals("held natural delete stayed uncredited through native removal and all later polls",
                beforeClear, com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx))
            StockPhaseWitness.mark(StockPhaseWitness.Phase.CLEANUP)
        } finally {
            device.pressHome()
            StreamService.testDropStopAssertions = 0
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(stream)
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun heldSoloStatusCannotBeCommittedToANewStreamGeneration() {
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        val committed = java.util.concurrent.atomic.AtomicInteger()
        var bound: StreamCoordinator.Bound? = null
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            ctx.startService(bar)
            waitFor("solo discovery ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            MediaControlsService.beforePollCommit = { held.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            MediaControlsService.pollCommitted = { committed.incrementAndGet() }
            MediaControlsService.requestObservedPoll!! { finished.countDown() }
            assertTrue("positive sample captured before the stream starts", held.await(5, java.util.concurrent.TimeUnit.SECONDS))
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            waitFor("new generation owns shared Stop", 5000, { barDiag() }) {
                StreamService.serving && card(StreamService.NOTIF_ID)?.actions?.any { it.title.toString() == "Stop" } == true
            }
            release.countDown()
            assertTrue("held sample returned after the stream started", finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            org.junit.Assert.assertEquals("pre-generation evidence never commits", 0, committed.get())
            assertFalse(controlsCardOn(StreamService.NOTIF_ID))
            MediaControlsService.beforePollCommit = null
            val newDone = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.requestObservedPoll!! { newDone.countDown() }
            assertTrue(newDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("a poll matching the new live generation commits", committed.get() == 1)
            waitFor("fresh same-generation controls may attach", 5000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
        } finally {
            release.countDown()
            MediaControlsService.beforePollCommit = null
            MediaControlsService.pollCommitted = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(stream)
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun realOwnerExitAfterTheFinalAssertionGetsOneFollowUpPhase() {
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        var bound: StreamCoordinator.Bound? = null
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            StreamService.testStopFirstSettleMs = 2400L
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            ctx.startService(bar)
            waitFor("shared controls posted", 15000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
            StreamService.testEvents.removeAll { it == "stop-first-attempt" || it == "owner-exit-queued" }
            InstrumentationRegistry.getInstrumentation().runOnMainSync { StreamService.controlsDetached() }
            waitFor("final assertion ran while phase is still settling", 8000, { barDiag() }) {
                StreamService.controlsReplacementBlocked() && StreamService.testEvents.count { it == "stop-first-attempt" } == 3
            }
            ctx.stopService(bar)
            waitFor("actual foreground exit is queued when no assertions remain", 5000, { barDiag() }) {
                StreamService.testEvents.contains("owner-exit-queued") && !MediaControlsService.testServiceAlive
            }
            waitFor("one follow-up phase restores shared Stop and settles", 15000, { barDiag() }) {
                !StreamService.controlsReplacementBlocked() && StreamService.testEvents.count { it == "stop-first-attempt" } == 6 &&
                    card(StreamService.NOTIF_ID)?.actions?.any { it.title.toString() == "Stop" } == true
            }
            assertTrue(StreamService.serving)
        } finally {
            StreamService.testStopFirstSettleMs = 450L
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(stream)
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun heldOldStreamFailuresCannotEnterRepairOrRetargetSuccessor() {
        checkCrossedFailure(badAuth = false)
        checkCrossedFailure(badAuth = true)
    }

    private fun checkCrossedFailure(badAuth: Boolean) {
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        val repairs = java.util.concurrent.atomic.AtomicInteger()
        val commits = java.util.concurrent.atomic.AtomicInteger()
        var bound: StreamCoordinator.Bound? = null
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            val first = StreamService.currentNotificationGeneration()
            assertTrue(first != null)
            ctx.startService(bar)
            waitFor("controls discovery ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            val block: () -> Unit = { held.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            if (badAuth) {
                stub.failAuth = true
                MediaControlsService.beforeBadAuthRepair = block
            } else {
                stub.failStatus = true
                MediaControlsService.beforePollFailure = block
            }
            MediaControlsService.badAuthRepairAdmitted = { repairs.incrementAndGet() }
            MediaControlsService.pollCommitted = { commits.incrementAndGet() }
            MediaControlsService.requestObservedPoll!! { finished.countDown() }
            assertTrue("observed old-generation ${if (badAuth) "BadAuth" else "failure"}", held.await(5, java.util.concurrent.TimeUnit.SECONDS))
            StreamCoordinator.release(ctx, bound)
            bound = null
            ctx.stopService(stream)
            waitFor("old stream fully retired", 5000, { barDiag() }) { StreamService.currentNotificationGeneration() == null }
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            assertTrue("successor has a distinct live generation", StreamService.currentNotificationGeneration() != first)
            release.countDown()
            assertTrue("old attempt returned", finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            org.junit.Assert.assertEquals("old status never entered shared pairing repair", 0, repairs.get())
            org.junit.Assert.assertEquals("old status never committed", 0, commits.get())
            assertFalse(controlsCardOn(StreamService.NOTIF_ID))
            stub.failAuth = false
            stub.failStatus = false
            MediaControlsService.beforeBadAuthRepair = null
            MediaControlsService.beforePollFailure = null
            val fresh = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.requestObservedPoll!! { fresh.countDown() }
            assertTrue(fresh.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(commits.get() == 1)
            waitFor("fresh verified successor controls attach", 5000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
        } finally {
            release.countDown()
            MediaControlsService.beforeBadAuthRepair = null
            MediaControlsService.badAuthRepairAdmitted = null
            MediaControlsService.beforePollFailure = null
            MediaControlsService.pollCommitted = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(stream)
            waitFor("stream and controller teardown complete before another fixture", 5000, { barDiag() }) {
                !StreamService.serving && !MediaControlsService.testServiceAlive
            }
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun admittedBadAuthNeverRepairsReplacementPairing() {
        checkRePairDuringRepair(duringAdopt = false)
        checkRePairDuringRepair(duringAdopt = true)
    }

    private fun checkRePairDuringRepair(duringAdopt: Boolean) {
        val vlc = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val original = HapticTickTest.StatusStub(com.bingemote.AutoSetupCheckTest.HelperTls.context, offerAdoption = true).apply { start() }
        val replacement = HapticTickTest.StatusStub(com.bingemote.AutoSetupCheckTest.HelperTls.context).apply { start() }
        val bar = Intent(ctx, MediaControlsService::class.java)
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val completed = java.util.concurrent.CountDownLatch(1)
        val store = Store(ctx)
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, vlc.port)
            HapticTickTest.pairWithHelper(store, original.port, "fixture-old")
            MediaControlsService.disablePeriodicPoll = true
            ctx.startService(bar)
            waitFor("old paired controller ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            vlc.failAuth = true
            val barrier: () -> Unit = { held.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            if (duringAdopt) original.beforeAdoptReply = barrier
            else MediaControlsService.badAuthRepairAdmitted = barrier
            MediaControlsService.requestObservedPoll!! { completed.countDown() }
            assertTrue("old repair crossed admission", held.await(5, java.util.concurrent.TimeUnit.SECONDS))
            HapticTickTest.pairWithHelper(store, replacement.port, "fixture-new")
            val generation = store.pairingGeneration
            val newRecord = store.folderPickerRecord()?.first?.encode()
            val newSlot = store.vlcAdoptRequestId
            assertTrue(newRecord != null)
            release.countDown()
            assertTrue("old repair returned", completed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            org.junit.Assert.assertEquals("successor generation cannot be invalidated by the old repair", generation, store.pairingGeneration)
            assertTrue("the exact successor record is still held", newRecord == store.folderPickerRecord()?.first?.encode())
            assertTrue("the successor password and replay slot did not change", store.vlcPassword == "fixture-new" && store.vlcAdoptRequestId == newSlot)
            assertTrue("no adopt or ACK reaches the successor endpoint", replacement.adoptionCalls.isEmpty())
            org.junit.Assert.assertEquals(if (duringAdopt) listOf("fetch") else emptyList<String>(), original.adoptionCalls.toList())
        } finally {
            release.countDown()
            original.beforeAdoptReply = null
            MediaControlsService.badAuthRepairAdmitted = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            waitFor("controls fully stopped before the next fixture", 5000, { barDiag() }) { !MediaControlsService.testServiceAlive }
            HapticTickTest.clearPairingAndPrefs(ctx)
            original.stop(); replacement.stop(); vlc.stop()
        }
    }

    @Test fun repeatedRecordValuesDoNotCarryAdoptAckOrClearAcrossGenerations() {
        checkGenerationOnlyRepairFence("adopt")
        checkGenerationOnlyRepairFence("ack")
        checkGenerationOnlyRepairFence("clear")
    }

    private fun checkGenerationOnlyRepairFence(stage: String) {
        val vlc = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val helper = HapticTickTest.StatusStub(com.bingemote.AutoSetupCheckTest.HelperTls.context, offerAdoption = true).apply { start() }
        val bar = Intent(ctx, MediaControlsService::class.java)
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        val store = Store(ctx)
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, vlc.port)
            HapticTickTest.pairWithHelper(store, helper.port, "fixture-same")
            val record = store.folderPickerRecord()!!.first.encode()
            MediaControlsService.disablePeriodicPoll = true
            val barrier: () -> Unit = { held.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            when (stage) {
                "adopt" -> com.bingemote.VlcAuthRepair.beforeHeldAdoptAdmissionForTest = barrier
                "ack" -> com.bingemote.VlcAuthRepair.beforeHeldAckAdmissionForTest = barrier
                else -> helper.beforeAdoptAckReply = barrier
            }
            vlc.failAuth = true
            ctx.startService(bar)
            waitFor("paired controller ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            MediaControlsService.requestObservedPoll!! { finished.countDown() }
            assertTrue("old repair reached $stage", held.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val prior = store.pairingGeneration
            val slot = store.vlcAdoptRequestId
            val pw = store.vlcPassword
            assertTrue(slot != null)
            // Exercise the generation fence without a record/token/password delta.
            store.vlcPassword = pw
            assertTrue(store.pairingGeneration > prior)
            val successorGeneration = store.pairingGeneration
            release.countDown()
            assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("same record and password remain in the newer generation", store.folderPickerRecord()?.first?.encode() == record &&
                store.vlcPassword == pw && store.pairingGeneration == successorGeneration)
            assertTrue("superseded repair leaves successor replay slot alone", store.vlcAdoptRequestId == slot)
            org.junit.Assert.assertEquals(when (stage) {
                "adopt" -> emptyList<String>()
                "ack" -> listOf("fetch")
                else -> listOf("fetch", "ack") // the admitted ACK completed only after the generation change
            }, helper.adoptionCalls.toList())
        } finally {
            release.countDown()
            com.bingemote.VlcAuthRepair.beforeHeldAdoptAdmissionForTest = null
            com.bingemote.VlcAuthRepair.beforeHeldAckAdmissionForTest = null
            helper.beforeAdoptAckReply = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            waitFor("controls fully stopped", 5000, { barDiag() }) { !MediaControlsService.testServiceAlive }
            HapticTickTest.clearPairingAndPrefs(ctx)
            helper.stop(); vlc.stop()
        }
    }

    @Test fun negativePollCannotClearAfterAGenerationOnlyWriter() {
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val bar = Intent(ctx, MediaControlsService::class.java)
        val store = Store(ctx)
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        val failures = java.util.concurrent.atomic.AtomicInteger()
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            ctx.startService(bar)
            waitFor("paired controller ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            stub.failStatus = true
            MediaControlsService.beforePollFailure = { held.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            MediaControlsService.pollFailureAppliedForTest = { failures.incrementAndGet() }
            MediaControlsService.requestObservedPoll!! { finished.countDown() }
            assertTrue("old negative reached publication barrier", held.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val record = store.folderPickerRecord()!!.first.encode()
            val generation = store.pairingGeneration
            val password = store.vlcPassword
            store.vlcPassword = password
            assertTrue(store.pairingGeneration > generation && store.folderPickerRecord()?.first?.encode() == record)
            release.countDown()
            assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            org.junit.Assert.assertEquals("stale negative did not enter the clear section", 0, failures.get())
        } finally {
            release.countDown()
            MediaControlsService.beforePollFailure = null
            MediaControlsService.pollFailureAppliedForTest = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun pairingWriterWaitsUntilFinalNegativeWithdrawalIsFinished() {
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val store = Store(ctx)
        val bar = Intent(ctx, MediaControlsService::class.java)
        val inScope = java.util.concurrent.CountDownLatch(1)
        val allowRender = java.util.concurrent.CountDownLatch(1)
        val writerEntered = java.util.concurrent.CountDownLatch(1)
        val writerFinished = java.util.concurrent.CountDownLatch(1)
        val pollFinished = java.util.concurrent.CountDownLatch(1)
        val foregroundWhenWriterFinished = java.util.concurrent.atomic.AtomicBoolean(true)
        var writer: Thread? = null
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            ctx.startService(bar)
            waitFor("initial controller ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            val initial = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.requestObservedPoll!! { initial.countDown() }
            assertTrue(initial.await(5, java.util.concurrent.TimeUnit.SECONDS))
            waitFor("solo row visible before negative", 5000, { barDiag() }) { controlsCardOn(101) }
            val samePassword = store.vlcPassword
            stub.failStatus = true
            MediaControlsService.beforeLockedNegativeRenderForTest = {
                inScope.countDown()
                allowRender.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            MediaControlsService.requestObservedPoll!! { pollFinished.countDown() }
            assertTrue("negative is held between its final check and local withdrawal", inScope.await(5, java.util.concurrent.TimeUnit.SECONDS))
            writer = kotlin.concurrent.thread {
                writerEntered.countDown()
                store.vlcPassword = samePassword
                foregroundWhenWriterFinished.set(MediaControlsService.foregroundUp)
                writerFinished.countDown()
            }
            assertTrue(writerEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("pairing write cannot pass the scoped final effect", writerFinished.await(200, java.util.concurrent.TimeUnit.MILLISECONDS))
            allowRender.countDown()
            assertTrue(pollFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(writerFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse("old withdrawal was already complete when the writer advanced", foregroundWhenWriterFinished.get())
            waitFor("old solo row removed", 5000, { barDiag() }) { !ids().contains(101) }
        } finally {
            allowRender.countDown()
            writer?.join(5000)
            MediaControlsService.beforeLockedNegativeRenderForTest = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun sameItemVisiblePlayingOrPausedRestorationCanLoseControlsAndRestoreStopAgain() {
        checkSharedRestoreThenLose("playing")
        checkSharedRestoreThenLose("paused")
        checkSharedRestoreThenLose("paused", byAmbiguousDisappearance = true)
    }

    private fun checkSharedRestoreThenLose(restoredState: String, byAmbiguousDisappearance: Boolean = false) {
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = androidx.test.uiautomator.UiDevice.getInstance(inst)
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        var bound: StreamCoordinator.Bound? = null
        fun poll() {
            val done = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.requestObservedPoll!! { done.countDown() }
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        fun expectVisibleControls(label: String) {
            device.openNotification()
            assertTrue("system shade actually shows $label", device.findObject(androidx.test.uiautomator.UiSelector().description(label)).waitForExists(5000))
            device.pressHome()
        }
        fun expectStop(tap: Boolean = false) {
            waitFor("real Stop after loss of controls", 8000, { barDiag() }) {
                !StreamService.controlsReplacementBlocked() &&
                    card(StreamService.NOTIF_ID)?.actions?.any { it.title.toString() == "Stop" } == true &&
                    !controlsCardOn(StreamService.NOTIF_ID)
            }
            device.openNotification()
            val stop = device.findObject(androidx.test.uiautomator.UiSelector().text("Stop"))
            if (!stop.waitForExists(1000)) {
                val title = ctx.applicationInfo.loadLabel(ctx.packageManager).toString()
                val row = device.findObject(androidx.test.uiautomator.UiSelector().text(title))
                assertTrue("the stream app card is visible", row.waitForExists(5000))
                val b = row.bounds
                assertTrue(device.swipe(b.centerX(), b.centerY(), b.centerX(), b.centerY() + 250, 12))
            }
            assertTrue("Stop is visible in the actual shade", stop.waitForExists(5000))
            assertFalse(ids().contains(101))
            if (tap) {
                bound?.let { StreamCoordinator.release(ctx, it) }
                bound = null
                stop.click()
                waitFor("visible Stop ended the actual shared stream", 8000, { barDiag() }) { !StreamService.serving }
            }
            device.pressHome()
        }
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            ctx.startService(bar)
            waitFor("controls discovery ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            poll()
            expectVisibleControls("Pause")
            val first = card(StreamService.NOTIF_ID)!!.deleteIntent
            val before = StreamService.testEvents.count { it == "stop-first-attempt" }
            stub.failStatus = true
            poll()
            expectStop()
            org.junit.Assert.assertEquals(before + 3, StreamService.testEvents.count { it == "stop-first-attempt" })

            // Same item, no button press and no owner recreation. Ordinary
            // fallback permits both a verified Playing and a Paused replacement.
            stub.failStatus = false
            stub.state = restoredState
            poll()
            expectVisibleControls(if (restoredState == "playing") "Pause" else "Play")
            assertTrue("actual restored controls own a new render", card(StreamService.NOTIF_ID)?.deleteIntent != first)
            assertTrue(MediaControlsService.testServiceAlive)
            if (byAmbiguousDisappearance) {
                org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
                val beforeClear = com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx)
                com.bingemote.PlaybackCardDismissal.holdNaturalForTest(ctx, card(StreamService.NOTIF_ID)!!.deleteIntent)
                device.openNotification()
                val play = device.findObject(androidx.test.uiautomator.UiSelector().description("Play"))
                assertTrue(play.waitForExists(5000))
                val y = play.bounds.centerY()
                assertTrue(device.swipe(device.displayWidth * 8 / 10, y, device.displayWidth / 20, y, 10))
                assertTrue("the swiped control is no longer visible in the shade", device.wait(
                    androidx.test.uiautomator.Until.gone(androidx.test.uiautomator.By.desc("Play")), 5000))
                waitFor("shared controls disappear", 5000, { barDiag() }) { !controlsCardOn(StreamService.NOTIF_ID) }
                org.junit.Assert.assertEquals("absence alone does not credit a clear", beforeClear,
                    com.bingemote.PlaybackCardDismissal.dismissedThrough(ctx))
                poll() // verified unchanged Paused, absence is ambiguous
                expectStop() // prior ordinary budget is already spent
                stub.playlistInconclusive = true
            } else stub.failStatus = true
            poll()
            expectStop()
            org.junit.Assert.assertEquals(before + 6, StreamService.testEvents.count { it == "stop-first-attempt" })
            repeat(2) { poll() }
            org.junit.Assert.assertEquals("unanswered repeated polls do not spend another phase", before + 6,
                StreamService.testEvents.count { it == "stop-first-attempt" })
            expectStop(tap = true)
        } finally {
            device.pressHome()
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(stream)
            waitFor("first variant fully retired before the next", 5000, { barDiag() }) {
                !StreamService.serving && !MediaControlsService.testServiceAlive
            }
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun stockUserDismissalRetiresTheExactPausedLeaseBeforeAnyLaterNegative() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "paused"; start() }
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = androidx.test.uiautomator.UiDevice.getInstance(inst)
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        var bound: StreamCoordinator.Bound? = null
        fun poll() {
            val done = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.requestObservedPoll!! { done.countDown() }
            assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        }
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            StreamService.testStopFirstSettleMs = 2600L
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            ctx.startService(bar)
            waitFor("controls ready", 5000, { barDiag() }) { MediaControlsService.requestObservedPoll != null }
            poll()
            val delivered = java.util.concurrent.LinkedBlockingQueue<SharedClear>()
            MediaControlsService.deleteDispositionForTest = { if (it) delivered.add(acceptedSharedClear()) }
            StreamService.testEvents.removeAll { it == "stop-first-attempt" || it == "owner-exit-queued" }
            StockPhaseWitness.mark(StockPhaseWitness.Phase.SHADE_OPEN)
            val shadeOpenedForWitness = device.openNotification()
            if (!shadeOpenedForWitness) StockPhaseWitness.mark(StockPhaseWitness.Phase.SHADE_OPEN_FALSE)
            poll() // refresh the Paused row before its real, unheld SystemUI clear
            waitFor("one exact dismissible Paused lease", 5000, { barDiag() }) {
                ids() == listOf(StreamService.NOTIF_ID) && controlsCardOn(StreamService.NOTIF_ID) &&
                    card(StreamService.NOTIF_ID)?.flags?.and(android.app.Notification.FLAG_ONGOING_EVENT) == 0
            }
            StockPhaseWitness.mark(StockPhaseWitness.Phase.READ_LEASE)
            val lease = checkNotNull(sharedSwipeFrame())
            assertFalse(lease.ongoing)
            assertTrue("no accepted clear before the stimulus", delivered.isEmpty())
            val dismissal = dismissPausedForAcceptance(inst, device, lease) { delivered.isEmpty() }
            StockPhaseWitness.mark(StockPhaseWitness.Phase.SHADE_GONE)
            assertTrue("leased controls disappear from the actual shade", device.wait(
                androidx.test.uiautomator.Until.gone(ShadeFixture.rowSelector("Play", ctx.packageName)), 2500))
            StockPhaseWitness.mark(StockPhaseWitness.Phase.NATURAL_RECEIPT)
            org.junit.Assert.assertEquals("SystemUI delivered the exact selected lease's authentic clear",
                SharedClear(lease.serial, lease.generation), delivered.poll(3, java.util.concurrent.TimeUnit.SECONDS))
            StockPhaseWitness.mark(StockPhaseWitness.Phase.RECOVERY)
            waitFor("last allowed assertion has run but phase is settling", 8000, { barDiag() }) {
                StreamService.controlsReplacementBlocked() && StreamService.testEvents.count { it == "stop-first-attempt" } == 3
            }
            val observedBy = System.currentTimeMillis()
            stub.failStatus = true
            fun applyNegative(requireSettling: Boolean) {
                val applied = java.util.concurrent.LinkedBlockingQueue<Boolean>()
                MediaControlsService.pollFailureAppliedForTest = {
                    applied.add(StreamService.controlsReplacementBlocked() &&
                        StreamService.testEvents.count { it == "stop-first-attempt" } == 3)
                }
                try {
                    poll()
                    org.junit.Assert.assertEquals("negative actually applied in the required recovery phase",
                        requireSettling, applied.poll(2, java.util.concurrent.TimeUnit.SECONDS))
                } finally { MediaControlsService.pollFailureAppliedForTest = null }
                assertFalse("negative cannot retire the already-cleared lease a second time",
                    StreamService.testEvents.contains("owner-exit-queued"))
            }
            applyNegative(requireSettling = true)
            waitFor("same clear phase finishes without another phase", 8000, { barDiag() }) {
                !StreamService.controlsReplacementBlocked() && card(StreamService.NOTIF_ID)?.actions?.any { it.title.toString() == "Stop" } == true
            }
            applyNegative(requireSettling = false)
            assertFalse(StreamService.controlsReplacementBlocked())
            assertTrue("no second accepted clear", delivered.isEmpty())
            org.junit.Assert.assertEquals(3, StreamService.testEvents.count { it == "stop-first-attempt" })
            dismissal?.requireUserRemoval(device, observedBy)
            StockPhaseWitness.mark(StockPhaseWitness.Phase.CLEANUP)
        } finally {
            device.pressHome()
            StreamService.testStopFirstSettleMs = 450L
            MediaControlsService.deleteDispositionForTest = null
            MediaControlsService.disablePeriodicPoll = false
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(stream)
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }

    @Test fun oneCardNoForegroundGapAcrossTheWholeLifecycle() {
        // Post-pairing-rework the phone reaches VLC ONLY through the paired helper's /vlc/relay:
        // an unpaired seed makes every poll fail closed and the service stops itself after 5
        // failures (the first red run's posts=1 fgUp=false at timeout was exactly that path).
        // Pair through the real secure save path and aim the fake helper's relay at a plaintext
        // StatusStub, the same wiring HapticTickTest and MoviesStaleLoadTest use.
        val stub = HapticTickTest.StatusStub(); stub.start()
        HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
        val stream = Intent(ctx, StreamService::class.java)
        val bar = Intent(ctx, MediaControlsService::class.java)
        StreamService.testEvents.clear()
        var bound: StreamCoordinator.Bound? = null
        try {
            // 1. Stream alone: its MIN card on the shared id.
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            waitFor("stream card on the shared id", 15_000, { barDiag() }) { ids().contains(StreamService.NOTIF_ID) }
            assertTrue("serving", StreamService.serving)
            assertTrue("foreground held from promotion", StreamService.testForegroundActive)

            // 2. Controls attach while streaming: one card, the controls row on the shared id.
            assertTrue("controls service start accepted", ctx.startService(bar) != null)
            waitFor("controls row on the shared id", 25_000, { barDiag() }) {
                controlsCardOn(StreamService.NOTIF_ID)
            }
            assertFalse("no solo bar card while streaming", ids().contains(101))
            assertTrue("serving continues under the controls", StreamService.serving)
            assertTrue("foreground held under the controls", StreamService.testForegroundActive)
            assertTrue("server still up under the controls", bound.server.baseUrl.startsWith("https://"))

            // Losing remote playback is not losing the phone's live transfer.
            stub.state = "stopped"
            waitFor("only the real stream card after playback stops", 12_000, { barDiag() }) {
                val n = card(StreamService.NOTIF_ID)
                n != null && n.contentView == null && n.actions?.any { it.title.toString() == "Stop" } == true
            }
            assertTrue("stream is still foreground during the drop", StreamService.testForegroundActive)
            assertTrue("stream server remains available", StreamService.serving)
            stub.state = "playing"
            waitFor("fresh playback reattaches the controls", 12_000, { barDiag() }) {
                controlsCardOn(StreamService.NOTIF_ID)
            }
            StreamService.testEvents.removeAll { it == "card-reasserted" || it == "stop-first-attempt" }
            StreamService.testDropStopAssertions = 2

            // 3. Controls detach mid-stream: the stream card returns on the shared id.
            // Continuous watch covering the actual detach transition: started BEFORE the detach
            // request, sampling until the re-assert event lands (timeout 15s). Any miss of the
            // shared id, or any drop of the foreground signal, fails - a first-appearance poll
            // would not catch a gap.
            val idGap = java.util.concurrent.atomic.AtomicBoolean(false)
            val fgGap = java.util.concurrent.atomic.AtomicBoolean(false)
            val watch = kotlin.concurrent.thread {
                val deadline = System.currentTimeMillis() + 15_000
                while (System.currentTimeMillis() < deadline &&
                    !StreamService.testEvents.contains("card-reasserted")) {
                    if (!ids().contains(StreamService.NOTIF_ID)) { idGap.set(true); break }
                    if (!StreamService.testForegroundActive) { fgGap.set(true); break }
                    Thread.sleep(25)
                }
            }
            ctx.stopService(bar)
            watch.join()
            assertFalse("shared id dropped during the detach transition", idGap.get())
            assertFalse("foreground dropped during the detach transition", fgGap.get())
            waitFor("stream card re-asserted after detach", 15_000, { StreamService.testEvents.toList().toString() }) {
                StreamService.testEvents.contains("card-reasserted")
            }
            waitFor("real Stop replaces the inert detached controls on the last assertion", 10_000, { barDiag() }) {
                StreamService.testEvents.count { it == "stop-first-attempt" } == 3 &&
                    card(StreamService.NOTIF_ID)?.actions?.any { it.title.toString() == "Stop" } == true
            }
            assertFalse("no solo bar card after detach", ids().contains(101))
            assertTrue("stream still serving after controls detach", StreamService.serving)
            assertTrue("foreground still held after controls detach", StreamService.testForegroundActive)
            assertTrue("server still up after controls detach", bound.server.baseUrl.startsWith("https://"))

            // 4. Both directions must work even at the exact issued-frame cap.
            MediaControlsService.issuedFrameLimitForTest = 1
            assertTrue("controls service restart accepted", ctx.startService(bar) != null)
            waitFor("controls row back on the shared id", 25_000, { barDiag() }) {
                controlsCardOn(StreamService.NOTIF_ID)
            }
            // No item, state or action changed. A different controller instance's
            // actual foreground exit nevertheless warrants its own Stop repair.
            StreamService.testEvents.removeAll { it == "stop-first-attempt" }
            ctx.stopService(bar)
            waitFor("second independently detached owner gets all three assertions", 8000, { barDiag() }) {
                StreamService.testEvents.count { it == "stop-first-attempt" } == 3 &&
                    !StreamService.controlsReplacementBlocked() &&
                    card(StreamService.NOTIF_ID)?.actions?.any { it.title.toString() == "Stop" } == true
            }
            assertTrue("live stream remains active through both owner exits", StreamService.serving)
            assertTrue(ctx.startService(bar) != null)
            waitFor("third controller instance reattaches", 25_000, { barDiag() }) { controlsCardOn(StreamService.NOTIF_ID) }
            val retiredStreamDelete = card(StreamService.NOTIF_ID)!!.deleteIntent
            StreamCoordinator.release(ctx, bound)
            bound = null
            ctx.stopService(stream)
            waitFor("bar back on its solo id", 15_000, { barDiag() }) { ids().contains(101) }
            waitFor("shared id gone", 15_000, { barDiag() }) { !ids().contains(StreamService.NOTIF_ID) }
            waitFor("stream destroyed", 15_000, { StreamService.testEvents.toList().toString() }) {
                StreamService.testEvents.contains("destroyed")
            }
            assertFalse("foreground signal cleared at destroy", StreamService.testForegroundActive)
            // Lifecycle accounting: exactly one promotion, no refusal, no restart of the stream service.
            val evs = StreamService.testEvents.toList()
            org.junit.Assert.assertEquals("exactly one foreground promotion", 1, evs.count { it == "card-asserted" })
            assertFalse("no refused promotion", evs.contains("created-refused"))
            assertFalse("no refused re-assert", evs.contains("card-reassert-refused"))
            org.junit.Assert.assertEquals("no service restart", 1, evs.count { it == "start-command" })
            // Post-destruction no-op path, executed: a stale controls-detached callback after destroy.
            val before = StreamService.testEvents.count { it == "card-reasserted" }
            StreamService.controlsDetached()
            org.junit.Assert.assertEquals("stale callback after destroy is a no-op", before,
                StreamService.testEvents.count { it == "card-reasserted" })
            assertFalse("no card after stale callback", ids().contains(StreamService.NOTIF_ID))
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            waitFor("controls migrate onto a restarted stream", 15_000, { barDiag() }) {
                controlsCardOn(StreamService.NOTIF_ID) && !ids().contains(101)
            }
            val accepted = java.util.concurrent.atomic.AtomicReference<Boolean>()
            val delivered = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.deleteDispositionForTest = { accepted.set(it); delivered.countDown() }
            retiredStreamDelete.send()
            assertTrue("retired stream delete reached the receiver", delivered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            org.junit.Assert.assertEquals("retired stream cannot clobber live stream", false, accepted.get())
            MediaControlsService.deleteDispositionForTest = null
            assertFalse("retired delete cannot arm current Stop-first phase", StreamService.controlsReplacementBlocked())
            InstrumentationRegistry.getInstrumentation().runOnMainSync { MediaControlsService.testRemoveTask() }
            waitFor("controls remain actionable after task removal", 10_000, { barDiag() }) {
                controlsCardOn(StreamService.NOTIF_ID) && StreamService.testForegroundActive
            }
            assertTrue("phone is still serving", StreamService.serving)
            stub.state = "stopped"
            waitFor("real Stop action remains after task removal and loss of playback", 12_000, { barDiag() }) {
                card(StreamService.NOTIF_ID)?.actions?.any { it.title.toString() == "Stop" } == true
            }
            bound?.let { StreamCoordinator.release(ctx, it) }
            bound = null
            card(StreamService.NOTIF_ID)!!.actions.first { it.title.toString() == "Stop" }.actionIntent.send()
            waitFor("Stop ends the stream without restoring a solo card", 12_000, { barDiag() }) {
                !StreamService.serving && !ids().contains(101) && !ids().contains(StreamService.NOTIF_ID)
            }

        } finally {
            MediaControlsService.issuedFrameLimitForTest = 96
            StreamService.testDropStopAssertions = 0
            MediaControlsService.deleteDispositionForTest = null
            runCatching { bound?.let { StreamCoordinator.release(ctx, it) } }
            ctx.stopService(bar)
            ctx.stopService(stream)
            stub.stop()
            // The test paired through the real secure save path; leave nothing for the next class.
            runCatching { HapticTickTest.clearPairingAndPrefs(ctx) }
        }
    }
}
