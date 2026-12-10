package com.bingemote.stream

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.bingemote.MediaControls
import com.bingemote.MediaControlsService
import com.bingemote.Store
import java.io.File
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The serving card drops itself when the shade bar comes up, whenever that happens - not only
 * when the stream starts under the bar (the race the 1.25.4 one-shot check could lose). The
 * stream keeps foreground protection and keeps serving throughout: bar up late, bar off again
 * mid-stream (the minimal card returns), and a sustained authorized media fetch across the bar
 * stopping while the screen is locked.
 */
class StreamServiceCardDropTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val nm: NotificationManager get() = context.getSystemService(NotificationManager::class.java)!!

    @Before fun notificationPermission() {
        // POST_NOTIFICATIONS exists from API 33; below that the grant is not needed (and errors).
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            UiDevice.getInstance(instrumentation).executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
        }
    }

    private fun waitUntil(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(200) }
        return cond()
    }

    private fun cardActive(id: Int) = nm.activeNotifications.any { it.id == id }

    /** The stream server is https with the phone's own key; connect the way the PC does: trust only that key. */
    private fun pinned(url: String): javax.net.ssl.HttpsURLConnection {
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
        c.connectTimeout = 4000; c.readTimeout = 8000
        return c
    }

    private fun status(url: String): Int {
        val c = pinned(url)
        return try { c.responseCode } finally { c.disconnect() }
    }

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
        val mediaFile = File(context.cacheDir, "card-drop-sustained.bin")
        var fetcher: Thread? = null
        val stopFetch = java.util.concurrent.atomic.AtomicBoolean(false)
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

            // Sustained authorized media fetch, started while the bar is still up: real bytes
            // through the token URL, in player-style range requests.
            mediaFile.writeBytes(ByteArray(4 * 1024 * 1024) { (it % 251).toByte() })
            val movieUrl = bound.server.addMovie(Uri.fromFile(mediaFile), "card-drop-sustained.bin")
            val fetched = java.util.concurrent.atomic.AtomicLong(0)
            val fetchError = java.util.concurrent.atomic.AtomicReference<String?>(null)
            fetcher = kotlin.concurrent.thread {
                try {
                    var offset = 0L
                    val total = mediaFile.length()
                    while (!stopFetch.get() && fetchError.get() == null) {
                        val end = minOf(offset + 256 * 1024 - 1, total - 1)
                        val c = pinned(movieUrl)
                        c.setRequestProperty("Range", "bytes=$offset-$end")
                        val code = c.responseCode
                        if (code !in 200..299) { fetchError.set("HTTP $code at $offset"); c.disconnect(); break }
                        val n = c.inputStream.use { it.readBytes().size }
                        c.disconnect()
                        if (n <= 0) { fetchError.set("empty range at $offset"); break }
                        fetched.addAndGet(n.toLong())
                        offset += n
                        if (offset >= total) offset = 0 // loop the movie, like a player rebuffering
                    }
                } catch (e: Exception) { if (!stopFetch.get()) fetchError.set(e.message ?: e.javaClass.simpleName) }
            }
            assertTrue("sustained fetch did not start", waitUntil(8000) { fetched.get() > 0 && fetchError.get() == null })

            // Locked: the bar stops mid-stream. The minimal card returns (the stream keeps its
            // foreground protection) and the fetch never breaks.
            val device = UiDevice.getInstance(instrumentation)
            device.executeShellCommand("input keyevent KEYCODE_SLEEP")
            store.lockScreenControls = false
            MediaControls.sync(context, store)
            assertTrue("bar did not stop", waitUntil(15000) { !MediaControlsService.foregroundUp })
            assertTrue("minimal card did not return when the bar stopped while locked", waitUntil(15000) { cardActive(StreamService.NOTIF_ID) })
            val atLock = fetched.get()
            Thread.sleep(30_000) // sustained locked stretch, fetch running throughout
            device.executeShellCommand("input keyevent KEYCODE_WAKEUP")
            stopFetch.set(true)
            fetcher!!.join(15000)
            assertNull("sustained fetch broke while locked: ${fetchError.get()}", fetchError.get())
            val done = fetched.get()
            assertTrue("fetch stalled while locked ($atLock -> $done bytes)", done >= atLock + 1024 * 1024)
            assertTrue("stream stopped while locked", StreamService.serving)
            assertTrue("card lost while locked", cardActive(StreamService.NOTIF_ID))
            val root = bound.server.baseUrl.substringBefore("/s/")
            assertEquals("server not answering after the locked stretch", 403, status("$root/x"))
        } finally {
            stopFetch.set(true)
            fetcher?.join(15000)
            mediaFile.delete()
            StreamCoordinator.release(context, bound)
            context.startService(Intent(context, StreamService::class.java).setAction(StreamService.ACTION_STOP))
            store.demoControls = wasDemo
            store.lockScreenControls = wasControls
            MediaControls.sync(context, store)
        }
    }
}
