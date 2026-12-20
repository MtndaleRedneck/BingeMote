package com.bingemote

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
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
        MediaControlsService.testVisibleDiscovery = true
    }
    @After fun after() {
        stop()
        MediaControlsService.performTick = original
        MediaControlsService.disablePeriodicPoll = false
        device.executeShellCommand("settings put system haptic_feedback_enabled 1")
        FixtureTeardown.cleanup(ctx)
    }
    private fun await(what: String, timeoutMs: Long = 5000, predicate: () -> Boolean) {
        val t0 = System.currentTimeMillis()
        val end = t0 + timeoutMs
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
    // Android returns this app's posts; an explicit filter also excludes delegated posts.
    private fun notifications() = ctx.getSystemService(NotificationManager::class.java).activeNotifications
        .filter { it.packageName == ctx.packageName }
    private fun activeNotification() = notifications().singleOrNull()?.notification
    private fun awaitCard() {
        await("rendered controls card posted") { activeNotification()?.contentView != null }
    }
    private fun awaitNoCard() = await("no playback notification", timeoutMs = 8000) { notifications().isEmpty() }
    private fun mainResumed(): Boolean {
        var resumed = false
        inst.runOnMainSync {
            resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).any { it is MainActivity }
        }
        return resumed
    }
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
        val posts = AtomicInteger()
        try {
            // Establish that the previous fixture's notification has left
            // Android before treating any row as this instance's startup state.
            awaitNoCard()
            MediaControlsService.postProbe = { posts.incrementAndGet() }
            HapticTickTest.seedPrefsPaired(ctx, true, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            await("service ready startup") { MediaControlsService.requestObservedPoll != null }
            assertTrue("new service must start with no notification", notifications().isEmpty())
            assertEquals("new service made no render before verified playback", 0, posts.get())
            stub.state = "stopped"
            poll("stopped", stub)
            assertTrue("first stopped sample cannot publish", notifications().isEmpty())
            assertEquals("stopped sample made no render", 0, posts.get())
            stub.state = "paused"
            assertEquals("haptics without a card", 0, hits.get())
            val beforeCommands = stub.commands.size
            poll("startup", stub)
            awaitCard()
            assertEquals("no commands before the first connected poll", beforeCommands, stub.commands.size)
        } finally { MediaControlsService.postProbe = null; stop(); stub.stop() }
    }
    private fun swipeCard(button: String) {
            device.openNotification()
            val target = device.wait(androidx.test.uiautomator.Until.findObject(androidx.test.uiautomator.By.desc(button)), 5000)
                ?: error("notification button not visible: $button")
            val y = target.visibleCenter.y
            assertTrue(device.swipe(device.displayWidth * 8 / 10, y, device.displayWidth / 20, y, 10))
        }
    @Test fun playingCardRestoresAfterRemovalButPausedDoesNot() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val sampled = CountDownLatch(1)
        val releaseSample = CountDownLatch(1)
        val sampleComplete = CountDownLatch(1)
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
            val deleteIntent = PlaybackCardDismissal.holdNaturalForTest(ctx, activeNotification()!!.deleteIntent)
            MediaControlsService.beforePollCommit = { sampled.countDown(); releaseSample.await(10, TimeUnit.SECONDS) }
            MediaControlsService.requestObservedPoll!! { sampleComplete.countDown() }
            assertTrue("old Playing was sampled before the swipe", sampled.await(5, TimeUnit.SECONDS))
            swipeCard("Pause")
            awaitNoCard()
            // Let the old freshness timer withdraw first while both the delete
            // callback and pre-swipe Playing sample are still withheld.
            await("expired foreground controls", 8000) { !MediaControlsService.foregroundUp }
            assertEquals("the pre-swipe response is still held at expiry", 1L, sampleComplete.count)
            MediaControlsService.beforePollCommit = null
            releaseSample.countDown()
            assertTrue("held poll completed", sampleComplete.await(5, TimeUnit.SECONDS))
            assertTrue("render-first detection cannot use a pre-swipe Playing sample", notifications().isEmpty())
            deleteIntent.send()
            await("confirmed delete persisted") { PlaybackCardDismissal.isDismissed(ctx) }
            // The activity can be resumed behind a still-focused shade. Close
            // that overlay before separately exercising an external app open.
            device.pressBack() // close the still-focused shade first
            device.pressHome()
            await("no resumed activity before independent app launch") { !mainResumed() }
            val activity = android.content.ComponentName(ctx, MainActivity::class.java).flattenToString()
            val launch = device.executeShellCommand("am start -W -n $activity")
            assertFalse("independent launcher failed: $launch", launch.contains("Error:"))
            await("independent external launch resumed MainActivity") { mainResumed() }
            inst.waitForIdleSync()
            assertTrue("sync must not repost cached Playing", notifications().isEmpty())
            device.pressHome()
            await("external launch left the front before testing the notification body") { !mainResumed() }
            stub.state = "paused"
            poll("paused-after-swipe", stub)
            assertTrue("paused after swipe must not repost", notifications().isEmpty())
            Store(ctx).skipMainSec = 10
            poll("paused-with-other-render-key", stub)
            assertTrue("changed key cannot repost paused controls", notifications().isEmpty())
            device.openNotification()
            stub.state = "playing"
            poll("restore-playing", stub)
            // Tap actual custom body space beside the first action, below
            // the platform header. Android 14 routes header hits to expand,
            // not to the row's body click listener.
            val row = ShadeFixture.row(device, "Pause")
            val point = ShadeFixture.bodyPoint(row)
            assertFalse("notification tap, not a prior activity launch, must reopen", mainResumed())
            assertTrue("physical tap on the actual notification body", device.click(point.x, point.y))
            await("rendered notification body resumed MainActivity") { mainResumed() }
        } finally {
            MediaControlsService.beforePollCommit = null
            releaseSample.countDown()
            device.pressHome(); stop(); stub.stop()
        }
    }
    @Test fun optimisticPauseTokenSurvivesConfirmationForTheSameItem() = checkOptimisticHandoff(changeItem = false)

    @Test fun optimisticPauseTokenCannotActOnAReplacementItem() = checkOptimisticHandoff(changeItem = true)

    @Test fun optimisticPauseCarryExpiresOnAReplacementCommit() = checkOptimisticHandoff(changeItem = true, afterConfirmation = true)

    @Test fun optimisticPauseDoesNotCarryPastItsPredecessorDeadline() = checkOptimisticHandoff(changeItem = false, expirePredecessor = true)

    @Test fun optimisticPauseDoesNotCarryAcrossInterveningPausedCommit() = checkOptimisticHandoff(changeItem = false, reconcilePausedFirst = true)

    @Test fun newerPlaySupersedesCarriedPauseBeforeWireHandoff() = checkOptimisticHandoff(changeItem = false, supersede = true)

    /** Uses the immutable action on the old notification's own RemoteViews.
     * The real shade independently verifies the old Pause is visible. */
    private fun checkOptimisticHandoff(changeItem: Boolean, afterConfirmation: Boolean = false,
        expirePredecessor: Boolean = false, reconcilePausedFirst: Boolean = false, supersede: Boolean = false) {
        val stub = HapticTickTest.StatusStub().apply { state = "paused"; start() }
        // Record the explicit intent where it is sent: the TLS helper's
        // item-control handler. The plaintext VLC stub only sees a toggle.
        val wire = HapticTickTest.StatusStub(AutoSetupCheckTest.HelperTls.context).apply { start() }
        val issued = java.util.concurrent.atomic.AtomicReference<android.app.PendingIntent>()
        val firstMutationReached = CountDownLatch(1)
        val releaseReply = CountDownLatch(1)
        val firstFinished = CountDownLatch(1)
        val verifiedAfterFirst = CountDownLatch(1)
        val subsequentDelivery = CountDownLatch(1)
        val secondResolution = java.util.concurrent.atomic.AtomicReference<Boolean>()
        val secondResolved = CountDownLatch(1)
        val beforeCarriedWire = CountDownLatch(1)
        val releaseCarriedWire = CountDownLatch(1)
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port, helperPort = wire.port)
            MediaControlsService.observeRenderedPlay = { if (it != null) issued.set(it) }
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            await("discovery ready before first toggle") { MediaControlsService.requestObservedPoll != null }
            device.openNotification()
            poll("initial Paused", stub)
            awaitCard()
            await("initial Play action issued") { issued.get() != null }
            val initial = checkNotNull(issued.get())
            stub.beforeCommandResponse = {
                firstMutationReached.countDown()
                assertTrue("release first response after capturing optimistic row", releaseReply.await(8, TimeUnit.SECONDS))
            }
            MediaControlsService.playbackCompleted = { if (it == 0) firstFinished.countDown() }
            initial.send()
            assertTrue("first toggle reached VLC before its reply", firstMutationReached.await(5, TimeUnit.SECONDS))
            assertEquals("first toggle changed VLC to Playing", "playing", stub.state)
            assertEquals(1, stub.commands.count { it.contains("pl_pause") })
            assertEquals("the first real item-control request was a resume", listOf("resume"), wire.itemPauseIntents.toList())
            await("an optimistic action distinct from old Play was issued") { issued.get() != null && issued.get() != initial }
            val pauseVisible = device.wait(androidx.test.uiautomator.Until.hasObject(androidx.test.uiautomator.By.desc("Pause")), 800)
            assertTrue("the earlier optimistic Pause reaches real SystemUI", pauseVisible)
            val oldNotification = checkNotNull(activeNotification())
            val olderRender = checkNotNull(oldNotification.deleteIntent)
            val oldContentView = checkNotNull(oldNotification.contentView)
            fun clickRetainedPause() {
                inst.runOnMainSync {
                    val oldRow = oldContentView.apply(ctx, FrameLayout(ctx))
                    assertEquals("the retained notification's own action is Pause", "Pause",
                        oldRow.findViewById<View>(R.id.btn_play_pause).contentDescription)
                    assertTrue(oldRow.findViewById<View>(R.id.btn_play_pause).performClick())
                }
            }
            // The confirmation must commit while the exact earlier issued token is held.
            // Model an Android update shed, so it cannot be replaced by a newer token in the fixture.
            MediaControlsService.suppressPlayingSubmissionForTest = true
            MediaControlsService.pollCommitted = { verifiedAfterFirst.countDown() }
            fun replaceItem() {
                stub.tapStamp = "f".repeat(64)
                wire.tapStamp = stub.tapStamp
                stub.filename = "successor.mkv"
            }
            if (changeItem && !afterConfirmation) replaceItem()
            // Model a fresh Playing commit that beats the old expiry callback
            // after the old deadline. Only the predecessor's deadline is lowered.
            if (expirePredecessor) MediaControlsService.clampPreviousPauseDeadlineForTest =
                android.os.SystemClock.elapsedRealtime() - 1L
            if (reconcilePausedFirst) stub.state = "paused"
            releaseReply.countDown()
            assertTrue("first command finished", firstFinished.await(5, TimeUnit.SECONDS))
            assertTrue("first fresh reconciliation committed", verifiedAfterFirst.await(5, TimeUnit.SECONDS))
            MediaControlsService.pollCommitted = null
            if (reconcilePausedFirst) {
                val stalePauseResolved = CountDownLatch(1)
                val acceptedWhilePaused = java.util.concurrent.atomic.AtomicReference<Boolean>()
                MediaControlsService.playbackResolutionForTest = { acceptedWhilePaused.set(it); stalePauseResolved.countDown() }
                // The same item resumes directly on the PC before the next
                // phone poll. A stale force-pause would no longer be a no-op.
                stub.state = "playing"
                clickRetainedPause()
                assertTrue("old Pause reaches ordinary admission immediately after Paused", stalePauseResolved.await(4, TimeUnit.SECONDS))
                assertEquals("the ordinary path also rejects the consumed Pause", false, acceptedWhilePaused.get())
                assertEquals(listOf("resume"), wire.itemPauseIntents.toList())
                assertEquals("independent resume stayed Playing", "playing", stub.state)
                MediaControlsService.playbackResolutionForTest = null
                val unrelatedPlayingCommitted = CountDownLatch(1)
                MediaControlsService.pollCommitted = { unrelatedPlayingCommitted.countDown() }
                poll("observe the same item's independent resume", stub)
                assertTrue("unrelated Playing committed after intervening Paused", unrelatedPlayingCommitted.await(4, TimeUnit.SECONDS))
                MediaControlsService.pollCommitted = null
            }
            if (afterConfirmation) {
                val replacementCommitted = CountDownLatch(1)
                MediaControlsService.pollCommitted = { replacementCommitted.countDown() }
                replaceItem()
                poll("replacement after compatibility", stub)
                assertTrue("replacement committed after the carry was created", replacementCommitted.await(4, TimeUnit.SECONDS))
                MediaControlsService.pollCommitted = null
            }
            if (!reconcilePausedFirst) assertEquals("withholding the new submission leaves the earlier app-query identity",
                olderRender, activeNotification()?.deleteIntent)
            val confirmedToken = issued.get()
            if (supersede) {
                // Use the logical fresh frame during this ordering test so the
                // carried Pause can issue the next optimistic Play. This is not a SystemUI receipt.
                MediaControlsService.includeQueuedControlsForTest = true
                MediaControlsService.beforeFinalCarriedDispatchForTest = {
                    beforeCarriedWire.countDown()
                    check(releaseCarriedWire.await(5, TimeUnit.SECONDS))
                }
            }
            MediaControlsService.beforePlaybackDelivery = { subsequentDelivery.countDown() }
            MediaControlsService.playbackResolutionForTest = { accepted ->
                secondResolution.set(accepted)
                secondResolved.countDown()
            }
            clickRetainedPause()
            assertTrue("exact retained action reached playback admission", secondResolved.await(4, TimeUnit.SECONDS))
            if (changeItem || expirePredecessor || reconcilePausedFirst) {
                assertEquals("old optimistic action rejected after incompatible reconciliation", false, secondResolution.get())
                assertEquals(1, stub.commands.count { it.contains("pl_pause") })
                assertEquals("playing", stub.state)
            } else {
                assertEquals("exact same-item optimistic Pause stays actionable after confirmation", true, secondResolution.get())
                assertTrue("same-item Pause reaches the dispatch worker", subsequentDelivery.await(4, TimeUnit.SECONDS))
                if (supersede) {
                    assertTrue("carried Pause held with the IO fence before its final wire check", beforeCarriedWire.await(4, TimeUnit.SECONDS))
                    await("the later Play action was issued") { issued.get() != null && issued.get() != confirmedToken }
                    val newerAccepted = CountDownLatch(1)
                    val newerWorker = CountDownLatch(1)
                    MediaControlsService.playbackResolutionForTest = { if (it) newerAccepted.countDown() }
                    MediaControlsService.beforePlaybackDelivery = { newerWorker.countDown() }
                    checkNotNull(issued.get()).send()
                    assertTrue("later Play admitted while carried Pause is held", newerAccepted.await(4, TimeUnit.SECONDS))
                    assertTrue("later Play worker came to the fence", newerWorker.await(4, TimeUnit.SECONDS))
                    assertEquals("no later wire command overtakes the carried Pause at the fence",
                        listOf("resume"), wire.itemPauseIntents.toList())
                    releaseCarriedWire.countDown()
                    await("the newer resume reaches the wire, not the superseded pause") { wire.itemPauseIntents.size >= 2 }
                    assertEquals(listOf("resume", "resume"), wire.itemPauseIntents.toList())
                } else {
                    await("exact second wire toggle") { stub.commands.count { it.contains("pl_pause") } == 2 }
                    assertEquals("paused", stub.state)
                }
            }
        } finally {
            releaseReply.countDown()
            releaseCarriedWire.countDown()
            MediaControlsService.beforeFinalCarriedDispatchForTest = null
            MediaControlsService.includeQueuedControlsForTest = false
            MediaControlsService.playbackResolutionForTest = null
            MediaControlsService.clampPreviousPauseDeadlineForTest = null
            MediaControlsService.beforePlaybackDelivery = null
            MediaControlsService.playbackCompleted = null
            MediaControlsService.pollCommitted = null
            MediaControlsService.observeRenderedPlay = null
            MediaControlsService.suppressPlayingSubmissionForTest = false
            device.pressHome()
            stop()
            wire.stop()
            stub.stop()
        }
    }

    @Test fun delayedDeleteEvidenceSurvivesServiceTeardown() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val intent = Intent(ctx, MediaControlsService::class.java)
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, true, stub.port)
            ctx.startService(intent)
            await("service ready") { MediaControlsService.requestObservedPoll != null }
            poll("playing", stub)
            awaitCard()
            val deleteIntent = PlaybackCardDismissal.holdNaturalForTest(ctx, activeNotification()!!.deleteIntent)
            swipeCard("Pause")
            awaitNoCard()
            // No old-instance callback, sync or poll may persist this swipe.
            stop()
            assertFalse("absence alone must not persist a dismissal", PlaybackCardDismissal.isDismissed(ctx))
            deleteIntent.send()
            await("delete delivered with no service alive") { PlaybackCardDismissal.isDismissed(ctx) }
            assertFalse("delete must not start controls service", MediaControlsService.testServiceAlive)
            stub.state = "paused"
            ctx.startService(intent)
            await("replacement discovery service ready") { MediaControlsService.requestObservedPoll != null }
            poll("paused-after-service-restart", stub)
            assertTrue("a replacement service reposted paused controls", notifications().isEmpty())
            stub.state = "playing"
            poll("playing-after-service-restart", stub)
            awaitCard()
        } finally {
            device.pressHome(); stop(); stub.stop()
        }
    }
    @Test fun silentPlayingPostSuppressionDoesNotRetireTheOldDelete() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val intent = Intent(ctx, MediaControlsService::class.java)
        val releaseHeld = CountDownLatch(1)
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, true, stub.port)
            ctx.startService(intent)
            await("original service ready") { MediaControlsService.requestObservedPoll != null }
            poll("original-playing", stub)
            awaitCard()
            val oldDelete = PlaybackCardDismissal.holdNaturalForTest(ctx, activeNotification()!!.deleteIntent)
            val beforeClear = PlaybackCardDismissal.dismissedThrough(ctx)
            swipeCard("Pause")
            awaitNoCard()
            // The OS need not send a callback before the row disappears. In this
            // ordering fixture, the receiver must not commit a clear until replay.
            assertEquals("no clear credited before explicit replay", beforeClear, PlaybackCardDismissal.dismissedThrough(ctx))
            stop()

            // Model a nonthrowing Android submission whose candidate is not visible.
            MediaControlsService.suppressPlayingSubmissionForTest = true
            MediaControlsService.includeQueuedControlsForTest = true
            ctx.startService(intent)
            await("replacement service ready") { MediaControlsService.requestObservedPoll != null }
            val committed = CountDownLatch(1)
            MediaControlsService.pollCommitted = { committed.countDown() }
            poll("playing-submission-suppressed", stub)
            assertTrue("Playing reached the renderer", committed.await(1, TimeUnit.SECONDS))
            MediaControlsService.pollCommitted = null
            assertTrue("OS shows no replacement card", notifications().isEmpty())
            val disposition = java.util.concurrent.atomic.AtomicReference<Boolean>()
            val received = CountDownLatch(1)
            MediaControlsService.deleteDispositionForTest = { disposition.set(it); received.countDown() }
            val held = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val staleCommit = AtomicInteger()
            MediaControlsService.beforePollCommit = { held.countDown(); releaseHeld.await(10, TimeUnit.SECONDS) }
            MediaControlsService.pollCommitted = { staleCommit.incrementAndGet() }
            MediaControlsService.requestObservedPoll!! { finished.countDown() }
            assertTrue("a new poll was held before the old delete", held.await(5, TimeUnit.SECONDS))
            oldDelete.send()
            assertTrue("old delete reached the receiver", received.await(5, TimeUnit.SECONDS))
            assertEquals("a newer queued-but-unposted candidate cannot retire the prior delete", true, disposition.get())
            assertTrue(PlaybackCardDismissal.isDismissed(ctx))
            releaseHeld.countDown()
            assertTrue("pre-clear poll completed after the callback", finished.await(5, TimeUnit.SECONDS))
            assertEquals("queued-looking candidate cannot let the pre-clear sample commit", 0, staleCommit.get())
            MediaControlsService.beforePollCommit = null
            MediaControlsService.pollCommitted = null
            MediaControlsService.deleteDispositionForTest = null
            stop()

            MediaControlsService.suppressPlayingSubmissionForTest = false
            MediaControlsService.includeQueuedControlsForTest = false
            stub.state = "paused"
            ctx.startService(intent)
            await("service ready after suppression") { MediaControlsService.requestObservedPoll != null }
            poll("paused-after-suppression", stub)
            assertTrue("Paused must still honor the valid old swipe", notifications().isEmpty())
            stub.state = "playing"
            poll("playing-actually-posts", stub)
            awaitCard()
            assertTrue("a submission alone is not evidence about the user's previous swipe", PlaybackCardDismissal.isDismissed(ctx))
        } finally {
            releaseHeld.countDown()
            MediaControlsService.beforePollCommit = null
            MediaControlsService.suppressPlayingSubmissionForTest = false
            MediaControlsService.includeQueuedControlsForTest = false
            MediaControlsService.deleteDispositionForTest = null
            MediaControlsService.pollCommitted = null
            device.pressHome(); stop(); stub.stop()
        }
    }
    @Test fun silentlyShedUpdateKeepsTheEarlierVisibleRowsActionsLive() {
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val intent = Intent(ctx, MediaControlsService::class.java)
        val posts = AtomicInteger()
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            Store(ctx).skipMainSec = 5
            ctx.startService(intent)
            await("service ready") { MediaControlsService.requestObservedPoll != null }
            poll("original controls", stub)
            awaitCard()
            val oldDelete = activeNotification()!!.deleteIntent
            MediaControlsService.postProbe = { posts.incrementAndGet() }
            MediaControlsService.suppressPlayingSubmissionForTest = true
            Store(ctx).skipMainSec = 10
            poll("changed update shed", stub)
            assertEquals("new desired render was submitted", 1, posts.get())
            Thread.sleep(1600) // elapsed resend threshold, not a delivery or command proof
            poll("healthy heartbeat with retained old row", stub)
            assertEquals("retained old row must not dedupe the newer update", 2, posts.get())
            assertEquals(oldDelete, activeNotification()!!.deleteIntent)
            device.openNotification()
            val oldButton = device.wait(androidx.test.uiautomator.Until.findObject(
                androidx.test.uiautomator.By.desc("Forward 5 seconds")), 5000)
                ?: error("the original button is not displayed in SystemUI")
            val center = oldButton.visibleCenter
            assertTrue(device.click(center.x, center.y))
            await("visible original seek dispatched") { stub.commands.any { it.contains("command=seek") } }
        } finally {
            MediaControlsService.postProbe = null
            MediaControlsService.suppressPlayingSubmissionForTest = false
            device.pressHome(); stop(); stub.stop()
        }
    }
    @Test fun backgroundItemChangeReplacesAnIncompatibleRowWithoutStoppingDiscovery() {
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            await("service ready") { MediaControlsService.requestObservedPoll != null }
            poll("initial item", stub)
            awaitCard()
            device.pressHome()
            MediaControlsService.testVisibleDiscovery = false
            await("genuine background") { !MediaControls.canDiscover() }
            val first = activeNotification()!!.deleteIntent
            stub.tapStamp = "f".repeat(64)
            stub.filename = "replacement.mkv"
            MediaControlsService.suppressPlayingSubmissionForTest = true
            poll("replacement submitted but old row retained", stub)
            assertEquals(first, activeNotification()!!.deleteIntent)
            inst.runOnMainSync { MediaControlsService.renderActionlessForTest() }
            assertTrue("actionless render cannot tear down a healthy pending replacement", MediaControlsService.testServiceAlive)
            assertEquals(first, activeNotification()!!.deleteIntent)
            MediaControlsService.suppressPlayingSubmissionForTest = false
            Thread.sleep(1600) // elapsed retry threshold, not display proof
            poll("fresh retry for replacement item", stub)
            await("fresh replacement remains foreground while backgrounded") {
                activeNotification()?.let { it.deleteIntent != first && it.contentView != null } == true
            }
            assertTrue(MediaControlsService.testServiceAlive)
        } finally {
            MediaControlsService.suppressPlayingSubmissionForTest = false
            stop(); stub.stop()
        }
    }

    @Test fun capPreservesTheCompatibleRetainedRowAndItsAction() {
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            Store(ctx).skipMainSec = 5
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            await("service ready") { MediaControlsService.requestObservedPoll != null }
            poll("original row", stub)
            val row = currentRow()
            val originalDelete = activeNotification()!!.deleteIntent
            MediaControlsService.issuedFrameLimitForTest = 1
            MediaControlsService.testVisibleDiscovery = false
            Store(ctx).skipMainSec = 10
            poll("changed desired row at cap", stub)
            assertEquals(originalDelete, activeNotification()!!.deleteIntent)
            assertTrue(MediaControlsService.testServiceAlive)
            inst.runOnMainSync { assertTrue(row.findViewById<View>(R.id.btn_forward).performClick()) }
            await("compatible retained row remains actionable") { stub.commands.any { it.contains("command=seek") } }
            stub.state = "paused"
            poll("actual Paused state while cap remains full", stub)
            await("new state supersedes old row even at cap") {
                activeNotification()?.let { it.deleteIntent != originalDelete && it.contentView != null } == true
            }
            device.openNotification()
            val play = device.findObject(androidx.test.uiautomator.UiSelector().description("Play"))
            assertTrue("Paused publishes a real visible Play button", play.waitForExists(5000))
            play.click()
            await("button resumes the same item") { stub.state == "playing" }
        } finally {
            device.pressHome()
            MediaControlsService.issuedFrameLimitForTest = 96
            stop(); stub.stop()
        }
    }

    @Test fun delayedOldDeleteWithdrawsAReplacementPausedCard() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 34)
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val intent = Intent(ctx, MediaControlsService::class.java)
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            HapticTickTest.seedPrefsPaired(ctx, true, stub.port)
            ctx.startService(intent)
            await("original service ready") { MediaControlsService.requestObservedPoll != null }
            poll("playing before the swipe", stub)
            awaitCard()
            val oldDelete = PlaybackCardDismissal.holdNaturalForTest(ctx, activeNotification()!!.deleteIntent)
            swipeCard("Pause")
            awaitNoCard()
            stop()

            stub.state = "paused"
            ctx.startService(intent)
            await("replacement ready") { MediaControlsService.requestObservedPoll != null }
            poll("replacement pauses before receipt of old swipe", stub)
            awaitCard()
            oldDelete.send()
            await("the old swipe was recorded") { PlaybackCardDismissal.isDismissed(ctx) }
            awaitNoCard()
            poll("paused cannot revive the withdrawn row", stub)
            assertTrue(notifications().isEmpty())
        } finally {
            device.pressHome(); stop(); stub.stop()
        }
    }
    @Test fun normalServiceShutdownDoesNotConcealPausedPlaybackAfterRestart() {
        val stub = HapticTickTest.StatusStub().apply { state = "paused"; start() }
        val store = Store(ctx)
        val intent = Intent(ctx, MediaControlsService::class.java)
        try {
            HapticTickTest.seedPrefsPaired(ctx, true, stub.port)
            ctx.startService(intent)
            await("service ready") { MediaControlsService.requestObservedPoll != null }
            poll("initial-paused", stub)
            awaitCard()
            store.lockScreenControls = false
            MediaControls.sync(ctx, store)
            await("normal shutdown") { !MediaControlsService.testServiceAlive }
            awaitNoCard()
            assertFalse(PlaybackCardDismissal.isDismissed(ctx))
            store.lockScreenControls = true
            MediaControls.sync(ctx, store)
            await("replacement service ready") { MediaControlsService.requestObservedPoll != null }
            poll("first-paused-after-normal-shutdown", stub)
            awaitCard()
        } finally { stop(); stub.stop() }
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
    @Test fun cardExpiresDuringAStalledPoll() {
        val stub = HapticTickTest.StatusStub(); stub.start()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        try {
            HapticTickTest.seedPrefsPaired(ctx, true, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            await("service ready") { MediaControlsService.requestObservedPoll != null }
            poll("connected", stub)
            awaitCard()
            MediaControlsService.beforePollCommit = { held.countDown(); release.await(10, TimeUnit.SECONDS) }
            MediaControlsService.requestObservedPoll!! { done.countDown() }
            assertTrue("poll reached the barrier", held.await(5, TimeUnit.SECONDS))
            awaitNoCard()
            assertEquals("card must expire without completion", 1L, done.count)
        } finally {
            MediaControlsService.beforePollCommit = null
            release.countDown()
            stop(); stub.stop()
        }
    }

    @Test fun oldVolumeReadCannotWriteAfterDismissalAndPlayingRepost() {
        val helper = HapticTickTest.StatusStub(AutoSetupCheckTest.HelperTls.context).apply { start() }
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(1)
        try {
            HapticTickTest.seedPrefsPaired(ctx, true, stub.port)
            HapticTickTest.pairWithHelper(Store(ctx), helper.port, "x")
            helper.beforeVolumeResponse = { held.countDown(); release.await(6, TimeUnit.SECONDS) }
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            await("service ready") { MediaControlsService.requestObservedPoll != null }
            poll("connected", stub)
            val row = currentRow()
            val deleteIntent = activeNotification()!!.deleteIntent
            MediaControlsService.volumeCompleted = { completed.countDown() }
            inst.runOnMainSync { assertTrue(row.findViewById<View>(R.id.btn_vol_up).performClick()) }
            assertTrue("volume read did not reach the paired PC", held.await(5, TimeUnit.SECONDS))
            // Dispatch the actual posted delete intent without a slow UI gesture,
            // so the held HTTP read is still live when the next real poll commits.
            deleteIntent.send()
            await("delete accepted") { PlaybackCardDismissal.isDismissed(ctx) }
            poll("confirmed-playing restores during volume read", stub)
            awaitCard()
            assertTrue("a Playing submission alone does not erase the previous swipe", PlaybackCardDismissal.isDismissed(ctx))
            assertEquals("old action is still blocked in its read", 1L, completed.count)
            release.countDown()
            assertTrue("the deferred volume action finished", completed.await(5, TimeUnit.SECONDS))
            assertEquals("no volume mutation from the retired card after repost", 0, helper.volumeWrites.get())
            val freshCompleted = CountDownLatch(1)
            MediaControlsService.volumeCompleted = { freshCompleted.countDown() }
            val freshRow = currentRow()
            inst.runOnMainSync { assertTrue(freshRow.findViewById<View>(R.id.btn_vol_up).performClick()) }
            assertTrue("an actual tap on the newer card still works", freshCompleted.await(5, TimeUnit.SECONDS))
            assertEquals("exactly the newer tap wrote volume", 1, helper.volumeWrites.get())
            assertFalse("newer interaction supersedes the old swipe", PlaybackCardDismissal.isDismissed(ctx))
        } finally {
            MediaControlsService.volumeCompleted = null
            release.countDown(); stop(); helper.stop(); stub.stop()
        }
    }

    @Test fun coldBackgroundActionDoesNotStartControls() {
        HapticTickTest.seedPrefsPaired(ctx, true, HapticTickTest.deadPort())
        MediaControlsService.testVisibleDiscovery = false
        val destroyed = CountDownLatch(1)
        MediaControlsService.serviceDestroyed = { destroyed.countDown() }
        try {
            ctx.startService(Intent(ctx, MediaControlsService::class.java).setAction("com.bingemote.action.PLAY_PAUSE"))
            assertTrue("cold action must stop the service", destroyed.await(5, TimeUnit.SECONDS))
            assertTrue(notifications().isEmpty())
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
