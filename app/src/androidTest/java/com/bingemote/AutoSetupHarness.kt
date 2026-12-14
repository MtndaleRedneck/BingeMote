package com.bingemote

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

internal object AutoSetupHarness {
    /** Minimal threaded HTTP fake: the handler maps (method, path, authorization, body) to (code, body). */
    internal class FakeServer(
        private val handler: (String, String, String?, String) -> Pair<Int, String>,
        tls: SSLContext? = null,
        /** When set, a request without exactly the app-specific helper token header gets 401 before the
         *  handler runs: the fake helper proves the token check, not just the TLS key. */
        private val requiredToken: String? = null,
    ) {
        private val socket: ServerSocket = tls?.serverSocketFactory?.createServerSocket(0) ?: ServerSocket(0)
        val port: Int = socket.localPort
        @Volatile private var stopped = false
        private val thread = Thread {
            while (!stopped) {
                val s = try { socket.accept() } catch (e: Exception) { break }
                Thread {
                    try {
                        s.soTimeout = 5000
                        val r = BufferedReader(InputStreamReader(s.getInputStream()))
                        val parts = (r.readLine() ?: "").split(" ")
                        var auth: String? = null
                        var token: String? = null
                        var length = 0
                        while (true) {
                            val line = r.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Authorization:", ignoreCase = true)) auth = line.substringAfter(':').trim()
                            if (line.startsWith("${FixtureTeardown.pcHelperTokenHeader}:", ignoreCase = true)) token = line.substringAfter(':').trim()
                            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
                        }
                        val chars = CharArray(length)
                        if (length > 0) r.read(chars)
                        val (code, body) = if (requiredToken != null && token != requiredToken) 401 to "{\"error\":\"bad token\"}"
                        else handler(parts.getOrElse(0) { "" }, parts.getOrElse(1) { "" }, auth, String(chars))
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        s.getOutputStream().apply {
                            write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes)
                            flush()
                        }
                        s.close()
                    } catch (e: Exception) {
                        try { s.close() } catch (_: Exception) {}
                    }
                }.start()
            }
        }

        fun start(): FakeServer { thread.start(); return this }
        fun stop() { stopped = true; try { socket.close() } catch (_: Exception) {} }
    }

    /** The fake helper's TLS identity: a checked-in throwaway test key pair (assets
     *  fakehelper-test.crt/.key), NOT a real credential. The secure transport pins this
     *  exact key, so instrumentation drives the real pinned-HTTPS path. PEM assets +
     *  pure JCA loading: no PKCS12/keystore-format risk on-device. */
    internal object HelperTls {
        private const val ALIAS_PASSWORD = "test-only"
        private fun loadCertAndKey(): Pair<X509Certificate, PrivateKey> {
            val assets = InstrumentationRegistry.getInstrumentation().context.assets
            val cert = assets.open("fakehelper-test.crt").use {
                CertificateFactory.getInstance("X.509").generateCertificate(it)
            } as X509Certificate
            val keyDer = assets.open("fakehelper-test.key").use { stream ->
                val pem = stream.readBytes().toString(Charsets.US_ASCII)
                android.util.Base64.decode(
                    pem.replace("-----BEGIN PRIVATE KEY-----", "")
                        .replace("-----END PRIVATE KEY-----", "")
                        .replace("\\s".toRegex(), ""),
                    android.util.Base64.DEFAULT,
                )
            }
            val key = java.security.KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyDer))
            return cert to key
        }
        val context: SSLContext by lazy {
            val (cert, key) = loadCertAndKey()
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null)
                setKeyEntry("fakehelper", key, ALIAS_PASSWORD.toCharArray(), arrayOf(cert))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                .apply { init(ks, ALIAS_PASSWORD.toCharArray()) }
            SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        }
        /** The SPKI pin of the fake helper's key - the credential record binds to exactly this. */
        val pinHex: String by lazy { PairedCredential.toHex(PinPolicy.hashSpki(loadCertAndKey().first.publicKey.encoded)) }
    }

    /** 64 lowercase hex, the helper-issued token shape PairedCredential requires. */
    internal val helperToken = "ab".repeat(32)

    /** Pair the test store with the fake helper through the REAL secure save path: a genuine
     *  PairedCredential record bound to the fake server's key pin. A fresh pcId per call keeps
     *  the process-wide key-change state out of the tests. Fails loudly (never silently
     *  unpaired) when the Keystore-backed store cannot persist on this device. */
    internal fun pairWithHelper(store: Store, helperPort: Int, vlcPassword: String?): PairedCredential {
        val c = PairedCredential.of(PairedCredential.newPcId(), HelperTls.pinHex, "127.0.0.1", helperPort, helperToken)!!
        val outcome = SecurePairSave.save(
            store.securePairStore, c.host, c.port, "FakePC", vlcPassword,
            SecureHttp.BoundPin(HelperTls.pinHex, helperToken), c.pcId,
        )
        assertEquals("the fixture must pair through the real secure save path", SecurePairSave.Outcome.SAVED, outcome)
        return c
    }

    internal fun freshStore(): Store {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("secrets", Context.MODE_PRIVATE).edit().clear().commit()
        return Store(ctx)
    }

    /** VLC's status endpoint behind a fixed password; 401 for anything else. */
    internal fun vlcServer(password: String, hits: AtomicInteger? = null): FakeServer =
        FakeServer({ _, path, auth, _ ->
            hits?.incrementAndGet()
            val expected = android.util.Base64.encodeToString(":$password".toByteArray(), android.util.Base64.NO_WRAP)
            if (path.startsWith("/requests/status.json") && auth == "Basic $expected") 200 to "{}"
            else 401 to "{}"
        }).start()

    internal fun helperServer(configured: Boolean, pending: Boolean, adoptPassword: String? = null, adoptCalls: AtomicInteger? = null, relayTarget: Int? = null, relayPassword: String? = null, vlcAuth: String? = null, adoptError: Int = 410): FakeServer =
        FakeServer({ _, path, _, body ->
            when {
                path == "/vlc/setup-status" -> 200 to ("{\"configured\":$configured,\"pending\":$pending" + (if (vlcAuth != null) ",\"vlcAuth\":\"$vlcAuth\"" else "") + "}")
                // The real helper relays the phone's VLC requests to loopback VLC with the PC's current password.
                path == "/vlc/relay" && relayTarget != null -> VlcRelayForward.forward(relayTarget, relayPassword, body)
                path == "/vlc/adopt" && adoptPassword != null && !body.contains("\"ack\":true") -> {
                    adoptCalls?.incrementAndGet()
                    200 to """{"password":"$adoptPassword"}"""
                }
                path == "/vlc/adopt" && adoptPassword != null -> 200 to """{"ok":true}"""
                path == "/vlc/adopt" -> adoptError to """{"error":"adopt refused"}"""
                else -> 404 to "{}"
            }
        }, HelperTls.context).start()

    /** FakeServer has no Closeable; small scope helper so refusal-case servers always stop. */
    internal fun <T : FakeServer, R> T.use(block: (T) -> R): R {
        try { return block(this) } finally { stop() }
    }
}
