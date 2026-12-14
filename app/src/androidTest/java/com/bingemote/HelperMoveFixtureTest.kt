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

import com.bingemote.AutoSetupHarness.FakeServer
import com.bingemote.AutoSetupHarness.HelperTls
import com.bingemote.AutoSetupHarness.freshStore
import com.bingemote.AutoSetupHarness.pairWithHelper
import com.bingemote.AutoSetupHarness.helperServer
import com.bingemote.AutoSetupHarness.vlcServer
import com.bingemote.AutoSetupHarness.helperToken
import com.bingemote.AutoSetupHarness.use

class HelperMoveFixtureTest {
    @org.junit.After fun cleanPairing() { FixtureTeardown.cleanup(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext) }
    @Test
    fun dhcpMoveProvesKeyWithoutTokenThenMovesStoredAddress() {
        // The PC's address changes (DHCP / new network): the old address is dead and the same
        // PC (same HelperTls key) answers at a new one. Goes through the PRODUCTION seam
        // (rediscoverOnce -> HelperMove): the discovered host must prove the STORED key with a
        // handshake that carries no token, the move changes only host/port, and the gate must
        // then flow requests to the new address. The loopback test servers are allowed through
        // the private-address filter explicitly (the emulator has no LAN address to use).
        val store = freshStore()
        val pings = { _: String, path: String, _: String?, _: String ->
            if (path == "/ping") 200 to "{}" else 404 to "{}"
        }
        val helperA = FakeServer(pings, HelperTls.context, requiredToken = helperToken).start()
        try {
            pairWithHelper(store, helperA.port, "pw-1")
            val before = store.pollSnapshot()
            assertEquals(helperA.port, before.helperPort)
            helperA.stop() // the old address dies
            val ping = { c: PairedCredential -> HelperClient.ping(c.host, c.port, c.token) }
            val anyAddress = { _: String -> true }
            // A plaintext listener at another address is not the PC: the seam must refuse it.
            FakeServer(pings, requiredToken = helperToken).start().use { plain ->
                assertEquals(null, rediscoverOnce(store, ping, { listOf(DiscoveredHelper("127.0.0.1", plain.port, "rogue")) }, anyAddress))
            }
            // The right key is the proof; a server that demands a different token still proves the key, and the stored token is never sent to it.
            val seen = java.util.concurrent.CopyOnWriteArrayList<String?>()
            val spy = { h: String, path: String, tok: String?, b: String -> seen.add(tok); pings(h, path, tok, b) }
            // The same PC at a new address: the key proves it, the stored address moves, identity stays.
            val helperB = FakeServer(spy, HelperTls.context, requiredToken = helperToken).start()
            try {
                val r = rediscoverOnce(store, ping, { listOf(DiscoveredHelper("127.0.0.1", helperB.port, "FakePC")) }, anyAddress)
                org.junit.Assert.assertTrue(r is RediscoveryResult.Moved)
                r as RediscoveryResult.Moved
                assertEquals(helperB.port, r.port)
                assertEquals(before.helperToken, r.token)
                // Discovery sent no application bytes carrying the token to the discovered host.
                assertTrue(seen.none { it == before.helperToken })
                val after = store.pollSnapshot()
                assertEquals(helperB.port, after.helperPort)
                assertEquals(before.pcId, after.pcId)
                assertEquals(before.helperToken, after.helperToken)
                assertTrue(HelperClient.ping("127.0.0.1", helperB.port, after.helperToken))
            } finally { helperB.stop() }
        } finally { runCatching { helperA.stop() } }
    }

}
