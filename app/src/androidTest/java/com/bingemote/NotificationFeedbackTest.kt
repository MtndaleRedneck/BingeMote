package com.bingemote

import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.json.JSONObject
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

private fun awaitServiceDestroyed(ctx: Context) {
    val done = java.util.concurrent.CountDownLatch(1)
    MediaControlsService.serviceDestroyed = { done.countDown() }
    ctx.stopService(Intent(ctx, MediaControlsService::class.java))
    if (MediaControlsService.testServiceAlive)
        assertTrue("prior service destruction not acknowledged", done.await(5, java.util.concurrent.TimeUnit.SECONDS))
    MediaControlsService.serviceDestroyed = null
}

/**
 * Haptic feedback: a bar button press must tick, and nothing else may.
 * The real Vibrator is replaced by a recorder through the MediaControlsService.performTick
 * seam - what the phone physically feels (VibratorManager + EFFECT_CLICK) cannot be proven
 * on an emulator. What IS proven here: (1) an action intent reaches tick, (2) the app's
 * own "Vibrate on press" setting suppresses it, (3) the system haptic switch suppresses
 * it, (4) the 2 s status poll never ticks.
 */
class HapticTickTest {
    @org.junit.After fun cleanSecurePairing() { FixtureTeardown.cleanup(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext) }
    @get:Rule val failureDump = FailureDumpRule()

    private val hits = AtomicInteger(0)
    private lateinit var device: UiDevice
    private lateinit var originalTick: (Context) -> Unit
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun setUp() {
        awaitServiceDestroyed(ctx)
        device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        device.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
        device.executeShellCommand("settings put system haptic_feedback_enabled 1")
        originalTick = MediaControlsService.performTick
        MediaControlsService.performTick = { hits.incrementAndGet() }
        clearPairingAndPrefs(ctx)
        seedPrefsPaired(ctx, haptics = true, port = deadPort())
    }

    @After fun tearDown() {
        device.executeShellCommand("settings put system haptic_feedback_enabled 1")
        ctx.stopService(Intent(ctx, MediaControlsService::class.java))
        MediaControlsService.performTick = originalTick
        clearPairingAndPrefs(ctx)
    }

    private fun withVolumeAction(haptics: Boolean, block: () -> Unit) {
        val stub = StatusStub(); stub.start()
        try {
            seedPrefsPaired(ctx, haptics, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
            waitFor("rendered volume action", 8000) { nm.activeNotifications.any { it.id == 101 && it.notification.contentView != null } }
            val row = nm.activeNotifications.first { it.id == 101 }.notification.contentView
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val view = row.apply(ctx, android.widget.FrameLayout(ctx))
                assertTrue(view.findViewById<android.view.View>(R.id.btn_vol_up).performClick())
            }
            block()
        } finally { awaitServiceDestroyed(ctx); stub.stop() }
    }

    @Test fun actionFiresTick() = withVolumeAction(true) {
        waitFor("tick on action", 5000) { hits.get() >= 1 }
        Thread.sleep(500)
        assertEquals("exactly one tick per press", 1, hits.get())
    }

    @Test fun appSettingOffSuppressesTick() = withVolumeAction(false) {
        Thread.sleep(1000)
        assertEquals(0, hits.get())
    }

    @Test fun systemSwitchOffSuppressesTick() {
        device.executeShellCommand("settings put system haptic_feedback_enabled 0")
        withVolumeAction(true) {
            Thread.sleep(1000)
            assertEquals(0, hits.get())
        }
    }

