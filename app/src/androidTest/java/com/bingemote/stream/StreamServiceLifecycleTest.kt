package com.bingemote.stream

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** The phone stream service on a real emulator: cold start binds to a ready server, a wrong token is refused,
 *  the notification Stop action ends the service, and a service with no stream stays alive until stopped. */
class StreamServiceLifecycleTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun serviceRunning(): Boolean {
        @Suppress("DEPRECATION")
        return (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
            .getRunningServices(100).any { it.service.className == StreamService::class.java.name }
    }

    private fun waitUntil(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(200) }
        return cond()
    }

    private fun status(url: String): Int {
        // The stream server is https with the phone's own key; connect the way the PC does: trust only that key.
        val c = URL(url).openConnection() as javax.net.ssl.HttpsURLConnection
        val want = StreamTls.pinHex()
        val tm = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {
                val got = com.bingemote.PinPolicy.hashSpki(chain!![0].publicKey.encoded).joinToString("") { "%02x".format(it) }
                if (got != want) throw java.security.cert.CertificateException("not the phone's stream key")
            }
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }
        val ctx = javax.net.ssl.SSLContext.getInstance("TLS"); ctx.init(null, arrayOf<javax.net.ssl.TrustManager>(tm), null)
        c.sslSocketFactory = ctx.socketFactory
        c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        c.connectTimeout = 4000; c.readTimeout = 4000
        return try { c.responseCode } finally { c.disconnect() }
    }

    private fun currentStopAction(): android.app.PendingIntent {
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
        var action: android.app.PendingIntent? = null
        assertTrue("stream Stop notification did not appear", waitUntil(8000) {
            action = nm.activeNotifications.firstOrNull { it.id == StreamService.NOTIF_ID }
                ?.notification?.actions?.firstOrNull { it.title.toString() == "Stop" }?.actionIntent
            action != null
        })
        return checkNotNull(action)
    }

    @Test fun coldStartServesRefusesWrongTokenAndStopActionEndsIt() {
        androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            .executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        context.stopService(Intent(context, StreamService::class.java))
        assertTrue("service still running before the test", waitUntil(8000) { !serviceRunning() })
        val bound = runBlocking { StreamCoordinator.bind(context) }
        try {
            assertTrue("service not running after cold bind", serviceRunning())
            val base = bound.server.baseUrl // https://<wifi-ip>:<port>/s/<token>
            val root = base.substringBefore("/s/")
            assertEquals("wrong token must be refused", 403, status("$root/s/0000000000000000000000000000000000/1"))
            assertEquals("no token must be refused", 403, status("$root/x"))
            assertEquals("right token, unknown id", 404, status("$base/99"))
        } finally { StreamCoordinator.release(context, bound) }
        val oldStop = currentStopAction()
        oldStop.send()
        assertTrue("service still running after Stop", waitUntil(10000) { !serviceRunning() })
        val replacement = runBlocking { StreamCoordinator.bind(context) }
        val replacementStop = try { currentStopAction() } finally { StreamCoordinator.release(context, replacement) }
        // A BIND_AUTO_CREATE client must not mask an erroneously delivered stopSelf.
        assertTrue("replacement should continue without a binding", serviceRunning() && StreamService.serving)
        assertNotEquals("replacement reused an old Stop action", oldStop, replacementStop)
        oldStop.send()
        Thread.sleep(600)
        assertTrue("retired Stop ended an unbound replacement stream", serviceRunning() && StreamService.serving)
        replacementStop.send()
        assertTrue("current Stop failed after replacement", waitUntil(10000) { !serviceRunning() })
        val promotions = StreamService.testEvents.count { it == "card-asserted" }
        oldStop.send()
        Thread.sleep(600)
        assertFalse("retired Stop started a service with no live instance", serviceRunning())
        assertEquals("retired Stop promoted a transient instance", promotions, StreamService.testEvents.count { it == "card-asserted" })
    }
}

/** No Wi-Fi: the stream service must refuse to serve (it binds Wi-Fi only) and stop itself; the phone then
 *  gets "server not ready" instead of a half-started server. Wi-Fi is switched back on afterwards. */
class StreamServiceNoWifiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

    private fun sh(c: String) = androidx.test.uiautomator.UiDevice.getInstance(instrumentation).executeShellCommand(c)

    @Test fun withWifiOffTheServiceStopsAndBindFailsCleanly() {
        context.stopService(Intent(context, StreamService::class.java))
        sh("svc wifi disable")
        try {
            Thread.sleep(4000)
            val failure = try { runBlocking { StreamCoordinator.bind(context) }; null } catch (e: Exception) { e }
            assertNotNull("bind must fail with no Wi-Fi", failure)
            assertTrue("unexpected failure: ${failure?.message}",
                failure!!.message.orEmpty().contains("server not ready") || failure.message.orEmpty().contains("bind failed"))
            @Suppress("DEPRECATION")
            val running = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getRunningServices(100).any { it.service.className == StreamService::class.java.name }
            val end = System.currentTimeMillis() + 10000
            var still = running
            while (still && System.currentTimeMillis() < end) {
                Thread.sleep(250)
                still = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                    .getRunningServices(100).any { it.service.className == StreamService::class.java.name }
            }
            assertFalse("service kept running with no Wi-Fi", still)
        } finally { sh("svc wifi enable"); Thread.sleep(5000) }
    }
}
