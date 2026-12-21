package com.bingemote

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.bingemote.stream.StreamCoordinator
import com.bingemote.stream.StreamService
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the existing foreground service and real shade across a post-stream check. */
@RunWith(AndroidJUnit4::class)
class PostStreamPollEvidenceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val device by lazy { UiDevice.getInstance(inst) }
    private fun notifications() = ctx.getSystemService(NotificationManager::class.java).activeNotifications
    private fun log(prefix: String, step: String, pixels: Boolean = false) {
        val dir = checkNotNull(ctx.getExternalFilesDir(null))
        val ids = notifications().joinToString(",") { row ->
            val n = row.notification
            val kind = if (n.actions?.any { it.title.toString() == "Stop" } == true) "Stop"
                else if (n.contentView != null) "Controls"
                else if (n.extras.getCharSequence("android.title") == "Checking PC playback") "Checking" else "Other"
            "${row.id}:$kind"
        }
        File(dir, "post-stream-$prefix.trace").appendText("${SystemClock.elapsedRealtime()} $step ids=[$ids] controlsFg=${MediaControlsService.foregroundUp} stream=${StreamService.serving}\n")
        if (pixels) assertTrue("capture $step", device.takeScreenshot(File(dir, "post-stream-$prefix-$step.png")))
    }
    private fun await(what: String, timeout: Long = 6_000L, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        while (!predicate() && SystemClock.elapsedRealtime() < end) Thread.sleep(50)
        assertTrue(what, predicate())
    }
    private enum class Outcome(val report: String, val lateEffect: String? = null) {
        PLAYING("positive"), NEGATIVE("negative"), TIMEOUT("timeout"), OPEN("open"), REPLACED("replaced"),
        LATE_POSITIVE("late-positive", "positive"), LATE_NEGATIVE("late-negative", "negative"),
        LATE_AUTH("late-auth", "auth"), LATE_SUBMIT("late-submit", "submit"),
        LATE_NO_CARD("late-no-card", "withdraw"), FAILED_SUCCESSOR("failed-successor"),
        LATE_DISMISSED_PAUSED("late-dismissed-paused", "render-exit"),
        LATE_NEGATIVE_WITHDRAW("late-negative-withdraw", "withdraw")
    }

    @Test fun freshPlayingMigratesOffTheEndedStream() = proveAfterStop(Outcome.PLAYING)
    @Test fun appliedNegativeRetiresTheEndedStreamCheck() = proveAfterStop(Outcome.NEGATIVE)
    @Test fun heldResponseCannotRepostAfterTimeout() = proveAfterStop(Outcome.TIMEOUT)
    @Test fun checkingRowBodyReopensApp() = proveAfterStop(Outcome.OPEN)
    @Test fun oldResponseAndTimeoutDoNotRemoveReplacementStream() = proveAfterStop(Outcome.REPLACED)
    @Test fun negativePastDeadlineCannotApplyBeforeTimerCallback() = proveAfterStop(Outcome.LATE_NEGATIVE)
    @Test fun positivePastDeadlineCannotApplyBeforeTimerCallback() = proveAfterStop(Outcome.LATE_POSITIVE)
    @Test fun authPastDeadlineCannotAdmitRepairBeforeTimerCallback() = proveAfterStop(Outcome.LATE_AUTH)
    @Test fun renderCrossingDeadlineMustNotSubmitSoloRow() = proveAfterStop(Outcome.LATE_SUBMIT)
    @Test fun noCardRenderCrossingDeadlineDoesNotCommit() = proveAfterStop(Outcome.LATE_NO_CARD)
    @Test fun successorWithoutServerCannotRenewTheOriginalDeadline() = proveAfterStop(Outcome.FAILED_SUCCESSOR)
    @Test fun dismissedSharedPausedRenderExitsThroughExpiryRollback() = proveAfterStop(Outcome.LATE_DISMISSED_PAUSED)
    @Test fun negativeWithdrawalCrossingDeadlineDoesNotReportApplied() = proveAfterStop(Outcome.LATE_NEGATIVE_WITHDRAW)

    private fun proveAfterStop(outcome: Outcome) {
        val prefix = outcome.report
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val stream = Intent(ctx, StreamService::class.java)
        val bar = Intent(ctx, MediaControlsService::class.java)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val applied = CountDownLatch(1)
        val done = CountDownLatch(1)
        val repair = CountDownLatch(1)
        val enteredBeforeDeadline = AtomicBoolean(false)
        val gateCrossedDeadline = AtomicBoolean(false)
        val expiryRolledBack = AtomicBoolean(false)
        val firstDeadline = AtomicLong()
        val attemptedServer = CountDownLatch(1)
        val attemptedBeforeDeadline = AtomicBoolean(false)
        var bound: StreamCoordinator.Bound? = null
        val stopNode = By.text("Stop")
        val checkingNode = By.text("Checking PC playback")
        val controlsNode = By.res(ctx.packageName, "btn_play_pause")
        val monitorRunning = AtomicBoolean(false)
        val monitorSawTwo = AtomicBoolean(false)
        val monitorSampled = AtomicBoolean(false)
        var monitor: Thread? = null
        fun assertSingleRowSampled() {
            monitorRunning.set(false)
            monitor?.join(1_000L)
            assertTrue("sampled app row IDs during handoff", monitorSampled.get())
            assertFalse("never observed two app rows during handoff", monitorSawTwo.get())
        }
        fun commit() {
            val ready = CountDownLatch(1)
            MediaControlsService.pollCommitted = { ready.countDown() }
            try {
                checkNotNull(MediaControlsService.requestObservedPoll).invoke {}
                assertTrue("fresh sample installed", ready.await(5, TimeUnit.SECONDS))
            } finally { MediaControlsService.pollCommitted = null }
        }
        try {
            device.executeShellCommand("wm dismiss-keyguard")
            device.pressHome()
            File(checkNotNull(ctx.getExternalFilesDir(null)), "post-stream-$prefix.trace").writeText("")
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            MediaControlsService.disablePeriodicPoll = true
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            ctx.startService(bar)
            await("controls service ready") { MediaControlsService.requestObservedPoll != null }
            commit()
            await("shared playback controls issued") { notifications().any { it.id == StreamService.NOTIF_ID && it.notification.contentView != null } }
            assertTrue(MediaControlsService.foregroundUp)
            if (outcome == Outcome.LATE_DISMISSED_PAUSED) {
                // Deliver the exact issued shared delete intent, not an invented
                // watermark. This fixture exercises effect ordering, not a swipe.
                val active = notifications().single { it.id == StreamService.NOTIF_ID }
                checkNotNull(active.notification.deleteIntent).send()
                await("authentic shared delete was recorded") { PlaybackCardDismissal.isDismissed(ctx) }
            }
            stub.state = "stopped"
            commit()
            device.openNotification()
            assertTrue("Stop is really visible while the stream still serves", device.wait(Until.hasObject(stopNode), 5_000L))
            assertTrue(StreamService.serving)
            assertTrue("live stream row says what it is", device.hasObject(By.text("Streaming to PC")))
            log(prefix, "live-stop", true)
            monitorRunning.set(true)
            monitor = Thread {
                while (monitorRunning.get()) {
                    val ids = notifications().map { it.id }
                    if (StreamService.NOTIF_ID in ids && 101 in ids) monitorSawTwo.set(true)
                    monitorSampled.set(true)
                    Thread.sleep(25)
                }
            }.apply { isDaemon = true; start() }
            MediaControlsService.testVisibleDiscovery = false
            if (outcome == Outcome.FAILED_SUCCESSOR) {
                MediaControlsService.beforePostStreamEffectForTest = { phase, deadline ->
                    if (phase == "submit") firstDeadline.compareAndSet(0L, deadline)
                }
            }
            StreamCoordinator.release(ctx, checkNotNull(bound))
            bound = null
            ctx.stopService(stream)
            await("stream destroyed") { !StreamService.serving }
            inst.runOnMainSync { }
            val stopObserved = SystemClock.elapsedRealtime()
            assertFalse("cached Playing must not migrate", notifications().any { it.id == 101 })
            log(prefix, "stream-ended-before-poll")

            val hold = {
                held.countDown()
                check(release.await(12, TimeUnit.SECONDS))
                Unit
            }
            when (outcome) {
                Outcome.NEGATIVE, Outcome.LATE_NEGATIVE, Outcome.LATE_NEGATIVE_WITHDRAW -> {
                    stub.failStatus = true
                    MediaControlsService.beforePollFailure = hold
                    MediaControlsService.pollFailureAppliedForTest = { applied.countDown() }
                }
                Outcome.LATE_AUTH -> {
                    stub.failAuth = true
                    MediaControlsService.beforeBadAuthRepair = hold
                    MediaControlsService.badAuthRepairAdmitted = { repair.countDown() }
                    MediaControlsService.pollFailureAppliedForTest = { applied.countDown() }
                }
                else -> {
                    stub.state = when (outcome) {
                        Outcome.LATE_NO_CARD -> "stopped"
                        Outcome.LATE_DISMISSED_PAUSED -> "paused"
                        else -> "playing"
                    }
                    MediaControlsService.beforePollCommit = hold
                    MediaControlsService.pollCommitted = { applied.countDown() }
                }
            }
            // Same production pollOnce path as onStreamStopped's refresh. The
            // periodic hook is off only to isolate the first post-stop result.
            checkNotNull(MediaControlsService.requestObservedPoll).invoke { done.countDown() }
            assertTrue("post-stream response is held before effect", held.await(5, TimeUnit.SECONDS))
            assertTrue("checking replaces Stop in the real shade", device.wait(Until.hasObject(checkingNode), 2_500L))
            assertFalse("dead Stop is gone before any response is applied", device.hasObject(stopNode))
            assertFalse("no cached media actions", device.hasObject(controlsNode))
            val rows = notifications()
            assertTrue("only the same shared ID; checking has no action buttons or delete effect",
                rows.size == 1 && rows[0].id == StreamService.NOTIF_ID && rows[0].notification.actions.isNullOrEmpty() &&
                    rows[0].notification.deleteIntent == null && rows[0].notification.contentIntent != null)
            assertTrue("checking keeps the existing service foreground", MediaControlsService.foregroundUp)
            log(prefix, "response-held", true)
            if (outcome.lateEffect != null) {
                MediaControlsService.postStreamExpiryForTest = { oldEpoch, newEpoch, cacheCleared ->
                    expiryRolledBack.set(newEpoch > oldEpoch && cacheCleared)
                }
                MediaControlsService.beforePostStreamEffectForTest = { phase, deadline ->
                    if (phase == outcome.lateEffect) {
                        val remaining = deadline - SystemClock.elapsedRealtime()
                        enteredBeforeDeadline.set(remaining > 0)
                        // Hold the real Main admission/effect boundary so the
                        // due Main timer has not executed when admission resumes.
                        if (remaining > 0) SystemClock.sleep(remaining + 50)
                        gateCrossedDeadline.set(SystemClock.elapsedRealtime() >= deadline)
                    }
                }
                release.countDown()
                assertTrue("late result attempted", done.await(7, TimeUnit.SECONDS))
                assertTrue("target effect reached Main before its deadline", enteredBeforeDeadline.get())
                assertTrue("deadline crossed inside effect on Main", gateCrossedDeadline.get())
                assertTrue("expiry invalidated epoch and cleared sample and freshness", expiryRolledBack.get())
                assertFalse("late outcome was not applied", applied.count == 0L)
                assertFalse("late auth repair is not admitted", repair.count == 0L)
                await("late effect did not preserve or republish foreground") {
                    notifications().isEmpty() && !MediaControlsService.foregroundUp
                }
                assertTrue("checking status removed from real shade", device.wait(Until.gone(checkingNode), 2_500L))
                assertFalse("no late solo or stale Stop in real shade", device.hasObject(controlsNode) || device.hasObject(stopNode))
                log(prefix, "effect-rejected-after-deadline", true)
                assertSingleRowSampled()
                return
            }
            if (outcome == Outcome.OPEN) {
                assertFalse("launcher or shade owns the screen before tap", device.currentPackageName == ctx.packageName)
                checkNotNull(device.findObject(checkingNode)).visibleCenter.let { assertTrue(device.click(it.x, it.y)) }
                await("real check-row body opens the app") { device.currentPackageName == ctx.packageName }
                log(prefix, "body-opened-app")
                assertSingleRowSampled()
                return
            }
            if (outcome == Outcome.REPLACED) {
                bound = runBlocking { StreamCoordinator.bind(ctx) }
                await("replacement stream serving") { StreamService.serving }
                assertTrue("replacement shows its own live Stop", device.wait(Until.hasObject(stopNode), 2_500L))
                assertFalse("replacement stream supersedes check", device.hasObject(checkingNode))
                release.countDown()
                assertTrue("old result attempt completed", done.await(5, TimeUnit.SECONDS))
                val remain = (stopObserved + 5_500L - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                Thread.sleep(remain)
                assertTrue("old deadline cannot remove live Stop", device.hasObject(stopNode))
                assertFalse("old result must not apply to replacement", applied.count == 0L)
                assertTrue("only shared ID remains", notifications().map { it.id } == listOf(StreamService.NOTIF_ID))
                log(prefix, "replacement-survived", true)
                assertSingleRowSampled()
                return
            }
            if (outcome == Outcome.FAILED_SUCCESSOR) {
                val deadline = firstDeadline.get()
                assertTrue("recorded original elapsed deadline", deadline > stopObserved)
                val wait = (deadline - 2_000L - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                Thread.sleep(wait)
                StreamService.beforeServerStartForTest = {
                    attemptedBeforeDeadline.set(SystemClock.elapsedRealtime() < deadline && StreamService.testForegroundActive)
                    attemptedServer.countDown()
                    true // stop this foreground successor before a server can exist
                }
                ctx.startService(stream)
                assertTrue("attempted successor reached pre-server startup", attemptedServer.await(3, TimeUnit.SECONDS))
                assertTrue("provisional stream was foreground before original deadline", attemptedBeforeDeadline.get())
                await("failed successor instance destroyed") { !StreamService.serving }
                assertTrue("checking can continue only for original remaining window", device.wait(Until.hasObject(checkingNode), 1_500L))
                assertFalse("no dead Stop from failed successor", device.hasObject(stopNode))
                await("original window expires without a new five-second check",
                    (deadline + 750L - SystemClock.elapsedRealtime()).coerceAtLeast(0L)) {
                    notifications().isEmpty() && !MediaControlsService.foregroundUp
                }
                assertTrue("expired check is physically gone", device.wait(Until.gone(checkingNode), 2_500L))
                release.countDown()
                assertTrue("old result attempt completed", done.await(5, TimeUnit.SECONDS))
                assertFalse("old result must not apply after failed replacement", applied.count == 0L)
                log(prefix, "original-deadline-preserved", true)
                assertSingleRowSampled()
                return
            }
            if (outcome == Outcome.TIMEOUT) {
                await("timeout removes row and demotes while positive response remains held",
                    (stopObserved + 6_000L - SystemClock.elapsedRealtime()).coerceAtLeast(0L)) {
                    notifications().isEmpty() && !MediaControlsService.foregroundUp
                }
                assertTrue("timeout removes the row in the shade", device.wait(Until.gone(checkingNode), 2_500L))
                assertFalse("a timeout must not reintroduce Stop", device.hasObject(stopNode))
                log(prefix, "timed-out", true)
                release.countDown()
                assertTrue("late result attempt completed", done.await(5, TimeUnit.SECONDS))
                assertFalse("late result did not apply", applied.count == 0L)
                assertTrue("late Playing cannot relaunch controls", notifications().isEmpty() && !MediaControlsService.foregroundUp)
                log(prefix, "late-result-rejected")
                assertSingleRowSampled()
                return
            }
            release.countDown()
            assertTrue("post-stream result applied, not merely completed", applied.await(5, TimeUnit.SECONDS))
            assertTrue("post-stream request completed", done.await(5, TimeUnit.SECONDS))
            log(prefix, "result-applied")
            if (outcome == Outcome.PLAYING) {
                assertTrue("fresh Playing is physically visible on the solo controls", device.wait(Until.hasObject(controlsNode), 4_000L))
                assertFalse("no visible dead stream Stop remains", device.hasObject(stopNode))
                await("only the solo playback notification remains") { notifications().map { it.id } == listOf(101) }
            } else {
                await("applied negative removes the row and demotes") { notifications().isEmpty() && !MediaControlsService.foregroundUp }
                assertTrue("dead stream Stop disappears from real shade", device.wait(Until.gone(stopNode), 4_000L))
                assertFalse("no solo remote on a failed status", device.hasObject(controlsNode))
            }
            assertFalse("transient checking row gone after the result", device.hasObject(checkingNode))
            log(prefix, "final-visible-state", true)
            assertSingleRowSampled()
        } catch (t: Throwable) {
            runCatching { log(prefix, "failure-before-cleanup", true) }
            throw t
        } finally {
            monitorRunning.set(false)
            monitor?.join(1_000L)
            release.countDown()
            MediaControlsService.beforePollCommit = null
            MediaControlsService.beforePollFailure = null
            MediaControlsService.beforeBadAuthRepair = null
            MediaControlsService.badAuthRepairAdmitted = null
            MediaControlsService.beforePostStreamEffectForTest = null
            MediaControlsService.postStreamExpiryForTest = null
            StreamService.beforeServerStartForTest = null
            MediaControlsService.pollCommitted = null
            MediaControlsService.pollFailureAppliedForTest = null
            ctx.stopService(bar)
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(stream)
            MediaControlsService.disablePeriodicPoll = false
            device.pressHome()
            HapticTickTest.clearPairingAndPrefs(ctx)
            stub.stop()
        }
    }
}