    @Test fun pollNeverTicks() {
        val stub = StatusStub(); stub.start()
        try {
            seedPrefsPaired(ctx, haptics = true, port = stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java)) // no action: pure polling
            Thread.sleep(5500) // first poll immediately, then every 2 s
            assertTrue("expected the poll to have run, saw ${stub.polls.get()} polls", stub.polls.get() >= 2)
            assertEquals("poll path must never tick", 0, hits.get())
        } finally { stub.stop() }
    }

    private fun waitFor(what: String, timeoutMs: Long, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(100)
        }
        org.junit.Assert.fail("timeout waiting for: $what")
    }

    companion object {
        private const val ACTION_VOL_UP = "com.bingemote.action.VOL_UP"
        internal fun deadPort(): Int = ServerSocket(0).use { it.localPort }

        internal fun seedPrefs(ctx: Context, haptics: Boolean, port: Int) {
            val prefsEditor = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putBoolean("setupDone", true)
                .putString("host", "127.0.0.1")
                .putInt("vlcPort", port)
                .putBoolean("lockScreenControls", true)
                .putBoolean("demoControls", false)
                .putBoolean("haptics", haptics)
                .putInt("skipMainSec", 5)
            // App-specific source seeding (Zephyr selects its VLC source; BM seeds nothing) through the adapter.
            FixtureTeardown.seedSourcePrefs(prefsEditor).apply()
            // App-specific "configured" seed through the adapter: BM's gate is the stored
            // VLC password plus plain-token helper state; Zephyr is configured only with a
            // Secure helper pairing (Store.isConfigured), seeded at a dead helper port.
            FixtureTeardown.seedConfigured(ctx)
        }

        /** 64 lowercase hex, the helper-issued token shape PairedCredential requires. */
        private val pairToken = "cd".repeat(32)

        /** Pair the test store with the fake helper through the REAL secure save path
         *  (same fixture shape as AutoSetupCheckTest): a genuine PairedCredential record
         *  bound to the fake server's key pin. A fresh pcId per call keeps the
         *  process-wide key-change state out of the tests. Fails loudly, never
         *  silently unpaired. */
        internal fun pairWithHelper(store: Store, helperPort: Int, vlcPassword: String?) {
            val pin = AutoSetupCheckTest.HelperTls.pinHex
            val c = PairedCredential.of(PairedCredential.newPcId(), pin, "127.0.0.1", helperPort, pairToken)!!
            val outcome = SecurePairSave.save(
                store.securePairStore, c.host, c.port, "FakePC", vlcPassword,
                SecureHttp.BoundPin(pin, pairToken), c.pcId,
            )
            org.junit.Assert.assertEquals(
                "the fixture must pair through the real secure save path",
                SecurePairSave.Outcome.SAVED, outcome,
            )
        }

        /** One process-wide TLS helper for the paired fixtures: stateless /ping 200 +
         *  /volume/get answers on the real pinned-HTTPS path; dies with the test
         *  process. VLC stays on each class's own plaintext stub (its request counts,
         *  polls and assertions are per-class): production polls VLC's plaintext web
         *  remote directly; only the helper channel is TLS-pinned. */
        internal val sharedTlsHelper by lazy {
            StatusStub(AutoSetupCheckTest.HelperTls.context).apply { start() }
        }

        /** seedPrefs PLUS a real secure pairing (production SecurePairSave path) bound
         *  to the shared TLS helper: the app gates polling and commands on a Secure
         *  pairing record, so fixtures exercising connected behavior must pair for
         *  real. Only the red suites use this; the 34 green seedPrefs callers are
         *  untouched on purpose - a pairing record changes rendered paired/unpaired
         *  UI state. */
        internal fun seedPrefsPaired(ctx: Context, haptics: Boolean, port: Int) {
            MediaControlsService.testVisibleDiscovery = true
            seedPrefs(ctx, haptics, port)
            pairWithHelper(Store(ctx), sharedTlsHelper.port, "x")
        }

        /** Pairing residue is process- and disk-wide: a record left by one class
         *  changes later classes' rendered and polled state. Forget through the
         *  production path and clear the same two prefs files
         *  AutoSetupCheckTest.freshStore() clears. */
        internal fun clearPairingAndPrefs(ctx: Context) {
            FixtureTeardown.cleanup(ctx)
        }
    }

    /**
     * Minimal VLC HTTP stub, faithful to the real player: a command CHANGES STATE ON
     * RECEIPT but its HTTP RESPONSE can be slow
     * (commandDelayMs); a status request snapshots state at ARRIVAL and can answer
     * late (statusDelayMs), which is how a stale in-flight poll is reproduced.
     */
    class StatusStub(tls: javax.net.ssl.SSLContext? = null, private val offerAdoption: Boolean = false) {
        companion object {
            /** The most recently started PLAINTEXT stub: the fake PC helper's /vlc/relay
             *  forwards here, mirroring the real helper's loopback relay to VLC (the phone's
             *  Vlc side no longer contacts VLC's own port). Tests run sequentially in one
             *  process and each starts its own plaintext stub before driving the app. */
            @Volatile internal var relayTargetPort: Int = -1

            /** The one item the stub has loaded: the helper-filtered identity (stable key + itemId)
             *  and the tap stamp the real helper would compute for it. Stable across polls, like the
             *  real helper's (SHA-256 of incarnation+itemId+item key); the app re-reads it every
             *  relay poll and binds each transport command to it via /vlc/item-control. */
            internal const val STUB_ITEM_URI = "hmac256:0123456789abcdef0123456789abcdef"
            internal const val STUB_ITEM_ID = 1L
            internal const val STUB_TAP_STAMP = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        }

        val polls = AtomicInteger(0)
        val commands = CopyOnWriteArrayList<String>()
        /** Diagnostic only: wall-clock request/response log (ms epoch), read by tests that opt in. */
        val reqLog = CopyOnWriteArrayList<String>()
        val adoptionCalls = CopyOnWriteArrayList<String>()
        @Volatile var beforeAdoptReply: (() -> Unit)? = null
        @Volatile var beforeAdoptAckReply: (() -> Unit)? = null
        fun mark(what: String) { reqLog += "${System.currentTimeMillis()} MARK $what" }
        @Volatile var state = "paused"
        @Volatile var tapStamp = STUB_TAP_STAMP
        @Volatile var playlistInconclusive = false
        @Volatile var filename = "demo.mkv"
        @Volatile var commandDelayMs = 0L
        @Volatile var statusDelayMs = 0L
        /** Next N commands are NOT applied and answer 500 after their delay. */
        @Volatile var failCommands = 0
        @Volatile var failStatus = false
        @Volatile var beforeVolumeResponse: (() -> Unit)? = null
        val volumeWrites = AtomicInteger()
        /** Answer the status endpoint 401 (VLC refuses the password). */
        @Volatile var failAuth = false
        /** Opt-in: never answer GET /movies/list - hold the socket with no bytes and no close,
         *  so HelperClient's read timeout turns the hang into ConnectTimeout, the Movies
         *  screen's only VLC-relay fallback trigger. (Returning from the handler lets ART
         *  finalize the socket within seconds, which delivers EOF -> Unreachable instead and
         *  never exercises the fallback.) Set by the stale-load test only; cleared by its @After. */
        @Volatile var hangMoviesList = false
        /** Opt-in: GET/POST /config answers {"moviesFolder": <this>} (JSON-escaped) instead of the
         *  VLC-status fallthrough. Lets a helper-paired test make the Movies heal check see a PC
         *  folder identical to the phone's, so a forced /movies/list failure reaches the VLC-relay
         *  fallback after ONE helper timeout, with no heal push and no second hang. Null: unchanged. */
        @Volatile var configMoviesFolder: String? = null
        private val isTls = tls != null
        @Volatile var beforeStatusResponse: (() -> Unit)? = null
        @Volatile var beforePingResponse: (() -> Unit)? = null
        @Volatile var beforeCommandResponse: (() -> Unit)? = null
        private val running = AtomicBoolean(true)
        private val server = tls?.serverSocketFactory?.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            ?: ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        fun start() {
            if (!isTls) relayTargetPort = port
            thread {
                while (running.get()) {
                    try {
                        val sock = server.accept()
                        thread {
                            try {
                                val r = BufferedReader(InputStreamReader(sock.getInputStream()))
                                val line = r.readLine() ?: ""
                                var contentLength = 0
                                while (true) {
                                    val h = r.readLine() ?: break
                                    if (h.isEmpty()) break
                                    if (h.startsWith("Content-Length:", ignoreCase = true)) contentLength = h.substringAfter(':').trim().toIntOrNull() ?: 0
                                }
                                if (line.contains("/vlc/adopt")) {
                                    val request = CharArray(contentLength)
                                    var read = 0
                                    while (read < request.size) {
                                        val n = r.read(request, read, request.size - read)
                                        if (n < 0) break
                                        read += n
                                    }
                                    val ack = JSONObject(String(request, 0, read)).optBoolean("ack", false)
                                    adoptionCalls += if (ack) "ack" else "fetch"
                                    // Only the ownership-race fixtures have a repair grant. The shared
                                    // helper must let genuine refusal tests reach the refused UI branch.
                                    if (offerAdoption) {
                                        if (!ack) beforeAdoptReply?.invoke() else beforeAdoptAckReply?.invoke()
                                    }
                                    val response = if (!offerAdoption) "410 Gone" else "200 OK"
                                    val body = when {
                                        !offerAdoption -> "{\"error\":\"adopt refused\"}"
                                        ack -> "{\"ok\":true}"
                                        else -> "{\"password\":\"fixture-adoption\"}"
                                    }
                                    val o = sock.getOutputStream()
                                    o.write("HTTP/1.1 $response\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray())
                                    o.flush(); sock.close(); return@thread
                                }
                                if (line.contains("/vlc/relay")) {
                                    // The fake PC helper's relay route: forward to the current plaintext VLC stub.
                                    val chars = CharArray(contentLength)
                                    if (contentLength > 0) r.read(chars)
                                    // Stream the relay answer through: a held VLC reply's early bytes reach the
                                    // phone as they arrive (the phone's relay read timeout is per read), so the
                                    // fixture can hold request A open while request B is accepted.
                                    VlcRelayForward.forwardStreaming(relayTargetPort, null, String(chars), sock.getOutputStream())
                                    reqLog += "${System.currentTimeMillis()} RELAY (streamed)"
                                    sock.close(); return@thread
                                }
                                if (line.contains("/vlc/item-control")) {
                                    // The fake PC helper's verified-mutation route, mirroring the real helper:
                                    // the stamp must name the item the stub currently has loaded before anything
                                    // is applied; a valid command is then forwarded to the VLC stub (delay,
                                    // failure injection, state change and command log all live there, unchanged).
                                    val chars = CharArray(contentLength)
                                    var off = 0
                                    while (off < contentLength) {
                                        val nread = r.read(chars, off, contentLength - off)
                                        if (nread <= 0) break
                                        off += nread
                                    }
                                    val j = try { JSONObject(String(chars, 0, off)) } catch (_: Exception) { null }
                                    val query = j?.optString("query") ?: ""
                                    val stamp = j?.optString("tapStamp") ?: ""
                                    val intent = if (j != null && j.has("pauseIntent")) j.optString("pauseIntent") else null
                                    val out = sock.getOutputStream()
                                    fun icReply(code: Int, body: String) {
                                        out.write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray())
                                        out.flush(); sock.close()
                                    }
                                    when {
                                        j == null -> icReply(400, "{\"error\":\"bad relay request\"}")
                                        stamp.length != 64 || stamp.any { it !in '0'..'9' && it !in 'a'..'f' } ->
                                            icReply(409, "{\"error\":\"playback item required\"}")
                                        stamp != tapStamp ->
                                            icReply(409, "{\"error\":\"playback item required\"}")
                                        query == "command=pl_pause" && intent != "pause" && intent != "resume" ->
                                            icReply(400, "{\"error\":\"invalid playback intent\"}")
                                        query != "command=pl_pause" && intent != null ->
                                            icReply(400, "{\"error\":\"invalid playback intent\"}")
                                        else -> {
                                            reqLog += "${System.currentTimeMillis()} ITEM-CONTROL $query"
                                            VlcRelayForward.forwardStreaming(relayTargetPort, null,
                                                JSONObject().put("page", "status.json").put("query", query).toString(),
                                                sock.getOutputStream())
                                            sock.close()
                                        }
                                    }
                                    return@thread
                                }
                                reqLog += "${System.currentTimeMillis()} ARRIVE ${line.take(70)} failStatus=$failStatus failAuth=$failAuth state=$state"
                                val snap: String
                                if (line.contains("command=")) {
                                    val fail = failCommands > 0
                                    if (fail) failCommands--
                                    if (!fail && line.contains("pl_pause")) state = if (state == "playing") "paused" else "playing"
                                    commands += line.substringAfter('?', "")
                                    if (commandDelayMs > 0) Thread.sleep(commandDelayMs)
                                    beforeCommandResponse?.invoke()
                                    if (fail) {
                                        val out = sock.getOutputStream()
                                        out.write("HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                        out.flush(); sock.close(); return@thread
                                    }
                                    snap = state
                                } else {
                                    // Helper endpoints when a test pairs this stub as the PC helper:
                                    // a real volume answer keeps helperDown out of the VLC-closed case.
                                    if (line.contains("/volume/set")) volumeWrites.incrementAndGet()
                                    if (line.contains("/volume/get")) {
                                        beforeVolumeResponse?.invoke()
                                        val vb = """{"volume":50,"mute":false}"""
                                        val out = sock.getOutputStream()
                                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${vb.toByteArray().size}\r\nConnection: close\r\n\r\n$vb".toByteArray())
                                        out.flush(); sock.close(); return@thread
                                    }
                                    // The PC helper stays alive while VLC is down: ping answers 200
                                    // even under failStatus/failAuth, which break only VLC itself.
                                    if (line.contains("/ping")) {
                                        beforePingResponse?.invoke()
                                        val pb = "{}"
                                        val out = sock.getOutputStream()
                                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${pb.toByteArray().size}\r\nConnection: close\r\n\r\n$pb".toByteArray())
                                        out.flush(); sock.close(); return@thread
                                    }
                                    if (line.contains("/config") && configMoviesFolder != null) {
                                        val esc = configMoviesFolder!!.replace("\\", "\\\\").replace("\"", "\\\"")
                                        val cb = """{"moviesFolder":"$esc"}"""
                                        reqLog += "${System.currentTimeMillis()} RESP 200 /config moviesFolder"
                                        val out = sock.getOutputStream()
                                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${cb.toByteArray().size}\r\nConnection: close\r\n\r\n$cb".toByteArray())
                                        out.flush(); sock.close(); return@thread
                                    }
                                    if (line.contains("/movies/list") && hangMoviesList) {
                                        // Deterministic hang: no bytes AND no close - hold the socket
                                        // (strong ref + live thread) until stop(), past the app's read
                                        // timeout, so HelperClient surfaces ConnectTimeout.
                                        reqLog += "${System.currentTimeMillis()} HANG /movies/list"
                                        while (running.get()) Thread.sleep(100)
                                        try { sock.close() } catch (_: Exception) {}
                                        return@thread
                                    }
                                    if (failAuth) {
                                        val out = sock.getOutputStream()
                                        out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                        out.flush(); sock.close(); return@thread
                                    }
                                    if (failStatus) {
                                        reqLog += "${System.currentTimeMillis()} RESP 500 (failStatus)"
                                        val out = sock.getOutputStream()
                                        out.write("HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                        out.flush(); sock.close(); return@thread
                                    }
                                    if (line.contains("playlist.json")) {
                                        // The helper-filtered current-item answer the phone parses: one stable
                                        // key + itemId + tapStamp while an item is loaded, {} when stopped.
                                        // failAuth/failStatus above already break this page too, and it answers
                                        // with the same delay as a status page so poll timing stays faithful.
                                        if (statusDelayMs > 0) Thread.sleep(statusDelayMs)
                                        val pb = if (state == "stopped" || playlistInconclusive) "{}" else
                                            """{"uri":"$STUB_ITEM_URI","itemId":$STUB_ITEM_ID,"tapStamp":"$tapStamp"}"""
                                        reqLog += "${System.currentTimeMillis()} RESP 200 playlist"
                                        val out = sock.getOutputStream()
                                        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${pb.toByteArray().size}\r\nConnection: close\r\n\r\n$pb".toByteArray())
                                        out.flush(); sock.close(); return@thread
                                    }
                                    snap = state // snapshot at arrival: the response may be stale by send time
                                    polls.incrementAndGet()
                                    if (statusDelayMs > 0) Thread.sleep(statusDelayMs)
                                }
                                if (!line.contains("command=")) beforeStatusResponse?.invoke()
                                reqLog += "${System.currentTimeMillis()} RESP 200 snap=$snap"
                                val plid = if (snap == "stopped") "" else ",\"currentplid\":$STUB_ITEM_ID"
                                val body = """{"time":30,"length":3600,"volume":128,"state":"$snap"$plid,"information":{"category":{"meta":{"filename":"$filename"}}}}"""
                                val out = sock.getOutputStream()
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray())
                                out.flush(); sock.close()
                            } catch (_: Exception) {}
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        fun stop() {
            running.set(false); try { server.close() } catch (_: Exception) {}
            if (!isTls && relayTargetPort == port) relayTargetPort = -1
        }
    }
}

/**
 * pauses instantly, but takes a second or two to change symbols.
 * The MediaControlsService.postProbe seam records every real bar post (state + time).
 * These tests pin the play/pause glyph contract against a stub PC whose command answer
 * is provably slow (2.5 s):
 *  1. the glyph must flip well before VLC's answer (target state shown on receipt);
 *  2. a successful slow command must never revert the glyph;
 *  3. known disconnected/dead PCs must never flip the glyph;
 *  4. rapid double taps must end consistent with the PC's real state;
 *  5. a status poll in flight across the command (stale response) must not undo the flip.
 * On the pre-fix code, tests 1 and 3 fail by construction (the flip waited for the
 * answer; a dead PC gave no feedback at all) - that red run is the delayed-response
 * repro of the reported behavior.
 */
class ImmediateFlipTest {
    @org.junit.After fun cleanSecurePairing() { FixtureTeardown.cleanup(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext) }
    // Same failure-evidence rule as the sheet tests: this class failed in run
    // 45310990361 with zero captures; never leave a failure undocumented.
    @get:Rule val failureDump = FailureDumpRule()

    private data class Post(val at: Long, val playing: Boolean)

    private val posts = CopyOnWriteArrayList<Post>()
    private lateinit var device: UiDevice
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    /** The latest play/pause action exactly as the bar rendered it (see tapPlayPause). */
    private val renderedPlayPause = java.util.concurrent.atomic.AtomicReference<android.app.PendingIntent>()

    @Before fun setUp() {
        awaitServiceDestroyed(ctx)
        device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        device.executeShellCommand("pm grant ${ctx.packageName} android.permission.POST_NOTIFICATIONS")
        posts.clear()
        renderedPlayPause.set(null)
        HapticTickTest.clearPairingAndPrefs(ctx)
        MediaControlsService.postProbe = { playing -> posts += Post(System.currentTimeMillis(), playing) }
        MediaControlsService.observeRenderedPlay = { if (it != null) renderedPlayPause.set(it) }
    }

    /** Tap play/pause the way a finger does: the action from the card the bar currently shows.
     *  The redesign only honors a tap that names the currently rendered card, so tests tap THIS,
     *  never a bare synthesized intent. Waits for the first actionable render (the card needs a
     *  verified, stamp-bearing status). */
    private fun tapPlayPause() {
        val end = System.currentTimeMillis() + 8000
        var pi = renderedPlayPause.get()
        while (pi == null && System.currentTimeMillis() < end) { Thread.sleep(50); pi = renderedPlayPause.get() }
        checkNotNull(pi) { "no rendered play/pause action was posted to tap" }.send()
    }

    @After fun tearDown() {
        awaitServiceDestroyed(ctx)
        MediaControlsService.observeRenderedPlay = null
        MediaControlsService.beforePollCommit = null
        MediaControlsService.beforePlaybackDelivery = null
        MediaControlsService.afterPollAttempt = null
        MediaControlsService.beforePollFailure = null
        MediaControlsService.pendingPollSkipped = null
        MediaControlsService.playbackPostFailure = null
        MediaControlsService.throwPlaybackPost = false
        MediaControlsService.cancelBeforePlaybackStart = false
        MediaControlsService.playbackCompleted = null
        MediaControlsService.pollCommitted = null
        MediaControlsService.disablePeriodicPoll = false
        MediaControlsService.postProbe = null
        HapticTickTest.clearPairingAndPrefs(ctx)
    }

    @Test fun glyphFlipsBeforeVlcAnswersAndNeverRevertsOnSuccess() {
        val stub = HapticTickTest.StatusStub(); stub.state = "paused"; stub.commandDelayMs = 2500; stub.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, haptics = false, port = stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            Thread.sleep(3000) // initial post + first title poll settle; steady-state polls dedup
            posts.clear()
            val t0 = System.currentTimeMillis()
            tapPlayPause()
            val end = t0 + 4000
            var flip: Post? = null
            while (System.currentTimeMillis() < end) {
                flip = posts.firstOrNull { it.playing }
                if (flip != null) break
                Thread.sleep(50)
            }
            assertTrue("no flip post within 4 s", flip != null)
            assertTrue("glyph flip took ${flip!!.at - t0} ms (must not wait for the 2.5 s VLC answer)",
                flip.at - t0 < 1000)
            Thread.sleep(3000) // the slow command lands at ~2.5 s; success must NOT revert
            assertTrue("successful command must not revert the glyph", posts.none { !it.playing })
        } finally { stub.stop() }
    }

    @Test fun disconnectedPlayIsTappableNoOp() {
        HapticTickTest.seedPrefsPaired(ctx, haptics = false, port = HapticTickTest.deadPort())
        ctx.startService(Intent(ctx, MediaControlsService::class.java))
        Thread.sleep(3000)
        posts.clear()
        // Deliberately a BARE intent: with no live card rendered (the PC is dead), a play/pause
        // tap must be dropped by the rendered-card binding, posting nothing. A rendered-action
        // tap is impossible here - no actionable card exists while disconnected.
        ctx.startService(Intent(ctx, MediaControlsService::class.java).setAction(ACTION_PLAY_PAUSE))
        Thread.sleep(2500)
        assertTrue("disconnected Play must never post Pause: $posts", posts.none { it.playing })
    }

    @Test fun knownLostConnectionDoesNotFlip() {
        val stub = HapticTickTest.StatusStub(); stub.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, haptics = false, port = stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            Thread.sleep(3000)
            stub.stop()
            Thread.sleep(3000) // a failed poll invalidates the last good connection
            posts.clear()
            tapPlayPause()
            Thread.sleep(1500)
            assertTrue("lost connection must not show playback: $posts", posts.none { it.playing })
        } finally { stub.stop() }
    }

    @Test fun rapidDoubleTapEndsConsistentWithPc() {
        val stub = HapticTickTest.StatusStub(); stub.state = "paused"; stub.start()
        ShadeFixtureTrace.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, haptics = false, port = stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            Thread.sleep(3000)
            posts.clear()
            ShadeFixtureTrace.add("rapid first fixture request")
            tapPlayPause()
            Thread.sleep(300) // rapid second tap; the first fast command has landed by now
            ShadeFixtureTrace.add("rapid second fixture request")
            tapPlayPause()
            Thread.sleep(4000) // commands + a reconciliation poll
            assertEquals("PC must get both toggles", 2, stub.commands.count { it.contains("pl_pause") })
            assertEquals("two toggles return the PC to paused", "paused", stub.state)
            assertTrue("final glyph must match the PC", posts.isNotEmpty() && !posts.last().playing)
        } catch (e: Throwable) {
            runCatching { ShadeFailureEvidence.record("rapid-double-toggle") }
            throw e
        } finally {
            ShadeFixtureTrace.stop()
            stub.stop()
        }
    }

    @Test fun staleInflightPollDoesNotUndoFlip() {
        val stub = HapticTickTest.StatusStub(); stub.state = "paused"; stub.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, haptics = false, port = stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            val connectedBy = System.currentTimeMillis() + 8000
            while (posts.none { !it.playing } && System.currentTimeMillis() < connectedBy) Thread.sleep(50)
            assertTrue("initial successful status not posted", posts.any { !it.playing })
            stub.statusDelayMs = 2000
            Thread.sleep(1500) // next poll is in flight with snapshot paused
            tapPlayPause()
            Thread.sleep(3500) // stale poll answers + a fresh poll reconciles
            val flips = posts.dropWhile { !it.playing }
            assertTrue("no flip observed", flips.isNotEmpty())
            assertTrue("stale in-flight poll undid the flip: $posts", flips.none { !it.playing })
        } finally { stub.stop() }
    }

    @Test fun pollPausedAfterEpochCheckCannotOverwriteNewerPlay() {
        val stub = HapticTickTest.StatusStub(); stub.state = "paused"; stub.start()
        val reached = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val completed = java.util.concurrent.CountDownLatch(1)
        try {
            HapticTickTest.seedPrefsPaired(ctx, haptics = false, port = stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            val readyBy = System.currentTimeMillis() + 8000
            while (posts.none { !it.playing } && System.currentTimeMillis() < readyBy) Thread.sleep(30)
            assertTrue("initial connection missing", posts.any { !it.playing })
            MediaControlsService.beforePollCommit = {
                MediaControlsService.observeHeldPoll?.invoke { completed.countDown() }
                reached.countDown()
                assertTrue("barrier release timeout", release.await(8, java.util.concurrent.TimeUnit.SECONDS))
            }
            assertTrue("poll never reached pre-commit barrier", reached.await(6, java.util.concurrent.TimeUnit.SECONDS))
            posts.clear()
            tapPlayPause()
            val flippedBy = System.currentTimeMillis() + 2000
            while (posts.none { it.playing } && System.currentTimeMillis() < flippedBy) Thread.sleep(20)
            assertTrue("connected Play did not respond while old poll paused", posts.any { it.playing })
            MediaControlsService.beforePollCommit = null
            release.countDown()
            assertTrue("old poll never completed", completed.await(4, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("old poll overwrote newer Play: $posts", posts.none { !it.playing })
        } finally {
            MediaControlsService.beforePollCommit = null
            MediaControlsService.afterPollAttempt = null
            release.countDown()
            stub.stop()
        }
    }

    @Test fun pollCannotRevertPlayBeforeCommandDelivery() {
        val stub = HapticTickTest.StatusStub(); stub.state = "paused"; stub.start()
        val reached = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            HapticTickTest.seedPrefsPaired(ctx, haptics = false, port = stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            val readyBy = System.currentTimeMillis() + 8000
            while (posts.none { !it.playing } && System.currentTimeMillis() < readyBy) Thread.sleep(30)
            assertTrue("initial connection missing", posts.any { !it.playing })
            MediaControlsService.beforePlaybackDelivery = {
                reached.countDown()
                assertTrue("delivery barrier timed out", release.await(8, java.util.concurrent.TimeUnit.SECONDS))
            }
            posts.clear()
            tapPlayPause()
            assertTrue(reached.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val skipped = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.pendingPollSkipped = { skipped.countDown() }
            assertTrue("no poll attempted while delivery pending", skipped.await(5, java.util.concurrent.TimeUnit.SECONDS))
            MediaControlsService.pendingPollSkipped = null
            assertTrue("same-epoch poll reverted optimistic Play: $posts", posts.isNotEmpty() && posts.all { it.playing })
            assertEquals("paused", stub.state)
            MediaControlsService.beforePlaybackDelivery = null
            release.countDown()
            Thread.sleep(1200)
            assertEquals("playing", stub.state)
            assertTrue(posts.all { it.playing })
        } finally {
            MediaControlsService.beforePlaybackDelivery = null
            release.countDown()
            stub.stop()
        }
    }

    @Test fun staleFailedPollCannotInvalidateNewerAction() {
        val stub = HapticTickTest.StatusStub(); stub.start()
        val reached = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val allowRecoveryCommit = java.util.concurrent.CountDownLatch(1)
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            val readyBy = System.currentTimeMillis() + 8000
            while (posts.none { !it.playing } && System.currentTimeMillis() < readyBy) Thread.sleep(30)
            assertTrue(posts.any { !it.playing })
            // Fully deterministic scenario (review-driven): no periodic polls from
            // here on. A recovery poll committing before tap #2 would re-establish
            // connectivity and MASK a broken epoch guard.
            MediaControlsService.disablePeriodicPoll = true
            // Anchor the connectivity window: start the held-failure scenario right
            // after a fresh successful poll commit. playbackConnected() needs a commit
            // within the last 5 s and only polls refresh it (MediaControls.kt:77,348);
            // without the anchor, this orchestration can itself outlast the window
            // (poll-phase + hold + second startService), so tap #2 is dropped by the
            // INTENDED disconnected guard and masquerades as a stale-failure
            // invalidation - the actual mechanism of run 45427938862's expected-2-was-1.
            // No corrective refresh after the stale completion: if the epoch guard ever
            // DID let the stale failure mark disconnected, tap #2 still fails red.
            val anchor = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.pollCommitted = { anchor.countDown() }
            val anchorBy = System.currentTimeMillis() + 6000
            while (anchor.count > 0 && System.currentTimeMillis() < anchorBy) {
                MediaControlsService.requestObservedPoll?.invoke { }
                anchor.await(700, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            MediaControlsService.pollCommitted = null
            assertTrue("fresh poll committed before the held-failure scenario", anchor.count == 0L)
            MediaControlsService.beforePollFailure = {
                MediaControlsService.observeHeldPoll?.invoke { done.countDown() }
                reached.countDown()
                assertTrue(release.await(8, java.util.concurrent.TimeUnit.SECONDS))
            }
            stub.failStatus = true
            MediaControlsService.requestTestPoll?.invoke()
            assertTrue(reached.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val tap1Completed = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.playbackCompleted = { remaining -> if (remaining == 0) tap1Completed.countDown() }
            tapPlayPause()
            // Command delivery goes startService -> main looper -> seam -> HTTP stub; on a
            // loaded CI emulator 1500 ms is marginal (run 45427938862 lost the second tap's
            // delivery to the clock while 3 same-tree runs passed it). 5 s keeps the exact
            // same assertion: a command that never arrives still fails, so this also
            // discriminates timing from a real stale-poll invalidation defect.
            val commandBy = System.currentTimeMillis() + 5000
            while (stub.commands.isEmpty() && System.currentTimeMillis() < commandBy) Thread.sleep(20)
            assertEquals(1, stub.commands.size)
            assertTrue("tap #1 fully completed", tap1Completed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            MediaControlsService.playbackCompleted = null
            // Tap #1's completion fires refreshNow(); that recovery poll would commit
            // after the stale completion and MASK a broken epoch guard by restoring
            // connectivity before tap #2. Hold it at its pre-commit seam so tap #2
            // reads the connectivity state exactly as the stale completion left it:
            // if the stale failure marked disconnected, tap #2 drops here, red.
            val recoveryAtCommit = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.beforePollCommit = {
                recoveryAtCommit.countDown()
                assertTrue(allowRecoveryCommit.await(8, java.util.concurrent.TimeUnit.SECONDS))
            }
            MediaControlsService.beforePollFailure = null
            stub.failStatus = false
            release.countDown()
            assertTrue(done.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("recovery poll reached its pre-commit hold", recoveryAtCommit.await(5, java.util.concurrent.TimeUnit.SECONDS))
            tapPlayPause()
            val bothBy = System.currentTimeMillis() + 5000
            while (stub.commands.size < 2 && System.currentTimeMillis() < bothBy) Thread.sleep(20)
            assertEquals("stale failure disabled newer connected tap", 2, stub.commands.size)
            // Invariant proven; require the held recovery poll to commit so the
            // service ends connected again (post-scenario health, not a mask).
            val recovered = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.pollCommitted = { recovered.countDown() }
            allowRecoveryCommit.countDown()
            assertTrue("recovery poll committed after the scenario", recovered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            MediaControlsService.pollCommitted = null
            MediaControlsService.beforePollCommit = null
        } finally {
            MediaControlsService.beforePollFailure = null
            MediaControlsService.afterPollAttempt = null
            MediaControlsService.pollCommitted = null
            MediaControlsService.beforePollCommit = null
            MediaControlsService.playbackCompleted = null
            MediaControlsService.disablePeriodicPoll = false
            allowRecoveryCommit.countDown()
            release.countDown(); stub.stop()
        }
    }

    @Test fun reversedDeliveryDoubleTapPreservesParity() {
        val stub = HapticTickTest.StatusStub(); stub.state = "paused"; stub.start()
        val firstHeld = java.util.concurrent.CountDownLatch(1)
        val releaseFirst = java.util.concurrent.CountDownLatch(1)
        val deliveries = java.util.concurrent.atomic.AtomicInteger()
        try {
            HapticTickTest.seedPrefsPaired(ctx, haptics = false, port = stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            val readyBy = System.currentTimeMillis() + 8000
            while (posts.none { !it.playing } && System.currentTimeMillis() < readyBy) Thread.sleep(30)
            assertTrue(posts.any { !it.playing })
            MediaControlsService.beforePlaybackDelivery = {
                if (deliveries.incrementAndGet() == 1) {
                    firstHeld.countDown()
                    assertTrue(releaseFirst.await(8, java.util.concurrent.TimeUnit.SECONDS))
                }
            }
            posts.clear()
            tapPlayPause()
            assertTrue(firstHeld.await(2, java.util.concurrent.TimeUnit.SECONDS))
            tapPlayPause()
            val secondBy = System.currentTimeMillis() + 3000
            while (stub.commands.isEmpty() && System.currentTimeMillis() < secondBy) Thread.sleep(20)
            assertEquals("second command must pass held first", 1, stub.commands.size)
            assertEquals("playing", stub.state)
            val skipped = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.pendingPollSkipped = { skipped.countDown() }
            assertTrue("no poll attempted while first delivery held", skipped.await(5, java.util.concurrent.TimeUnit.SECONDS))
            MediaControlsService.pendingPollSkipped = null
            assertTrue("pending first delivery lost double-tap target", posts.isNotEmpty() && !posts.last().playing)
            MediaControlsService.beforePlaybackDelivery = null
            releaseFirst.countDown()
            val bothBy = System.currentTimeMillis() + 3000
            while (stub.commands.size < 2 && System.currentTimeMillis() < bothBy) Thread.sleep(20)
            assertEquals(2, stub.commands.size)
            assertEquals("paused", stub.state)
            Thread.sleep(1000)
            assertTrue(!posts.last().playing)
        } finally {
            MediaControlsService.beforePlaybackDelivery = null
            releaseFirst.countDown()
            stub.stop()
        }
    }

    @Test fun throwingOptimisticPostReleasesPendingAndPollingResumes() {
        checkPreStartCleanup(throwPost = true)
    }

    @Test fun cancelledBeforeCoroutineEntryReleasesPendingAndPollingResumes() {
        checkPreStartCleanup(throwPost = false)
    }

    private fun checkPreStartCleanup(throwPost: Boolean) {
        val stub = HapticTickTest.StatusStub(); stub.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            val readyBy = System.currentTimeMillis() + 8000
            while (posts.none { !it.playing } && System.currentTimeMillis() < readyBy) Thread.sleep(30)
            assertTrue(posts.any { !it.playing })
            MediaControlsService.throwPlaybackPost = throwPost
            MediaControlsService.cancelBeforePlaybackStart = !throwPost
            val postedFailure = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.playbackPostFailure = { postedFailure.countDown() }
            val targetDone = java.util.concurrent.CountDownLatch(1)
            val counts = java.util.concurrent.CopyOnWriteArrayList<Int>()
            MediaControlsService.playbackCompleted = { counts += it; targetDone.countDown() }
            tapPlayPause()
            if (throwPost) assertTrue(postedFailure.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("target action completion missing", targetDone.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("pending accounting not zero/nonnegative: $counts", counts.isNotEmpty() && counts.all { it == 0 })
            val committed = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.pollCommitted = { committed.countDown() }
            MediaControlsService.requestTestPoll?.invoke()
            assertTrue("fresh post-completion poll did not commit", committed.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("cancelled/failed prelaunch sent command", stub.commands.isEmpty())
            MediaControlsService.throwPlaybackPost = false
            MediaControlsService.cancelBeforePlaybackStart = false
            tapPlayPause()
            val commandBy = System.currentTimeMillis() + 2000
            while (stub.commands.isEmpty() && System.currentTimeMillis() < commandBy) Thread.sleep(30)
            assertEquals("subsequent connected Play must still work", 1, stub.commands.size)
        } finally {
            MediaControlsService.throwPlaybackPost = false
            MediaControlsService.cancelBeforePlaybackStart = false
            MediaControlsService.playbackPostFailure = null
            MediaControlsService.playbackCompleted = null
            MediaControlsService.pollCommitted = null
            stub.stop()
        }
    }

    @Test fun heldStatusReturnAfterDestructionCannotPost() {
        val stub = HapticTickTest.StatusStub(); stub.start()
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val returned = java.util.concurrent.CountDownLatch(1)
        try {
            MediaControlsService.disablePeriodicPoll = true
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            val startedBy = System.currentTimeMillis() + 3000
            while (!MediaControlsService.testServiceAlive && System.currentTimeMillis() < startedBy) Thread.sleep(20)
            // Pre-finally evidence at the failure point (I2: post-teardown dumps
            // cannot prove the precondition state).
            if (!MediaControlsService.testServiceAlive)
                PreconditionDiag.capture("flip-service-alive", "service alive", startedBy - 3000,
                    "observerSet=${MediaControlsService.requestObservedPoll != null} testPollSet=${MediaControlsService.requestTestPoll != null} heldSet=${MediaControlsService.observeHeldPoll != null}")
            assertTrue(MediaControlsService.testServiceAlive)
            val connected = java.util.concurrent.CountDownLatch(1)
            MediaControlsService.requestObservedPoll?.invoke { connected.countDown() }
            val t0c = System.currentTimeMillis()
            val connectedOk = connected.await(2, java.util.concurrent.TimeUnit.SECONDS)
            if (!connectedOk)
                PreconditionDiag.capture("flip-observed-poll", "observed poll", t0c,
                    "alive=${MediaControlsService.testServiceAlive} observerSet=${MediaControlsService.requestObservedPoll != null} testPollSet=${MediaControlsService.requestTestPoll != null} heldSet=${MediaControlsService.observeHeldPoll != null}")
            assertTrue(connectedOk)
            assertTrue(posts.any { !it.playing })
            stub.beforeStatusResponse = {
                held.countDown()
                assertTrue(release.await(8, java.util.concurrent.TimeUnit.SECONDS))
            }
            MediaControlsService.requestObservedPoll?.invoke { returned.countDown() }
            assertTrue(held.await(2, java.util.concurrent.TimeUnit.SECONDS))
            awaitServiceDestroyed(ctx)
            posts.clear()
            assertEquals("target returned before held response release", 1L, returned.count)
            release.countDown()
            assertTrue("held status never returned", returned.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("destroyed service posted status", posts.isEmpty())
        } finally {
            MediaControlsService.beforePollCommit = null
            MediaControlsService.afterPollAttempt = null
            MediaControlsService.disablePeriodicPoll = false
            release.countDown(); stub.stop()
        }
    }

    @Test fun heldPlaybackFailureAfterDestructionCannotRevert() {
        val stub = HapticTickTest.StatusStub(); stub.failCommands = 1; stub.start()
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val completed = java.util.concurrent.CountDownLatch(1)
        try {
            HapticTickTest.seedPrefsPaired(ctx, false, stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            val readyBy = System.currentTimeMillis() + 8000
            while (posts.none { !it.playing } && System.currentTimeMillis() < readyBy) Thread.sleep(30)
            assertTrue(posts.any { !it.playing })
            stub.beforeCommandResponse = {
                held.countDown()
                assertTrue(release.await(8, java.util.concurrent.TimeUnit.SECONDS))
            }
            MediaControlsService.playbackCompleted = { assertEquals("held target pending count", 0, it); completed.countDown() }
            tapPlayPause()
            assertTrue(held.await(2, java.util.concurrent.TimeUnit.SECONDS))
            awaitServiceDestroyed(ctx)
            posts.clear()
            assertEquals("playback completed before held response release", 1L, completed.count)
            release.countDown()
            assertTrue(completed.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("destroyed service reverted glyph", posts.isEmpty())
        } finally {
            MediaControlsService.beforePlaybackDelivery = null
            MediaControlsService.playbackCompleted = null
            release.countDown(); stub.stop()
        }
    }

    @Test fun lateFailureDoesNotStompNewerPress() {
        val stub = HapticTickTest.StatusStub(); stub.state = "paused"
        stub.commandDelayMs = 1500; stub.failCommands = 1 // press 1's command fails LATE
        stub.start()
        try {
            HapticTickTest.seedPrefsPaired(ctx, haptics = false, port = stub.port)
            ctx.startService(Intent(ctx, MediaControlsService::class.java))
            Thread.sleep(3000)
            posts.clear()
            tapPlayPause()
            Thread.sleep(400) // press 2 supersedes while press 1's command is still in flight
            tapPlayPause()
            Thread.sleep(5000) // press 1 fails at ~1.5 s; press 2 succeeds ~1.9 s; polls reconcile
            assertEquals("PC must see both commands", 2, stub.commands.count { it.contains("pl_pause") })
            assertTrue("flip posts for both presses", posts.count { it.playing } >= 1)
            // The late failure must not post a stale revert: exactly ONE pause-state
            // post (press 2's flip). An unguarded revert would add a second one.
            assertEquals("late failure stomped the newer press: $posts", 1, posts.count { !it.playing })
            // press 1 was never applied, press 2 toggled: PC ends PLAYING, and the
            // reconciliation poll must bring the glyph to that confirmed state.
            assertEquals("playing", stub.state)
            assertTrue("poll must reconcile glyph to the PC's real state: $posts", posts.last().playing)
        } finally { stub.stop() }
    }

    companion object {
        private const val ACTION_PLAY_PAUSE = "com.bingemote.action.PLAY_PAUSE"
    }
}
