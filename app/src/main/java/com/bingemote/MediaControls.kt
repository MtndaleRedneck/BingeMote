package com.bingemote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.content.Context
import android.content.Intent
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class MediaControlsStatusQuery(
    val retry: Boolean, val status: () -> VlcStatus, val heal: () -> Boolean,
)

/** Starts or stops the lock-screen controls service to match the setting. */
object MediaControls {
    fun allowed(context: Context): Boolean =
        androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()

    fun requestOrOpenSettings(activity: android.app.Activity) {
        val prefs = activity.getSharedPreferences("notification_permission", Context.MODE_PRIVATE)
        if (android.os.Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked",false)) {
            prefs.edit().putBoolean("asked",true).apply()
            requestPermission(activity)
        } else {
            activity.startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,activity.packageName))
        }
    }

    /** MainActivity wires this to its Activity Result launcher at startup; the
     *  legacy requestPermissions path remains as the fallback for any other host. */
    internal var permissionRequest: (() -> Unit)? = null

    fun requestPermission(activity: android.app.Activity) {
        if (android.os.Build.VERSION.SDK_INT >= 33 && !allowed(activity)) {
            val launcher = permissionRequest
            if (launcher != null) launcher()
            else androidx.core.app.ActivityCompat.requestPermissions(activity,
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 126)
        }
    }

    fun sync(context: Context, store: Store) {
        val i = Intent(context, MediaControlsService::class.java)
        // The CI screenshot state seeds demo controls with no PC paired.
        val demo = BuildConfig.DEBUG && store.demoControls
        if (store.lockScreenControls && (MediaControlsPlayback.configured(store) || demo) && allowed(context)) {
            androidx.core.content.ContextCompat.startForegroundService(context, i)
        } else context.stopService(i)
    }
}

/** Five-button remote notification. This is NOT a media session: Android owns the
 * notification header, but our RemoteViews owns the controls. Requires ordinary
 * notification permission on Android 13+. Samsung rendering remains unproven. */
private const val NOTIF_ID = 101
private const val CHANNEL_ID = "remote_controls_v1"

/** How long after a phone-served hand-off VLC's slow or missing answers are expected rather
 *  than a dead PC: opening a stream pulled from the phone keeps VLC busy far longer than the
 *  2 s poll, and five counted misses in that stretch killed the bar exactly when it was wanted. */
private const val HANDBOFF_QUIET_MS = 60_000L
private const val ACTION_MEDIA_REWIND = "com.bingemote.action.REWIND"
private const val ACTION_MEDIA_FAST_FORWARD = "com.bingemote.action.FAST_FORWARD"
private const val ACTION_MEDIA_PLAY_PAUSE = "com.bingemote.action.PLAY_PAUSE"
private const val ACTION_MEDIA_VOL_DOWN = "com.bingemote.action.VOL_DOWN"
private const val ACTION_MEDIA_VOL_UP = "com.bingemote.action.VOL_UP"

