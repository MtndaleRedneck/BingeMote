package com.bingemote.stream

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.net.URL
import com.bingemote.MediaControls
import com.bingemote.MediaControlsService
import com.bingemote.Store
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The serving card drops itself when the shade bar comes up, whenever that happens - not only
 * when the stream starts under the bar (the race the 1.25.4 one-shot check could lose). The
 * stream keeps serving throughout: bar up late, bar off again mid-stream, and the screen off.
 */
class StreamServiceCardDropTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val nm: NotificationManager get() = context.getSystemService(NotificationManager::class.java)!!

    @Before fun notificationPermission() {
        UiDevice.getInstance(instrumentation).executeShellCommand("pm grant com.bingemote android.permission.POST_NOTIFICATIONS")
    }

    private fun waitUntil(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(200) }
        return cond()
    }

    private fun cardActive(id: Int) = nm.activeNotifications.any { it.id == id }

    @Test fun cardDropsWhenControlsComeUpAndStreamKeepsServing() {
        val store = Store(context)
        val wasControls = store.lockScreenControls
        val wasDemo = store.demoControls
        // Clean slate: no stream, no bar.
        context.startService(Intent(context, StreamService::class.java).setAction(StreamService.ACTION_STOP))
        store.lockScreenControls = false
        MediaControls.sync(context, store)
        assertTrue("stream still running before the test", waitUntil(8000) { !StreamService.serving })
        assertTrue("bar still up before the test", waitUntil(8000) { !MediaControlsService.foregroundUp })

        val bound = runBlocking { StreamCoordinator.bind(context) }
        try {
            // With no bar up, the smallest card Android allows must be there (the stream is foreground).
            assertTrue("serving card not posted without the bar", waitUntil(8000) { cardActive(StreamService.NOTIF_ID) })

            // The bar comes up LATE (demo controls need no paired PC). The serving card must drop
            // and the stream must keep serving.
            store.demoControls = true
            store.lockScreenControls = true
            MediaControls.sync(context, store)
            assertTrue("bar did not come up", waitUntil(15000) { MediaControlsService.foregroundUp })
            assertTrue("serving card still up after the bar arrived", waitUntil(15000) { !cardActive(StreamService.NOTIF_ID) })
            assertTrue("stream stopped when the bar arrived", StreamService.serving)

            // The bar turned off again mid-stream: the minimal card comes back (foreground
            // protection) and the stream keeps serving.
            store.lockScreenControls = false
            MediaControls.sync(context, store)
            assertTrue("bar did not stop", waitUntil(15000) { !MediaControlsService.foregroundUp })
            assertTrue("minimal card did not return when the bar stopped", waitUntil(15000) { cardActive(StreamService.NOTIF_ID) })
            assertTrue("stream stopped when the bar went away", StreamService.serving)

            // Sustained locked/background stretch: 45 s with the screen off, then a real fetch.
            val device = UiDevice.getInstance(instrumentation)
            device.executeShellCommand("input keyevent KEYCODE_SLEEP")
            Thread.sleep(45_000)
            device.executeShellCommand("input keyevent KEYCODE_WAKEUP")
            assertTrue("stream stopped while the screen was off", StreamService.serving)
            assertTrue("card lost while the screen was off", cardActive(StreamService.NOTIF_ID))
            val base = bound.server.baseUrl
            val root = base.substringBefore("/s/")
            assertEquals("server not answering after the screen-off stretch", 403, status("$root/x"))
        } finally {
            StreamCoordinator.release(context, bound)
            context.startService(Intent(context, StreamService::class.java).setAction(StreamService.ACTION_STOP))
            store.demoControls = wasDemo
            store.lockScreenControls = wasControls
            MediaControls.sync(context, store)
        }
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
}
