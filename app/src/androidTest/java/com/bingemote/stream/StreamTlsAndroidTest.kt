package com.bingemote.stream

import com.bingemote.PinPolicy
import java.net.InetAddress
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import org.junit.Assert.*
import org.junit.Test

/** The phone's stream identity on a real Android Keystore (emulator): the key exists, the pin is stable, a TLS
 *  client that pins it connects, and a client that pins a different key is refused before any byte is sent. */
class StreamTlsAndroidTest {
    private fun client(pinHex: String): SSLSocket {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out java.security.cert.X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out java.security.cert.X509Certificate>?, a: String?) {
                val got = PinPolicy.hashSpki(c!![0].publicKey.encoded).joinToString("") { "%02x".format(it) }
                if (got != pinHex) throw java.security.cert.CertificateException("pin mismatch")
            }
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS"); ctx.init(null, arrayOf(tm), null)
        return ctx.socketFactory.createSocket() as SSLSocket
    }

    @Test fun pinIsStableAndHex64() {
        val a = StreamTls.pinHex(); val b = StreamTls.pinHex()
        assertEquals(a, b)
        assertTrue(a.matches(Regex("[0-9a-f]{64}")))
    }

    @Test fun pinnedClientConnectsAndWrongPinIsRefused() {
        val server = StreamTls.serverSocketFactory().createServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            repeat(2) {
                try {
                    val s = server.accept() as SSLSocket
                    try { s.startHandshake(); s.getOutputStream().write("ok".toByteArray()); s.getOutputStream().flush() } catch (_: Exception) {}
                    s.close()
                } catch (_: Exception) {}
            }
        }
        t.start()
        try {
            val addr = java.net.InetSocketAddress("127.0.0.1", server.localPort)
            client(StreamTls.pinHex()).use { s ->
                s.soTimeout = 5000; s.connect(addr, 5000); s.startHandshake()
                assertEquals('o'.code, s.getInputStream().read())
            }
            val bad = client("00".repeat(32))
            try { bad.connect(addr, 5000); bad.startHandshake(); fail("a wrong pin must fail the handshake") }
            catch (e: javax.net.ssl.SSLException) { /* expected */ } finally { bad.close() }
        } finally { server.close(); t.join(3000) }
    }
}
