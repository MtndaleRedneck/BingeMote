package com.bingemote

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import android.util.Log
import android.view.WindowManager

/** The two "Phone" settings: pause the movie when the phone rings, and keep the screen on. */
internal object PhoneSwitches {
    // The call screen can stop the app just before the ringing broadcast arrives.
    private const val RELEASE_DELAY_MS = 5000L
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val holders = mutableSetOf<String>()
    private var receiver: BroadcastReceiver? = null
    private val pausing = java.util.concurrent.atomic.AtomicBoolean()

    fun canReadPhone(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    fun applyScreen(activity: Activity, keepOn: Boolean) {
        if (keepOn) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** The app in front and the notification controls each keep the ring watcher alive. Main thread. */
    fun hold(context: Context, who: String) {
        holders += who
        sync(context)
    }

    fun release(context: Context, who: String) {
        holders -= who
        val app = context.applicationContext
        main.postDelayed({ sync(app) }, RELEASE_DELAY_MS)
    }

    fun sync(context: Context) {
        val app = context.applicationContext
        val wanted = holders.isNotEmpty() && Store(app).pauseOnRing && canReadPhone(app)
        val current = receiver
        if (wanted && current == null) {
            val next = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    onCallState(app, intent.getStringExtra(TelephonyManager.EXTRA_STATE))
                }
            }
            // This broadcast comes from the system for every SIM.
            val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(next, filter, Context.RECEIVER_EXPORTED)
            else app.registerReceiver(next, filter)
            receiver = next
        } else if (!wanted && current != null) {
            app.unregisterReceiver(current)
            receiver = null
        }
    }

    private fun onCallState(app: Context, state: String?) {
        if (state != TelephonyManager.EXTRA_STATE_RINGING) return
        // One pause attempt at a time, however many times the system reports the ring.
        if (!pausing.compareAndSet(false, true)) return
        Log.i("PhoneSwitches", "Phone is ringing, pausing")
        Thread {
            // A movie that is changing, or a PC screen that just woke, can't be paused yet, so try again while the phone rings.
            try {
                for (attempt in 1..5) {
                    val done = runCatching { pauseOnce(Store(app)) }.getOrDefault(false)
                    if (done) break
                    Thread.sleep(1000)
                }
            } finally {
                pausing.set(false)
            }
        }.start()
    }

    /** Sends an explicit pause (never a toggle), and only when something is playing. */
    internal fun pauseOnce(store: Store): Boolean {
        val generation = store.pairingGeneration
        val record = (store.helperPairing() as? PairedCredential.State.Secure)?.credential ?: return true
        val status = Vlc.statusHeld(record)
        if (status.suppressPlayback) return false
        if (status.playing && store.pairingGeneration == generation) {
            Vlc.sendItemCommand(record, status, "command=pl_pause", "pause")
        }
        return true
    }
}