class MediaControlsService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    @Volatile private var lastConnectedAt = 0L
    private fun playbackConnected(): Boolean = lastConnectedAt != 0L &&
        android.os.SystemClock.elapsedRealtime() - lastConnectedAt <= 5000 &&
        lastStatus?.suppressPlayback != true
    private var failures = 0
    private val commandEpoch = java.util.concurrent.atomic.AtomicLong()
    private val pollVersion = java.util.concurrent.atomic.AtomicLong()
    private var pendingPlayback = 0
    @Volatile private var destroyed = false
    private val pollMutex = Mutex()
    private var foregroundStarted = false
    // Main-thread lifecycle flag: a Recents-removed task has only borrowed these controls for its live stream.
    private var keptForStreamAfterTaskRemoval = false
    private var lastRender: List<Any?>? = null
    /** The notification id THIS instance currently holds foreground on: the solo id alone,
     *  the stream's shared id while a stream serves. Never changes without an immediate
     *  startForeground re-assert on the new id, so foreground state is never dropped. */
    @Volatile private var fgId = NOTIF_ID
    /** The last card this instance posted, kept so an id migration can re-assert it verbatim. */
    @Volatile private var lastPosted: Notification? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeCtl = this
        if (BuildConfig.DEBUG) { testServiceAlive = true; requestTestPoll = { refreshNow() }; requestObservedPoll = { observer -> scope.launch { pollOnce(observer) } }; observeHeldPoll = { observer -> activePollObserver = observer } }
        // A prior version's session is released when its process is replaced.
        // No new session is created here, so the row cannot supply a media token.
    }

    /** One volume button step (5%). Same contract as the in-app volume row
     * (RemoteState.volumeStep): when the helper answers, drive WINDOWS volume (and
     * unmute only if it was muted); otherwise drive VLC volume, capped at 100%. */
    @Volatile private var lastStatus: VlcStatus? = null
    private var idleAfterRelay = false
    private fun volumeBy(store: Store, delta: Int) {
        scope.launch {
            try {
                if (MediaControlsPlayback.volumeBy(store, delta, lastStatus) { lastStatus = it }) refreshNow()
            } catch (e: Exception) { if (e is CancellationException) throw e }
        }
    }

    private data class RenderedCard(
        val generation: Long,
        val status: VlcStatus,
        val playing: Boolean,
        val skipSec: Int,
        val record: PairedCredential?,
    )
    private val renderedCard = RenderedCardActions<RenderedCard>()
    private val mixerCard = RenderedCardActions<Pair<PairedCredential, Long>>()
    private var observedAt = 0L

    private fun mixerStillCurrent(entry: Pair<PairedCredential, Long>): Boolean = synchronized(this) {
        val store = Store(this)
        !destroyed && store.pairingGeneration == entry.second &&
            android.os.SystemClock.elapsedRealtime() - observedAt <= 5000 &&
            lastStatus?.suppressPlayback == true
    }

    private fun mixerStep(entry: Pair<PairedCredential, Long>, delta: Int) {
        scope.launch {
            try {
                if (!mixerStillCurrent(entry)) return@launch
                val pairing = entry.first
                val volume = HelperClient.volumeGet(pairing.host, pairing.port, pairing.token, pairing)
                if (!mixerStillCurrent(entry)) return@launch
                HelperClient.volumeSet(pairing.host, pairing.port, pairing.token, (volume.volume + delta).coerceIn(0, 100), pairing)
                if (volume.mute && mixerStillCurrent(entry))
                    HelperClient.volumeMute(pairing.host, pairing.port, pairing.token, false, pairing)
            } catch (e: Exception) { if (e is CancellationException) throw e }
        }
    }
    @Volatile private var observedGeneration = -1L

    private fun isCurrentCard(card: RenderedCard): Boolean = synchronized(this) {
        val store = Store(this)
        if (destroyed || !playbackConnected() || store.pairingGeneration != card.generation) return false
        card.status.tapStamp != null && lastStatus?.tapStamp == card.status.tapStamp
    }

    private fun captureCardAction(card: RenderedCard, deltaSec: Int?): (() -> Unit)? {
        val record = card.record ?: return null
        val command = if (deltaSec == null) "command=pl_pause" else Vlc.relativeSeekCommand(deltaSec)
        return action@ {
            if (!isCurrentCard(card)) return@action
            Vlc.sendItemCommand(record, card.status, command, if (deltaSec != null) null else if (card.playing) "pause" else "resume")
        }
    }

    private fun jump(card: RenderedCard, deltaSec: Int) {
        val action = captureCardAction(card, deltaSec) ?: return
        scope.launch {
            try {
                action()
                refreshNow()
            } catch (e: Exception) { if (e is CancellationException) throw e }
        }
    }

    @Synchronized override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (destroyed) return START_NOT_STICKY
        if (!MediaControls.allowed(this)) {
                stopSelf()
            return START_NOT_STICKY
        }
        // A start with no button action is a sync (app opened, movie started): post the bar
        // again even if the text is unchanged, so a swiped-away or lost bar comes back.
        if (MediaControlsPlayback.repostOnSync && intent?.action == null && foregroundStarted) {
            lastRender = null
            val current = lastStatus?.takeIf { playbackConnected() }
            if (current == null) lastConnectedAt = 0L
            postMediaNotification(current != null && lastPlaying, 0, 0, current?.let { Vlc.displayTitle(it) })
        }
        // Enter foreground immediately, before the first network poll.
        if (!foregroundStarted) {
            postMediaNotification(lastPlaying, 0, 0, null)
        }
        if (!(BuildConfig.DEBUG && Store(this).demoControls)) {
        if (pollJob?.isActive != true) {
                pollJob = scope.launch {
                while (isActive) {
                    if (!(BuildConfig.DEBUG && disablePeriodicPoll)) pollOnce()
                    delay(2000)
                }
            }
        }
        }
        // Acknowledge the tap independently of command eligibility.
        val recognized = intent?.action in setOf(ACTION_MEDIA_REWIND, ACTION_MEDIA_FAST_FORWARD,
            ACTION_MEDIA_PLAY_PAUSE, ACTION_MEDIA_VOL_DOWN, ACTION_MEDIA_VOL_UP)
        if (recognized) tick()
        // A suppressed item has no transport or VLC-volume fallback. Its optional mixer-only
        // action is resolved from the rendered token, and drives the independent Windows endpoint.
        if (intent?.action == ACTION_MEDIA_VOL_DOWN || intent?.action == ACTION_MEDIA_VOL_UP) {
            val token = intent.data?.schemeSpecificPart
            if (token != null) {
                val entry = mixerCard.resolve(token)
                if (entry != null && mixerStillCurrent(entry)) mixerStep(entry, if (intent.action == ACTION_MEDIA_VOL_UP) 5 else -5)
                return START_STICKY
            }
        }
        // Disconnected Play still cannot send a command or change playback state.
        if (recognized && (!playbackConnected() || lastStatus?.suppressPlayback == true)) return START_STICKY
        val card = when (intent?.action) {
            ACTION_MEDIA_REWIND, ACTION_MEDIA_FAST_FORWARD, ACTION_MEDIA_PLAY_PAUSE ->
                renderedCard.resolve(intent.data?.schemeSpecificPart)?.takeIf(::isCurrentCard) ?: return START_STICKY
            else -> null
        }
        if (recognized) { commandEpoch.incrementAndGet(); pollVersion.incrementAndGet() }
        when (intent?.action) {
            // Both skips use the primary interval, matching the in-app controls.
            // One Store per tap (was two constructions per expression); lifetime and
            // initialization are unchanged - built here on Main per command, as before.
            ACTION_MEDIA_REWIND -> { jump(checkNotNull(card), -card.skipSec); return START_STICKY }
            ACTION_MEDIA_FAST_FORWARD -> { jump(checkNotNull(card), card.skipSec); return START_STICKY }
            ACTION_MEDIA_PLAY_PAUSE -> {
                //  the glyph used to wait for VLC's answer (1-2 s on a
                // busy player). Flip on receipt for instant feedback. If the command
                // never lands, revert - but only when no newer bar action superseded
                // this press (a late failure must not stomp a later flip). The 2 s
                // poll reconciles any remaining divergence with the PC's real state.
                val captured = checkNotNull(card)
                val prev = captured.playing
                val delivery = captureCardAction(captured, null) ?: return START_STICKY
                pendingPlayback++
                val epochAtPress = commandEpoch.get()
                lastPlaying = !prev
                try {
                    if (BuildConfig.DEBUG && throwPlaybackPost) throw IllegalStateException("Forced notification post failure")
                    postMediaNotification(lastPlaying, 0, 0, lastStatus?.takeIf { playbackConnected() }?.let { Vlc.displayTitle(it) })
                } catch (t: Throwable) {
                    pendingPlayback--
                    pollVersion.incrementAndGet()
                    lastPlaying = prev
                    if (BuildConfig.DEBUG) { playbackPostFailure?.invoke(); playbackCompleted?.invoke(pendingPlayback) }
                    refreshNow()
                    return START_STICKY
                }
                // Register completion before starting: cancellation before coroutine
                // entry must release the pending count too, not only body finally.
                val completionObserver = if (BuildConfig.DEBUG) playbackCompleted else null
                val deliveryObserver = if (BuildConfig.DEBUG) beforePlaybackDelivery else null
                val playbackJob = try { scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    try {
                        deliveryObserver?.invoke()
                        delivery()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        synchronized(this@MediaControlsService) {
                            if (!destroyed && epochAtPress == commandEpoch.get()) {
                                lastConnectedAt = 0L
                                lastPlaying = prev
                                postMediaNotification(prev, 0, 0, lastStatus?.takeIf { playbackConnected() }?.let { Vlc.displayTitle(it) })
                            }
                        }
                    }
                } } catch (t: Throwable) {
                    pendingPlayback--
                    pollVersion.incrementAndGet()
                    lastPlaying = prev
                    refreshNow()
                    return START_STICKY
                }
                playbackJob.invokeOnCompletion {
                    val remaining = synchronized(this@MediaControlsService) {
                        pendingPlayback--
                        pollVersion.incrementAndGet()
                        pendingPlayback
                    }
                    completionObserver?.invoke(remaining)
                    refreshNow()
                }
                if (BuildConfig.DEBUG && cancelBeforePlaybackStart) playbackJob.cancel()
                else playbackJob.start()
                return START_STICKY
            }
            ACTION_MEDIA_VOL_DOWN -> { volumeBy(Store(this), -Vlc.VOLUME_STEP); return START_STICKY }
            ACTION_MEDIA_VOL_UP -> { volumeBy(Store(this), Vlc.VOLUME_STEP); return START_STICKY }
        }
        if (BuildConfig.DEBUG && Store(this).demoControls) { seedDemo(); return START_STICKY }
        return START_STICKY
    }

    @Volatile private var lastPlaying = false
    private fun refreshNow() { if (!destroyed) scope.launch { pollOnce() } }

    /**  short confirmation tick on each bar button press. Honors
     * the app's "Vibrate on press" setting AND the system haptic-feedback switch;
     * the notification channel itself never vibrates, and the status poll path
     * never calls this. */
    // HAPTIC_FEEDBACK_ENABLED is deprecated with no per-app replacement; honoring the
    // system haptic switch is the intended behavior here.
    @Suppress("DEPRECATION")
    private fun tick() {
        try {
            if (!Store(this).haptics) return
            if (android.provider.Settings.System.getInt(contentResolver,
                    android.provider.Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 1) return
            performTick(this)
        } catch (_: Exception) { }
    }

    companion object {
        /** Test seam: instrumented tests substitute a recorder; production vibrates. */
        // The AudioAttributes overload is the only vibrate path on API < 33; the
        // VibrationAttributes path above is used on 33+.
        @Suppress("DEPRECATION")
        internal var performTick: (Context) -> Unit = { ctx ->
            val vibrator = ctx.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
            val effect = android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_CLICK)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                vibrator?.vibrate(effect, android.os.VibrationAttributes.Builder()
                    .setUsage(android.os.VibrationAttributes.USAGE_TOUCH).build())
            } else {
                vibrator?.vibrate(effect, android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            }
        }

        /** Test seam: instrumented tests watch every real bar post (true = play glyph). */
        internal var observeRenderedPlay: ((android.app.PendingIntent?) -> Unit)? = null
        internal var postProbe: ((Boolean) -> Unit)? = null

        /** The live instance, if any: stream-side peer calls resolve through this so a callback
         *  meant for a destroyed instance can never reach it (cleared first in onDestroy). */
        @Volatile private var activeCtl: MediaControlsService? = null

        /** MainActivity.onStart is the only production caller. Actionless service syncs,
         * pending handoffs, and notification actions cannot mark a task as reopened. */
        internal fun activityTaskOpened() {
            activeCtl?.clearTaskRemovalRetention()
        }

        /** The stream just started serving: if this card runs on its solo id, it migrates onto
         *  the stream's shared id so exactly one card shows. No-op when no controls run. */
        internal fun peerStreamStarted() {
            val ctl = activeCtl ?: return
            ctl.migrateToSharedId()
        }

        /** The stream just stopped: if this card rode the shared id, it returns to its solo id
         *  and the leftover shared card is cancelled. No-op when no controls run. */
        internal fun peerStreamStopped() {
            val ctl = activeCtl ?: return
            ctl.onStreamStopped()
        }

        /** True while this service runs foreground (on its solo id, or on the stream's shared
         * id while a stream serves: one visible card, both services foreground). */
        @Volatile var foregroundUp = false
            private set
        /** Debug-only barrier before atomic poll commit, never a production hook. */
        internal var beforePollCommit: (() -> Unit)? = null
        internal var beforePlaybackDelivery: (() -> Unit)? = null
        internal var afterPollAttempt: (() -> Unit)? = null
        internal var observeHeldPoll: (((() -> Unit)) -> Unit)? = null
        internal var beforePollFailure: (() -> Unit)? = null
        internal var pendingPollSkipped: (() -> Unit)? = null
        internal var playbackPostFailure: (() -> Unit)? = null
        internal var throwPlaybackPost = false
        internal var cancelBeforePlaybackStart = false
        @Volatile internal var testServiceAlive = false
        internal var serviceDestroyed: (() -> Unit)? = null
        internal var requestTestPoll: (() -> Unit)? = null
        internal var disablePeriodicPoll = false
        internal var requestObservedPoll: (((() -> Unit)) -> Unit)? = null
        internal var playbackCompleted: ((Int) -> Unit)? = null
        internal var pollCommitted: (() -> Unit)? = null
    }

    @Volatile private var activePollObserver: (() -> Unit)? = null
    /** One immediate retry on a network blip, the same rule the main screen's poll uses: a
     *  single dropped packet or a busy-VLC answer must not count as a give-up strike. A
     *  connect timeout is not a blip - the PC is gone - so it is not retried (would double
     *  the wait). */
    private suspend fun <T> twiceIO(block: () -> T): T = kotlinx.coroutines.withContext(Dispatchers.IO) {
        try { block() }
        catch (e: Vlc.BadAuth) { throw e }
        catch (e: Vlc.ConnectTimeout) { throw e }
        catch (e: HelperClient.ConnectTimeout) { throw e }
        catch (e: Exception) { block() }
    }

    private suspend fun pollOnce(observer: (() -> Unit)? = null) = pollMutex.withLock {
        activePollObserver = observer ?: if (BuildConfig.DEBUG) afterPollAttempt else null
        try { pollBody() } finally {
            val observer = activePollObserver
            activePollObserver = null
            observer?.invoke()
        }
    }
    private fun recordPollFailure(epoch: Long, observer: (() -> Unit)?) {
        observer?.invoke()
        synchronized(this@MediaControlsService) {
            if (destroyed || epoch != pollVersion.get() || pendingPlayback > 0) return
            lastConnectedAt = 0L
            if (lastStatus != null || lastPlaying) {
                lastStatus = null
                lastPlaying = false
                postMediaNotification(false, 0, 0, null)
            }
            // The stretch right after a phone-served hand-off: VLC is busy opening the stream
            // and slow or silent answers are expected, so they cost no strikes. Outside it the
            // give-up rule stands unchanged.
            if (System.currentTimeMillis() - Store(this).lastStreamPlayAt < HANDBOFF_QUIET_MS) return
            // While the phone is serving a movie to the PC, VLC's slow answers are not a dead PC.
            if (MediaControlsStream.active &&
                (MediaControlsPlayback.suppressStrikesWhileServing || keptForStreamAfterTaskRemoval)) return
            failures++
            if (failures >= 5) stopSelf()
        }
    }
    private suspend fun pollBody() {
        // 1.12.4: guard the WHOLE body. On 1.12.3 only the VLC call was protected, so
        // one bad state push or notification post threw out of the poll coroutine and
        // killed the service silently - the bar simply vanished.
        try {
            val store = Store(this)
            if (!store.lockScreenControls || !MediaControlsPlayback.configured(store)) {
                        stopSelf()
                return
            }
            val epoch = synchronized(this@MediaControlsService) {
                if (destroyed) return
                if (pendingPlayback > 0) {
                    if (BuildConfig.DEBUG) pendingPollSkipped?.invoke()
                    return
                }
                pollVersion.get()
            }
            val failureObserver = if (BuildConfig.DEBUG) beforePollFailure else null
            val commitObserver = if (BuildConfig.DEBUG) beforePollCommit else null
            val committedObserver = if (BuildConfig.DEBUG) pollCommitted else null
            val queryGeneration = store.pairingGeneration
            val playback = MediaControlsPlayback.statusQuery(store)
            val st = try {
                if (playback.retry) twiceIO(playback.status) else playback.status()
            } catch (e: Vlc.BadAuth) {
                // The one automatic heal: adopt the PC's current password once; never push ours.
                if (playback.heal()) return
                recordPollFailure(epoch, failureObserver)
                return
            } catch (e: Exception) { if (e is CancellationException) throw e;
                recordPollFailure(epoch, failureObserver)
                return
            }
            if (epoch != pollVersion.get()) return
            commitObserver?.invoke()
            // One monitor protects epoch validation, state mutation and the post.
            // onStartCommand takes the same monitor before its epoch bump/flip.
            synchronized(this@MediaControlsService) {
                if (destroyed || epoch != pollVersion.get() || pendingPlayback > 0) return
                if (store.pairingGeneration != queryGeneration) return
                observedGeneration = queryGeneration
                failures = 0
                lastConnectedAt = android.os.SystemClock.elapsedRealtime()
                observedAt = lastConnectedAt
                if (st.state.equals("stopped", true)) {
                    idleAfterRelay = idleAfterRelay || lastStatus?.relayOwned != null
                } else {
                    idleAfterRelay = false
                }
                if (st.suppressPlayback || idleAfterRelay) {
                    lastConnectedAt = 0L
                    lastStatus = st
                    lastPlaying = false
                    postMediaNotification(false, 0, 0, null)
                    return
                }
                val playing = st.playing
                lastStatus = st
                lastPlaying = playing
                // Phone-served playbacks show the remembered hand-off name, not VLC's
                // relay id or the file's embedded tag.
                postMediaNotification(playing, st.timeSec, st.lengthSec, Vlc.displayTitle(st))
                committedObserver?.invoke()
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            }
    }

    // Debug-only visual seed; real button behavior is exercised against a stub PC.
    private fun seedDemo() {
        postMediaNotification(true, 2052, 6624, "demo.mkv")
    }

    @Synchronized private fun postMediaNotification(playing: Boolean, timeSec: Long, lengthSec: Long, title: String?) {
        if (destroyed) return
        val config = resources.configuration
        val inactive = !playing && title.isNullOrBlank() && lastConnectedAt == 0L
        val store = Store(this)
        val status = lastStatus?.takeIf { !inactive && playbackConnected() && !it.suppressPlayback && !it.state.equals("stopped", true) }
        val record = if (status?.tapStamp != null && store.pairingGeneration == observedGeneration)
            store.folderPickerRecord()?.takeIf { it.second == observedGeneration }?.first else null
        val mixer = if (inactive && lastStatus?.suppressPlayback == true && observedAt != 0L &&
            android.os.SystemClock.elapsedRealtime() - observedAt <= 5000)
            store.folderPickerRecord()?.takeIf { it.second == observedGeneration } else null
        val card = status?.takeIf { record != null }?.let {
            RenderedCard(observedGeneration, it, playing, store.skipMainSec, record)
        }
        val key = listOf(playing, title, inactive, store.skipMainSec, config.uiMode, resources.displayMetrics.densityDpi,
            card?.status?.tapStamp, card?.generation, card?.status?.inputUrl, mixer?.second)
        if (foregroundStarted && key == lastRender) return
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
            )
        }
        val cardToken = renderedCard.prepare(card)
        val mixerToken = mixerCard.prepare(mixer)
        val openApp = android.app.PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        fun serviceIntent(action: String, token: String?) = android.app.PendingIntent.getService(
            this, action.hashCode(), Intent(this, MediaControlsService::class.java).setAction(action).apply {
                if (token != null) data = android.net.Uri.fromParts("playback-card", token, null)
            }, android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val dm = resources.displayMetrics.density
        fun px(dp: Int) = (dp * dm + 0.5f).toInt()
        val skipSec = store.skipMainSec
        val row = android.widget.RemoteViews(packageName, R.layout.notification_controls)
        val labels = listOf("Back $skipSec seconds", "Volume down", if (playing) "Pause" else "Play", "Volume up", "Forward $skipSec seconds")
        val ids = listOf(R.id.btn_rewind, R.id.btn_vol_down, R.id.btn_play_pause, R.id.btn_vol_up, R.id.btn_forward)
        val actions = listOf(ACTION_MEDIA_REWIND, ACTION_MEDIA_VOL_DOWN, ACTION_MEDIA_PLAY_PAUSE, ACTION_MEDIA_VOL_UP, ACTION_MEDIA_FAST_FORWARD)
        // One shared content box per glyph (NotificationArt.forBar) keeps the edge
        // gaps between buttons perfectly even in the equal-weight slots.
        val big = px(48)
        val barPx = px(36)
        val icons = listOf(NotificationArt.forBar(NotificationArt.skip(big, false, skipSec.toString()), barPx), NotificationArt.forBar(NotificationArt.volumeDown(big), barPx),
            NotificationArt.forBar(if (playing) NotificationArt.pause(big) else NotificationArt.play(big), barPx), NotificationArt.forBar(NotificationArt.volumeUp(big), barPx),
            NotificationArt.forBar(NotificationArt.skip(big, true, skipSec.toString()), barPx))
        val dark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val tint = if (dark) android.graphics.Color.WHITE else android.graphics.Color.rgb(38, 38, 45)
        ids.indices.forEach { i ->
            val bitmap = icons[i].copy(android.graphics.Bitmap.Config.ARGB_8888, true)
            val paint = android.graphics.Paint().apply {
                colorFilter = android.graphics.PorterDuffColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_IN)
            }
            android.graphics.Canvas(bitmap).drawBitmap(icons[i], 0f, 0f, paint)
            row.setImageViewBitmap(ids[i], bitmap)
            row.setContentDescription(ids[i], labels[i])
            val independentVolume = actions[i] == ACTION_MEDIA_VOL_DOWN || actions[i] == ACTION_MEDIA_VOL_UP
            if (mixerToken != null && !independentVolume)
                row.setViewVisibility(ids[i], android.view.View.INVISIBLE)
            if (independentVolume && (!inactive || mixerToken != null))
                row.setOnClickPendingIntent(ids[i], serviceIntent(actions[i], mixerToken))
            else if (cardToken != null)
                row.setOnClickPendingIntent(ids[i], serviceIntent(actions[i], cardToken))
        }
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bingemote)
            .setContentTitle(title?.ifBlank { null } ?: if (inactive) "Playback remote" else "Playing")
            .setContentText(if (mixerToken != null) "PC volume" else "Playback remote")
            .setContentIntent(openApp)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .apply { if (!inactive || mixerToken != null) setCustomContentView(row) }
            //  no expanded form - the big view repeated the same row,
            // so the shade offered a pointless expand arrow. Collapsed-only: one fixed
            // row. (OEM shades may still decorate; validated on the CI profile.)
            .apply { if (!inactive || mixerToken != null) setStyle(Notification.DecoratedCustomViewStyle()) }
            .apply {
                if (android.os.Build.VERSION.SDK_INT >= 36) {
                    // Android 16's promoted-ongoing ("Live Update") surface has an
                    // explicit opt-out; compileSdk predates the constant, so reflect.
                    try {
                        Notification.Builder::class.java
                            .getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType ?: Boolean::class.java)
                            .invoke(this, false)
                    } catch (_: Exception) { }
                }
            }
            .build()
        postProbe?.invoke(playing)
        lastPosted = n
        if (foregroundStarted) {
            nm.notify(fgId, n)
        } else {
            // One card only (the owner's standing ask): while a phone stream serves, this card
            // rides the STREAM service's notification id - the stream service already holds
            // foreground on that id for its whole lifetime, so both services share one visible
            // card and neither ever drops foreground state. Alone, this service keeps its own id.
            fgId = if (MediaControlsStream.active) MediaControlsStream.notificationId else NOTIF_ID
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                startForeground(fgId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(fgId, n)
            }
        }
        foregroundStarted = true
        foregroundUp = true
        if (fgId == MediaControlsStream.notificationId) {
            // Pure observability on the stream side; the shared card is already posted above.
            MediaControlsStream.attached()
        }
        renderedCard.commit(cardToken, card)
        mixerCard.commit(mixerToken, mixer)
        if (BuildConfig.DEBUG) observeRenderedPlay?.invoke(cardToken?.let { serviceIntent(ACTION_MEDIA_PLAY_PAUSE, it) })
        lastRender = key
    }

    /** A stream started while this card runs on the solo id: migrate onto the shared id so the
     *  shade keeps exactly one card. Re-assert FIRST on the new id (a foreground-to-foreground
     *  update, always allowed while this service is foreground), then cancel the old id - at no
     *  instant is this service without a posted foreground card. */
    @Synchronized private fun migrateToSharedId() {
        if (destroyed || !foregroundStarted || fgId != NOTIF_ID) return
        val n = lastPosted ?: return
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(MediaControlsStream.notificationId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(MediaControlsStream.notificationId, n)
        }
        fgId = MediaControlsStream.notificationId
        getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        MediaControlsStream.attached()
    }

    /** The stream stopped while this card rode the shared id: return to the solo id. Same order
     *  as the migration - re-assert on the new id first, then cancel the leftover on the old id. */
    @Synchronized private fun migrateToSoloId() {
        if (destroyed || !foregroundStarted || fgId != MediaControlsStream.notificationId) return
        val n = lastPosted ?: return
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, n)
        }
        fgId = NOTIF_ID
        getSystemService(NotificationManager::class.java).cancel(MediaControlsStream.notificationId)
    }

    @Synchronized private fun clearTaskRemovalRetention() {
        if (!destroyed) keptForStreamAfterTaskRemoval = false
    }

    @Synchronized private fun onStreamStopped() {
        if (destroyed) return
        if (keptForStreamAfterTaskRemoval) stopSelf() else migrateToSoloId()
    }

    @Synchronized override fun onTaskRemoved(rootIntent: Intent?) {
        val store = Store(this)
        keptForStreamAfterTaskRemoval = MediaControlsStream.active && foregroundStarted &&
            fgId == MediaControlsStream.notificationId && store.lockScreenControls &&
            MediaControls.allowed(this) && MediaControlsPlayback.configured(store)
        // Never start a new service from Recents. Keep the already-running shared card and
        // let the existing poll and item guards continue to decide which actions are allowed.
        if (keptForStreamAfterTaskRemoval) refreshNow() else stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        synchronized(this) {
            destroyed = true
            pollVersion.incrementAndGet()
            commandEpoch.incrementAndGet()
        }
        // Unregister FIRST: after this line no stream-side peer call can reach this instance.
        if (activeCtl === this) activeCtl = null
        foregroundUp = false
        val wasShared = fgId == MediaControlsStream.notificationId
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (wasShared) {
            // The remove above took the shared card with it; the stream service, still holding
            // foreground on that id for its whole lifetime, re-asserts its own card now - a
            // foreground-to-foreground update, never a background promotion.
            MediaControlsStream.detached()
        }
        scope.cancel()
        super.onDestroy()
        if (BuildConfig.DEBUG) { testServiceAlive = false; requestTestPoll = null; requestObservedPoll = null; observeHeldPoll = null; serviceDestroyed?.invoke() }
    }
}
