package com.bingemote.stream

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.bingemote.HapticTickTest
import com.bingemote.MainActivity
import com.bingemote.MediaControlsService
import com.bingemote.PlaybackCardDismissal
import com.bingemote.ShadeFixture
import java.io.File
import java.net.URL
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Hosted Android integration, never counted as a physical swipe.
 * The qualified stock dismissal fixture uses a natural OS callback; other race cases exercise
 * the receiver directly. Synthetic PC status models resume without admitting a replay RPC. */
class HostedShadeWriterLifecycleTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val nm = ctx.getSystemService(NotificationManager::class.java)
    private val key = StreamService.NOTIF_ID
    private val renderSerial = "com.bingemote.playback_shade.RENDER_SERIAL"

    private fun onHostedMain(block: () -> Unit) {
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        inst.runOnMainSync {
            try { block() } catch (error: Throwable) { failure.set(error) }
        }
        failure.get()?.let { throw it }
    }

    // ActivityScenario 1.6.1 filters lifecycle callbacks against launch data. Track the
    // matching fixture Activity independently, including recreation, so cleanup does
    // not need an ActivityScenario.onActivity callback which can throw on Main.
    private fun withHostedActivity(launch: Intent, block: (ActivityScenario<MainActivity>) -> Unit) {
        val trackingIntent = Intent(launch)
        val monitor = androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
        var tracked: MainActivity? = null // main thread only
        var trackingError: Throwable? = null
        val observer = androidx.test.runner.lifecycle.ActivityLifecycleCallback { activity, stage ->
            try {
                if (stage == androidx.test.runner.lifecycle.Stage.DESTROYED && tracked === activity) {
                    tracked = null
                } else if (stage == androidx.test.runner.lifecycle.Stage.CREATED && activity is MainActivity &&
                    activity.intent.filterEquals(trackingIntent)) {
                    check(tracked == null || tracked === activity) { "More than one Activity matches the hosted fixture launch" }
                    tracked = activity
                }
            } catch (error: Throwable) {
                if (trackingError == null) trackingError = error
            }
        }
        AutoCloseable { onHostedMain { monitor.removeLifecycleCallback(observer) } }.use {
            onHostedMain { monitor.addLifecycleCallback(observer) }
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                // Restore only before ActivityScenario's required close. Nested use retains
                // a primary failure while still attempting restore, close and unregistration.
                AutoCloseable {
                    onHostedMain {
                        trackingError?.let { throw it }
                        tracked?.let { if (it.intent.data != trackingIntent.data) it.intent = Intent(trackingIntent) }
                    }
                }.use {
                    onHostedMain {
                        trackingError?.let { throw it }
                        checkNotNull(tracked) { "Hosted fixture Activity was not tracked after launch" }
                    }
                    block(scenario)
                }
            }
        }
    }

    private fun eventually(label: String, match: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 11000L
        do { if (match()) return; SystemClock.sleep(50) } while (SystemClock.elapsedRealtime() < until)
        assertTrue(label, match())
    }

    private fun controls(playing: Boolean): Notification? = nm.activeNotifications.singleOrNull {
        it.id == key && it.tag == null && it.notification.channelId == "remote_controls_v1" &&
            ((it.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) == playing
    }?.notification

    private data class Running(val stub: HapticTickTest.StatusStub, val url: String, val bytes: ByteArray, val generation: String)

    private fun withHostedFixture(block: (Running) -> Unit) {
        val device = UiDevice.getInstance(inst)
        val stub = HapticTickTest.StatusStub().apply { state = "playing"; start() }
        val bytes = ByteArray(512) { (it % 53).toByte() }
        val file = File(ctx.cacheDir, "one-key-test.bin").apply { writeBytes(bytes) }
        val bar = Intent(ctx, MediaControlsService::class.java)
        val stream = Intent(ctx, StreamService::class.java)
        var bound: StreamCoordinator.Bound? = null
        try {
            device.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
            eventually("active Wi-Fi IPv4 required for a real BingeMote stream server") {
                val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
                val net = cm.activeNetwork ?: return@eventually false
                cm.getNetworkCapabilities(net)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true &&
                    cm.getLinkProperties(net)?.linkAddresses?.any { it.address is java.net.Inet4Address } == true
            }
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            inst.runOnMainSync {
                StreamService.enableHostedPrototypeForTest = true
                MediaControlsService.testVisibleDiscovery = true
            }
            // Exercise the warm path: solo controls use the same actual ID before the server starts.
            assertNotNull(ctx.startService(bar))
            eventually("solo has one actual unified controls key") { controls(true) != null && nm.activeNotifications.size == 1 }
            val soloFrame = checkNotNull(controls(true))
            val soloDelete = checkNotNull(soloFrame.deleteIntent)
            val soloSerial = soloFrame.extras.getLong(renderSerial)
            assertTrue(soloSerial > 0)
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            val b = checkNotNull(bound)
            val url = b.server.addMovie(Uri.fromFile(file), "one-key-test.bin")
            range(url, 10, bytes)
            val generation = checkNotNull(StreamService.currentNotificationGeneration())
            assertTrue(b.server.servedAny)
            // This is a synthetic signal with no Windows app in this fixture. A successful
            // byte read alone must NOT admit hosted controls any more.
            assertEquals(StreamService.CHANNEL, nm.activeNotifications.single { it.id == key }.notification.channelId)
            inst.runOnMainSync {
                StreamService.prototypeCommittedHandoff(b.server)
                MediaControlsService.renderActionlessForTest()
            }
            eventually("ordinary acknowledgement and cached redraw stay Serving") { servingCard() }
            inst.runOnMainSync {
                StreamService.prototypeCommitFixtureEpisode(b.server, com.bingemote.HostedShadeWriter.Episode(
                    com.bingemote.Store(ctx).pairingGeneration, HapticTickTest.StatusStub.STUB_TAP_STAMP))
            }
            StreamCoordinator.release(ctx, b)
            bound = null // binder must not mask stopping the real foreground file server
            eventually("an independently issued hosted frame takes over the original unified key") {
                (controls(true)?.extras?.getLong(renderSerial) ?: 0) > soloSerial && nm.activeNotifications.size == 1
            }
            val clearBeforeSoloReplay = PlaybackCardDismissal.dismissedThrough(ctx)
            val deleteAccepted = java.util.concurrent.atomic.AtomicReference<Boolean?>()
            inst.runOnMainSync { MediaControlsService.deleteDispositionForTest = { deleteAccepted.set(it) } }
            soloDelete.send()
            eventually("stale solo delete is rejected after the warm transfer") { deleteAccepted.get() == false }
            assertEquals(clearBeforeSoloReplay, PlaybackCardDismissal.dismissedThrough(ctx))
            inst.runOnMainSync { MediaControlsService.deleteDispositionForTest = null }
            block(Running(stub, url, bytes, generation))
        } finally {
            bound?.let { StreamCoordinator.release(ctx, it) }
            ctx.stopService(bar)
            ctx.stopService(stream)
            try {
                eventually("prototype instances fully torn down before resetting test configuration") {
                    !MediaControlsService.testServiceAlive && !StreamService.serving
                }
            } finally {
                inst.runOnMainSync {
                    MediaControlsService.deleteDispositionForTest = null
                    MediaControlsService.beforeFinalHostedPhaseSnapshotForTest = null
                    MediaControlsService.testHideHostedSnapshot = false
                    MediaControlsService.testReplaceHostedSnapshot = null
                    StreamService.testInterceptHostedFrame = null
                    StreamService.testRefuseHostedFrame = null
                    MediaControlsService.testVisibleDiscovery = false
                    MediaControlsService.disablePeriodicPoll = false
                    StreamService.enableHostedPrototypeForTest = false
                }
                try { HapticTickTest.clearPairingAndPrefs(ctx) }
                finally { stub.stop(); file.delete() }
            }
        }
    }

    @Test fun vanishedPhasePredecessorCannotAdmitAPausedReplacement() = withHostedFixture { (stub, url, bytes, generation) ->
        val observations = java.util.concurrent.atomic.AtomicInteger()
        val pausedWrites = java.util.concurrent.atomic.AtomicInteger()
        val ended = StreamService.testEvents.count { it == "controls-lease-ended" }
        val cleared = PlaybackCardDismissal.dismissedThrough(ctx)
        val commands = stub.commands.toList()
        inst.runOnMainSync {
            MediaControlsService.beforeFinalHostedPhaseSnapshotForTest = {
                observations.incrementAndGet()
                MediaControlsService.testHideHostedSnapshot = true
            }
            StreamService.testInterceptHostedFrame = { frame ->
                if (frame.channelId == "remote_controls_v1" && frame.flags and Notification.FLAG_ONGOING_EVENT == 0)
                    pausedWrites.incrementAndGet()
                false
            }
        }
        stub.state = "paused"
        eventually("exact Playing row disappeared before the Paused submit; lease retires to Serving") {
            observations.get() == 1 && StreamService.testEvents.count { it == "controls-lease-ended" } == ended + 1 && servingCard()
        }
        val pollsAfterAbsence = stub.polls.get()
        eventually("same Paused playback is polled after the bounded fallback") {
            !StreamService.controlsReplacementBlocked() && stub.polls.get() > pollsAfterAbsence
        }
        assertEquals("no Paused frame reached the writer", 0, pausedWrites.get())
        assertEquals(1, observations.get())
        assertTrue(servingCard())
        assertEquals("a missing sample is not an authenticated clear", cleared, PlaybackCardDismissal.dismissedThrough(ctx))
        assertEquals(commands, stub.commands.toList())
        assertEquals(generation, StreamService.currentNotificationGeneration())
        range(url, 25, bytes)
    }

    @Test fun oneKeySurvivesRecentsAndPausingThenRestoresFreshPlayingWithoutCommand() = withHostedFixture { (stub, url, bytes, generation) ->
            inst.runOnMainSync { MediaControlsService.testRemoveTask() }
            eventually("task removal retains real playing controls and the serving generation") {
                controls(true) != null && StreamService.currentNotificationGeneration() == generation
            }
            range(url, 32, bytes)
            val leaseEndsBeforePause = StreamService.testEvents.count { it == "controls-lease-ended" }
            stub.state = "paused"
            eventually("hosted fresh Paused") { controls(false)?.deleteIntent != null }
            assertEquals("a verified phase change does not retire the same live hosted row",
                leaseEndsBeforePause, StreamService.testEvents.count { it == "controls-lease-ended" })
            assertEquals("phase replacement keeps one notification", 1, nm.activeNotifications.size)
            val proofArgs = InstrumentationRegistry.getArguments()
            val stockQualification = proofArgs.getString("stockShadeQualification") == "true"
            if (proofArgs.getString("productionHostedProof") == "true") {
                assertTrue("production hosted proof requires stock SystemUI dismissal", stockQualification)
                assertTrue("the production hosted build flag must be on", com.bingemote.BuildConfig.HOSTED_SHADE_PRODUCTION)
            }
            val shadeDevice = if (stockQualification) UiDevice.getInstance(inst) else null
            if (shadeDevice != null) {
                check(StockShadeUserDismissal.isQualifiedHostedFixture(ctx.packageName))
                assertTrue("production hosted writer code is enabled in this Android fixture", StreamService.hostedPrototypeEnabled())
                shadeDevice.executeShellCommand("wm dismiss-keyguard")
                assertTrue("open the actual notification shade", shadeDevice.openNotification())
                ShadeFixture.row(shadeDevice, "Play", packageName = ctx.packageName)
            }
            val frame = checkNotNull(controls(false))
            val serial = frame.extras.getLong(renderSerial, 0L)
            assertTrue("exact issued Paused render", serial > 0L)
            val beforeCommands = stub.commands.toList()
            if (shadeDevice == null) {
                // Nonqualification runs retain the original direct receiver exercise.
                checkNotNull(frame.deleteIntent).send()
            } else {
                val selected = nm.activeNotifications.single { it.id == key && it.tag == null }
                val exactDelete = checkNotNull(frame.deleteIntent)
                val beforeCredit = PlaybackCardDismissal.dismissedThrough(ctx)
                assertTrue("the hosted Paused render has not already been credited", beforeCredit < serial)
                val accepted = java.util.concurrent.LinkedBlockingQueue<Pair<Long, String?>>()
                onHostedMain { MediaControlsService.deleteDispositionForTest = { ok ->
                    if (ok) accepted.add(PlaybackCardDismissal.dismissedThrough(ctx) to StreamService.currentNotificationGeneration())
                } }
                try {
                    val requestedAt = StockShadeUserDismissal.dismissExactPausedRow(inst, ctx.packageName) {
                        val current = nm.activeNotifications.singleOrNull { it.key == selected.key }?.notification
                        current != null && current.deleteIntent == exactDelete && current.extras.getLong(renderSerial, 0L) == serial &&
                            controls(false)?.deleteIntent == exactDelete && StreamService.currentNotificationGeneration() == generation &&
                            PlaybackCardDismissal.dismissedThrough(ctx) == beforeCredit && accepted.isEmpty()
                    }
                    assertTrue("the exact old Paused controls disappear from the actual shade", shadeDevice.wait(
                        Until.gone(ShadeFixture.rowSelector("Play", ctx.packageName)), 5000))
                    assertEquals("the exact hosted Paused lease reached the receiver naturally",
                        serial to generation, accepted.poll(3, java.util.concurrent.TimeUnit.SECONDS))
                    val observedBy = System.currentTimeMillis()
                    assertTrue("Android logged the exact hosted user removal",
                        StockShadeUserDismissal.sawExactUserRemoval(shadeDevice, selected.key, requestedAt, observedBy))
                    assertTrue("no second accepted hosted removal", accepted.isEmpty())
                } finally {
                    onHostedMain { MediaControlsService.deleteDispositionForTest = null }
                    shadeDevice.pressHome()
                }
            }
            eventually("accepted serial turns the same key into truthful Serving") {
                PlaybackCardDismissal.dismissedThrough(ctx) >= serial && nm.activeNotifications.singleOrNull()?.let {
                    it.id == key && it.tag == null && it.notification.channelId == StreamService.CHANNEL &&
                        it.notification.contentIntent != null
                } == true
            }
            val pausedPolls = stub.polls.get()
            eventually("a further Paused status poll can't displace Serving") {
                stub.polls.get() > pausedPolls && controls(false) == null && StreamService.currentNotificationGeneration() == generation
            }
            range(url, 50, bytes)
            stub.state = "playing"
            eventually("fresh passive PC Playing restores exactly one controls card") { controls(true) != null && nm.activeNotifications.size == 1 }
            assertTrue(checkNotNull(controls(true)).extras.getLong(renderSerial) > serial)
            assertEquals(generation, StreamService.currentNotificationGeneration())
            assertEquals("no launch or transport replay from notification recovery", beforeCommands, stub.commands.toList())
            range(url, 75, bytes)
    }

    @Test fun oldPausedReceiptWinsWhenNewPausedSubmissionIsShed() = withHostedFixture { (stub, url, bytes, generation) ->
        stub.state = "paused"
        eventually("Paused A in the app snapshot") { controls(false)?.deleteIntent != null }
        val a = checkNotNull(controls(false)); val aSerial = a.extras.getLong(renderSerial)
        val shed = java.util.concurrent.atomic.AtomicLong()
        val before = stub.commands.toList()
        inst.runOnMainSync {
            StreamService.testInterceptHostedFrame = { next ->
                val serial = next.extras.getLong(renderSerial)
                val paused = next.flags and Notification.FLAG_ONGOING_EVENT == 0
                (paused && serial > aSerial).also { if (it) shed.set(serial) }
            }
            val store = com.bingemote.Store(ctx)
            store.skipMainSec = if (store.skipMainSec == 15) 30 else 15
            MediaControlsService.requestTestPoll?.invoke()
        }
        eventually("B accepted by the app but withheld from the platform") { shed.get() > aSerial }
        assertEquals(aSerial, checkNotNull(controls(false)).extras.getLong(renderSerial))
        checkNotNull(a.deleteIntent).send() // Synthetic receiver evidence, not a shade gesture.
        eventually("A receipt is persisted and the shared card goes quiet") {
            PlaybackCardDismissal.dismissedThrough(ctx) == aSerial && servingCard()
        }
        assertEquals(generation, StreamService.currentNotificationGeneration())
        assertEquals(before, stub.commands.toList())
        range(url, 60, bytes)
    }

    @Test fun currentPlayingSurvivesOldPausedReceiptAndOtherItemCannotRecoverTheEpisode() = withHostedFixture { (stub, url, bytes, generation) ->
        stub.state = "paused"
        eventually("old Paused A published") { controls(false)?.deleteIntent != null }
        val a = checkNotNull(controls(false)); val serial = a.extras.getLong(renderSerial)
        val before = PlaybackCardDismissal.dismissedThrough(ctx)
        val noCommand = stub.commands.toList()
        stub.state = "playing"
        eventually("new Playing B reaches the app snapshot") { (controls(true)?.extras?.getLong(renderSerial) ?: 0) > serial }
        val applied = java.util.concurrent.atomic.AtomicReference<Boolean?>()
        inst.runOnMainSync { MediaControlsService.deleteDispositionForTest = { applied.set(it) } }
        checkNotNull(a.deleteIntent).send()
        eventually("old receipt doesn't supersede current verified Playing") { applied.get() == false }
        assertEquals(before, PlaybackCardDismissal.dismissedThrough(ctx))
        assertNotNull(controls(true))
        stub.tapStamp = "e".repeat(64)
        eventually("same receiver playing a different item goes back to Serving") { servingCard() }
        assertEquals(generation, StreamService.currentNotificationGeneration())
        assertEquals(noCommand, stub.commands.toList())
        range(url, 80, bytes)
    }

    @Test fun freshlyVerifiedPlayingCanRetryExactFrameWhenSnapshotIsMissing() = withHostedFixture { (stub, url, bytes, _) ->
        val serial = checkNotNull(controls(true)).extras.getLong(renderSerial)
        val retried = java.util.concurrent.atomic.AtomicLong()
        val before = stub.commands.toList()
        inst.runOnMainSync {
            MediaControlsService.testHideHostedSnapshot = true
            StreamService.testInterceptHostedFrame = { next ->
                val candidate = next.extras.getLong(renderSerial)
                if (candidate == serial) {
                    retried.incrementAndGet()
                    MediaControlsService.testHideHostedSnapshot = false
                }
                false
            }
            MediaControlsService.requestTestPoll?.invoke()
        }
        eventually("the original immutable verified Playing frame was retried") { retried.get() == 1L }
        assertEquals(serial, checkNotNull(controls(true)).extras.getLong(renderSerial))
        assertEquals(before, stub.commands.toList())
        range(url, 90, bytes)
    }

    @Test fun sustainedMissingSnapshotDoesNotRefillPlayingRecoveryAcrossSerials() = withHostedFixture { (stub, url, bytes, generation) ->
        val serial = checkNotNull(controls(true)).extras.getLong(renderSerial)
        val attempts = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val beforeCommands = stub.commands.toList()
        inst.runOnMainSync {
            MediaControlsService.testHideHostedSnapshot = true
            StreamService.testInterceptHostedFrame = { next ->
                val candidate = next.extras.getLong(renderSerial)
                if (candidate > 0L) attempts.add(candidate)
                // Make the bounded behavior reproducible: Serving can post; controls cannot.
                candidate > 0L
            }
            MediaControlsService.requestTestPoll?.invoke()
        }
        eventually("the same Playing phase reaches terminal quiet after one exact retry and one rebuild") {
            attempts.size >= 2 && servingCard()
        }
        val atQuiet = stub.polls.get()
        eventually("several later fresh polls still report the unchanged Playing phase") { stub.polls.get() >= atQuiet + 4 }
        val completed = attempts.toList()
        assertEquals("new serial cannot mint another retry", 2, completed.size)
        assertEquals(serial, completed[0])
        assertTrue(completed[1] > serial)
        assertTrue(servingCard())
        assertEquals(generation, StreamService.currentNotificationGeneration())
        assertEquals(beforeCommands, stub.commands.toList())
        range(url, 90, bytes)
    }

    @Test fun olderSoloClearSurvivesANewerShedSoloSubmissionBeforeAnyHandoff() {
        val stub = HapticTickTest.StatusStub().apply { state = "paused"; start() }
        val bar = Intent(ctx, MediaControlsService::class.java)
        try {
            UiDevice.getInstance(inst).executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            inst.runOnMainSync {
                StreamService.enableHostedPrototypeForTest = true
                MediaControlsService.testVisibleDiscovery = true
            }
            assertNotNull(ctx.startService(bar))
            eventually("solo Paused A is in the app snapshot") { controls(false)?.deleteIntent != null }
            val a = checkNotNull(controls(false))
            val aSerial = a.extras.getLong(renderSerial)
            val bSerial = java.util.concurrent.atomic.AtomicLong()
            inst.runOnMainSync {
                MediaControlsService.testInterceptSoloFrame = { frame ->
                    (frame.extras.getLong(renderSerial) > aSerial).also {
                        if (it) bSerial.set(frame.extras.getLong(renderSerial))
                    }
                }
                val store = com.bingemote.Store(ctx)
                store.skipMainSec = if (store.skipMainSec == 15) 30 else 15
                MediaControlsService.requestTestPoll?.invoke()
            }
            eventually("newer solo B was admitted but withheld from Android") { bSerial.get() > aSerial }
            assertEquals(aSerial, checkNotNull(controls(false)).extras.getLong(renderSerial))
            checkNotNull(a.deleteIntent).send() // Receiver ordering, not a physical shade swipe.
            eventually("real A identity is not lost to an unshown B") {
                PlaybackCardDismissal.dismissedThrough(ctx) == aSerial && controls(false) == null
            }
            assertNull(StreamService.currentNotificationGeneration())
            assertTrue(stub.commands.isEmpty())
        } finally {
            ctx.stopService(bar)
            try { eventually("solo fixture service stopped") { !MediaControlsService.testServiceAlive } }
            finally {
                inst.runOnMainSync {
                    MediaControlsService.testInterceptSoloFrame = null
                    MediaControlsService.testVisibleDiscovery = false
                    StreamService.enableHostedPrototypeForTest = false
                }
                try { HapticTickTest.clearPairingAndPrefs(ctx) }
                finally { stub.stop() }
            }
        }
    }

    @Test fun incompatibleNonNullSnapshotRetiresAfterOneRetryWithoutPersistingAClear() = withHostedFixture { (stub, url, bytes, _) ->
        val current = checkNotNull(controls(true)).extras.getLong(renderSerial)
        val attempts = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val clearedBefore = PlaybackCardDismissal.dismissedThrough(ctx)
        inst.runOnMainSync {
            MediaControlsService.testReplaceHostedSnapshot = Long.MAX_VALUE // non-null, never issued by this owner
            StreamService.testInterceptHostedFrame = { next ->
                val serial = next.extras.getLong(renderSerial)
                if (serial > 0L) attempts.add(serial)
                serial > 0L
            }
            MediaControlsService.requestTestPoll?.invoke()
        }
        eventually("unusable non-null snapshot still reaches Serving") { servingCard() && attempts.size >= 2 }
        val quiet = stub.polls.get()
        eventually("unchanged fresh polls do not spin a second recovery") { stub.polls.get() >= quiet + 4 }
        assertEquals(current, attempts.first())
        assertEquals(2, attempts.size)
        assertEquals(clearedBefore, PlaybackCardDismissal.dismissedThrough(ctx))
        assertTrue(servingCard())
        range(url, 100, bytes)
    }

    @Test fun quietBodyRestoresStillPausedOnlyAfterVisibleOpenAndMatchingFreshPoll() = withHostedFixture { (stub, url, bytes, _) ->
        stub.state = "paused"
        eventually("fresh bound Paused before receiver exercise") { controls(false)?.deleteIntent != null }
        val a = checkNotNull(controls(false)); val serial = a.extras.getLong(renderSerial)
        val before = stub.commands.toList()
        checkNotNull(a.deleteIntent).send() // synthetic delete; never proof of a shade gesture
        eventually("quiet Serving with this clear's app entry") { servingCard() }
        val body = checkNotNull(nm.activeNotifications.single().notification.contentIntent)
        val launch = Intent(ctx, com.bingemote.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        withHostedActivity(launch) {
            assertNull("ordinary foreground launch alone is not this persistently cleared card's grant", controls(false))
            val beforeOpen = stub.polls.get()
            body.send() // already-resumed singleTop delivery; physical cold open remains a device criterion
            eventually("actual visible Activity plus a new matching Paused read") {
                com.bingemote.MediaControls.isActuallyResumed() && stub.polls.get() > beforeOpen &&
                    (controls(false)?.extras?.getLong(renderSerial) ?: 0) > serial
            }
            assertEquals(before, stub.commands.toList())
            range(url, 110, bytes)
        }
    }

    @Test fun shedFirstPausedRestoreRemainsQuietUntilASecondGenuineServingBodyTap() = withHostedFixture { (stub, url, bytes, generation) ->
        stub.state = "paused"
        eventually("initial Paused Controls") { controls(false)?.deleteIntent != null }
        val initial = checkNotNull(controls(false))
        val receipt = PlaybackCardDismissal.DismissedRender(initial.extras.getLong(renderSerial), generation)
        checkNotNull(initial.deleteIntent).send() // synthetic clear, not a physical swipe
        eventually("Serving after clear") { servingCard() }
        val launch = Intent(ctx, com.bingemote.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        withHostedActivity(launch) {
            val commands = stub.commands.toList()
            val attempts = java.util.concurrent.CopyOnWriteArrayList<Long>()
            val quietBefore = StreamService.testEvents.count { it == "controls-lease-ended" }
            inst.runOnMainSync {
                StreamService.testInterceptHostedFrame = { frame ->
                    val serial = frame.extras.getLong(renderSerial)
                    if (serial > 0) attempts.add(serial)
                    serial > 0 // admitted by the writer but never presented to Android
                }
            }
            checkNotNull(nm.activeNotifications.single().notification.contentIntent).send()
            eventually("first reopen submitted once, then bounded withdrawal returned to Serving") {
                attempts.size == 1 && servingCard() && StreamService.testEvents.count { it == "controls-lease-ended" } > quietBefore
            }
            assertFalse(PlaybackCardDismissal.interactedAfter(ctx, receipt))
            assertEquals(receipt.serial, PlaybackCardDismissal.dismissedThrough(ctx))
            val atQuiet = stub.polls.get()
            eventually("ordinary Paused polls do not reopen") { stub.polls.get() >= atQuiet + 3 }
            assertEquals(1, attempts.size)
            assertTrue(servingCard())
            inst.runOnMainSync { StreamService.testInterceptHostedFrame = null }
            val beforeRetry = stub.polls.get()
            checkNotNull(nm.activeNotifications.single().notification.contentIntent).send()
            eventually("second Serving-body tap refreshes the same still-Paused item") {
                stub.polls.get() > beforeRetry && (controls(false)?.extras?.getLong(renderSerial) ?: 0L) > attempts.single()
            }
            assertFalse(PlaybackCardDismissal.interactedAfter(ctx, receipt))
            assertEquals(commands, stub.commands.toList())
            range(url, 120, bytes)
        }
    }

    @Test fun refusedPausedRestoreCannotReplayItsOriginalLaunchAfterActivityRecreation() = replayedPausedOpen(refused = true)

    @Test fun shedPausedRestoreCannotReplayItsOriginalLaunchAfterActivityRecreation() = replayedPausedOpen(refused = false)

    private fun replayedPausedOpen(refused: Boolean) = withHostedFixture { (stub, url, bytes, generation) ->
        stub.state = "paused"
        eventually("initial Paused row") { controls(false)?.deleteIntent != null }
        val initial = checkNotNull(controls(false))
        val receipt = PlaybackCardDismissal.DismissedRender(initial.extras.getLong(renderSerial), generation)
        checkNotNull(initial.deleteIntent).send()
        eventually("quiet Serving after synthetic clear") { servingCard() }
        val body = checkNotNull(nm.activeNotifications.single().notification.contentIntent)
        val commands = stub.commands.toList()
        val attempts = java.util.concurrent.CopyOnWriteArrayList<Long>()
        fun acceptedOpens() = StreamService.testEvents.count { it == "paused-open-accepted" }
        val initialOpens = acceptedOpens()
        fun leasesEnded() = StreamService.testEvents.count { it == "controls-lease-ended" }
        val initialLeases = leasesEnded()
        inst.runOnMainSync {
            val block: (Notification) -> Boolean = { frame ->
                val serial = frame.extras.getLong(renderSerial)
                if (serial > 0) attempts.add(serial)
                serial > 0
            }
            if (refused) StreamService.testRefuseHostedFrame = block else StreamService.testInterceptHostedFrame = block
        }
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        val oldLaunch = java.util.concurrent.atomic.AtomicReference<Intent>()
        withHostedActivity(Intent(ctx, com.bingemote.MainActivity::class.java).addFlags(flags)) { open ->
            body.send()
            eventually("one failed delivery from the real Serving PendingIntent and quiet fallback") {
                attempts.size == 1 && acceptedOpens() == initialOpens + 1 && servingCard() &&
                    (refused || leasesEnded() > initialLeases)
            }
            open.onActivity { activity ->
                assertEquals("stream-open", activity.intent.data?.scheme)
                oldLaunch.set(Intent(activity.intent).setFlags(flags))
            }
        }
        // Model task restoration with the exact original launch proof, then exercise Android recreation.
        val replay = checkNotNull(oldLaunch.get())
        withHostedActivity(replay) { restored ->
            restored.recreate()
            restored.onActivity { assertEquals(replay.data, it.intent.data) }
            val beforeRetry = stub.polls.get()
            eventually("recreated Activity receives fresh Paused polls") { stub.polls.get() >= beforeRetry + 3 }
            assertEquals(1, attempts.size)
            assertEquals(initialOpens + 1, acceptedOpens())
            assertTrue(servingCard())
            assertFalse(PlaybackCardDismissal.interactedAfter(ctx, receipt))
            inst.runOnMainSync {
                StreamService.testRefuseHostedFrame = null
                StreamService.testInterceptHostedFrame = null
            }
            val nextBody = checkNotNull(nm.activeNotifications.single().notification.contentIntent)
            assertNotEquals(body, nextBody)
            nextBody.send()
            eventually("only a newly issued Serving body can restore Paused Controls") {
                acceptedOpens() == initialOpens + 2 && (controls(false)?.extras?.getLong(renderSerial) ?: 0) > attempts.single()
            }
            assertFalse(PlaybackCardDismissal.interactedAfter(ctx, receipt))
            assertEquals(receipt.serial, PlaybackCardDismissal.dismissedThrough(ctx))
            assertEquals(commands, stub.commands.toList())
            range(url, 130, bytes)
        }
    }

    @Test fun rejectedReplacementDeliveryDoesNotRearmWhenItsActivityIsRecreatedAfterWithdrawal() = withHostedFixture { (stub, url, bytes, generation) ->
        stub.state = "paused"
        eventually("initial Paused row") { controls(false)?.deleteIntent != null }
        val initial = checkNotNull(controls(false))
        val receipt = PlaybackCardDismissal.DismissedRender(initial.extras.getLong(renderSerial), generation)
        checkNotNull(initial.deleteIntent).send()
        eventually("quiet Serving after synthetic clear") { servingCard() }
        val firstBody = checkNotNull(nm.activeNotifications.single().notification.contentIntent)
        val commands = stub.commands.toList()
        val attempts = java.util.concurrent.CopyOnWriteArrayList<Long>()
        fun events(kind: String) = StreamService.testEvents.count { it == kind }
        val acceptedBefore = events("paused-open-accepted")
        val rejectedBefore = events("paused-open-rejected")
        val endedBefore = events("controls-lease-ended")
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        val retainedRejected = java.util.concurrent.atomic.AtomicReference<Intent>()
        withHostedActivity(Intent(ctx, com.bingemote.MainActivity::class.java).addFlags(flags)) { scenario ->
            inst.runOnMainSync {
                MediaControlsService.disablePeriodicPoll = true
                StreamService.testInterceptHostedFrame = { frame ->
                    val serial = frame.extras.getLong(renderSerial)
                    if (serial > 0) attempts.add(serial)
                    serial > 0
                }
            }
            firstBody.send()
            eventually("a shed Controls submission while its replacement Serving body still shows") {
                attempts.size == 1 && servingCard() && nm.activeNotifications.single().notification.contentIntent != firstBody
            }
            val rejectedBody = checkNotNull(nm.activeNotifications.single().notification.contentIntent)
            rejectedBody.send()
            eventually("a real replacement body delivery was consumed but rejected while Controls owns the lease") {
                events("paused-open-rejected") == rejectedBefore + 1 && events("controls-lease-ended") == endedBefore
            }
            scenario.onActivity { activity -> retainedRejected.set(Intent(activity.intent).setFlags(flags)) }
            inst.runOnMainSync { MediaControlsService.requestTestPoll?.invoke() }
            eventually("the missing Controls lease retired to Serving with another new body") {
                events("controls-lease-ended") > endedBefore && servingCard() &&
                    nm.activeNotifications.single().notification.contentIntent != rejectedBody
            }
        }
        val replay = checkNotNull(retainedRejected.get())
        withHostedActivity(replay) { restored ->
            restored.recreate()
            restored.onActivity { assertEquals(replay.data, it.intent.data) }
            inst.runOnMainSync { MediaControlsService.disablePeriodicPoll = false }
            val beforePolls = stub.polls.get()
            eventually("later status reads do not re-arm the rejected original proof") { stub.polls.get() >= beforePolls + 3 }
            assertEquals(1, attempts.size)
            assertEquals(acceptedBefore + 1, events("paused-open-accepted"))
            inst.runOnMainSync { StreamService.testInterceptHostedFrame = null }
            checkNotNull(nm.activeNotifications.single().notification.contentIntent).send()
            eventually("fresh actually delivered body restores the same still-Paused Controls") {
                events("paused-open-accepted") == acceptedBefore + 2 &&
                    (controls(false)?.extras?.getLong(renderSerial) ?: 0) > attempts.single()
            }
            assertFalse(PlaybackCardDismissal.interactedAfter(ctx, receipt))
            assertEquals(commands, stub.commands.toList())
            range(url, 140, bytes)
        }
    }

    @Test fun bothQuietReplacementWritesCanMissButOldServingBodyStillOpensUiOnly() = withHostedFixture { (stub, url, bytes, generation) ->
        stub.state = "paused"
        eventually("initial Paused row") { controls(false)?.deleteIntent != null }
        val initial = checkNotNull(controls(false))
        val receipt = PlaybackCardDismissal.DismissedRender(initial.extras.getLong(renderSerial), generation)
        checkNotNull(initial.deleteIntent).send()
        eventually("completed clear fallback with quiet Serving") { servingCard() && !StreamService.controlsReplacementBlocked() }
        val oldBody = checkNotNull(nm.activeNotifications.single().notification.contentIntent)
        val commands = stub.commands.toList()
        val quietWrites = java.util.concurrent.atomic.AtomicInteger()
        val controlsWrites = java.util.concurrent.atomic.AtomicInteger()
        fun accepted() = StreamService.testEvents.count { it == "paused-open-accepted" }
        val acceptedBefore = accepted()
        inst.runOnMainSync {
            StreamService.testInterceptHostedFrame = { frame ->
                val serving = frame.channelId == StreamService.CHANNEL
                if (serving) quietWrites.incrementAndGet()
                serving // both replacement Serving writes admitted locally, neither displayed
            }
            StreamService.testRefuseHostedFrame = { frame ->
                val isControls = frame.extras.getLong(renderSerial) > 0
                if (isControls) controlsWrites.incrementAndGet()
                isControls
            }
        }
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        val originalUri = java.util.concurrent.atomic.AtomicReference<Uri>()
        withHostedActivity(Intent(ctx, com.bingemote.MainActivity::class.java).addFlags(flags)) { first ->
            oldBody.send()
            eventually("one refused Controls attempt and both quiet replacement writes") {
                controlsWrites.get() == 1 && quietWrites.get() == 2 && accepted() == acceptedBefore + 1
            }
            first.onActivity { originalUri.set(checkNotNull(it.intent.data)) }
        }
        withHostedActivity(Intent(ctx, com.bingemote.MainActivity::class.java).addFlags(flags)) { second ->
            assertEquals(oldBody, nm.activeNotifications.single().notification.contentIntent)
            oldBody.send() // stays an ordinary immutable Activity launch, despite its spent refresh proof
            val opened = java.util.concurrent.atomic.AtomicBoolean()
            eventually("the unchanged old body really opens the app") {
                second.onActivity { opened.set(it.intent.data == originalUri.get()) }
                opened.get()
            }
            val beforePolls = stub.polls.get()
            eventually("quiet after additional ordinary polls") { stub.polls.get() >= beforePolls + 3 }
            assertEquals(1, controlsWrites.get())
            assertEquals(2, quietWrites.get())
            assertEquals(acceptedBefore + 1, accepted())
            assertTrue(servingCard())
            assertFalse(PlaybackCardDismissal.interactedAfter(ctx, receipt))
            assertEquals(receipt.serial, PlaybackCardDismissal.dismissedThrough(ctx))
            assertEquals(commands, stub.commands.toList())
            range(url, 150, bytes)
        }
    }

    private fun servingCard(): Boolean = nm.activeNotifications.singleOrNull()?.let {
        it.id == key && it.tag == null && it.notification.channelId == StreamService.CHANNEL
    } == true

    private fun range(url: String, start: Int, bytes: ByteArray) {
        val client = URL(url).openConnection() as HttpsURLConnection
        try {
            val expected = StreamTls.pinHex()
            val trust = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val actual = com.bingemote.PinPolicy.hashSpki(checkNotNull(chain)[0].publicKey.encoded)
                        .joinToString("") { "%02x".format(it) }
                    if (actual != expected) throw java.security.cert.CertificateException("unexpected local stream")
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            client.sslSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), null) }.socketFactory
            client.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            client.connectTimeout = 3000
            client.readTimeout = 3000
            client.setRequestProperty("Range", "bytes=$start-${start + 7}")
            assertEquals(206, client.responseCode)
            assertArrayEquals(bytes.copyOfRange(start, start + 8), client.inputStream.use { it.readBytes() })
        } finally { client.disconnect() }
    }
}
