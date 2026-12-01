package com.bingemote.stream

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.bingemote.PinPolicy
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.security.auth.x500.X500Principal

/**
 * The phone's own TLS identity for the movie stream server. One EC P-256 key lives in the Android Keystore
 * (it never leaves the device); the Keystore also issues the self-signed certificate TLS needs. The PC does not
 * check the certificate chain or name: it pins the SHA-256 of this key's public half, which the phone sends over
 * the already pinned helper channel when it asks the PC to play (see [com.bingemote.HelperClient.playStream]).
 * Nothing here ever falls back to plain HTTP: if the key cannot be made, the stream server does not start.
 */
object StreamTls {
    private const val ALIAS = "bingemote-stream-tls"
    private const val PROVIDER = "AndroidKeyStore"

    /** The key's identity material: key managers for the server and the SubjectPublicKeyInfo bytes of the public key. */
    class Material(val keyManagers: Array<KeyManager>, val spki: ByteArray)

    /** Tests on a plain JVM can supply their own material; production leaves this null. */
    @Volatile internal var override: Material? = null

    @Volatile private var cached: Material? = null

    fun material(): Material {
        override?.let { return it }
        cached?.let { return it }
        return synchronized(this) { cached ?: load().also { cached = it } }
    }

    private fun load(): Material {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        if (!ks.containsAlias(ALIAS) || ks.getCertificate(ALIAS) == null) generate()
        val cert = ks.getCertificate(ALIAS) ?: throw IllegalStateException("stream key missing")
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, null)
        return Material(kmf.keyManagers, cert.publicKey.encoded)
    }

    private fun generate() {
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        kpg.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
                .setCertificateSubject(X500Principal("CN=bingemote-phone"))
                .build()
        )
        kpg.generateKeyPair()
    }

    /** Hex SHA-256 of the key's SubjectPublicKeyInfo: exactly what the PC pins (same hash the phone pins for the PC). */
    fun pinHex(): String = PinPolicy.hashSpki(material().spki).joinToString("") { "%02x".format(it) }

    /** Server sockets that speak TLS with this key and nothing else (no client certificates). */
    fun serverSocketFactory(): SSLServerSocketFactory {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(material().keyManagers, null, null)
        return ctx.serverSocketFactory
    }
}
