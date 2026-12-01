package com.bingemote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The key-change heal probe suspends mid-poll-cycle, so its outcome is bound to the cycle's
 *  pairing generation: a re-pair, forget or rediscovery landing while the probe is in flight
 *  must drop the stale cycle and restore the latch the probe may have cleared. These tests
 *  inject the probe (production default calls HelperClient.healKeyChange) and mutate the store
 *  from inside it. Network calls the cycle makes before the probe (volumeGet on port 1,
 *  Vlc.status on 127.0.0.1:8080) refuse fast; the Context is never touched because the only
 *  consumer (SubtitleJournal) is lazy. */
class RemoteStateHealConcurrencyTest {
    private val pin = "ab".repeat(32)
    private val tok = "a1".repeat(32)
    private val tok2 = "b2".repeat(32)
    private val pc = "0".repeat(32)
    private val pc2 = "f".repeat(32)

    /** Minimal JVM SharedPreferences over a map (same shape as VlcTargetTest's). */
    private class FakePrefs : android.content.SharedPreferences {
        val m = HashMap<String, Any?>()
        override fun getString(key: String?, defValue: String?): String? = m[key] as? String ?: defValue
        override fun getInt(key: String?, defValue: Int): Int = m[key] as? Int ?: defValue
        override fun getAll(): MutableMap<String, *> = HashMap(m)
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getLong(key: String?, defValue: Long): Long = m[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = m[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = m[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = m.containsKey(key)
        override fun edit(): android.content.SharedPreferences.Editor = Ed()
        override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        inner class Ed : android.content.SharedPreferences.Editor {
            private val w = HashMap<String, Any?>(); private val rm = HashSet<String>()
            override fun putString(key: String?, value: String?) = apply { key?.let { w[it] = value; rm.remove(it) } }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { key?.let { w[it] = value } }
            override fun putLong(key: String?, value: Long) = apply { key?.let { w[it] = value } }
            override fun putFloat(key: String?, value: Float) = apply { }
            override fun putBoolean(key: String?, value: Boolean) = apply { key?.let { w[it] = value } }
            override fun remove(key: String?) = apply { key?.let { rm.add(it); w.remove(it) } }
            override fun clear() = apply { }
            override fun commit(): Boolean { go(); return true }
            override fun apply() { go() }
            private fun go() { for (r in rm) m.remove(r); for ((k, v) in w) m[k] = v }
        }
    }

    private fun pairedStore(): Store {
        val store = Store(FakePrefs(), FakePrefs())
        store.setupDone = true
        val (outcome, gen) = store.savePairingAndGeneration("127.0.0.1", 1, "PC", "vlcpw", SecureHttp.BoundPin(pin, tok), pc)
        check(outcome == SecurePairSave.Outcome.SAVED && gen != null) { "test setup: pairing save refused: $outcome" }
        return store
    }

    /** pollOnce publishes through withContext(Dispatchers.Main); a plain JVM unit test has no
     *  Android Main dispatcher, so install an unconfined test one (kotlinx-coroutines-test). */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @OptIn(ExperimentalCoroutinesApi::class)
    @After fun tearDown() { Dispatchers.resetMain(); KeyChangeState.resetForTests() }

    @Test fun rePairSamePcMidProbeRestoresLatchAndDropsStaleCycle() = runBlocking {
        val store = pairedStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)   // production runs RemoteState on lifecycleScope (a SupervisorJob): a failing cycle child must not cancel the others
        try {
            KeyChangeState.mark(pc)
            val rs = RemoteState(android.content.ContextWrapper(null), store, scope) { _ ->
                // A re-pair of the SAME PC landing while the probe is suspended: the generation
                // moves, the pcId stays. The probe leaves the latch SET, so WITHOUT the fence the
                // stale cycle would publish keyChanged=true from the old pairing's snapshot.
                store.savePairingAndGeneration("127.0.0.1", 1, "PC", "vlcpw2", SecureHttp.BoundPin(pin, tok), pc)
            }
            rs.pollOnce()
            assertTrue("latch intact after a mid-probe re-pair of the same PC", KeyChangeState.isChanged(pc))
            assertFalse("stale cycle must not publish the old pairing's latch (fails without the fence)", rs.keyChanged)
        } finally { scope.cancel() }
    }

    @Test fun rePairNewPcMidProbeDropsCycleAndNewPairingStaysUnlatched() = runBlocking {
        val store = pairedStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)   // production runs RemoteState on lifecycleScope (a SupervisorJob): a failing cycle child must not cancel the others
        try {
            KeyChangeState.mark(pc)
            val rs = RemoteState(android.content.ContextWrapper(null), store, scope) { _ ->
                // A re-pair to a NEW PC mid-probe, latch left SET on the old pcId: WITHOUT the
                // fence the stale cycle would publish keyChanged=true for a pairing the phone no
                // longer has, and the new pairing must never inherit any latch.
                store.savePairingAndGeneration("127.0.0.1", 1, "PC2", "vlcpw2", SecureHttp.BoundPin(pin, tok2), pc2)
            }
            rs.pollOnce()
            assertFalse("the new pairing never inherits the old latch", KeyChangeState.isChanged(pc2))
            assertFalse("stale cycle must not publish the old pairing's latch (fails without the fence)", rs.keyChanged)
        } finally { scope.cancel() }
    }

    @Test fun provenHealWithNoPairingChangeLiftsLatchAndCycleContinues() = runBlocking {
        val store = pairedStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)   // production runs RemoteState on lifecycleScope (a SupervisorJob): a failing cycle child must not cancel the others
        try {
            KeyChangeState.mark(pc)
            val rs = RemoteState(android.content.ContextWrapper(null), store, scope) { pcId ->
                // The probe saw the stored key again: it lifts the latch and the cycle proceeds.
                KeyChangeState.clear(pcId)
            }
            rs.pollOnce()
            assertFalse("proven heal lifts the latch", KeyChangeState.isChanged(pc))
            assertFalse("keyChanged reflects the lifted latch", rs.keyChanged)
        } finally { scope.cancel() }
    }
}
