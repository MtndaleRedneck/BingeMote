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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Evidence only: observe what existing code does after its shared Stop row loses the stream. */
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
                else if (n.contentView != null) "Controls" else "Other"
            "${row.id}:$kind"
        }
        File(dir, "post-stream-$prefix.trace").appendText("${SystemClock.elapsedRealtime()} $step ids=[$ids] controlsFg=${MediaControlsService.foregroundUp} stream=${StreamService.serving}\n")
        if (pixels) assertTrue("capture $step", device.takeScreenshot(File(dir, "post-stream-$prefix-$step.png")))
    }
    private fun await(what: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 6_000L
        while (!predicate() && SystemClock.elapsedRealtime() < end) Thread.sleep(50)
        assertTrue(what, predicate())
    }
    @Test fun freshPlayingMigratesOffTheEndedStream() = proveAfterStop(positive = true)
    @Test fun appliedNegativeRetiresTheEndedStreamStop() = proveAfterStop(positive = false)

    private fun proveAfterStop(positive: Boolean) {
        val prefix = if (positive) "positive" else "negative"
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val stream = Intent(ctx, StreamService::class.java)
        val bar = Intent(ctx, MediaControlsService::class.java)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val applied = CountDownLatch(1)
        val done = CountDownLatch(1)
        var bound: StreamCoordinator.Bound? = null
        val stopNode = By.text("Stop")
        val controlsNode = By.res(ctx.packageName, "btn_play_pause")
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
            // Keep the shared Stop path real, but avoid confounding it with a swipe.
            stub.state = "stopped"
            commit()
            device.openNotification()
            assertTrue("Stop is really visible while the stream still serves", device.wait(Until.hasObject(stopNode), 5_000L))
            assertTrue(StreamService.serving)
            log(prefix, "live-stop", true)
            MediaControlsService.testVisibleDiscovery = false
            StreamCoordinator.release(ctx, checkNotNull(bound))
            bound = null
            ctx.stopService(stream)
            await("stream destroyed") { !StreamService.serving }
            inst.runOnMainSync { }
            assertFalse("cached Playing must not migrate", notifications().any { it.id == 101 })
            log(prefix, "stream-ended-before-poll", true)

            val hold = {
                held.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                Unit
            }
            if (positive) {
                stub.state = "playing"
                MediaControlsService.beforePollCommit = hold
                MediaControlsService.pollCommitted = { applied.countDown() }
            } else {
                stub.failStatus = true
                MediaControlsService.beforePollFailure = hold
                MediaControlsService.pollFailureAppliedForTest = { applied.countDown() }
            }
            // Same production pollOnce path as onStreamStopped's refresh. The
            // periodic hook is off only to isolate the first post-stop result.
            checkNotNull(MediaControlsService.requestObservedPoll).invoke { done.countDown() }
            assertTrue("post-stream response is held before effect", held.await(5, TimeUnit.SECONDS))
            log(prefix, "response-held", true)
            release.countDown()
            assertTrue("post-stream result applied, not merely completed", applied.await(5, TimeUnit.SECONDS))
            assertTrue("post-stream request completed", done.await(5, TimeUnit.SECONDS))
            log(prefix, "result-applied")
            if (positive) {
                assertTrue("fresh Playing is physically visible on the solo controls", device.wait(Until.hasObject(controlsNode), 4_000L))
                assertFalse("no visible dead stream Stop remains", device.hasObject(stopNode))
                await("only the solo playback notification remains") { notifications().map { it.id } == listOf(101) }
            } else {
                await("no app notification remains after checked negative") { notifications().isEmpty() }
                assertTrue("dead stream Stop disappears from real shade", device.wait(Until.gone(stopNode), 4_000L))
                assertFalse("no solo remote on a failed status", device.hasObject(controlsNode))
            }
            log(prefix, "final-visible-state", true)
        } catch (t: Throwable) {
            runCatching { log(prefix, "failure-before-cleanup", true) }
            throw t
        } finally {
            release.countDown()
            MediaControlsService.beforePollCommit = null
            MediaControlsService.beforePollFailure = null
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
