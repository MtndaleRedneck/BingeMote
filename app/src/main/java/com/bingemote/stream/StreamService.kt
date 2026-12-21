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
import com.bingemote.HostedShadeWriter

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
    private var servingOpenApp: PendingIntent? = null
    private var pausedOpenUri: android.net.Uri? = null
    private var pausedOpenIntent: PendingIntent? = null
    @Volatile private var prototypeActuallyForeground = false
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
    private val hostedWriter = com.bingemote.HostedShadeWriter<Notification>(notificationGeneration) { frame ->
        if (!canAssertCard()) false else try {
            // Test-only shed simulation: an admitted submission need not ever reach Android.
            if (com.bingemote.BuildConfig.DEBUG && enableHostedPrototypeForTest && testRefuseHostedFrame?.invoke(frame) == true) return@HostedShadeWriter false
            if (com.bingemote.BuildConfig.DEBUG && enableHostedPrototypeForTest && testInterceptHostedFrame?.invoke(frame) == true) return@HostedShadeWriter true
            // The server is already foreground. This is a reassert/update on its sole physical key.
            startForeground(NOTIF_ID, frame, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            true
        } catch (_: IllegalStateException) { false } catch (_: SecurityException) { false }
    }
    private var nextHostedHandoff = 0L
    private var hostedFallback: com.bingemote.HostedShadeWriter.Authority? = null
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
        if (!hostedPrototypeEnabled()) serving = true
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
        if (hostedPrototypeEnabled()) {
            // Body navigation is a direct Activity intent, not a notification trampoline or a transport action.
            // The exact stream instance owns and cancels its token. MainActivity owns all normal revisit behavior.
            val open = Intent(this, com.bingemote.MainActivity::class.java)
                .setData(android.net.Uri.fromParts("stream-open", notificationGeneration, null))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            servingOpenApp = PendingIntent.getActivity(this, NOTIF_ID, open, PendingIntent.FLAG_IMMUTABLE)
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("BingeMote")
            .setContentText(getString(com.bingemote.R.string.live_stream_notification_status))
            .setSmallIcon(com.bingemote.R.drawable.ic_stat_bingemote) // the branded status glyph, same as MediaControls
            .setContentIntent(servingOpenApp)
            .addAction(0, "Stop", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .build()
        card = notification
        // Claim this generation FIRST, so any controls-side callback that lands during
        // startup binds to this instance and no stale instance can be reached.
        stamp = token.claim(this)
        try {
            if (hostedPrototypeEnabled()) com.bingemote.MediaControlsService.prototypePrepareStreamTakeover()
            if (com.bingemote.BuildConfig.DEBUG && testForegroundRefusal) throw IllegalStateException("test: foreground start refused")
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) // type under verification
            prototypeActuallyForeground = hostedPrototypeEnabled()
            ev("card-asserted")
            if (com.bingemote.BuildConfig.DEBUG) testForegroundActive = true
        } catch (e: Exception) { fgRefused = true; ev("created-refused"); stopSelf() } // foreground start refused: end the service instead of crashing
        // If the controls card is already up on its solo id, it migrates onto the shared id now,
        // so both cards never persist together. Peer call resolves the CURRENT controls instance
        // only; nothing happens when no controls run.
        if (!fgRefused) {
            if (hostedPrototypeEnabled()) serving = true
            com.bingemote.MediaControlsService.peerStreamStarted()
        }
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
    private fun canAssertCard(): Boolean = !destroyed && !fgRefused && token.isCurrent(this, stamp) &&
        (!hostedPrototypeEnabled() || prototypeActuallyForeground)

    private fun onControlsDetached(ownershipEnded: Boolean) = beginStopFirst(null, ownershipEnded)

    private fun revokePausedOpenGrant() {
        // Revoke the refresh proof, not the Activity launch. Android may still show
        // the previous Serving row if both bounded replacement writes are shed.
        // Such a button must still open the app normally, without a refresh grant.
        pausedOpenIntent = null
        pausedOpenUri = null
    }

    private fun issuePausedOpenGrant() {
        revokePausedOpenGrant()
        val uri = android.net.Uri.fromParts("stream-open", "$notificationGeneration/${java.util.UUID.randomUUID()}", null)
        pausedOpenUri = uri
        pausedOpenIntent = PendingIntent.getActivity(this, NOTIF_ID,
            Intent(this, com.bingemote.MainActivity::class.java).setData(uri)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
    }

    private fun setPrototypeEpisode(episode: HostedShadeWriter.Episode?) {
        revokePausedOpenGrant()
        // The previous presentation and scheduled fallback lose authority on this very turn.
        val hadControls = hostedWriter.isShowingControls()
        val wasFallingBack = stopFirstActive
        val permit = hostedWriter.commitHandoff(episode) ?: return
        fallbackHandler.removeCallbacks(stopFirstRetry)
        fallbackHandler.removeCallbacks(stopFirstDone)
        hostedFallback = null
        stopFirstActive = false
        stopFirstSwipeSerial = null
        stopFirstRequiresPlaying = false
        stopFirstAttemptsLeft = 0
        ownerExitPending = false
        if (hadControls || wasFallingBack) card?.let { hostedWriter.serving(permit, it) }
        com.bingemote.MediaControlsService.prototypeEpisodeChanged(notificationGeneration, episode != null)
    }

    private fun onControlsLeaseEnded(serial: Long) {
        if (!canAssertCard() || serial <= lastEndedControlsLease) return
        lastEndedControlsLease = serial
        ev("controls-lease-ended")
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
            if (!hostedPrototypeEnabled() && ownershipEnded && stopFirstAttemptsLeft == 0) {
                ownerExitPending = true
                ev("owner-exit-queued")
            }
            return
        }
        val trigger = when {
            swipeSerial != null -> com.bingemote.SharedStopBudget.Trigger.USER_CLEAR
            ownershipEnded -> com.bingemote.SharedStopBudget.Trigger.FOREGROUND_EXIT
            else -> com.bingemote.SharedStopBudget.Trigger.RECONCILE
        }
        if (!stopBudget.allows(trigger)) return
        if (hostedPrototypeEnabled()) {
            hostedFallback = (if (swipeSerial != null) hostedWriter.cleared(notificationGeneration, swipeSerial)
                else hostedWriter.withdrew()) ?: return
            if (swipeSerial != null) issuePausedOpenGrant()
        }
        check(stopBudget.start(trigger)) // same-main ownership; rejected writer events spend nothing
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
        if (hostedPrototypeEnabled() && hostedWriter.interacted(serial)) revokePausedOpenGrant()
        if (stopFirstActive && serial > (stopFirstSwipeSerial ?: 0L)) {
            // A genuine later tap is positive OS display evidence. An old
            // sequence must not send a future Stop over that interacted row.
            finishStopFirst(newerInteraction = true)
        }
    }

    private fun assertStopInPhase() {
        if (stopFirstAttemptsLeft == 0) return
        stopFirstAttemptsLeft--
        ev("stop-first-attempt")
        if (com.bingemote.BuildConfig.DEBUG && testDropStopAssertions > 0) {
            testDropStopAssertions--
            return
        }
        reassertStreamCard()
    }

    private fun publishHostedServing(authority: HostedShadeWriter.Authority) {
        val n = card ?: return
        val fallback = pausedOpenIntent?.let { intent -> n.clone().apply { contentIntent = intent } } ?: n
        if (hostedWriter.serving(authority, fallback)) ev("card-reasserted") else ev("card-reassert-refused")
    }

    private fun reassertStreamCard() {
        val n = card ?: return
        if (hostedPrototypeEnabled()) {
            hostedFallback?.let(::publishHostedServing)
            return
        }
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
        if (com.bingemote.BuildConfig.DEBUG && beforeServerStartForTest?.invoke() == true) {
            stopSelf()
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
        com.bingemote.MediaControlsService.peerStreamReady()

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
        hostedWriter.end()
        if (prototypeActuallyForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            prototypeActuallyForeground = false
        }
        revokePausedOpenGrant()
        servingOpenApp?.cancel()
        servingOpenApp = null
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
        com.bingemote.MediaControlsService.peerStreamStopped(wasServing = server != null)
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
        // Local instrumented prototype only. Do not change mode during a live session.
        @Volatile internal var enableHostedPrototypeForTest = false
        @Volatile internal var testInterceptHostedFrame: ((Notification) -> Boolean)? = null
        @Volatile internal var testRefuseHostedFrame: ((Notification) -> Boolean)? = null
        internal fun hostedPrototypeEnabled() = com.bingemote.BuildConfig.HOSTED_SHADE_PRODUCTION ||
            (com.bingemote.BuildConfig.DEBUG && enableHostedPrototypeForTest)

        private fun prototypeOwner(generation: String): StreamService? = token.current()?.takeIf {
            hostedPrototypeEnabled() && it.canAssertCard() && it.notificationGeneration == generation && it.server != null
        }

        internal fun prototypeConsiderDelete(generation: String, serial: Long): HostedShadeWriter.ClearDisposition {
            val rejected = HostedShadeWriter.ClearDisposition.REJECTED
            val s = prototypeOwner(generation) ?: return rejected
            val episode = s.hostedWriter.beginPoll()?.episode ?: return rejected
            val settings = com.bingemote.Store(s)
            if (!episode.matches(settings)) return rejected
            return s.hostedWriter.considerDelete(generation, serial)
        }

        internal fun prototypeCommittedHandoff(server: StreamServer) {
            if (!hostedPrototypeEnabled()) return
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            val s = token.current()?.takeIf { it.canAssertCard() && it.server === server } ?: return
            // Existing PC contracts don't identify the exact active episode at this boundary.
            // Acknowledgement, title/duration, current UI target and historical ranges cannot bind it.
            s.setPrototypeEpisode(null)
        }

        internal fun beginIdentityHandoff(server: StreamServer): Long? {
            if (!hostedPrototypeEnabled()) return null
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            val owner = token.current()?.takeIf { it.canAssertCard() && it.server === server } ?: return null
            val sequence = ++owner.nextHostedHandoff
            owner.setPrototypeEpisode(null)
            return sequence
        }

        internal fun confirmIdentityHandoff(server: StreamServer, sequence: Long?, receiver: com.bingemote.StreamTarget.Target,
                                            pairingGeneration: Long, playbackIdentity: String?) {
            if (!hostedPrototypeEnabled() || sequence == null || playbackIdentity == null) return
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            val owner = token.current()?.takeIf {
                it.canAssertCard() && it.server === server && it.nextHostedHandoff == sequence
            } ?: return
            val settings = com.bingemote.Store(owner)
            if (settings.pairingGeneration != pairingGeneration ||
                runCatching { com.bingemote.StreamTarget.capture(settings) }.getOrNull() != receiver) return
            owner.setPrototypeEpisode(HostedShadeWriter.Episode(pairingGeneration, playbackIdentity, receiver))
        }

        internal fun prototypeCommitFixtureEpisode(server: StreamServer, episode: HostedShadeWriter.Episode) {
            check(com.bingemote.BuildConfig.DEBUG && enableHostedPrototypeForTest && episode.receiver == null &&
                android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            val s = checkNotNull(token.current()?.takeIf { it.canAssertCard() && it.server === server })
            s.setPrototypeEpisode(episode)
        }

        internal fun prototypeStartPoll(generation: String): HostedShadeWriter.PollTicket? =
            prototypeOwner(generation)?.hostedWriter?.beginPoll()

        internal fun prototypePollCurrent(ticket: HostedShadeWriter.PollTicket): Boolean =
            prototypeOwner(ticket.authority.generation)?.hostedWriter?.accepts(ticket) == true

        internal fun prototypeEpisodeMismatch(ticket: HostedShadeWriter.PollTicket, confirmedDifferent: Boolean) {
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            val s = prototypeOwner(ticket.authority.generation)?.takeIf { it.hostedWriter.accepts(ticket) } ?: return
            if (confirmedDifferent) s.setPrototypeEpisode(null)
            else if (s.hostedWriter.isShowingControls()) {
                // One positive-to-inconclusive transition may retire the current card. An already
                // quiet owner must not restart a new bounded fallback on every unresolved poll.
                com.bingemote.MediaControlsService.prototypeEpisodeChanged(ticket.authority.generation, false)
                s.beginStopFirst(null, ownershipEnded = true)
            }
        }

        internal fun prototypeObservedPlayback(ticket: HostedShadeWriter.PollTicket, playing: Boolean) {
            prototypeOwner(ticket.authority.generation)?.hostedWriter?.observedPlayback(ticket, playing)
        }

        internal fun requestedVisibleShadeReopen(uri: android.net.Uri) {
            if (!hostedPrototypeEnabled() || !com.bingemote.MediaControls.isActuallyResumed()) return
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            val s = token.current()?.takeIf { it.canAssertCard() && it.pausedOpenUri == uri } ?: return
            // Consume every matching delivery before deciding whether to refresh. If a
            // Controls lease already exists, Android can still be showing the older Serving
            // row. Its rejected URI must not re-arm from a recreated Activity after withdrawal.
            s.revokePausedOpenGrant()
            val episode = s.hostedWriter.beginPoll()?.episode ?: return
            if (!episode.matches(com.bingemote.Store(s))) return
            s.issuePausedOpenGrant()
            val nextGrant = checkNotNull(s.pausedOpenUri)
            if (!s.hostedWriter.requestVisibleReopen()) {
                // Do not overwrite a Controls lease. If it retires, its existing bounded
                // fallback publishes the fresh grant; the delivered URI stays revoked.
                ev("paused-open-rejected")
                return
            }
            ev("paused-open-accepted")
            if (s.stopFirstActive) s.finishStopFirst(newerInteraction = true)
            // Keep the one Serving row usable if the Controls sink refuses, the read fails, or
            // the Activity backgrounds. One bounded same-key reassert covers a shed replacement;
            // never write over an admitted Controls frame or another tap/handoff's new grant.
            s.hostedWriter.quietPausedAuthority()?.let(s::publishHostedServing)
            s.fallbackHandler.postDelayed({
                if (s.canAssertCard() && s.pausedOpenUri == nextGrant && !s.stopFirstActive) {
                    s.hostedWriter.quietPausedAuthority()?.let(s::publishHostedServing)
                }
            }, 900L)
            com.bingemote.MediaControlsService.hostedVisibleReopen(s.notificationGeneration)
        }

        internal fun hostedAppBackgrounded() {
            if (!hostedPrototypeEnabled()) return
            token.current()?.takeIf { it.canAssertCard() }?.hostedWriter?.cancelVisibleReopen()
        }

        internal fun canRestoreVisiblePause(ticket: HostedShadeWriter.PollTicket): Boolean =
            com.bingemote.MediaControls.isActuallyResumed() &&
                prototypeOwner(ticket.authority.generation)?.hostedWriter?.mayRestorePaused(ticket) == true

        internal fun keepsPausedRestore(ticket: HostedShadeWriter.PollTicket, serial: Long): Boolean =
            prototypeOwner(ticket.authority.generation)?.hostedWriter?.keepsPausedRestore(ticket, serial) == true

        internal fun prototypePublishControls(ticket: HostedShadeWriter.PollTicket, serial: Long, playing: Boolean,
                                               seen: HostedShadeWriter.SeenRow, frame: Notification): Boolean {
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
            val s = prototypeOwner(ticket.authority.generation)?.takeUnless { it.stopFirstActive } ?: return false
            val written = s.hostedWriter.controls(ticket, serial, playing, seen, frame, visiblyReopening = canRestoreVisiblePause(ticket))
            if (written && playing) s.revokePausedOpenGrant()
            return written
        }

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
        @Volatile internal var beforeServerStartForTest: (() -> Boolean)? = null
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
