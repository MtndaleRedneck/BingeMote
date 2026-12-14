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
import com.bingemote.AutoSetupHarness.freshStore
import com.bingemote.AutoSetupHarness.pairWithHelper
import com.bingemote.AutoSetupHarness.helperServer
import com.bingemote.AutoSetupHarness.vlcServer
import com.bingemote.AutoSetupHarness.helperToken
import com.bingemote.AutoSetupHarness.use

/**
 * The step-3 automatic check driven for real: AutoSetupCheck runs the production
 * HelperClient / Vlc / VlcAuthRepair code over actual HTTP against fake PC and VLC
 * servers on localhost. No demo states, no assigned UI state - the same calls the
 * setup screen's LaunchedEffect makes. The helper side is REAL pinned HTTPS: the
 * fixture pairs through the production SecurePairSave path with a credential bound
 * to the fake server's key (a checked-in throwaway test identity, never a real
 * secret). No production bypass and no RequestGate weakening - the transport's
 * secure-only rule is exercised, not circumvented.
 */
class AutoSetupCheckTest {
    internal object HelperTls {
        val context get() = AutoSetupHarness.HelperTls.context
        val pinHex get() = AutoSetupHarness.HelperTls.pinHex
    }

    @org.junit.After fun cleanPairing() { FixtureTeardown.cleanup(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext) }

