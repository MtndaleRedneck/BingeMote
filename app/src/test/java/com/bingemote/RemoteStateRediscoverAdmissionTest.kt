package com.bingemote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** RemoteState.rediscover must go through the shared RediscoverAdmission (Zephyr parity): one
 *  attempt in flight plus a 60 s gap, so a dead PC cannot mean a UDP broadcast every failed poll.
 *  The store stays UNPAIRED here, so the admitted attempt's rediscoverOnce has no record and
 *  returns without any network; the admission bookkeeping is what these tests observe. */
class RemoteStateRediscoverAdmissionTest {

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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun tearDown() { scope.cancel() }

    @Test fun secondCallInsideTheGapIsNotAdmitted() = runBlocking {
        var now = 100_000L
        val rs = RemoteState(android.content.ContextWrapper(null), Store(FakePrefs(), FakePrefs()), scope,
            rediscoverAdmission = RediscoverAdmission(clock = { now }))
        val first = rs.rediscover()
        assertNotNull("first rediscovery is admitted", first)
        assertNotNull("admitted attempt completes (unpaired store: no network)", withTimeoutOrNull(10_000) { first!!.join() })
        assertNull("a poll-cycle rediscovery inside the 60 s gap must not start another broadcast", rs.rediscover())
        now += 60_000L
        assertNotNull("rediscovery is admitted again once the gap has passed", rs.rediscover())
    }
}
