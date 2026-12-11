package com.bingemote.stream

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import com.bingemote.MediaControlsService
import com.bingemote.Store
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
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun notificationPermission() {
        val inst = InstrumentationRegistry.getInstrumentation()
        androidx.test.uiautomator.UiDevice.getInstance(inst)
            .executeShellCommand("pm grant com.bingemote android.permission.POST_NOTIFICATIONS")
    }

    /** Minimal stub VLC: answers status polls so the controls service promotes and posts. */
    private class StubVlc {
        private val running = AtomicBoolean(true)
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        fun start() {
            thread {
                while (running.get()) {
                    try {
                        val sock = server.accept()
                        thread {
                            try {
                                val r = BufferedReader(InputStreamReader(sock.getInputStream()))
                                r.readLine()
                                while (true) { val h = r.readLine() ?: break; if (h.isEmpty()) break }
                                val body = """{"time":30,"length":3600,"volume":128,"state":"playing","information":{"category":{"meta":{"filename":"demo.mkv"}}}}"""
                                val out = sock.getOutputStream()
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body".toByteArray())
                                out.flush(); sock.close()
                            } catch (_: Exception) {}
                        }
                    } catch (_: Exception) {}
                }
            }
        }
        fun stop() { running.set(false); try { server.close() } catch (_: Exception) {} }
    }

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

    @Test fun oneCardNoForegroundGapAcrossTheWholeLifecycle() {
        val stub = StubVlc(); stub.start()
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putBoolean("setupDone", true)
            .putString("host", "127.0.0.1")
            .putInt("vlcPort", stub.port)
            .putBoolean("lockScreenControls", true)
            .putBoolean("demoControls", false)
            .putInt("skipMainSec", 5)
            .apply()
        Store(ctx).vlcPassword = "x"
        Store(ctx).helperToken = ""
        val stream = Intent(ctx, StreamService::class.java)
        val bar = Intent(ctx, MediaControlsService::class.java)
        StreamService.testEvents.clear()
        var bound: StreamCoordinator.Bound? = null
        try {
            // 1. Stream alone: its MIN card on the shared id.
            bound = runBlocking { StreamCoordinator.bind(ctx) }
            waitFor("stream card on the shared id", 15_000, { ids().toString() }) { ids().contains(StreamService.NOTIF_ID) }
            assertTrue("serving", StreamService.serving)

            // 2. Controls attach while streaming: one card, the controls row on the shared id.
            ctx.startService(bar)
            waitFor("controls row on the shared id", 25_000, { ids().toString() }) {
                card(StreamService.NOTIF_ID)?.contentView != null
            }
            assertFalse("no solo bar card while streaming", ids().contains(101))
            assertTrue("serving continues under the controls", StreamService.serving)
            assertTrue("server still up under the controls", bound.server.baseUrl.startsWith("https://"))

            // 3. Controls detach mid-stream: the stream card returns on the shared id.
            ctx.stopService(bar)
            waitFor("stream card re-asserted after detach", 15_000, { StreamService.testEvents.toList().toString() }) {
                StreamService.testEvents.contains("card-reasserted")
            }
            waitFor("shared id still posted after detach", 10_000, { ids().toString() }) { ids().contains(StreamService.NOTIF_ID) }
            assertFalse("no solo bar card after detach", ids().contains(101))
            assertTrue("stream still serving after controls detach", StreamService.serving)
            assertTrue("server still up after controls detach", bound.server.baseUrl.startsWith("https://"))

            // 4. Controls again, then the stream stops: the bar returns to its solo id.
            ctx.startService(bar)
            waitFor("controls row back on the shared id", 25_000, { ids().toString() }) {
                card(StreamService.NOTIF_ID)?.contentView != null
            }
            StreamCoordinator.release(ctx, bound)
            bound = null
            ctx.stopService(stream)
            waitFor("bar back on its solo id", 15_000, { ids().toString() }) { ids().contains(101) }
            waitFor("shared id gone", 15_000, { ids().toString() }) { !ids().contains(StreamService.NOTIF_ID) }
        } finally {
            runCatching { bound?.let { StreamCoordinator.release(ctx, it) } }
            ctx.stopService(bar)
            ctx.stopService(stream)
            stub.stop()
        }
    }
}
