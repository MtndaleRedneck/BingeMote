package com.bingemote.stream

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * Foreground service that keeps the phone awake and serving while the Player streams.
 *
 * Type RESOLVED: dataSync (serving files over the network) per
 * https://developer.android.com/develop/background-work/services/fgs/service-types
 *
 * Verified constraints (https://developer.android.com/develop/background-work/services/fgs/timeout):
 *  - dataSync services get 6 HOURS per 24h (Android 15+), shared across the app's
 *    dataSync services; the clock resets when the app comes to the foreground.
 *    Full-length movies fit, but marathons can exhaust it - onTimeout must stop
 *    cleanly, and a start with the budget exhausted throws
 *    ForegroundServiceStartNotAllowedException (caller must catch and say so).
 *  - Started only from direct user interaction (tap in the Movies screen), so the
 *    app is foreground and the full budget is available - the recommended pattern.
 * Still open: WIFI lock behavior + 2-hour screen-off soak test gates any claim.
 */
class StreamService : Service() {

    inner class Binder : android.os.Binder() {
        fun server(): StreamServer? = this@StreamService.server
        /** True when THIS instance's foreground start was refused; the instance is stopping and must not serve. */
        fun refused(): Boolean = this@StreamService.fgRefused
    }
    private val binder = Binder()

    private var server: StreamServer? = null
    /** Instance-local (no static state to reset): the foreground start was refused in onCreate. */
    @Volatile private var fgRefused = false
    /** True when THIS instance posted its own MIN card (not created under the controls). Dropped when the controls come up. */
    @Volatile private var ownCardPosted = false
    /** The MIN card, kept so it can be re-posted if the controls stop mid-stream. */
    private var card: Notification? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var watchdogStop = false
    private var watchdog: Thread? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        serving = true
        val nm = getSystemService(NotificationManager::class.java)
        // Android forces exactly one thing here: a FOREGROUND service must show SOME notification
        // while it runs. Two cases: when the shade-controls service (MediaControlsService) is
        // already foreground, its controls card keeps this whole process foreground-imported, so
        // this service stays simply STARTED - no second card at all (the owner's standing ask),
        // and the 6h/24h dataSync budget is not even touched. When the controls are not up, the
        // smallest result the platform allows: a MIN-importance channel - silent, no status-bar
        // icon, no badge, collapsed at the bottom of the shade. Channel importance is frozen once
        // a channel exists on a device, so this is a NEW channel id and the old one
        // (IMPORTANCE_LOW) is deleted; the leftover channel entry vanishes from Settings on upgrade.
        // If the controls come up AFTER this card posted, the controls service calls
        // controlsForegroundNow and this card is dropped then (dropOwnCard). If the controls
        // service ever stops mid-stream, controlsForegroundGone re-posts this minimal card, so the
        // stream keeps foreground protection for the whole stream; a refused re-promote is logged
        // and serving continues (a refusal must never kill a playing movie).
        nm.deleteNotificationChannel(OLD_CHANNEL)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, StreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("BingeMote")
            .setContentText("Serving a movie to your PC") // honest only while a handoff is in flight or a fetch is live; a failed handoff stops the service (MoviesScreen)
            .setSmallIcon(com.bingemote.R.drawable.ic_stat_bingemote) // the branded status glyph, same as MediaControls
            .addAction(0, "Stop", stopIntent)
            .setOngoing(true)
            .build()
        card = notification
        try {
            if (com.bingemote.BuildConfig.DEBUG && testForegroundRefusal) throw IllegalStateException("test: foreground start refused")
            if (com.bingemote.MediaControlsService.foregroundUp) ev("created-under-controls") // controls card carries the ongoing state; no card of our own
            else { startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC); ownCardPosted = true } // type under verification
        } catch (e: Exception) { fgRefused = true; ev("created-refused"); stopSelf() } // foreground start refused: end the service instead of crashing
        if (!fgRefused) active = this
    }

    /** The shade bar just became foreground: its card now carries the ongoing state, so this
     *  card goes away THEN - not only when the stream starts under the controls. The service
     *  stays STARTED with its wake + Wi-Fi locks and the watchdog; if the bar later stops
     *  mid-stream, repostCard brings the minimal card back. */
    internal fun dropOwnCard() {
        if (!ownCardPosted) return
        ownCardPosted = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        ev("card-dropped-under-controls")
    }

    /** The shade bar stopped mid-stream: the minimal card comes back so the stream keeps
     *  foreground protection for the whole stream. This service was started from the foreground,
     *  so promoting it again is the supported path (the Android 12+ restriction is on LAUNCHING a
     *  foreground service from the background, not on a running service re-entering foreground);
     *  a refusal must never kill a playing movie, so a failed re-post only logs and serving continues. */
    internal fun repostCard() {
        if (ownCardPosted) return
        val n = card ?: return
        try {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            ownCardPosted = true
            ev("card-reposted")
        } catch (e: Exception) { ev("card-repost-refused") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A stateless restart must not stand: when the process was killed the streams
        // died with it, and a START_STICKY rebuild would hold the wake + Wi-Fi locks
        // with servedAny false and no target, so the watchdog could never arm (N1).
        // NOT_STICKY keeps every stop rule for REAL streams exactly as settled; it
        // only ends the zero-state zombie.
        ev("start-command")
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        // Refused foreground start: never build the server, locks or watchdog for this instance.
        if (fgRefused) { ev("start-guard-refused"); stopSelf(); return START_NOT_STICKY }
        if (intent.action == ACTION_STOP || server != null) {
            if (intent.action == ACTION_STOP) stopSelf()
            return START_NOT_STICKY
        }
        val wifiAddr = wifiAddress() ?: run { stopSelf(); return START_NOT_STICKY } // bind Wi-Fi only
        val srv = StreamServer(this, wifiAddr)
        // Movie + sidecar subtitle URIs arrive via the activity binder/intent extras
        // (hooked up when the Movies screen wiring lands); subtitles get /sub/<n> URLs.
        StreamCoordinator.servedReceivers.clear()
        StreamCoordinator.servedTarget = null
        try { srv.start() } catch (e: Exception) { runCatching { srv.stop() }; stopSelf(); return START_NOT_STICKY }
        server = srv
        ev("server-built")

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = if (Build.VERSION.SDK_INT >= 29)
            wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "bingemote:stream")
        else
            @Suppress("DEPRECATION") wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "bingemote:stream")
        wifiLock?.setReferenceCounted(false)
        wifiLock?.acquire()
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bingemote:stream")
            .also { it.acquire(6 * 60 * 60 * 1000L) } // safety net; stop paths release it sooner
        ev("locks-acquired")
        startWatchdog(srv)
        ev("watchdog-started")
        return START_NOT_STICKY
    }

    /**
     * Auto-stop when the stream is genuinely done (teardown C1, settled):
     * the SAME 5-minute rule covers every player target. The watchdog
     * polls the player the stream was actually handed to (StreamCoordinator.servedTarget,
     * captured at play time) - never the mutable UI source selection, so flipping
     * sources mid-stream can't wrongly stop or strand a stream. Decision logic lives
     * in the pure-JVM StreamIdlePolicy (unit-tested): armed after the first served
     * stream, an open connection is always life, playing/paused/unknown/unreachable
     * all cancel, Wi-Fi loss alone never stops the service.
     */
    private fun startWatchdog(srv: StreamServer) {
        watchdogStop = false
        watchdog = Thread {
            val policy = StreamIdlePolicy()
            while (!watchdogStop) {
                try { Thread.sleep(60_000) } catch (e: InterruptedException) { break }
                if (watchdogStop) break
                val state = try { servedTargetState() }
                catch (e: Exception) { StreamIdlePolicy.PlayerState.UNKNOWN } // unreachable cancels
                if (policy.tick(srv.servedAny, srv.openStreams.get(), state)) { stopSelf(); break }
            }
        }.apply { isDaemon = true; name = "stream-watchdog"; start() }
    }

    /** Status of the player the stream was handed to (settled C1 covers both paths).
     *  No handoff yet = UNKNOWN = never auto-stop. */
    private fun servedTargetState(): StreamIdlePolicy.PlayerState = StreamCoordinator.receiverState()

    /** Android 15+: dataSync budget (6h/24h) exhausted. Stop serving cleanly. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        if (active === this) active = null
        serving = false
        watchdogStop = true
        watchdog?.interrupt()
        server?.stop()
        StreamCoordinator.servedReceivers.clear()
        StreamCoordinator.servedTarget = null
        runCatching { wifiLock?.release() }
        runCatching { wakeLock?.release() }
        // StreamServer drains owned provider/copy workers before deleting its cache.
        ev("destroyed")
        super.onDestroy()
    }

    private fun wifiAddress(): java.net.InetAddress? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        return cm.getLinkProperties(network)?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is java.net.Inet4Address }
    }

    companion object {
        /** True while this service runs: the shade bar (MediaControls) must not give up while a phone movie is being served. */
        @Volatile var serving = false
        const val OLD_CHANNEL = "stream" // retired IMPORTANCE_LOW channel, deleted on service start
        const val CHANNEL = "stream_min"
        const val NOTIF_ID = 4101
        const val ACTION_STOP = "com.bingemote.stream.STOP_STREAM"
        /** The live instance, if any, so the shade bar can tell it to drop its card. */
        @Volatile private var active: StreamService? = null
        /** Called when the controls service becomes foreground: a serving card posted before that
         *  moment is dropped then, so both cards never persist together. Hops to the main thread:
         *  the controls poll posts from Dispatchers.IO. */
        internal fun controlsForegroundNow() {
            val svc = active ?: return
            android.os.Handler(android.os.Looper.getMainLooper()).post { svc.dropOwnCard() }
        }
        /** Called when the controls service stops being foreground: the minimal card comes back
         *  so the stream keeps foreground protection (main-thread hop, same as the drop). */
        internal fun controlsForegroundGone() {
            val svc = active ?: return
            android.os.Handler(android.os.Looper.getMainLooper()).post { svc.repostCard() }
        }
        /** Debug-build test seam ONLY (BuildConfig.DEBUG gate at the use): the instrumented test sets and resets it. Not production state. */
        @Volatile internal var testForegroundRefusal = false
        /** Debug-build test seam ONLY: lifecycle events so a test can prove what a refused instance did NOT build. */
        internal val testEvents = java.util.concurrent.CopyOnWriteArrayList<String>()
        internal fun ev(s: String) { if (com.bingemote.BuildConfig.DEBUG) testEvents.add(s) }
    }
}
