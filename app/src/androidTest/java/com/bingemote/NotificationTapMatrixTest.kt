package com.bingemote

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the actual RemoteViews PendingIntents, not manufactured action strings. */
class NotificationTapMatrixTest {
    @get:Rule val failureDump = FailureDumpRule()

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val device = UiDevice.getInstance(inst)
    private val hits = AtomicInteger()
    private lateinit var original: (Context) -> Unit
    private val ids = listOf(R.id.btn_rewind, R.id.btn_vol_down, R.id.btn_play_pause, R.id.btn_vol_up, R.id.btn_forward)

    private fun stop() {
        val latch = CountDownLatch(1)
        MediaControlsService.serviceDestroyed = { latch.countDown() }
        ctx.stopService(Intent(ctx, MediaControlsService::class.java))
        if (MediaControlsService.testServiceAlive) assertTrue(latch.await(5, TimeUnit.SECONDS))
        MediaControlsService.serviceDestroyed = null
    }
    @Before fun before() {
        stop()
        device.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
        device.executeShellCommand("settings put system haptic_feedback_enabled 1")
        original = MediaControlsService.performTick
        MediaControlsService.performTick = { hits.incrementAndGet() }
        MediaControlsService.disablePeriodicPoll = true
    }
    @After fun after() {
        stop()
        MediaControlsService.performTick = original
        MediaControlsService.disablePeriodicPoll = false
        device.executeShellCommand("settings put system haptic_feedback_enabled 1")
        FixtureTeardown.cleanup(ctx)
    }
    private fun await(what: String, predicate: () -> Boolean) {
        val t0 = System.currentTimeMillis()
        val end = t0 + 5000
        while (System.currentTimeMillis() < end) { if (predicate()) return; Thread.sleep(30) }
        // Pre-finally evidence at the failure point; the rule dump runs post-teardown.
        PreconditionDiag.capture("tapmatrix-await", what, t0,
            "alive=${MediaControlsService.testServiceAlive} observerSet=${MediaControlsService.requestObservedPoll != null}")
        fail("Timed out: $what")
    }
    private fun poll(tag: String = "", stub: HapticTickTest.StatusStub? = null) {
        val latch = CountDownLatch(1)
        val stubBefore = stub?.polls?.get()
        MediaControlsService.requestObservedPoll!! { latch.countDown() }
        val t0 = System.currentTimeMillis()
        val observed = latch.await(5, TimeUnit.SECONDS)
        if (!observed) PreconditionDiag.capture("tapmatrix-poll", "observed poll $tag", t0,
            "iteration=$tag alive=${MediaControlsService.testServiceAlive} observerSet=${MediaControlsService.requestObservedPoll != null} testPollSet=${MediaControlsService.requestTestPoll != null} stubPollsBefore=$stubBefore stubPollsAfter=${stub?.polls?.get()} (unchanged=pre-HTTP path; increased=completion path - a diagnosis lead, not exoneration)")
        assertTrue("observed poll", observed)
    }
    private fun activeNotification() = ctx.getSystemService(NotificationManager::class.java)
        .activeNotifications.singleOrNull { it.packageName == ctx.packageName }?.notification
    private fun awaitCard() {
        await("rendered controls card posted") { activeNotification()?.contentView != null }
    }
    private fun awaitNoCard() = await("no playback notification") { activeNotification() == null }
    private fun currentRow(): View {
        awaitCard()
        val n = activeNotification()!!
        lateinit var row: View
        inst.runOnMainSync { row = n.contentView.apply(ctx, FrameLayout(ctx)) }
        return row
    }
    private fun matrix(appOn: Boolean = true, systemOn: Boolean = true) {
        for (id in ids) {
            stop(); hits.set(0)
            val stub = HapticTickTest.StatusStub(); stub.start()
            try {
                // The redesign renders actionable bar buttons only for a Secure-paired helper
                // (Store.isConfigured requires PairedCredential.State.Secure): pair it through
                // BM's own production-path fixture instead of seeding bare legacy prefs, which
                // resolve to NeedsRepair by design and render nothing.
                HapticTickTest.seedPrefsPaired(ctx, appOn, stub.port)
                device.executeShellCommand("settings put system haptic_feedback_enabled ${if (systemOn) 1 else 0}")
                ctx.startService(Intent(ctx, MediaControlsService::class.java))
                await("service ready $id") { MediaControlsService.requestObservedPoll != null }
                poll("connected/$id", stub)
                val row = currentRow()
                val beforeCommands = stub.commands.size
                val posts = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
                MediaControlsService.postProbe = { posts.add(it) }
                inst.runOnMainSync { assertTrue(row.findViewById<View>(id).performClick()) }
                if (appOn && systemOn) await("one feedback for $id") { hits.get() == 1 }
                Thread.sleep(500)
                assertEquals("feedback $id", if (appOn && systemOn) 1 else 0, hits.get())
                if (id == R.id.btn_play_pause) {
                    await("connected Play command $id") { stub.commands.drop(beforeCommands).any { it.contains("pl_pause") } }
                    assertTrue("connected Play glyph feedback missing", posts.isNotEmpty())
                }
            } finally { MediaControlsService.postProbe = null; stop(); stub.stop() }
        }
    }
    @Test fun startupAndStoppedPollDoNotPostUntilPlaybackIsVerified() {
        val stub = HapticTickTest.StatusStub(); stub.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, true, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            await("service ready startup") { MediaControlsService.requestObservedPoll != null }
            assertTrue(activeNotification() == null)
            stub.state = "stopped"
            poll("stopped", stub)
            assertTrue(activeNotification() == null)
            stub.state = "paused"
            assertEquals("haptics without a card", 0, hits.get())
            val beforeCommands = stub.commands.size
            poll("startup", stub)
            awaitCard()
            assertEquals("no commands before the first connected poll", beforeCommands, stub.commands.size)
        } finally { stop(); stub.stop() }
    }
    @Test fun playingCardRestoresAfterRemovalButPausedDoesNot() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        fun swipeCard(button: String) {
            device.openNotification()
            val target = device.wait(androidx.test.uiautomator.Until.findObject(androidx.test.uiautomator.By.desc(button)), 5000)
                ?: error("notification button not visible: $button")
            val y = target.visibleCenter.y
            assertTrue(device.swipe(device.displayWidth * 8 / 10, y, device.displayWidth / 20, y, 10))
        }
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, true, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            await("service ready") { MediaControlsService.requestObservedPoll != null }
            poll("playing", stub)
            awaitCard()
            assertTrue(activeNotification()!!.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
            assertEquals(ctx.packageName, activeNotification()!!.contentIntent.creatorPackage)
            assertTrue(activeNotification()!!.contentIntent.isActivity)
            val openApp = activeNotification()!!.contentIntent
            swipeCard("Pause")
            awaitNoCard()
            poll("restore-playing", stub)
            awaitCard()
            stub.state = "paused"
            poll("paused", stub)
            assertEquals(0, activeNotification()!!.flags and android.app.Notification.FLAG_ONGOING_EVENT)
            swipeCard("Play")
            awaitNoCard()
            poll("stay-dismissed-paused", stub)
            assertTrue(activeNotification() == null)
            device.pressHome()
            openApp.send()
            await("notification opens this app") { device.currentPackageName == ctx.packageName }
        } finally { device.pressHome(); stop(); stub.stop() }
    }
    @Test fun connectedAllFiveAcknowledgeOnce() = matrix()
    // Even a held action from a previously visible card must not work after loss.
    @Test fun lostConnectionWithdrawsCardAndLeaksNothing() {
        val stub = HapticTickTest.StatusStub(); stub.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, true, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            await("service ready lost") { MediaControlsService.requestObservedPoll != null }
            poll("lost-connect", stub)
            val staleRow = currentRow()
            hits.set(0)
            val beforeCommands = stub.commands.size
            stub.failStatus = true
            poll("lost-fail", stub)
            awaitNoCard()
            inst.runOnMainSync { staleRow.findViewById<View>(R.id.btn_play_pause).performClick() }
            Thread.sleep(500)
            assertEquals("haptics after the connection died", 0, hits.get())
            assertEquals("commands after the connection died", beforeCommands, stub.commands.size)
        } finally { stop(); stub.stop() }
    }
    @Test fun coldBackgroundActionDoesNotStartControls() {
        HapticTickTest.seedPrefsPaired(ctx, true, HapticTickTest.deadPort())
        MediaControlsService.testVisibleDiscovery = false
        val destroyed = CountDownLatch(1)
        MediaControlsService.serviceDestroyed = { destroyed.countDown() }
        try {
            ctx.startService(Intent(ctx, MediaControlsService::class.java).setAction("com.bingemote.action.PLAY_PAUSE"))
            assertTrue("cold action must stop the service", destroyed.await(5, TimeUnit.SECONDS))
            assertTrue(activeNotification() == null)
            assertEquals(0, hits.get())
        } finally { MediaControlsService.serviceDestroyed = null }
    }
    @Test fun appOffSuppressesAllFive() = matrix(appOn = false)
    @Test fun systemOffSuppressesAllFive() = matrix(systemOn = false)
    @Test fun unknownAndStartNeverAcknowledge() {
        HapticTickTest.seedPrefsPaired(ctx, true, HapticTickTest.deadPort())
        ctx.startService(Intent(ctx, MediaControlsService::class.java))
        await("service") { MediaControlsService.testServiceAlive }
        ctx.startService(Intent(ctx, MediaControlsService::class.java).setAction("unknown"))
        Thread.sleep(500)
        assertEquals(0, hits.get())
    }
}