    @Test
    fun blankCopyWithVerifiedProbeIsIncomplete() {
        // I2 blocker: the verified probe (vlcAuth present) must not skip the phone-side copy
        // check. A blank stored copy with no adopt grant left is INCOMPLETE - never an OK
        // green on the PC's say-so alone.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false, vlcAuth = "ok")
        try {
            pairWithHelper(store, helper.port, null)
            assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

    @Test
    fun blankCopyWithVerifiedProbeHealsThenOk() {
        // The same blank copy heals through the adopt grant first; only then does the verified
        // probe's "ok" green the check.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false, adoptPassword = "pw-healed", vlcAuth = "ok")
        try {
            pairWithHelper(store, helper.port, null)
            assertEquals(AutoSetupCheck.Outcome.OK, AutoSetupCheck.run(store))
            assertEquals("pw-healed", store.vlcPassword)
        } finally { helper.stop() }
    }

    @Test
    fun pendingWithBlankCopyAndSpentGrantIsIncomplete() {
        // The deferred green must not skip the phone-side copy check either: blank copy +
        // no adopt grant -> INCOMPLETE, never OK_DEFERRED.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = true)
        try {
            pairWithHelper(store, helper.port, null)
            assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

    @Test
    fun pendingWithBlankCopyHealsThenDeferred() {
        // Blank copy heals first; only then does the pending write defer the green.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = true, adoptPassword = "pw-def")
        try {
            pairWithHelper(store, helper.port, null)
            assertEquals(AutoSetupCheck.Outcome.OK_DEFERRED, AutoSetupCheck.run(store))
            assertEquals("pw-def", store.vlcPassword)
        } finally { helper.stop() }
    }

    @Test
    fun configuredAndVlcAnswersIsOk() {
        val store = freshStore()
        val vlc = vlcServer("pw-1")
        val helper = helperServer(configured = true, pending = false, relayTarget = vlc.port, relayPassword = "pw-1")
        // Relay world on ZP: the instrumented run stubs Vlc.transport to hit VLC directly with the
        // stored password (StubVlcTransportListener); this test asserts relay semantics, so point the
        // transport at the production relay for its duration.
        val stubTransport = Vlc.transport
        Vlc.transport = { page, query, connectMs, readMs -> HelperClient.vlcRelay(page, query, connectMs, readMs) }
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.OK, AutoSetupCheck.run(store))
        } finally { Vlc.transport = stubTransport; helper.stop(); vlc.stop() }
    }

    @Test
    fun helper503IsSetupUnknownNeverDoneNeverRePair() {
        // E6: the helper's strict setup-status 503 means "could not verify right now" - a
        // distinct retry outcome, never a green Done and never a re-pair refusal.
        val store = freshStore()
        val helper = FakeServer({ _, path, _, _ ->
            if (path == "/vlc/setup-status") 503 to """{"ok":false}""" else 404 to "{}"
        }, HelperTls.context).start()
        val vlc = vlcServer("pw-1")
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.SETUP_UNKNOWN, AutoSetupCheck.run(store))
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun stalePhonePasswordWithSpentGrantIsIncomplete() {
        // E7: the PC's copy is the same superseded password the phone holds, VLC has the
        // current one (relay 401 -> 422 -> the one allowed heal), and the one-shot adopt grant
        // is already spent (410) - the heal can NEVER fix it. A spent grant is 5b "setup
        // didn't finish" (INCOMPLETE), never 5c's "try again in a moment" - a retry claim
        // would loop forever against a dead grant.
        val store = freshStore()
        val vlc = vlcServer("new-pw")
        val helper = helperServer(configured = true, pending = false, adoptPassword = null, relayTarget = vlc.port, relayPassword = "old-pw")
        // Relay world on ZP: the instrumented run stubs Vlc.transport to hit VLC directly with the
        // stored password (StubVlcTransportListener); this test asserts relay semantics, so point the
        // transport at the production relay for its duration.
        val stubTransport = Vlc.transport
        Vlc.transport = { page, query, connectMs, readMs -> HelperClient.vlcRelay(page, query, connectMs, readMs) }
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "old-pw")
            assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(store))
        } finally { Vlc.transport = stubTransport; helper.stop(); vlc.stop() }
    }

    @Test
    fun pendingAttestationIsDeferredWithoutPokingVlc() {
        val store = freshStore()
        val vlcHits = AtomicInteger(0)
        val helper = helperServer(configured = false, pending = true)
        val vlc = vlcServer("pw-1", vlcHits) // must never be contacted: old settings still live
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.OK_DEFERRED, AutoSetupCheck.run(store))
            assertEquals(0, vlcHits.get())
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun configuredButVlcClosedIsOkNotOpen() {
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false, vlcAuth = "closed")
        val deadPort = ServerSocket(0).use { it.localPort } // closed the moment the socket frees
        try {
            store.vlcPort = deadPort; pairWithHelper(store, helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.OK_NOT_OPEN, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

    @Test
    fun stalePhoneCopyIsHarmlessWhenPcRelays() {
        // Relay world: the probe runs with the PC's current password, never the phone's stored
        // copy - a stale copy on the phone breaks nothing and triggers no adoption fetch.
        // (The adopt-heal still covers the PC's copy being refused and the blank-copy backfill;
        // see refusedWithSpentGrantIsSetupUnknown and noPasswordAtPairFinishHealsThroughAdopt.)
        val store = freshStore()
        val adoptCalls = AtomicInteger(0)
        val vlc = vlcServer("pw-2") // VLC only takes the PC's current password
        val helper = helperServer(configured = true, pending = false, adoptPassword = "pw-2", adoptCalls = adoptCalls, relayTarget = vlc.port, relayPassword = "pw-2")
        // Relay world on ZP: the instrumented run stubs Vlc.transport to hit VLC directly with the
        // stored password (StubVlcTransportListener); this test asserts relay semantics, so point the
        // transport at the production relay for its duration.
        val stubTransport = Vlc.transport
        Vlc.transport = { page, query, connectMs, readMs -> HelperClient.vlcRelay(page, query, connectMs, readMs) }
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "stale") // the phone's copy is wrong
            assertEquals(AutoSetupCheck.Outcome.OK, AutoSetupCheck.run(store))
            assertEquals(0, adoptCalls.get()) // the phone's copy is never probed: nothing to heal
            assertEquals("stale", store.vlcPassword) // the stored copy is untouched
        } finally { Vlc.transport = stubTransport; helper.stop(); vlc.stop() }
    }

    @Test
    fun verifiedStaleProbeIsRefused() {
        // vlcAuth "stale": the helper probed the running VLC with the vlcrc's own password and
        // VLC rejected it - the VERIFIED refusal, the only probe-only path that may say so.
        val store = freshStore()
        val helper = helperServer(configured = true, pending = false, vlcAuth = "stale")
        try {
            pairWithHelper(store, helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.REFUSED, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

    @Test
    fun postHealRecheckRefusalIsRefused() {
        // Old path, the heal succeeds, and the re-check is refused again: VLC has now answered
        // no to the PC's freshly served copy - a verified refusal, REFUSED stands.
        val store = freshStore()
        val vlc = vlcServer("new-pw")
        val helper = helperServer(configured = true, pending = false, adoptPassword = "served-pw", relayTarget = vlc.port, relayPassword = "old-pw")
        // Relay world on ZP: the instrumented run stubs Vlc.transport to hit VLC directly with the
        // stored password (StubVlcTransportListener); this test asserts relay semantics, so point the
        // transport at the production relay for its duration.
        val stubTransport = Vlc.transport
        Vlc.transport = { page, query, connectMs, readMs -> HelperClient.vlcRelay(page, query, connectMs, readMs) }
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "old-pw")
            assertEquals(AutoSetupCheck.Outcome.REFUSED, AutoSetupCheck.run(store))
            assertEquals("served-pw", store.vlcPassword) // the healed copy is kept
        } finally { Vlc.transport = stubTransport; helper.stop(); vlc.stop() }
    }

    @Test
    fun refusedWithSpentGrantIsIncomplete() {
        // VLC refuses the relayed copy (relay 401 -> 422 -> the one allowed heal) and the
        // grant is spent (adopt -> 410). REFUSED stays reserved for a VERIFIED refusal, and
        // a SPENT grant is 5b "setup didn't finish" (INCOMPLETE) - never 5c's "try again in
        // a moment", which would loop forever against a dead grant. The stored copy is
        // still never overwritten.
        val store = freshStore()
        val vlc = vlcServer("other") // every password the PC has is refused
        val helper = helperServer(configured = true, pending = false, relayTarget = vlc.port, relayPassword = "stale") // adopt -> 410
        // Relay world on ZP: the instrumented run stubs Vlc.transport to hit VLC directly with the
        // stored password (StubVlcTransportListener); this test asserts relay semantics, so point the
        // transport at the production relay for its duration.
        val stubTransport = Vlc.transport
        Vlc.transport = { page, query, connectMs, readMs -> HelperClient.vlcRelay(page, query, connectMs, readMs) }
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "stale")
            assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(store))
            assertEquals("stale", store.vlcPassword) // a failed heal never overwrites the stored copy
        } finally { Vlc.transport = stubTransport; helper.stop(); vlc.stop() }
    }

    @Test
    fun refusedWithTransientAdoptErrorIsSetupUnknown() {
        // Same refusal, but the adopt fetch failed TRANSIENTLY (503, not 410): the grant may
        // still clear on its own, so the honest claim is 5c's SETUP_UNKNOWN ("try again in a
        // moment") - only a PROVEN spent grant earns the INCOMPLETE wording.
        val store = freshStore()
        val vlc = vlcServer("other") // every password the PC has is refused
        val helper = helperServer(configured = true, pending = false, relayTarget = vlc.port, relayPassword = "stale", adoptError = 503)
        // Relay world on ZP: the instrumented run stubs Vlc.transport to hit VLC directly with the
        // stored password (StubVlcTransportListener); this test asserts relay semantics, so point the
        // transport at the production relay for its duration.
        val stubTransport = Vlc.transport
        Vlc.transport = { page, query, connectMs, readMs -> HelperClient.vlcRelay(page, query, connectMs, readMs) }
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "stale")
            assertEquals(AutoSetupCheck.Outcome.SETUP_UNKNOWN, AutoSetupCheck.run(store))
            assertEquals("stale", store.vlcPassword)
        } finally { Vlc.transport = stubTransport; helper.stop(); vlc.stop() }
    }

    @Test
    fun nothingConfiguredIsIncomplete() {
        // I2 5b: "nothing configured on the PC" is its own honest state (INCOMPLETE), not a
        // VLC refusal - no VLC contact happened, so the phone must not claim one.
        val store = freshStore()
        val vlcHits = AtomicInteger(0)
        val helper = helperServer(configured = false, pending = false)
        val vlc = vlcServer("pw-1", vlcHits)
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.INCOMPLETE, AutoSetupCheck.run(store))
            assertEquals(0, vlcHits.get()) // no probe: the PC says nothing is set up
        } finally { helper.stop(); vlc.stop() }
    }

    @Test
    fun pcDownIsUnreachable() {
        val store = freshStore()
        val deadPort = ServerSocket(0).use { it.localPort }
        store.vlcPort = deadPort; pairWithHelper(store, deadPort, "pw-1")
        assertEquals(AutoSetupCheck.Outcome.PC_UNREACHABLE, AutoSetupCheck.run(store))
    }

    @Test
    fun noPasswordAtPairFinishHealsThroughAdopt() {
        // I2 pair-recovery: the pair reply carried NO password (the PC could not verify the
        // vlcrc at the commit boundary - the explicit-null reply) but the PC has one
        // configured. The relay never probes the phone's copy, so a blank copy would wedge
        // isFullyPaired forever: the check backfills it with the ONE allowed adopt heal,
        // then the probe passes: OK - no re-pair, no "update your PC".
        val store = freshStore()
        val vlc = vlcServer("pw-9")
        val helper = helperServer(configured = true, pending = false, adoptPassword = "pw-9", relayTarget = vlc.port, relayPassword = "pw-9")
        // Relay world on ZP: the instrumented run stubs Vlc.transport to hit VLC directly with the
        // stored password (StubVlcTransportListener); this test asserts relay semantics, so point the
        // transport at the production relay for its duration.
        val stubTransport = Vlc.transport
        Vlc.transport = { page, query, connectMs, readMs -> HelperClient.vlcRelay(page, query, connectMs, readMs) }
        try {
            store.vlcPort = vlc.port; pairWithHelper(store, helper.port, null) // NO vlcPassword: the pair finished without one
            assertEquals(AutoSetupCheck.Outcome.OK, AutoSetupCheck.run(store))
            assertEquals("pw-9", store.vlcPassword)
        } finally { Vlc.transport = stubTransport; helper.stop(); vlc.stop() }
    }

    @Test
    fun missingSetupStatusRouteIsUnsupportedNotARetryLoop() {
        // An old PC helper has no /vlc/setup-status (404 -> MissingRoute): the honest outcome
        // is UNSUPPORTED (the update card), never a "couldn't reach the PC" retry loop.
        val store = freshStore()
        val helper = FakeServer({ _, _, _, _ -> 404 to "{}" }, HelperTls.context).start()
        try {
            store.vlcPort = helper.port; pairWithHelper(store, helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.UNSUPPORTED, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

    @Test
    fun badTokenIsBrokenPairing() {
        // I2 5c: a 401 from the HELPER means the stored pairing token is dead - a broken
        // pairing (BROKEN_PAIRING), not a VLC refusal. VLC was never contacted.
        val store = freshStore()
        val helper = FakeServer({ _, _, _, _ -> 401 to """{"error":"bad token"}""" }, HelperTls.context).start()
        try {
            store.vlcPort = helper.port; pairWithHelper(store, helper.port, "pw-1")
            assertEquals(AutoSetupCheck.Outcome.BROKEN_PAIRING, AutoSetupCheck.run(store))
        } finally { helper.stop() }
    }

}
