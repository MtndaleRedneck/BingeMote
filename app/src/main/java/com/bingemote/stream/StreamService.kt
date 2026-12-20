package com.bingemote.stream

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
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
    /** This instance's generation stamp, claimed first in onCreate and released first in onDestroy. */
    private var stamp = 0L
    private val notificationGeneration = java.util.UUID.randomUUID().toString()
    private val stopUri = android.net.Uri.fromParts("stream-session", notificationGeneration, null)
    private var stopReceiverRegistered = false
    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_STOP && intent.data == stopUri && !destroyed && token.isCurrent(this@StreamService, stamp)) stopSelf()
        }
    }
    /** Set at the very start of onDestroy: peer re-assert calls landing after this are no-ops. */
    @Volatile private var destroyed = false
    /** The MIN card, kept so it can be re-asserted when the controls card goes away mid-stream. */
    private var card: Notification? = null
    private val fallbackHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var stopFirstActive = false
    private var stopFirstSwipeSerial: Long? = null
    private var stopFirstRequiresPlaying = false
    private var stopFirstAttemptsLeft = 0
    private var ownerExitPending = false
    private var lastEndedControlsLease = 0L
    private val stopBudget = com.bingemote.SharedStopBudget()
    private val stopFirstRetry = Runnable {
        if (canAssertCard() && stopFirstActive) assertStopInPhase()
    }
    private val stopFirstDone = Runnable {
        if (canAssertCard() && stopFirstActive) finishStopFirst()
    }
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var watchdogStop = false
    private var watchdog: Thread? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        serving = true
        val nm = getSystemService(NotificationManager::class.java)
        // One card, two services, zero foreground gaps (the owner's standing ask is exactly
        // one card). This service is ALWAYS foreground for its whole serving lifetime and NEVER
        // drops foreground state mid-stream: when the shade-controls service (MediaControlsService)
        // runs at the same time, both services hold foreground on the SAME notification id, so the
        // shade still shows exactly one card - the controls card, which the controls service keeps
        // refreshed on that id. When the controls are not up, this service's own card is the
        // smallest result the platform allows: a MIN-importance channel - silent, no status-bar
        // icon, no badge, collapsed at the bottom of the shade. Channel importance is frozen once
        // a channel exists on a device, so this is a NEW channel id and the old one
        // (IMPORTANCE_LOW) is deleted; the leftover channel entry vanishes from Settings on upgrade.
        // Because this service never leaves foreground, no transition ever depends on promoting a
        // service from the background: a controls teardown only RE-ASSERTS this card on the id this
        // service already holds, which is a foreground-to-foreground update and always permitted.
        nm.deleteNotificationChannel(OLD_CHANNEL)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Streaming", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
        )
        // A notification's Stop can only reach its live service instance. A held
        // Stop from an old card cannot start a service or end a replacement stream.
        val stopIntent = PendingIntent.getBroadcast(this, 0,
            Intent(ACTION_STOP).setPackage(packageName).setData(stopUri), PendingIntent.FLAG_IMMUTABLE)
        androidx.core.content.ContextCompat.registerReceiver(this, stopReceiver,
            IntentFilter(ACTION_STOP).apply { addDataScheme("stream-session") },
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        stopReceiverRegistered = true
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("BingeMote")
            .setContentText("Playback remote") // No remote actions until the controls service verifies a current item.
            .setSmallIcon(com.bingemote.R.drawable.ic_stat_bingemote) // the branded status glyph, same as MediaControls
            .addAction(0, "Stop", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .build()
        card = notification
        // Claim this generation FIRST, so any controls-side callback that lands during
        // startup binds to this instance and no stale instance can be reached.
        stamp = token.claim(this)
        try {
            if (com.bingemote.BuildConfig.DEBUG && testForegroundRefusal) throw IllegalStateException("test: foreground start refused")
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) // type under verification
            ev("card-asserted")
            if (com.bingemote.BuildConfig.DEBUG) testForegroundActive = true
        } catch (e: Exception) { fgRefused = true; ev("created-refused"); stopSelf() } // foreground start refused: end the service instead of crashing
        // If the controls card is already up on its solo id, it migrates onto the shared id now,
        // so both cards never persist together. Peer call resolves the CURRENT controls instance
        // only; nothing happens when no controls run.
        if (!fgRefused) com.bingemote.MediaControlsService.peerStreamStarted()
    }

    /** The controls card took over the shared id: pure observability - the controls service owns
     *  the visible content on the shared id while it runs; this service keeps holding foreground
     *  on that id untouched. */
    private fun onControlsAttached() {
        ev("controls-attached")
    }

    /** The controls service is gone mid-stream and its stopForeground removed the shared card:
     *  re-assert this instance's own card on the id this service ALREADY holds foreground on.
     *  This is a foreground-to-foreground update, never a promotion from the background, so it
     *  cannot hit the background-start restriction. Guards: only the live generation, never a
     *  destroyed instance, never a refused one. */
    private fun canAssertCard(): Boolean = !destroyed && !fgRefused && token.isCurrent(this, stamp)

    private fun onControlsDetached(ownershipEnded: Boolean) = beginStopFirst(null, ownershipEnded)

    private fun onControlsLeaseEnded(serial: Long) {
        if (com.bingemote.BuildConfig.DEBUG) com.bingemote.ShadeFixtureTrace.add("stream lease ended serial=$serial")
        if (!canAssertCard() || serial <= lastEndedControlsLease) return
        lastEndedControlsLease = serial
        // A local lease surrendered once is a distinct owner transition,
        // not repeated reconciliation of the same unanswered absence.
        beginStopFirst(null, ownershipEnded = true)
    }

    /** A genuine clear can cancel another same-key submission. Don't read the
     * merged app snapshot or infer delivery from startForeground returning.
     * One ID, three bounded assertions; controls wait until after the last one. */
    private fun beginStopFirst(swipeSerial: Long?, ownershipEnded: Boolean = false, carryPlayingFence: Boolean = false) {
        if (!canAssertCard()) return
        if (stopFirstActive && swipeSerial == null) {
            // An assertion after the actual exit covers it. In the quiet tail
            // after the last assertion, queue exactly one bounded follow-up.
            if (ownershipEnded && stopFirstAttemptsLeft == 0) {
                ownerExitPending = true
                ev("owner-exit-queued")
            }
            return
        }
        if (com.bingemote.BuildConfig.DEBUG) com.bingemote.ShadeFixtureTrace.add("stop phase open swipe=$swipeSerial ownerExit=$ownershipEnded")
        val trigger = when {
            swipeSerial != null -> com.bingemote.SharedStopBudget.Trigger.USER_CLEAR
            ownershipEnded -> com.bingemote.SharedStopBudget.Trigger.FOREGROUND_EXIT
            else -> com.bingemote.SharedStopBudget.Trigger.RECONCILE
        }
        if (!stopBudget.start(trigger)) return
        fallbackHandler.removeCallbacks(stopFirstRetry)
        fallbackHandler.removeCallbacks(stopFirstDone)
        stopFirstActive = true
        ownerExitPending = false
        stopFirstSwipeSerial = swipeSerial
        stopFirstRequiresPlaying = swipeSerial != null || carryPlayingFence
        stopFirstAttemptsLeft = 3
        assertStopInPhase()
        fallbackHandler.postDelayed(stopFirstRetry, 900)
        fallbackHandler.postDelayed(stopFirstRetry, 1900)
        val settleMs = if (com.bingemote.BuildConfig.DEBUG) testStopFirstSettleMs else 450L
        fallbackHandler.postDelayed(stopFirstDone, 1900 + settleMs)
    }

    private fun finishStopFirst(newerInteraction: Boolean = false) {
        if (com.bingemote.BuildConfig.DEBUG) com.bingemote.ShadeFixtureTrace.add("stop phase finish interaction=$newerInteraction pending=$ownerExitPending")
        val requirePlaying = stopFirstRequiresPlaying && !newerInteraction
        val followUp = ownerExitPending && !newerInteraction
        stopFirstActive = false
        stopFirstSwipeSerial = null
        stopFirstRequiresPlaying = false
        stopFirstAttemptsLeft = 0
        ownerExitPending = false
        fallbackHandler.removeCallbacks(stopFirstRetry)
        fallbackHandler.removeCallbacks(stopFirstDone)
        if (followUp) {
            beginStopFirst(null, ownershipEnded = true, carryPlayingFence = requirePlaying)
            return
        }
        com.bingemote.MediaControlsService.peerStopFirstFinished(notificationGeneration, requirePlaying, newerInteraction)
    }

    private fun onControlsInteracted(serial: Long) {
        if (!canAssertCard()) return
        stopBudget.interacted()
        if (stopFirstActive && serial > (stopFirstSwipeSerial ?: 0L)) {
            // A genuine later tap is positive OS display evidence. An old
            // sequence must not send a future Stop over that interacted row.
            finishStopFirst(newerInteraction = true)
        }
    }

    private fun assertStopInPhase() {
        if (stopFirstAttemptsLeft == 0) return
        stopFirstAttemptsLeft--
        if (com.bingemote.BuildConfig.DEBUG) com.bingemote.ShadeFixtureTrace.add("stop assertion remaining=$stopFirstAttemptsLeft")
        ev("stop-first-attempt")
        if (com.bingemote.BuildConfig.DEBUG && testDropStopAssertions > 0) {
            testDropStopAssertions--
            return
        }
        reassertStreamCard()
    }

    private fun reassertStreamCard() {
        val n = card ?: return
        try {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            ev("card-reasserted")
        } catch (e: Exception) { ev("card-reassert-refused") } // a refusal must never kill a playing movie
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
        // Ignore service intents from an obsolete notification. If it cold-started
        // this component, give it no server, locks or playback.
        if (intent.action == ACTION_STOP) {
            if (server == null) stopSelf()
            return START_NOT_STICKY
        }
        if (server != null) return START_NOT_STICKY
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
                val served = srv.servedAny
                if (policy.tick(served, srv.openStreams.get(), state, srv.awaitingFirstFetch) &&
                    srv.handoffGate.stopIfIdle({ srv.servedAny == served && srv.openStreams.get() == 0 && !srv.awaitingFirstFetch }) { stopSelf() }) break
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
        // Invalidate FIRST: after these two lines no peer callback can reach this instance,
        // and a queued stale runnable is provably a no-op (ServingTokenTest).
        destroyed = true
        fallbackHandler.removeCallbacks(stopFirstRetry)
        fallbackHandler.removeCallbacks(stopFirstDone)
        token.release(this, stamp)
        if (stopReceiverRegistered) unregisterReceiver(stopReceiver)
        if (com.bingemote.BuildConfig.DEBUG) testForegroundActive = false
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
        // If the controls card rode the shared id, it returns to its solo id now: the controls
        // instance re-asserts its own foreground on its own id, an update it is always allowed
        // to make while it runs. Peer call resolves the CURRENT controls instance only.
        com.bingemote.MediaControlsService.peerStreamStopped()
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
        /** Generation-stamped ownership of the live instance: every cross-service callback
         *  resolves through this token, so a callback captured by a destroyed or superseded
         *  instance is a complete no-op (ServingTokenTest proves the invariant). */
        private val token = ServingToken<StreamService>()
        /** Called by the controls service when it promotes onto the shared notification id.
         *  Main-thread only (service lifecycle callbacks); resolves the CURRENT instance. */
        internal fun controlsAttached() {
            val svc = token.current() ?: return
            svc.onControlsAttached()
        }
        /** Called by the controls service AFTER its stopForeground removed the shared card:
         *  the serving instance re-asserts its own card on the id it already holds foreground
         *  on. Main-thread only; stale generations and destroyed instances no-op. */
        internal fun controlsDetached(generation: String? = currentNotificationGeneration()) {
            token.current()?.takeIf { it.notificationGeneration == generation }?.onControlsDetached(ownershipEnded = false)
        }

        /** MediaControlsService calls this only after relinquishing its shared
         * foreground hold in onDestroy, not when a queried row seems absent. */
        internal fun controlsOwnerRelinquished(generation: String) {
            token.current()?.takeIf { it.notificationGeneration == generation }?.onControlsDetached(ownershipEnded = true)
        }

        internal fun sharedControlsLeaseEnded(generation: String, serial: Long) {
            token.current()?.takeIf { it.notificationGeneration == generation }?.onControlsLeaseEnded(serial)
        }

        internal fun currentNotificationGeneration(): String? =
            token.current()?.takeIf { it.canAssertCard() }?.notificationGeneration

        internal fun controlsReplacementBlocked(): Boolean =
            token.current()?.let { it.canAssertCard() && it.stopFirstActive } == true

        internal fun controlsSwiped(generation: String, serial: Long) {
            token.current()?.takeIf { it.notificationGeneration == generation }?.beginStopFirst(serial)
        }

        internal fun controlsInteracted(generation: String, serial: Long) {
            token.current()?.takeIf { it.notificationGeneration == generation }?.onControlsInteracted(serial)
        }

        internal fun observedControlsPlayback(generation: String, playback: com.bingemote.SharedStopBudget.VerifiedPlayback) {
            token.current()?.takeIf { it.notificationGeneration == generation && it.canAssertCard() }
                ?.stopBudget?.observed(playback)
        }

        /** Debug-build test seam ONLY (BuildConfig.DEBUG gate at the use): the instrumented test sets and resets it. Not production state. */
        @Volatile internal var testForegroundRefusal = false
        @Volatile internal var testDropStopAssertions = 0
        @Volatile internal var testStopFirstSettleMs = 450L
        /** Debug-build test seam ONLY (writes are BuildConfig.DEBUG-gated at each boundary): mirrors this
         *  service's foreground state - set at the successful promotion, cleared in onDestroy - so the
         *  instrumented test can assert foreground is HELD across the controls handoff. Not production state. */
        @Volatile internal var testForegroundActive = false
        /** Debug-build test seam ONLY: lifecycle events so a test can prove what a refused instance did NOT build. */
        internal val testEvents = java.util.concurrent.CopyOnWriteArrayList<String>()
        internal fun ev(s: String) { if (com.bingemote.BuildConfig.DEBUG) testEvents.add(s) }
    }
}
