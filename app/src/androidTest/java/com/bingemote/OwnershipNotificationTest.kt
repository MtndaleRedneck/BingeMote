package com.bingemote

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.runner.AndroidJUnit4
import androidx.test.uiautomator.UiDevice
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Foreign playback ownership: the shade must not carry a movie title or transport actions for
 *  another helper's item, must swallow stale actions without a VLC command, and must recover
 *  when the exact same pairing proves ownership again. Uses the real service, notification
 *  manager and pinned helper path; the helper/VLC are local fixtures. */
@RunWith(AndroidJUnit4::class)
class OwnershipNotificationTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val nm get() = ctx.getSystemService(NotificationManager::class.java)
    private lateinit var helper: FakeHelper
    private lateinit var vlc: FakeVlc
    private var originalTick: ((Context) -> Unit)? = null
    private var originalHaptics: String? = null
    private var restoreHaptics = false
    private val device get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    private val relayId = "012345678901234567890123456789ab"
    private val relayUri = "http://127.0.0.1:8901/m/$relayId"

    @Before fun setUp() {
        stopControlsAndWait()
        FixtureTeardown.resetPlayback(ctx)
        device.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
        originalHaptics = device.executeShellCommand("settings get system haptic_feedback_enabled").trim()
        device.executeShellCommand("settings put system haptic_feedback_enabled 1")
        restoreHaptics = true
        MediaControlsService.disablePeriodicPoll = true
        vlc = FakeVlc().apply { start() }
        helper = FakeHelper(vlc.port).apply { start() }
        val editor = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putBoolean("setupDone", true)
            .putString("host", "127.0.0.1")
            .putInt("vlcPort", vlc.port)
            .putBoolean("lockScreenControls", true)
            .putBoolean("demoControls", false)
            .putBoolean("haptics", true)
        assertTrue(FixtureTeardown.seedSourcePrefs(editor).commit())
        val store = Store(ctx)
        AutoSetupHarness.pairWithHelper(store, helper.port, "fixture-vlc")
        assertTrue("fixture must configure the actual notification source", MediaControlsPlayback.configured(store))
        assertTrue("fixture must grant notification permission", MediaControls.allowed(ctx))
    }

    private fun stopControlsAndWait() {
        val destroyed = CountDownLatch(1)
        MediaControlsService.serviceDestroyed = { destroyed.countDown() }
        try {
            ctx.stopService(Intent(ctx, MediaControlsService::class.java))
            if (MediaControlsService.testServiceAlive)
                assertTrue("service destruction not observed", destroyed.await(5, TimeUnit.SECONDS))
        } finally {
            MediaControlsService.serviceDestroyed = null
        }
    }

    @After fun tearDown() {
        try { stopControlsAndWait() } finally {
            originalTick?.let { MediaControlsService.performTick = it }
            MediaControlsService.disablePeriodicPoll = false
            if (restoreHaptics) {
                val previous = originalHaptics
                if (previous == "0" || previous == "1")
                    device.executeShellCommand("settings put system haptic_feedback_enabled $previous")
                else device.executeShellCommand("settings delete system haptic_feedback_enabled")
            }
            if (::helper.isInitialized) helper.stop()
            if (::vlc.isInitialized) vlc.stop()
            FixtureTeardown.cleanup(ctx)
        }
    }

    private fun waitForNotification(title: String?, controls: Boolean, timeoutMs: Long = 8000, expectedId: Int? = null): android.service.notification.StatusBarNotification {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val active = nm.activeNotifications.firstOrNull { (expectedId == null || it.id == expectedId) && it.notification.extras.getCharSequence("android.title")?.toString() == title }
            if (active != null && (active.notification.contentView != null) == controls) return active
            Thread.sleep(100)
        }
        throw AssertionError("notification title=$title controls=$controls not observed; active=" +
            nm.activeNotifications.map { it.notification.extras.getCharSequence("android.title")?.toString() to (it.notification.contentView != null) })
    }

    private fun assertNoStaleCard(ownedCardId: Int) {
        val inactive = waitForNotification("Playback remote", true, expectedId = ownedCardId)
        assertEquals("PC volume", inactive.notification.extras.getCharSequence("android.text")?.toString())
        val row = inactive.notification.contentView.apply(ctx, android.widget.FrameLayout(ctx))
        for (id in listOf(R.id.btn_rewind, R.id.btn_play_pause, R.id.btn_forward)) {
            val button = row.findViewById<android.view.View>(id)
            assertEquals(android.view.View.INVISIBLE, button.visibility)
            assertTrue(!button.hasOnClickListeners())
        }
        assertTrue(row.findViewById<android.view.View>(R.id.btn_vol_up).performClick())
        assertTrue("independent Windows mixer was not called", helper.volumeWrite.await(5, TimeUnit.SECONDS))
        assertTrue("a stale movie title survived on a separate card", nm.activeNotifications.none {
            it.notification.extras.getCharSequence("android.title")?.toString() == "Owned movie"
        })
    }

    private fun pollAndRequirePlaylistRead() {
        val before = vlc.playlistReads.get()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (MediaControlsService.requestObservedPoll == null && System.nanoTime() < deadline) Thread.sleep(25)
        val requestPoll = checkNotNull(MediaControlsService.requestObservedPoll) { "controls service did not start" }
        val observed = CountDownLatch(1)
        requestPoll { observed.countDown() }
        assertTrue("controls poll did not finish", observed.await(8, TimeUnit.SECONDS))
        assertTrue("controls poll never requested playlist.json", vlc.playlistReads.get() > before)
    }

    @Test fun foreignSuppressesTitleAndActionsThenRecovers() {
        ctx.startService(Intent(ctx, MediaControlsService::class.java))
        // Own the exact item and require a visible title plus the transport row.
        vlc.playlistBody = """{"uri":"$relayUri","itemId":3,"own":true,"title":"Owned movie"}"""
        vlc.statusBody = status("playing", 3)
        pollAndRequirePlaylistRead()
        val active = waitForNotification("Owned movie", true)
        val ownedCardId = active.id
        assertNotNull(active.notification.contentView)
        // Same item proven foreign: one observed poll removes title and transport actions,
        // without deleting the service's foreground notification.
        vlc.playlistBody = """{"uri":"$relayUri","itemId":3,"own":false}"""
        pollAndRequirePlaylistRead()
        assertNoStaleCard(ownedCardId)
        assertEquals(0, vlc.commands.size)
        // A stale notification action is delivered but sends no VLC command.
        val delivered = CountDownLatch(1)
        originalTick = MediaControlsService.performTick
        MediaControlsService.performTick = { delivered.countDown() }
        ctx.startService(Intent(ctx, MediaControlsService::class.java).setAction("com.bingemote.action.PLAY_PAUSE"))
        assertTrue("stale action did not reach the service", delivered.await(5, TimeUnit.SECONDS))
        // The tick is synchronous inside onStartCommand before eligibility checks.
        // Drain the main callback, then give any erroneously launched network work time to hit the fixture.
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertTrue("the delivered stale action sent a VLC command", !vlc.commandReceived.await(1, TimeUnit.SECONDS))
        assertNoStaleCard(ownedCardId)
        // A blank playlist read does not revive the stale title or actions.
        vlc.playlistBody = "{}"
        pollAndRequirePlaylistRead()
        assertNoStaleCard(ownedCardId)
        // Ownership returns for the same item: title and actions recover on the next observed poll.
        vlc.playlistBody = """{"uri":"$relayUri","itemId":3,"own":true,"title":"Owned movie"}"""
        pollAndRequirePlaylistRead()
        val recovered = waitForNotification("Owned movie", true, expectedId = ownedCardId)
        assertNotNull(recovered.notification.contentView)
    }

    @Test fun aRealOldCardCannotControlAReplacementMovie() {
        val captured = java.util.concurrent.atomic.AtomicReference<android.app.PendingIntent>()
        MediaControlsService.observeRenderedPlay = { if (it != null) captured.set(it) }
        try {
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            vlc.playlistBody = """{"uri":"$relayUri","itemId":3,"own":true,"title":"Same title","tapStamp":"${"a".repeat(64)}"}"""
            vlc.statusBody = status("playing", 3)
            pollAndRequirePlaylistRead()
            waitForNotification("Same title", true)
            val old = checkNotNull(captured.get()) { "no actual play action was rendered" }
            // Same title and glyph on the replacement: the stamp alone must trigger a new card.
            vlc.playlistBody = """{"uri":"$relayUri","itemId":4,"own":true,"title":"Same title","tapStamp":"${"b".repeat(64)}"}"""
            vlc.statusBody = status("playing", 4)
            pollAndRequirePlaylistRead()
            val current = checkNotNull(captured.get())
            org.junit.Assert.assertNotEquals("stale PendingIntent was reused", old, current)
            val delivered = CountDownLatch(1)
            originalTick = MediaControlsService.performTick
            MediaControlsService.performTick = { delivered.countDown() }
            old.send()
            assertTrue("old card action did not reach the service", delivered.await(5, TimeUnit.SECONDS))
            assertTrue("old card reached the mutation route", !helper.itemWrite.await(1, TimeUnit.SECONDS))
            assertEquals(0, vlc.commands.size)
            current.send()
            assertTrue("current card did not reach the mutation route", helper.itemWrite.await(5, TimeUnit.SECONDS))
            val payload = JSONObject(helper.itemPayload)
            assertEquals("b".repeat(64), payload.getString("tapStamp"))
            assertEquals("pause", payload.getString("pauseIntent"))
        } finally {
            MediaControlsService.observeRenderedPlay = null
        }
    }

    private fun status(state: String, plid: Int): String = JSONObject()
        .put("state", state).put("time", 12).put("length", 3600).put("volume", 128).put("currentplid", plid).toString()

    private inner class FakeVlc {
        val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val commands = java.util.concurrent.CopyOnWriteArrayList<String>()
        val playlistReads = java.util.concurrent.atomic.AtomicInteger()
        val commandReceived = CountDownLatch(1)
        @Volatile var statusBody = status("playing", 3)
        @Volatile var playlistBody = """{"uri":"$relayUri","itemId":3,"own":true,"title":"Owned movie"}"""
        fun start() = thread {
            while (!server.isClosed) try {
                val s = server.accept()
                thread {
                    try {
                        val r = s.getInputStream().bufferedReader()
                        val line = r.readLine() ?: return@thread
                        val path = line.split(' ')[1]
                        if (path.contains("command=")) { commands += path; commandReceived.countDown() }
                        val body = when {
                            path.contains("/requests/playlist.json") -> playlistBody.also { playlistReads.incrementAndGet() }
                            path.contains("/requests/status.json") -> statusBody
                            else -> "{}"
                        }
                        s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray())
                        s.close()
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
        }
        fun stop() = server.close()
    }

    private inner class FakeHelper(private val vlcPort: Int) {
        val itemWrite = CountDownLatch(1)
        val volumeWrite = CountDownLatch(1)
        @Volatile var itemPayload = ""

        val server = AutoSetupHarness.HelperTls.context.serverSocketFactory.createServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val port = (server as javax.net.ssl.SSLServerSocket).localPort
        fun start() = thread {
            while (!server.isClosed) try {
                val s = server.accept()
                thread {
                    try {
                        val r = s.getInputStream().bufferedReader()
                        val line = r.readLine() ?: return@thread
                        val path = line.split(' ')[1]
                        val headers = generateSequence { r.readLine()?.takeIf { it.isNotEmpty() } }.toList()
                        val len = headers.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                        require(len in 0..8192) { "unexpected fixture body size" }
                        val chars = CharArray(len)
                        var offset = 0
                        while (offset < len) {
                            val n = r.read(chars, offset, len - offset)
                            if (n < 0) throw java.io.EOFException("partial fixture request")
                            offset += n
                        }
                        // The simulated status requests carry only ASCII page/query names.
                        val body = chars.concatToString()
                        val answer = when {
                            path == "/ping" -> 200 to "{}"
                            path == "/vlc/item-control" -> {
                                itemPayload = body
                                itemWrite.countDown()
                                200 to "{}"
                            }
                            path == "/vlc/relay" -> {
                                val req = JSONObject(body)
                                val page = req.getString("page")
                                val query = req.optString("query")
                                val url = URL("http://127.0.0.1:$vlcPort/requests/$page" + if (query.isBlank()) "" else "?$query")
                                val c = url.openConnection() as HttpURLConnection
                                val rc = c.responseCode
                                val text = c.inputStream.bufferedReader().readText()
                                if (page == "playlist.json" && rc == 200) 200 to text else rc to text
                            }
                            path == "/volume/set" -> { volumeWrite.countDown(); 200 to "{}" }
                            path == "/volume/get" -> 200 to """{"volume":50,"mute":false}"""
                            else -> 404 to "{}"
                        }
                        s.getOutputStream().write("HTTP/1.1 ${answer.first} OK\r\nContent-Type: application/json\r\nContent-Length: ${answer.second.toByteArray().size}\r\nConnection: close\r\n\r\n${answer.second}".toByteArray())
                        s.close()
                    } catch (_: Exception) {}
                }
            } catch (_: Exception) {}
        }
        fun stop() = server.close()
    }
}
