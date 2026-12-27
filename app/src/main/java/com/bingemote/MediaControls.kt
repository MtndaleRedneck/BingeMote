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
    @Volatile private var visibleActivity: android.app.Activity? = null
    @Volatile private var resumedActivity: android.app.Activity? = null
    internal fun activityResumed(activity: android.app.Activity) { resumedActivity = activity }
    internal fun activityPaused(activity: android.app.Activity): Boolean {
        if (resumedActivity !== activity) return false
        resumedActivity = null
        return true
    }
    internal fun isActuallyResumed(activity: android.app.Activity? = null): Boolean =
        resumedActivity != null && (activity == null || resumedActivity === activity)
    internal fun activityStarted(activity: android.app.Activity) { visibleActivity = activity }
    internal fun activityStopped(activity: android.app.Activity) {
        if (visibleActivity === activity) {
            visibleActivity = null
            MediaControlsService.stopIfOnlyDiscovering()
        }
    }
    internal fun canDiscover(): Boolean = visibleActivity != null ||
        (BuildConfig.DEBUG && MediaControlsService.testVisibleDiscovery)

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
        if (!store.lockScreenControls || !(MediaControlsPlayback.configured(store) || demo) || !allowed(context)) {
            context.stopService(i)
        } else if (canDiscover()) {
            // A visible activity may run an ordinary service to discover playback. It is
            // promoted only after a fresh poll proves a useful card; there is no empty FGS.
            try { context.startService(i) } catch (_: IllegalStateException) {
                // The task could have left the foreground at the platform boundary.
            }
        }
    }
}

/** Five-button remote notification. This is NOT a media session: Android owns the
 * notification header, but our RemoteViews owns the controls. Requires ordinary
 * notification permission on Android 13+. Samsung rendering remains unproven. */
private const val NOTIF_ID = 101
private const val CHANNEL_ID = "remote_controls_v1"
private const val EXTRA_RENDER_SERIAL = "com.bingemote.playback_shade.RENDER_SERIAL"
private const val MAX_ISSUED_FRAMES = 96
private const val MAX_SAMPLE_AGE_MS = 5000L
private const val POST_STREAM_CHECK_MS = 5000L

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
        android.os.SystemClock.elapsedRealtime() - lastConnectedAt <= MAX_SAMPLE_AGE_MS &&
        lastStatus?.suppressPlayback != true
    private val commandEpoch = java.util.concurrent.atomic.AtomicLong()
    private val pollVersion = java.util.concurrent.atomic.AtomicLong()
    private var pendingPlayback = 0
    @Volatile private var destroyed = false
    private val pollMutex = Mutex()
    private var foregroundStarted = false
    // Main-thread lifecycle flag: a Recents-removed task has only borrowed these controls for its live stream.
    private var keptForStreamAfterTaskRemoval = false
    private var lastRender: List<Any?>? = null
    private var possibleDismissal = false
    private var actionLifetime = 0L
    private data class VlcResumeEpisode(val epoch: Long, val pausedAt: Long, val deadline: Long)
    private var awaitingVlcResume: VlcResumeEpisode? = null
    private data class IssuedFrame(val card: RenderedCard?, val mixer: MixerCard?, val id: Int,
        val streamGeneration: String?, val optimisticResume: VlcResumeEpisode?)
    private data class Submission(val key: List<Any?>, val id: Int, val serial: Long, val notification: Notification)
    private var submission: Submission? = null
    private var stopFirstRecovery = false
    private var needsFreshFallbackObservation = false
    private var soloClearRequiresFreshPlaying = false
    private var issuedDomain: List<Any?>? = null
    private val issuedFrames = LinkedHashMap<Long, IssuedFrame>()
    private var renderedSerial = 0L // latest attempted logical render, never proof of SystemUI posting
    private var attemptedPlayingSerial = 0L
    private var lastSubmissionAt = 0L
    /** The notification id THIS instance currently holds foreground on: the solo id alone,
     *  the stream's shared id while a stream serves. Never changes without an immediate
     *  startForeground re-assert on the new id, so foreground state is never dropped. */
    @Volatile private var fgId = NOTIF_ID // logical UI state; prototype maps both to one untagged physical key
    private var prototypeSoloForeground = false
    private val prototypeSoloReceipts = PrototypeSoloReceipts()
    private var prototypeTakeoverPending = false
    private var heldStreamGeneration: String? = null
    private data class SharedControlsLease(val generation: String, val serial: Long)
    private var sharedControlsLease: SharedControlsLease? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeCtl = this
        PhoneSwitches.hold(this, "controls")
        if (BuildConfig.DEBUG) { testServiceAlive = true; requestTestPoll = { refreshNow() }; requestObservedPoll = { observer -> scope.launch { pollOnce(observer) } }; observeHeldPoll = { observer -> activePollObserver = observer } }
        // A prior version's session is released when its process is replaced.
        // No new session is created here, so the row cannot supply a media token.
    }

    /** One volume button step (5%). Same contract as the in-app volume row
     * (RemoteState.volumeStep): when the helper answers, drive WINDOWS volume (and
     * unmute only if it was muted); otherwise drive VLC volume, capped at 100%. */
    @Volatile private var lastStatus: VlcStatus? = null
    private fun volumeBy(card: RenderedCard, delta: Int) {
        val acceptedLifetime = actionLifetime
        fun stillCurrent(): Boolean = synchronized(this) {
            acceptedLifetime == actionLifetime && isCurrentCard(card)
        }
        val job = scope.launch {
            try {
                if (!stillCurrent()) return@launch
                val record = card.record ?: return@launch
                if (MediaControlsPlayback.volumeBy(record, delta, ::stillCurrent)) refreshNow()
            } catch (e: Exception) { if (e is CancellationException) throw e }
        }
        if (BuildConfig.DEBUG) job.invokeOnCompletion { volumeCompleted?.invoke() }
    }

    private data class RenderedCard(
        val generation: Long,
        val status: VlcStatus,
        val playing: Boolean,
        val skipSec: Int,
        val record: PairedCredential?,
        val serial: Long = 0L,
    )
    private val renderedCard = RenderedCardActions<RenderedCard>()
    // This is admission for old Play/Pause PendingIntents only. These frames
    // are never used to render, repost, claim an OS receipt, or hold a lease.
    private data class ConfirmedVlcToggle(val card: RenderedCard, val id: Int, val stream: String?, val confirmedAt: Long)
    private var confirmedVlcToggles: Map<String, ConfirmedVlcToggle> = emptyMap()
    // Only a carried Pause and VLC toggles accepted while it is in flight
    // share this IO fence. Main never waits on either the fence or transport.
    private var liveCarriedDispatch: Mutex? = null
    private data class MixerCard(val record: PairedCredential, val generation: Long, val serial: Long = 0L)
    private val mixerCard = RenderedCardActions<MixerCard>()
    private var observedAt = 0L
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // Nonzero only while the ended stream's ID carries a real in-progress check.
    // Main owns its lifetime. The deadline is independent of the poll mutex/network.
    @Volatile private var postStreamCheckUntil = 0L
    @Volatile private var postStreamSuccessorStarting = false // survives check expiry until successor ready/stopped
    private val expirePostStreamCheck = Runnable {
        synchronized(this) { endExpiredPostStreamCheck() }
    }

    private fun clearPostStreamCheck() {
        postStreamCheckUntil = 0L
        mainHandler.removeCallbacks(expirePostStreamCheck)
    }

    private fun postStreamCheckExpired(): Boolean = postStreamCheckUntil != 0L &&
        android.os.SystemClock.elapsedRealtime() >= postStreamCheckUntil

    // Always runs on Main under the service monitor. The scheduled cleanup is
    // not the deadline authority: foreground/binder work can beat its callback.
    private fun endExpiredPostStreamCheck(): Boolean {
        if (!postStreamCheckExpired()) return false
        withdrawCard()
        return true
    }

    private fun admitPostStreamEffect(phase: String): Boolean {
        if (BuildConfig.DEBUG && postStreamCheckUntil != 0L) beforePostStreamEffectForTest?.invoke(phase, postStreamCheckUntil)
        // A successor may hold the shared foreground ID before its server
        // exists. Do not apply an observation while that startup is provisional.
        return !endExpiredPostStreamCheck() && !postStreamSuccessorStarting
    }

    private class PendingPlaying(val commit: (preserveOnly: Boolean) -> Boolean)
    private var pendingPlaying: PendingPlaying? = null // under this service's monitor
    private val reevaluateFreshness = Runnable {
        synchronized(this) {
            val staged = pendingPlaying
            pendingPlaying = null
            val observed = snapshotControlsSerial(getSystemService(NotificationManager::class.java))
            // A queried row is only a hint to preserve an already issued
            // frame, never a receipt or authority to repost after a clear.
            if (staged != null && !possibleDismissal && !stopFirstRecovery &&
                !soloClearRequiresFreshPlaying && !needsFreshFallbackObservation &&
                observed != null && issuedFrames[observed]?.card != null &&
                staged.commit(true)) return@synchronized
            renderCurrent()
        }
    }

    private fun scheduleFreshnessCheck() {
        mainHandler.removeCallbacks(reevaluateFreshness)
        // Polls refresh this deadline without reissuing PendingIntents. Losing the
        // deadline withdraws the card even while a network operation is hung.
        val remaining = MAX_SAMPLE_AGE_MS + 1 - (android.os.SystemClock.elapsedRealtime() - observedAt)
        mainHandler.postDelayed(reevaluateFreshness, remaining.coerceAtLeast(1))
    }

    private fun mixerStillCurrent(entry: MixerCard): Boolean = synchronized(this) {
        val store = Store(this)
        !destroyed && !haltRequested && !possibleDismissal && store.lockScreenControls && MediaControls.allowed(this) &&
            entry.serial > PlaybackCardDismissal.dismissedThrough(this) && store.pairingGeneration == entry.generation &&
            android.os.SystemClock.elapsedRealtime() - observedAt <= MAX_SAMPLE_AGE_MS &&
            lastStatus?.let { it.foreignRelay && cardPlaybackState(it) } == true
    }

    private fun mixerStep(entry: MixerCard, delta: Int) {
        val acceptedLifetime = actionLifetime
        fun stillCurrent(): Boolean = synchronized(this) {
            acceptedLifetime == actionLifetime && mixerStillCurrent(entry)
        }
        scope.launch {
            try {
                if (!stillCurrent()) return@launch
                val pairing = entry.record
                val volume = HelperClient.volumeGet(pairing.host, pairing.port, pairing.token, pairing)
                if (!stillCurrent()) return@launch
                HelperClient.volumeSet(pairing.host, pairing.port, pairing.token, (volume.volume + delta).coerceIn(0, 100), pairing)
                if (volume.mute && stillCurrent())
                    HelperClient.volumeMute(pairing.host, pairing.port, pairing.token, false, pairing)
            } catch (e: Exception) { if (e is CancellationException) throw e }
        }
    }
    @Volatile private var observedGeneration = -1L
    private var observedHostedTicket: HostedShadeWriter.PollTicket? = null

    private fun isCurrentCard(card: RenderedCard): Boolean = synchronized(this) {
        lastStatus?.playing == card.status.playing && sameCurrentCardOwner(card)
    }

    // Called under the service monitor. Ownership alone never authorizes transport:
    // the same item's previous phase can still occupy the shared row.
    private fun sameCurrentCardOwner(card: RenderedCard): Boolean {
        val store = Store(this)
        if (destroyed || haltRequested || possibleDismissal || !foregroundStarted || !playbackConnected() ||
            !store.lockScreenControls || !MediaControls.allowed(this) || store.pairingGeneration != card.generation ||
            card.serial <= PlaybackCardDismissal.dismissedThrough(this)) return false
        return card.status.tapStamp != null && lastStatus?.tapStamp == card.status.tapStamp
    }

    private fun confirmedToggleStillCurrent(toggle: ConfirmedVlcToggle): Boolean = synchronized(this) {
        val card = toggle.card
        val store = Store(this)
        if (toggle.id != fgId || toggle.stream != heldStreamGeneration || toggle.stream != MediaControlsStream.generation() ||
            (toggle.stream != null && MediaControlsStream.stopFirstActive()) ||
            stopFirstRecovery || needsFreshFallbackObservation || soloClearRequiresFreshPlaying ||
            PlaybackCardDismissal.isDismissed(this) ||
            android.os.SystemClock.elapsedRealtime() - toggle.confirmedAt > MAX_SAMPLE_AGE_MS ||
            lastStatus?.inputUrl != card.status.inputUrl || !isCurrentCard(card)) return false
        val (record, generation) = store.folderPickerRecord() ?: return false
        generation == card.generation && record.encode() == card.record?.encode()
    }

    /** A verified Paused -> Playing transition may confirm the exact Pause
     * glyph we already issued while the preceding Play was in flight. No other
     * action on that old card is carried across the authoritative transition. */
    private fun carryConfirmedVlcToggles(card: RenderedCard?, id: Int, stream: String?,
        episode: VlcResumeEpisode): Map<String, ConfirmedVlcToggle> {
        val confirmed = card?.takeIf { it.playing && it.status.playing && it.record != null } ?: return emptyMap()
        val stamp = confirmed.status.tapStamp ?: return emptyMap()
        if (fgId != id || heldStreamGeneration != stream || stream != MediaControlsStream.generation() ||
            possibleDismissal || stopFirstRecovery ||
            PlaybackCardDismissal.isDismissed(this)) return emptyMap()
        val dismissed = PlaybackCardDismissal.dismissedThrough(this)
        val record = checkNotNull(confirmed.record).encode()
        return renderedCard.snapshot().mapNotNull { (token, old) ->
            val oldFrame = issuedFrames[old.serial]
            if (oldFrame == null || oldFrame.card !== old || oldFrame.id != id || oldFrame.optimisticResume !== episode ||
                oldFrame.streamGeneration != stream || old.serial <= dismissed ||
                !old.playing || old.status.playing || old.status.suppressPlayback ||
                old.generation != confirmed.generation || old.status.tapStamp != stamp ||
                old.status.inputUrl != confirmed.status.inputUrl || old.record?.encode() != record) null
            else token to ConfirmedVlcToggle(confirmed.copy(serial = old.serial), oldFrame.id, oldFrame.streamGeneration, observedAt)
        }.toMap()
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
        if (haltRequested) {
            if (intent?.action != null || !MediaControls.canDiscover()) return START_NOT_STICKY
            haltRequested = false
        }
        if (!MediaControls.allowed(this)) {
            withdrawCard()
            haltRequested = true
            stopSelf()
            return START_NOT_STICKY
        }
        val demo = BuildConfig.DEBUG && Store(this).demoControls
        if (!foregroundStarted && !MediaControls.canDiscover() && !demo) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == null && foregroundStarted && !demo) renderCurrent()
        if (!demo && pollJob?.isActive != true) {
            pollJob = scope.launch {
                while (isActive) {
                    if (!(BuildConfig.DEBUG && disablePeriodicPoll)) pollOnce()
                    delay(2000)
                }
            }
        }
        // Only an action belonging to the current card may acknowledge a tap.
        val recognized = intent?.action in setOf(ACTION_MEDIA_REWIND, ACTION_MEDIA_FAST_FORWARD,
            ACTION_MEDIA_PLAY_PAUSE, ACTION_MEDIA_VOL_DOWN, ACTION_MEDIA_VOL_UP)
        val token = intent?.data?.schemeSpecificPart
        // A suppressed item has no transport or VLC-volume fallback. Its optional mixer-only
        // action is resolved from the rendered token, and drives the independent Windows endpoint.
        val volume = intent?.action == ACTION_MEDIA_VOL_DOWN || intent?.action == ACTION_MEDIA_VOL_UP
        if (recognized && volume) {
            val entry = mixerCard.resolve(token)
            if (entry != null && mixerStillCurrent(entry)) {
                noteCardInteraction(entry.serial)
                tick()
                mixerStep(entry, if (intent?.action == ACTION_MEDIA_VOL_UP) 5 else -5)
                return START_NOT_STICKY
            }
        }
        val isToggle = intent?.action == ACTION_MEDIA_PLAY_PAUSE
        var confirmedToggle: ConfirmedVlcToggle? = null
        val card = if (recognized) {
            val regular = renderedCard.resolve(token)?.takeIf { entry ->
                if (!isCurrentCard(entry)) false
                else if (!isToggle || entry.record == null || !entry.playing || entry.status.playing) true
                else {
                    // The ordinary path must not revive an optimistic VLC Pause
                    // rejected by the first authoritative Paused reconciliation.
                    val episode = issuedFrames[entry.serial]?.optimisticResume
                    episode != null && episode === awaitingVlcResume && episode.epoch == commandEpoch.get() &&
                        episode.pausedAt == observedAt && android.os.SystemClock.elapsedRealtime() <= episode.deadline
                }
            }
            val rawCarried = if (regular == null && isToggle && pendingPlayback == 0 && lastPlaying)
                token?.let(confirmedVlcToggles::get) else null
            val carried = rawCarried?.takeIf(::confirmedToggleStillCurrent)
            val current = regular ?: carried?.card
            if (BuildConfig.DEBUG && isToggle) playbackResolutionForTest?.invoke(current != null)
            if (current == null) return START_NOT_STICKY
            confirmedToggle = carried
            // A current or carried toggle supersedes the entire earlier set.
            if (isToggle) confirmedVlcToggles = emptyMap()
            noteCardInteraction(current.serial, carried?.stream ?: issuedFrames[current.serial]?.streamGeneration)
            tick()
            commandEpoch.incrementAndGet()
            pollVersion.incrementAndGet()
            current
        } else null
        when (intent?.action) {
            // Both skips use the primary interval, matching the in-app controls.
            // One Store per tap (was two constructions per expression); lifetime and
            // initialization are unchanged - built here on Main per command, as before.
            ACTION_MEDIA_REWIND -> { jump(checkNotNull(card), -card.skipSec); return START_NOT_STICKY }
            ACTION_MEDIA_FAST_FORWARD -> { jump(checkNotNull(card), card.skipSec); return START_NOT_STICKY }
            ACTION_MEDIA_PLAY_PAUSE -> {
                //  the glyph used to wait for VLC's answer (1-2 s on a
                // busy player). Flip on receipt for instant feedback. If the command
                // never lands, revert - but only when no newer bar action superseded
                // this press (a late failure must not stomp a later flip). The 2 s
                // poll reconciles any remaining divergence with the PC's real state.
                val captured = checkNotNull(card)
                val prev = captured.playing
                val carried = confirmedToggle
                val delivery = captureCardAction(captured, null) ?: return START_NOT_STICKY
                pendingPlayback++
                val epochAtPress = commandEpoch.get()
                awaitingVlcResume = if (!prev && !captured.status.playing && captured.record != null) {
                    VlcResumeEpisode(epochAtPress, observedAt, lastConnectedAt + MAX_SAMPLE_AGE_MS)
                } else null
                lastPlaying = !prev
                try {
                    if (BuildConfig.DEBUG && throwPlaybackPost) throw IllegalStateException("Forced notification post failure")
                    renderCurrent()
                } catch (t: Throwable) {
                    pendingPlayback--
                    pollVersion.incrementAndGet()
                    lastPlaying = prev
                    awaitingVlcResume = null
                    if (BuildConfig.DEBUG) { playbackPostFailure?.invoke(); playbackCompleted?.invoke(pendingPlayback) }
                    refreshNow()
                    return START_NOT_STICKY
                }
                // Register completion before starting: cancellation before coroutine
                // entry must release the pending count too, not only body finally.
                val completionObserver = if (BuildConfig.DEBUG) playbackCompleted else null
                val deliveryObserver = if (BuildConfig.DEBUG) beforePlaybackDelivery else null
                val finalCarryObserver = if (BuildConfig.DEBUG) beforeFinalCarriedDispatchForTest else null
                val fence = if (carried != null) Mutex().also { liveCarriedDispatch = it }
                    else if (captured.record != null) liveCarriedDispatch else null
                fun clearOwnFence() {
                    if (carried != null && liveCarriedDispatch === fence) liveCarriedDispatch = null
                }
                val playbackJob = try { scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    try {
                        deliveryObserver?.invoke()
                        // A later tap accepted before this check invalidates the carried Pause.
                        // If it arrives after the check, it cannot overtake this hand-off on IO.
                        fun deliverWithFinalFence() {
                            if (carried != null) {
                                finalCarryObserver?.invoke()
                                if (!synchronized(this@MediaControlsService) {
                                        epochAtPress == commandEpoch.get() && confirmedToggleStillCurrent(carried)
                                    }) return
                            }
                            delivery()
                        }
                        if (fence != null) fence.withLock { deliverWithFinalFence() } else deliverWithFinalFence()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                            synchronized(this@MediaControlsService) {
                                if (!destroyed && epochAtPress == commandEpoch.get()) {
                                    lastPlaying = prev
                                    awaitingVlcResume = null
                                    renderCurrent()
                                }
                            }
                        }
                    }
                } } catch (t: Throwable) {
                    clearOwnFence()
                    pendingPlayback--
                    pollVersion.incrementAndGet()
                    lastPlaying = prev
                    awaitingVlcResume = null
                    refreshNow()
                    return START_NOT_STICKY
                }
                playbackJob.invokeOnCompletion {
                    val remaining = synchronized(this@MediaControlsService) {
                        clearOwnFence()
                        pendingPlayback--
                        pollVersion.incrementAndGet()
                        pendingPlayback
                    }
                    completionObserver?.invoke(remaining)
                    refreshNow()
                }
                if (BuildConfig.DEBUG && cancelBeforePlaybackStart) playbackJob.cancel()
                else playbackJob.start()
                return START_NOT_STICKY
            }
            ACTION_MEDIA_VOL_DOWN -> { volumeBy(checkNotNull(card), -Vlc.VOLUME_STEP); return START_NOT_STICKY }
            ACTION_MEDIA_VOL_UP -> { volumeBy(checkNotNull(card), Vlc.VOLUME_STEP); return START_NOT_STICKY }
        }
        if (BuildConfig.DEBUG && Store(this).demoControls) { seedDemo(); return START_NOT_STICKY }
        return START_NOT_STICKY
    }

    @Volatile private var lastPlaying = false
    @Volatile private var haltRequested = false

    @Synchronized private fun stopDiscovery() {
        if (foregroundStarted || MediaControls.canDiscover()) return
        haltRequested = true
        stopSelf()
    }

    @Synchronized private fun renderCurrent(fromFreshPoll: Boolean = false, confirmingResume: VlcResumeEpisode? = null) {
        val status = lastStatus
        postMediaNotification(lastPlaying, status?.let { Vlc.displayTitle(it) }, fromFreshPoll = fromFreshPoll,
            confirmingResume = confirmingResume)
    }
    private fun refreshNow() { if (!destroyed && !haltRequested) scope.launch { pollOnce() } }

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
        internal var beforePostStreamEffectForTest: ((String, Long) -> Unit)? = null
        internal var postStreamExpiryForTest: ((Long, Long, Boolean) -> Unit)? = null

        /** The live instance, if any: stream-side peer calls resolve through this so a callback
         *  meant for a destroyed instance can never reach it (cleared first in onDestroy). */
        @Volatile private var activeCtl: MediaControlsService? = null
        internal fun awaitingPostStream(): Boolean =
            activeCtl?.let { it.postStreamCheckUntil != 0L || it.postStreamSuccessorStarting } == true

        /** MainActivity.onStart is the only production caller. Actionless service syncs,
         * pending handoffs, and notification actions cannot mark a task as reopened. */
        internal fun activityTaskOpened() {
            activeCtl?.clearTaskRemovalRetention()
        }

        internal fun stopIfOnlyDiscovering() { activeCtl?.stopDiscovery() }
        internal fun testRemoveTask() {
            if (BuildConfig.DEBUG) activeCtl?.onTaskRemoved(null)
        }
        @Volatile internal var testVisibleDiscovery = false
        @Volatile internal var deleteDispositionForTest: ((Boolean) -> Unit)? = null
        @Volatile internal var suppressPlayingSubmissionForTest = false
        internal fun renderActionlessForTest() { if (BuildConfig.DEBUG) activeCtl?.renderCurrent() }
        @Volatile internal var includeQueuedControlsForTest = false
        @Volatile internal var beforeFinalHostedPhaseSnapshotForTest: (() -> Unit)? = null
        @Volatile internal var testHideHostedSnapshot = false
        @Volatile internal var testReplaceHostedSnapshot: Long? = null
        @Volatile internal var testInterceptSoloFrame: ((Notification) -> Boolean)? = null
        @Volatile internal var issuedFrameLimitForTest = MAX_ISSUED_FRAMES
        internal fun confirmedCardDismissal(render: PlaybackCardDismissal.DismissedRender) {
            val ctl = activeCtl
            if (ctl != null) ctl.onConfirmedCardDismissal(render)
            else render.streamGeneration?.let { MediaControlsStream.beginStopFirst(it, render.serial) }
        }

        internal fun peerStopFirstFinished(generation: String, requirePlaying: Boolean, newerInteraction: Boolean) {
            if (MediaControlsStream.generation() == generation) {
                activeCtl?.onStopFirstFinished(requirePlaying, newerInteraction)
            }
        }

        /** The stream just started serving: if this card runs on its solo id, it migrates onto
         *  the stream's shared id so exactly one card shows. No-op when no controls run. */
        internal fun prototypePrepareStreamTakeover() { activeCtl?.prepareStreamTakeover() }
        internal fun hostedVisibleReopen(generation: String) { activeCtl?.onHostedVisibleReopen(generation) }
        internal fun prototypeEpisodeChanged(generation: String, poll: Boolean) { activeCtl?.onPrototypeEpisodeChanged(generation, poll) }
        internal fun prototypeCanAcceptSoloDelete(serial: Long) = activeCtl?.acceptsCurrentSoloDelete(serial) == true

        internal fun peerStreamStarted() {
            val ctl = activeCtl ?: return
            ctl.migrateToSharedId()
        }

        /** The stream just stopped: if this card rode the shared id, it returns to its solo id
         *  and the leftover shared card is cancelled. No-op when no controls run. */
        internal fun peerStreamStopped(wasServing: Boolean) {
            val ctl = activeCtl ?: return
            ctl.onStreamStopped(wasServing)
        }

        internal fun peerStreamReady() { activeCtl?.onStreamReady() }

        /** True while this service runs foreground (on its solo id, or on the stream's shared
         * id while a stream serves: one visible card, both services foreground). */
        @Volatile var foregroundUp = false
            private set
        /** Debug-only barrier before atomic poll commit, never a production hook. */
        internal var beforePollCommit: (() -> Unit)? = null
        internal var beforePlaybackDelivery: (() -> Unit)? = null
        @Volatile internal var playbackResolutionForTest: ((Boolean) -> Unit)? = null
        @Volatile internal var beforeFinalCarriedDispatchForTest: (() -> Unit)? = null
        // Only shortens the predecessor deadline for the queued-commit test.
        @Volatile internal var clampPreviousPauseDeadlineForTest: Long? = null
        internal var afterPollAttempt: (() -> Unit)? = null
        internal var observeHeldPoll: (((() -> Unit)) -> Unit)? = null
        internal var beforePollFailure: (() -> Unit)? = null
        @Volatile internal var pollFailureAppliedForTest: (() -> Unit)? = null
        @Volatile internal var beforeLockedNegativeRenderForTest: (() -> Unit)? = null
        @Volatile internal var beforeVerifiedExpiryScopeForTest: (() -> Unit)? = null
        @Volatile internal var beforeBadAuthRepair: (() -> Unit)? = null
        @Volatile internal var badAuthRepairAdmitted: (() -> Unit)? = null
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
        internal var volumeCompleted: (() -> Unit)? = null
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
    private suspend fun recordPollFailure(epoch: Long, streamGeneration: String?, pairingGeneration: Long,
                                          hostedTicket: HostedShadeWriter.PollTicket?,
                                          store: Store, observer: (() -> Unit)?) {
        observer?.invoke()
        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
            synchronized(this@MediaControlsService) {
                if (destroyed || epoch != pollVersion.get() || pendingPlayback > 0 ||
                    (hostedTicket != null && !MediaControlsStream.prototypePollCurrent(hostedTicket)) ||
                    pairingGeneration != store.pairingGeneration || streamGeneration != MediaControlsStream.generation()) return@synchronized
                // The scoped exclusion covers the final local notification
                // effect too. No blocking transport or suspension runs here.
                val cleared = store.runIfPairingCurrent(pairingGeneration) {
                    if (BuildConfig.DEBUG) beforeLockedNegativeRenderForTest?.invoke()
                    if (!admitPostStreamEffect("negative")) return@runIfPairingCurrent false
                    val checking = postStreamCheckUntil != 0L
                    lastConnectedAt = 0L
                    observedAt = 0L
                    lastStatus = null
                    lastPlaying = false
                    pendingPlaying = null
                    if (checking) withdrawCard() else renderCurrent()
                    !checking || epoch == pollVersion.get()
                } == true
                if (cleared && BuildConfig.DEBUG) pollFailureAppliedForTest?.invoke()
            }
        }
    }
    private suspend fun pollBody() {
        // 1.12.4: guard the WHOLE body. On 1.12.3 only the VLC call was protected, so
        // one bad state push or notification post threw out of the poll coroutine and
        // killed the service silently - the bar simply vanished.
        try {
            val store = Store(this)
            if (!store.lockScreenControls || !MediaControlsPlayback.configured(store)) {
                kotlinx.coroutines.withContext(Dispatchers.Main.immediate) { renderCurrent() }
                return
            }
            val epoch = synchronized(this@MediaControlsService) {
                if (destroyed || haltRequested || postStreamCheckExpired() || postStreamSuccessorStarting) return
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
            val queryStreamGeneration = MediaControlsStream.generation()
            // Capture this before the network request, not when formatting the result. A handoff,
            // clear or lifecycle withdrawal invalidates already in-flight reports.
            val queryHostedTicket = if (MediaControlsStream.hostedPrototypeEnabled() && queryStreamGeneration != null)
                MediaControlsStream.prototypeStartPoll(queryStreamGeneration) ?: return else null
            if (queryHostedTicket != null && !queryHostedTicket.episode.matches(store)) {
                kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                    if (epoch == pollVersion.get()) MediaControlsStream.prototypeEpisodeMismatch(queryHostedTicket, true)
                }
                return
            }
            val playback = MediaControlsPlayback.statusQuery(store, queryGeneration)
            val st = try {
                if (playback.retry) twiceIO(playback.status) else playback.status()
            } catch (e: Vlc.BadAuth) {
                if (queryHostedTicket != null) {
                    recordPollFailure(epoch, queryStreamGeneration, queryGeneration, queryHostedTicket, store, failureObserver)
                    return
                }
                if (BuildConfig.DEBUG) beforeBadAuthRepair?.invoke()
                val admitRepair = kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                    synchronized(this@MediaControlsService) {
                        !destroyed && !haltRequested && epoch == pollVersion.get() && pendingPlayback == 0 &&
                            queryGeneration == store.pairingGeneration && queryStreamGeneration == MediaControlsStream.generation() &&
                            admitPostStreamEffect("auth")
                    }
                }
                if (!admitRepair) return
                if (BuildConfig.DEBUG) badAuthRepairAdmitted?.invoke()
                // The existing pairing-global repair may finish after admission
                // if it still owns the exact pairing. No stale status is reused;
                // we cannot recall helper work already admitted to transport.
                val healed = playback.heal()
                recordPollFailure(epoch, queryStreamGeneration, queryGeneration, queryHostedTicket, store, if (healed) null else failureObserver)
                return
            } catch (e: Exception) { if (e is CancellationException) throw e;
                recordPollFailure(epoch, queryStreamGeneration, queryGeneration, queryHostedTicket, store, failureObserver)
                return
            }
            if (epoch != pollVersion.get()) return
            val observedEpisodeId = st.tapStamp
            val observedOwner = (st.relayOwned == true || queryHostedTicket?.episode?.receiver == null)
            val explicitlyEnded = st.state.equals("stopped", true) || st.state.equals("ended", true) || st.state.equals("error", true)
            if (queryHostedTicket != null && (observedEpisodeId != queryHostedTicket.episode.itemStamp ||
                    !observedOwner || st.suppressPlayback || explicitlyEnded)) {
                val confirmedDifferent = !st.playbackTransition && (explicitlyEnded ||
                    (observedEpisodeId != null && (observedEpisodeId != queryHostedTicket.episode.itemStamp || !observedOwner) &&
                        cardPlaybackState(st)))
                kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                    if (epoch == pollVersion.get()) MediaControlsStream.prototypeEpisodeMismatch(queryHostedTicket, confirmedDifferent)
                }
                return
            }
            val sampledAt = android.os.SystemClock.elapsedRealtime()
            fun observationCurrent(): Boolean = !destroyed && !haltRequested && epoch == pollVersion.get() && pendingPlayback == 0 &&
                store.pairingGeneration == queryGeneration && queryStreamGeneration == MediaControlsStream.generation() &&
                (queryHostedTicket == null || (queryHostedTicket.episode.matches(store) && MediaControlsStream.prototypePollCurrent(queryHostedTicket))) &&
                android.os.SystemClock.elapsedRealtime() - sampledAt <= MAX_SAMPLE_AGE_MS
            val commit: (Boolean) -> Boolean = commit@ { preserveOnly ->
                // Both consumers run on Main under the service monitor. Only
                // complete evidence can replace the old action deadline.
                if (!observationCurrent()) return@commit false
                if (preserveOnly && BuildConfig.DEBUG) beforeVerifiedExpiryScopeForTest?.invoke()
                val installed = store.runIfPairingCurrent(queryGeneration) {
                    if (android.os.SystemClock.elapsedRealtime() - sampledAt > MAX_SAMPLE_AGE_MS) {
                        return@runIfPairingCurrent false
                    }
                    // Consume this resume on the FIRST authoritative commit,
                    // even if it still reports Paused. Another Paused poll or
                    // a later unrelated Playing result cannot renew its action.
                    val confirmingResume = awaitingVlcResume?.takeIf { episode ->
                        val deadline = if (BuildConfig.DEBUG)
                            minOf(episode.deadline, clampPreviousPauseDeadlineForTest ?: episode.deadline) else episode.deadline
                        !preserveOnly && st.playing && !st.suppressPlayback && lastStatus?.playing == false &&
                            observedGeneration == queryGeneration && observedAt == episode.pausedAt &&
                            commandEpoch.get() == episode.epoch && playbackConnected() &&
                            android.os.SystemClock.elapsedRealtime() <= deadline
                    }
                    if (!admitPostStreamEffect("positive")) return@runIfPairingCurrent false
                    val checking = postStreamCheckUntil != 0L
                    awaitingVlcResume = null
                    observedHostedTicket = queryHostedTicket
                    observedGeneration = queryGeneration
                    observedAt = sampledAt
                    lastConnectedAt = if (st.suppressPlayback || !cardPlaybackState(st)) 0L else observedAt
                    lastStatus = st
                    lastPlaying = st.playing && !st.suppressPlayback
                    scheduleFreshnessCheck()
                    if (!preserveOnly) renderCurrent(fromFreshPoll = true, confirmingResume = confirmingResume)
                    // A fresh result ends this particular check exactly once. A
                    // successful solo submission already consumed it. EVERY
                    // other render exit (dismissal, no eligible card, suppression)
                    // withdraws before any observer can report it as applied.
                    if (checking && postStreamCheckUntil != 0L) {
                        if (BuildConfig.DEBUG) beforePostStreamEffectForTest?.invoke("render-exit", postStreamCheckUntil)
                        withdrawCard()
                    }
                    !checking || epoch == pollVersion.get()
                } == true
                if (!installed) return@commit false
                committedObserver?.invoke()
                true
            }
            val staged = synchronized(this) {
                val previous = lastStatus
                val compatible = st.tapStamp != null && st.tapStamp == previous?.tapStamp && st.inputUrl == previous?.inputUrl
                // A successor collected only AFTER the old sample expired
                // can't preserve an old frame. One poll owns this stage slot.
                if (foregroundStarted && issuedFrames.isNotEmpty() && observedGeneration == queryGeneration &&
                    previous?.playing == true && !previous.suppressPlayback && st.playing && !st.suppressPlayback && compatible &&
                    Vlc.displayTitle(previous) == Vlc.displayTitle(st) && playbackConnected() && observationCurrent()) {
                    PendingPlaying(commit).also { pendingPlaying = it }
                } else null
            }
            try {
                commitObserver?.invoke()
                kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                    synchronized(this@MediaControlsService) {
                        if (staged == null || pendingPlaying === staged) {
                            if (pendingPlaying === staged) pendingPlaying = null
                            commit(false)
                        }
                    }
                }
            } finally {
                synchronized(this) { if (staged != null && pendingPlaying === staged) pendingPlaying = null }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
        }
    }

    // Debug-only visual seed; real button behavior is exercised against a stub PC.
    private fun seedDemo() {
        postMediaNotification(true, "demo.mkv", demo = true)
    }

    private fun cardPlaybackState(status: VlcStatus): Boolean =
        status.playing || status.state.equals("paused", true)

    @androidx.annotation.MainThread
    @Synchronized private fun postMediaNotification(playing: Boolean, title: String?, demo: Boolean = false,
        fromFreshPoll: Boolean = false, confirmingResume: VlcResumeEpisode? = null) {
        if (destroyed || haltRequested) return
        val config = resources.configuration
        val store = Store(this)
        if (!store.lockScreenControls || !MediaControls.allowed(this) ||
            !(MediaControlsPlayback.configured(store) || demo)) {
            withdrawCard()
            haltRequested = true
            stopSelf()
            return
        }
        // A routine redraw or the old expiry timer cannot replace the check.
        if (postStreamCheckUntil != 0L && (endExpiredPostStreamCheck() || !fromFreshPoll || demo)) return
        val fresh = observedAt != 0L && android.os.SystemClock.elapsedRealtime() - observedAt <= MAX_SAMPLE_AGE_MS &&
            store.pairingGeneration == observedGeneration
        val status = lastStatus?.takeIf { fresh && playbackConnected() && !it.suppressPlayback && cardPlaybackState(it) }
        val record = if (status?.tapStamp != null)
            store.folderPickerRecord()?.takeIf { it.second == observedGeneration }?.first else null
        val mixer = if (fresh && lastStatus?.let { it.foreignRelay && cardPlaybackState(it) } == true)
            store.folderPickerRecord()?.takeIf { it.second == observedGeneration }?.let { MixerCard(it.first, it.second) } else null
        val card = status?.takeIf { record != null }?.let {
            RenderedCard(observedGeneration, it, playing, store.skipMainSec, record)
        }
        val streamGeneration = MediaControlsStream.generation()
        val prototypeHosted = MediaControlsStream.hostedPrototypeEnabled() && streamGeneration != null
        if (prototypeHosted && (!fromFreshPoll || observedHostedTicket?.let(MediaControlsStream::prototypePollCurrent) != true)) {
            // An authoritative absence can remove the local actions, but a cached positive sample
            // never manufactures a hosted presentation. Unproven handoff stays Serving.
            if (lastStatus == null && lastRender != null) withdrawCard()
            return
        }
        if (prototypeHosted && card != null) observedHostedTicket?.let {
            // An inconclusive/missing result must not masquerade as a verified Paused transition.
            MediaControlsStream.prototypeObservedPlayback(it, card.status.playing)
        }
        if (fromFreshPoll && streamGeneration != null && card != null) {
            val item = listOf("vlc", card.generation, card.status.tapStamp)
            MediaControlsStream.observedPlayback(streamGeneration, SharedStopBudget.VerifiedPlayback(item, card.status.playing))
        }
        if (card == null && mixer == null && !demo) {
            withdrawCard()
            return
        }
        if (!foregroundStarted && !MediaControls.canDiscover() && !demo) {
            stopDiscovery()
            return
        }
        val ongoing = card?.status?.playing == true
        val visiblePause = prototypeHosted && card != null && !ongoing &&
            observedHostedTicket?.let(MediaControlsStream::canRestoreVisiblePause) == true
        val inactive = mixer != null && card == null
        val fgTarget = if (streamGeneration != null) MediaControlsStream.notificationId else NOTIF_ID
        if (!demo && streamGeneration != null && MediaControlsStream.stopFirstActive()) return
        val afterSoloClear = !demo && soloClearRequiresFreshPlaying && PlaybackCardDismissal.isDismissed(this)
        if (afterSoloClear && !ongoing && !visiblePause) {
            withdrawCard()
            return
        }
        val postStreamReplacement = needsFreshFallbackObservation || afterSoloClear
        if (!demo && postStreamReplacement && !fromFreshPoll) return
        val key = listOf(playing, ongoing, title, inactive, store.skipMainSec, config.uiMode, resources.displayMetrics.densityDpi,
            card?.status?.tapStamp, card?.generation, card?.status?.inputUrl, mixer?.generation)
        val nm = getSystemService(NotificationManager::class.java)
        // The ID may still exist as the stream's fallback, which is not our card.
        val observedSerial = snapshotControlsSerial(nm)
        val controlsPresent = lastRender != null && observedSerial != null && !postStreamReplacement &&
            (!prototypeHosted || frameIsActionable(observedSerial))
        val domain = listOf(fgTarget, streamGeneration, card?.status?.tapStamp, card?.generation,
            card?.status?.playing, mixer?.generation)
        if (prototypeHosted && fromFreshPoll && ongoing && lastRender == key && !possibleDismissal &&
            !stopFirstRecovery && !postStreamReplacement && fgId == fgTarget &&
            (observedSerial == null || !frameIsActionable(observedSerial))) {
            val exact = submission?.takeIf { it.key == key && it.id == fgTarget }
            if (exact != null && issuedFrames[exact.serial]?.card?.let(::isCurrentCard) == true &&
                submit(nm, exact.notification, fgTarget, true, true, true)) {
                lastSubmissionAt = android.os.SystemClock.elapsedRealtime()
                return
            }
        }
        // On a verified phase change the previous frame cannot take actions. An
        // exact same-owner snapshot can still account for the row, without
        // granting transport, bypassing the writer, or proving display.
        val exactPhasePredecessor = prototypeHosted && fromFreshPoll && !controlsPresent && card != null &&
            observedSerial != null && observedSerial > 0 && fgId == fgTarget &&
            sharedControlsLease?.let { it.generation == streamGeneration && it.serial == observedSerial } == true &&
            issuedFrames[observedSerial]?.let { frame ->
                frame.id == fgTarget && frame.streamGeneration == streamGeneration &&
                    frame.card?.let { prior -> prior.status.playing != ongoing && sameCurrentCardOwner(prior) } == true
            } == true
        if (!demo && !postStreamReplacement && !stopFirstRecovery && !possibleDismissal && foregroundStarted && lastRender != null &&
            !controlsPresent && !exactPhasePredecessor) {
            // A missing row is ambiguous, but a sample already on this render's
            // stack must not restore it. This is not durable evidence of a swipe.
            possibleDismissal = true
            invalidateDismissedActions()
            return
        }
        if (!demo && stopFirstRecovery && (!fromFreshPoll || (!ongoing && !visiblePause))) return
        if (postStreamReplacement && !prototypeHosted) needsFreshFallbackObservation = false
        if (!demo && prototypeHosted && !ongoing && !visiblePause && controlsPresent && observedSerial != null &&
            observedHostedTicket?.let { MediaControlsStream.keepsPausedRestore(it, observedSerial) } == true) return
        if (!demo && !visiblePause && (possibleDismissal || PlaybackCardDismissal.isDismissed(this))) {
            if (!ongoing) {
                if (controlsPresent || (foregroundStarted && fgId == NOTIF_ID)) withdrawCard() else {
                    clearCardActions()
                    restoreMissingStreamFallback()
                }
                return
            }
            val needsFreshPlaying = possibleDismissal || !controlsPresent ||
                attemptedPlayingSerial <= PlaybackCardDismissal.dismissedThrough(this)
            if (needsFreshPlaying) {
                if (!fromFreshPoll) return
                lastRender = null // rebuild action tokens even if the visual key is unchanged
            }
        }
        val expectedPausedPredecessor = observedSerial.takeIf { exactPhasePredecessor && !ongoing }
        val eligibleResume = confirmingResume?.takeIf { episode ->
            val deadline = if (BuildConfig.DEBUG)
                minOf(episode.deadline, clampPreviousPauseDeadlineForTest ?: episode.deadline) else episode.deadline
            fromFreshPoll && controlsPresent && !postStreamReplacement && !stopFirstRecovery &&
                android.os.SystemClock.elapsedRealtime() <= deadline
        }
        val changingDomain = !demo && issuedDomain != domain
        if (changingDomain) {
            // Target/ID/playback state changes are not cosmetic pressure. Retire
            // obsolete action domains, freeing capacity for one accurate new row.
            val carry = eligibleResume?.let { carryConfirmedVlcToggles(card, fgTarget, streamGeneration, it) }.orEmpty()
            clearCardActions()
            confirmedVlcToggles = carry
            issuedDomain = domain
        }
        val incompatibleRow = !demo && observedSerial != null && !frameIsActionable(observedSerial)
        // A healthy foreground refresh may have submitted a replacement while
        // Android still shows the obsolete row. An actionless render must not
        // stop discovery or tear down the FGS while that replacement is pending.
        if (incompatibleRow && !fromFreshPoll && fgTarget == fgId) return
        val now = android.os.SystemClock.elapsedRealtime()
        // A matching app snapshot is only a dedupe hint, never posted evidence.
        if (!stopFirstRecovery && !incompatibleRow && controlsPresent && foregroundStarted && fgId == fgTarget &&
            key == lastRender && (demo || observedSerial == renderedSerial)) return
        if (!demo && !changingDomain && !stopFirstRecovery && controlsPresent && fgId == fgTarget &&
            key == lastRender && now - lastSubmissionAt < 1500) return
        // Retrying a shed update reuses the immutable frame and its exact delete
        // and action intents. Allocate distinct frames only for real changes.
        val prior = submission?.takeIf { !demo && it.key == key && it.id == fgTarget &&
            it.serial > PlaybackCardDismissal.dismissedThrough(this) && frameIsActionable(it.serial) }
        if (prior != null) {
            postProbe?.invoke(playing)
            if (submit(nm, prior.notification, fgTarget, fromFreshPoll, ongoing, incompatibleRow, expectedPausedPredecessor)) {
                lastSubmissionAt = now
                if (fromFreshPoll && ongoing) {
                    attemptedPlayingSerial = prior.serial
                    soloClearRequiresFreshPlaying = false
                    stopFirstRecovery = false
                    possibleDismissal = false
                }
                lastRender = key
            }
            return
        }
        val frameLimit = if (BuildConfig.DEBUG) issuedFrameLimitForTest else MAX_ISSUED_FRAMES
        if (issuedFrames.size >= frameLimit) {
            // Without receipt evidence no valid older action is safe to evict.
            // Keep the actionable row; real tap/clear or a target change frees space.
            return
        }
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Playback", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
            )
        }
        if (nm.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) {
            withdrawCard()
            return
        }
        val delete = if (demo) null else PlaybackCardDismissal.newAction(this, streamGeneration)
        val serial = delete?.serial ?: 0L
        val publishedCard = card?.copy(serial = serial)
        val publishedMixer = mixer?.copy(serial = serial)
        val cardToken = renderedCard.prepare(publishedCard)
        val mixerToken = mixerCard.prepare(publishedMixer)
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
            val token = if (independentVolume && mixerToken != null) mixerToken else cardToken
            if (token != null) row.setOnClickPendingIntent(ids[i], serviceIntent(actions[i], token))
        }
        val n = Notification.Builder(this, CHANNEL_ID)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setDeleteIntent(delete?.intent)
            .addExtras(android.os.Bundle().apply { putLong(EXTRA_RENDER_SERIAL, serial) })
            .setSmallIcon(R.drawable.ic_stat_bingemote)
            .setContentTitle(if (inactive) "Playback remote" else title?.ifBlank { null } ?: "Playing")
            .setContentText(if (mixerToken != null) "PC volume" else "Playback remote")
            .setContentIntent(openAppIntent())
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setCustomContentView(row)
            //  no expanded form - the big view repeated the same row,
            // so the shade offered a pointless expand arrow. Collapsed-only: one fixed
            // row. (OEM shades may still decorate; validated on the CI profile.)
            .setStyle(Notification.DecoratedCustomViewStyle())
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
        if (!submit(nm, n, fgTarget, fromFreshPoll, ongoing, incompatibleRow, expectedPausedPredecessor)) return
        renderedSerial = serial
        lastSubmissionAt = now
        if (visiblePause) {
            // This is only a submission. The Serving tap did not touch or prove display of these Controls.
            possibleDismissal = false
            stopFirstRecovery = false
            soloClearRequiresFreshPlaying = false
        }
        if (fromFreshPoll && ongoing) {
            attemptedPlayingSerial = serial
            soloClearRequiresFreshPlaying = false
            stopFirstRecovery = false
            possibleDismissal = false
        }
        if (!demo) {
            val optimisticResume = awaitingVlcResume?.takeIf { episode ->
                pendingPlayback > 0 && playing && !ongoing && publishedCard?.record != null &&
                    episode.epoch == commandEpoch.get() && episode.pausedAt == observedAt
            }
            issuedFrames[serial] = IssuedFrame(publishedCard, publishedMixer, fgTarget, streamGeneration, optimisticResume)
            submission = Submission(key, fgTarget, serial, n)
        }
        renderedCard.retain(cardToken, publishedCard)
        mixerCard.retain(mixerToken, publishedMixer)
        if (BuildConfig.DEBUG) observeRenderedPlay?.invoke(cardToken?.let { serviceIntent(ACTION_MEDIA_PLAY_PAUSE, it) })
        lastRender = key
    }

    private fun openAppIntent() = android.app.PendingIntent.getActivity(
        this, 1, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
    )

    private fun submit(nm: NotificationManager, n: Notification, targetId: Int, fromFreshPoll: Boolean,
                       ongoing: Boolean, forceForegroundUpdate: Boolean, expectedPausedPredecessor: Long? = null): Boolean {
        val oldId = fgId
        val wasForeground = foregroundStarted
        val simulateSuppressed = BuildConfig.DEBUG && suppressPlayingSubmissionForTest && fromFreshPoll && ongoing
        // A deliberately shed test update must not consume a live handoff, nor
        // change the foreground ID when the platform received no replacement.
        if (simulateSuppressed && postStreamCheckUntil != 0L) return false
        val prototype = MediaControlsStream.hostedPrototypeEnabled()
        val sharedGeneration = if (targetId == MediaControlsStream.notificationId) MediaControlsStream.generation() else null
        if (prototype && (prototypeTakeoverPending || simulateSuppressed)) return false
        try {
            if (!simulateSuppressed) {
                if (prototype && sharedGeneration != null) {
                    if (!fromFreshPoll || !admitPostStreamEffect("submit")) return false
                    val ticket = observedHostedTicket?.takeIf { it.authority.generation == sharedGeneration } ?: return false
                    val serial = n.extras.getLong(EXTRA_RENDER_SERIAL, 0L)
                    if (BuildConfig.DEBUG && expectedPausedPredecessor != null) beforeFinalHostedPhaseSnapshotForTest?.invoke()
                    val snapshot = snapshotControlsSerial(nm)
                    if (expectedPausedPredecessor != null && (snapshot != expectedPausedPredecessor ||
                            sharedControlsLease?.let { it.generation == sharedGeneration && it.serial == snapshot } != true ||
                            expectedPausedPredecessor <= PlaybackCardDismissal.dismissedThrough(this))) {
                        // The first snapshot accounted for a non-actionable predecessor. If
                        // it no longer accounts for the row, do not admit this fresh Paused
                        // frame. Take the ordinary possible-absence path, not a durable clear.
                        possibleDismissal = true
                        invalidateDismissedActions()
                        return false
                    }
                    val seen = when {
                        snapshot == serial && !forceForegroundUpdate -> HostedShadeWriter.SeenRow.SAME_FRAME
                        !forceForegroundUpdate && snapshot != null && snapshot < serial && frameIsActionable(snapshot) ->
                            HostedShadeWriter.SeenRow.COMPATIBLE_OLDER_FRAME
                        else -> HostedShadeWriter.SeenRow.MISSING_OR_INCOMPATIBLE
                    }
                    if (!MediaControlsStream.prototypePublishControls(ticket, serial, ongoing, seen, n)) return false
                    needsFreshFallbackObservation = false // consume only after the stream writer accepts
                } else {
                    // After hosted ownership ends, an old pause or the Recents task cannot
                    // promote this service again. Wait for visible ordinary discovery instead.
                    if (prototype && !prototypeSoloForeground && !MediaControls.canDiscover()) return false
                    val platformId = MediaControlsStream.platformNotificationId(targetId)
                    if (prototype && prototypeSoloForeground && testInterceptSoloFrame?.invoke(n) == true) {
                        if (!admitPostStreamEffect("submit")) return false
                        // Simulate an admitted update shed by the platform, not a shown notification.
                    } else if (wasForeground && oldId == targetId && !forceForegroundUpdate && (!prototype || prototypeSoloForeground)) {
                        if (!admitPostStreamEffect("submit")) return false
                        nm.notify(platformId, n)
                    } else if (android.os.Build.VERSION.SDK_INT >= 29) {
                        if (!admitPostStreamEffect("submit")) return false
                        startForeground(platformId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                        if (prototype) prototypeSoloForeground = true
                    } else {
                        if (!admitPostStreamEffect("submit")) return false
                        startForeground(platformId, n)
                        if (prototype) prototypeSoloForeground = true
                    }
                }
            }
        } catch (_: IllegalStateException) {
            withdrawCard()
            return false
        } catch (_: SecurityException) {
            withdrawCard()
            return false
        }
        if (prototype && sharedGeneration == null && targetId == NOTIF_ID && prototypeSoloForeground) {
            prototypeSoloReceipts.issued(prototypeSoloOwner(), n.extras.getLong(EXTRA_RENDER_SERIAL, 0L))
        }
        fgId = targetId
        heldStreamGeneration = if (targetId == MediaControlsStream.notificationId) MediaControlsStream.generation() else null
        val generation = heldStreamGeneration
        if (generation == null || sharedControlsLease?.generation != generation) sharedControlsLease = null
        if (!simulateSuppressed && generation != null) {
            val renderSerial = n.extras.getLong(EXTRA_RENDER_SERIAL, 0L)
            // A non-demo serial is only rendered for a verified actionable
            // card: Playing, allowed Paused, or eligible independent mixer.
            // This is local shared ownership, not an OS display receipt.
            if (renderSerial > 0L) sharedControlsLease = SharedControlsLease(generation, renderSerial)
        }
        if (wasForeground && oldId != targetId) {
            clearPostStreamCheck()
            val physicalOld = MediaControlsStream.platformNotificationId(oldId)
            if (physicalOld != MediaControlsStream.platformNotificationId(targetId)) nm.cancel(physicalOld)
        }
        foregroundStarted = true
        foregroundUp = true
        if (fgId == MediaControlsStream.notificationId) MediaControlsStream.attached()
        return true
    }

    @Synchronized private fun onConfirmedCardDismissal(render: PlaybackCardDismissal.DismissedRender) {
        if (destroyed) return
        val serial = render.serial
        if (sharedControlsLease?.let { it.serial == serial && it.generation == render.streamGeneration } == true) {
            // Its authenticated clear already owns recovery. Subsequent
            // ordinary withdrawal is not a second exit of this same row.
            sharedControlsLease = null
        }
        // Any accepted clear fences samples begun before it, even when a
        // queued-looking newer serial leads us to retain that newer row's actions.
        pollVersion.incrementAndGet()
        pruneFramesBefore(serial + 1)
        val streamGeneration = render.streamGeneration
        if (streamGeneration != null && streamGeneration == MediaControlsStream.generation()) {
            if (MediaControlsStream.hostedPrototypeEnabled()) {
                // A receipt can win over a merely attempted newer Paused frame. Fence all its
                // newer pending action tokens too, even though the durable record is the real serial.
                commandEpoch.incrementAndGet()
                clearCardActions()
                sharedControlsLease = null
                possibleDismissal = true
                stopFirstRecovery = true
                MediaControlsStream.beginStopFirst(streamGeneration, serial)
                return
            }
            // A newer validated interaction on this stream is affirmative
            // evidence, unlike a queried row. Do not clobber its Paused controls.
            val hasLiveAction = playbackConnected() || issuedFrames.values.any { frame ->
                frame.mixer?.let(::mixerStillCurrent) == true
            }
            val laterLiveInteraction = fgId == MediaControlsStream.notificationId && hasLiveAction &&
                PlaybackCardDismissal.interactedAfter(this, render)
            if (!laterLiveInteraction) {
                stopFirstRecovery = true
                MediaControlsStream.beginStopFirst(streamGeneration, serial)
            }
            return
        }
        if (!PlaybackCardDismissal.isDismissed(this)) return
        // Includes a genuine shared clear arriving during the streamless gap.
        // A newer submitted-looking serial proves nothing: always fence the
        // next render. Preserve newer eligible Playing actions independently.
        soloClearRequiresFreshPlaying = true
        if (lastStatus?.playing == true && playbackConnected()) return
        possibleDismissal = true
        invalidateDismissedActions()
        if (foregroundStarted) withdrawCard()
    }

    private fun noteCardInteraction(serial: Long, generation: String? = issuedFrames[serial]?.streamGeneration) {
        PlaybackCardDismissal.interacting(this, serial, generation)
        if (!PlaybackCardDismissal.isDismissed(this)) soloClearRequiresFreshPlaying = false
        pruneFramesBefore(serial)
        if (generation != null) MediaControlsStream.interacted(generation, serial)
    }

    @Synchronized private fun onStopFirstFinished(requirePlaying: Boolean, newerInteraction: Boolean) {
        if (destroyed) return
        stopFirstRecovery = requirePlaying
        // An ordinary detach does not write or mimic durable swipe evidence, but
        // no sample started before the end of its shared phase can restore.
        needsFreshFallbackObservation = !newerInteraction
        pollVersion.incrementAndGet()
        if (!newerInteraction && !(BuildConfig.DEBUG && disablePeriodicPoll)) refreshNow()
    }

    private fun pruneFramesBefore(serial: Long) {
        issuedFrames.entries.removeAll { it.key < serial }
        confirmedVlcToggles = confirmedVlcToggles.filterValues { it.card.serial >= serial }
        renderedCard.removeWhere { it.serial < serial }
        mixerCard.removeWhere { it.serial < serial }
        if (submission?.let { it.serial < serial } == true) submission = null
    }

    private fun frameIsActionable(serial: Long): Boolean {
        val frame = issuedFrames[serial] ?: return false
        return frame.card?.let(::isCurrentCard) == true || frame.mixer?.let(::mixerStillCurrent) == true
    }

    private fun invalidateDismissedActions(forceStreamFallback: Boolean = false) {
        pollVersion.incrementAndGet()
        commandEpoch.incrementAndGet()
        val retired = retireSharedControlsLease()
        clearCardActions()
        if (!retired) restoreMissingStreamFallback(forceStreamFallback)
    }

    /** Disappearance/withdrawal ends the local lease together with its
     * actions. A later inconclusive poll cannot end it again. This consumes
     * no durable swipe evidence and does not infer an OS post or dismissal. */
    private fun retireSharedControlsLease(): Boolean {
        val lease = sharedControlsLease ?: return false
        sharedControlsLease = null
        if (fgId != MediaControlsStream.notificationId || lease.generation != MediaControlsStream.generation()) return false
        MediaControlsStream.controlsLeaseEnded(lease.generation, lease.serial)
        return true
    }

    private fun snapshotControlsSerial(nm: NotificationManager): Long? {
        if (BuildConfig.DEBUG && includeQueuedControlsForTest) return renderedSerial
        if (BuildConfig.DEBUG && MediaControlsStream.hostedPrototypeEnabled() && fgId == MediaControlsStream.notificationId) {
            if (testHideHostedSnapshot) return null
            testReplaceHostedSnapshot?.let { return it }
        }
        return nm.activeNotifications.firstOrNull {
            it.packageName == packageName && it.id == MediaControlsStream.platformNotificationId(fgId) && it.tag == null && it.notification.channelId == CHANNEL_ID
        }
            ?.notification?.extras?.getLong(EXTRA_RENDER_SERIAL, -1L)
    }

    private fun clearCardActions() {
        pendingPlaying = null
        actionLifetime++
        renderedCard.commit(null, null)
        awaitingVlcResume = null
        confirmedVlcToggles = emptyMap()
        mixerCard.commit(null, null)
        issuedFrames.clear()
        submission = null
    }

    /** Missing shared controls must not leave a live stream without its own Stop card.
     *  The stream can reassert only its own already-foreground notification. */
    private fun restoreMissingStreamFallback(force: Boolean = false) {
        val generation = heldStreamGeneration ?: return
        if (fgId != MediaControlsStream.notificationId || generation != MediaControlsStream.generation()) return
        val nm = getSystemService(NotificationManager::class.java)
        if (force || nm.activeNotifications.none { it.id == MediaControlsStream.platformNotificationId(fgId) }) MediaControlsStream.detached(generation)
    }

    // Controls may temporarily disappear while a local transfer is live. Leave the
    // shared foreground ID with the stream's own Stop notification, not a placeholder.
    private fun withdrawCard() {
        val checking = postStreamCheckUntil != 0L
        var expiredEpochBefore: Long? = null
        if (checking) {
            if (BuildConfig.DEBUG && !postStreamCheckExpired()) beforePostStreamEffectForTest?.invoke("withdraw", postStreamCheckUntil)
            // Every exit, including a fresh reply that ends in no render,
            // performs the same expiry rollback before discarding the deadline.
            if (postStreamCheckExpired()) {
                if (BuildConfig.DEBUG) expiredEpochBefore = pollVersion.get()
                pollVersion.incrementAndGet()
                needsFreshFallbackObservation = true
                lastConnectedAt = 0L
                observedAt = 0L
                lastStatus = null
                lastPlaying = false
            }
        }
        clearPostStreamCheck()
        // Expiry or loss can withdraw before the main render branch checks for a
        // user-cleared row. Preserve the transient fence before clearing markers.
        if (!possibleDismissal && foregroundStarted && lastRender != null &&
            snapshotControlsSerial(getSystemService(NotificationManager::class.java)) == null) {
            possibleDismissal = true
            invalidateDismissedActions()
        }
        clearCardActions()
        mainHandler.removeCallbacks(reevaluateFreshness)
        if (BuildConfig.DEBUG && expiredEpochBefore != null) postStreamExpiryForTest?.invoke(
            expiredEpochBefore, pollVersion.get(), observedAt == 0L && lastConnectedAt == 0L && lastStatus == null &&
                !lastPlaying && pendingPlaying == null && postStreamCheckUntil == 0L && !mainHandler.hasCallbacks(reevaluateFreshness),
        )
        val hadCard = lastRender != null
        val retiredLease = retireSharedControlsLease()
        lastRender = null
        renderedSerial = 0L
        attemptedPlayingSerial = 0L
        stopFirstRecovery = false
        if (foregroundStarted && fgId == MediaControlsStream.notificationId && MediaControlsStream.active &&
            (!checking || MediaControlsStream.generation() != null)) {
            if (!retiredLease && hadCard) heldStreamGeneration?.let(MediaControlsStream::detached)
            return
        }
        if (foregroundStarted && (!MediaControlsStream.hostedPrototypeEnabled() || prototypeSoloForeground)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            prototypeSoloForeground = false
        }
        foregroundStarted = false
        foregroundUp = false
        fgId = NOTIF_ID
        heldStreamGeneration = null
        if (!MediaControls.canDiscover()) stopDiscovery()
    }

    private fun prototypeSoloOwner(): PrototypeSoloReceipts.Owner {
        val store = Store(this)
        return PrototypeSoloReceipts.Owner(store.pairingGeneration, "VLC")
    }

    @Synchronized private fun acceptsCurrentSoloDelete(serial: Long): Boolean =
        !destroyed && !haltRequested && !prototypeTakeoverPending && fgId == NOTIF_ID &&
            MediaControlsStream.generation() == null && prototypeSoloReceipts.accepts(prototypeSoloOwner(), serial)

    @Synchronized private fun prepareStreamTakeover() {
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        prototypeTakeoverPending = true
        prototypeSoloReceipts.retire()
        pollVersion.incrementAndGet()
        commandEpoch.incrementAndGet()
        clearCardActions()
        lastRender = null
        needsFreshFallbackObservation = true
        if (prototypeSoloForeground) {
            // Do not DETACH: Android may force-post the departed service's queued view.
            // On Main, retire it before the new, independently foreground server asserts 4101.
            stopForeground(STOP_FOREGROUND_REMOVE)
            prototypeSoloForeground = false
        }
    }

    @Synchronized private fun onHostedVisibleReopen(generation: String) {
        if (destroyed || generation != MediaControlsStream.generation() || !MediaControls.isActuallyResumed()) return
        pollVersion.incrementAndGet()
        commandEpoch.incrementAndGet()
        clearCardActions()
        lastRender = null
        observedHostedTicket = null
        needsFreshFallbackObservation = true
        stopFirstRecovery = true
        refreshNow()
    }

    @Synchronized private fun onPrototypeEpisodeChanged(generation: String, poll: Boolean) {
        if (destroyed || generation != MediaControlsStream.generation()) return
        pollVersion.incrementAndGet()
        commandEpoch.incrementAndGet()
        clearCardActions()
        sharedControlsLease = null
        lastRender = null
        lastStatus = null
        lastPlaying = false
        observedAt = 0L
        lastConnectedAt = 0L
        observedHostedTicket = null
        possibleDismissal = false
        stopFirstRecovery = false
        needsFreshFallbackObservation = true
        if (poll && !(BuildConfig.DEBUG && disablePeriodicPoll)) refreshNow()
    }

    @Synchronized private fun migrateToSharedId() {
        if (MediaControlsStream.hostedPrototypeEnabled()) {
            val generation = MediaControlsStream.generation() ?: return
            prototypeTakeoverPending = false
            if (foregroundStarted) {
                fgId = MediaControlsStream.notificationId
                heldStreamGeneration = generation
            }
        }
        if (postStreamCheckUntil != 0L) {
            // The provisional successor holds the same ID, but does not get a
            // new check budget unless it really starts a server and later ends.
            postStreamSuccessorStarting = true
            pollVersion.incrementAndGet()
        } else if (foregroundStarted && fgId == NOTIF_ID) renderCurrent()
    }

    @Synchronized private fun onStreamReady() {
        postStreamSuccessorStarting = false
        if (destroyed || !foregroundStarted || fgId != MediaControlsStream.notificationId) return
        if (postStreamCheckUntil != 0L) {
            if (!endExpiredPostStreamCheck()) clearPostStreamCheck()
            pollVersion.incrementAndGet()
        }
        if (needsFreshFallbackObservation && !(BuildConfig.DEBUG && disablePeriodicPoll)) refreshNow()
    }

    @Synchronized private fun clearTaskRemovalRetention() {
        if (!destroyed) keptForStreamAfterTaskRemoval = false
    }

    private fun showPostStreamCheck(): Boolean {
        val store = Store(this)
        val nm = getSystemService(NotificationManager::class.java)
        if (!store.lockScreenControls || !MediaControls.allowed(this) || !MediaControlsPlayback.configured(store) ||
            (nm.getNotificationChannel(CHANNEL_ID)?.importance ?: NotificationManager.IMPORTANCE_NONE) == NotificationManager.IMPORTANCE_NONE) {
            withdrawCard()
            return false
        }
        val check = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_bingemote)
            .setContentTitle(getString(R.string.pc_playback_check_title))
            .setContentText(getString(R.string.pc_playback_check_text))
            .setContentIntent(openAppIntent())
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setOnlyAlertOnce(true)
            .build()
        // Update the existing foreground ID, not a second notification.
        // The pending check is neither a media render nor a shared lease.
        return submit(nm, check, fgId, fromFreshPoll = false, ongoing = false, forceForegroundUpdate = true)
    }

    @Synchronized private fun onStreamStopped(wasServing: Boolean) {
        if (destroyed || MediaControlsStream.active) return
        postStreamSuccessorStarting = false
        if (keptForStreamAfterTaskRemoval) { stopSelf(); return }
        if (MediaControlsStream.hostedPrototypeEnabled()) {
            // The server has relinquished 4101 first. No Check re-promotion or cached frame.
            prototypeTakeoverPending = false
            clearPostStreamCheck()
            pollVersion.incrementAndGet()
            commandEpoch.incrementAndGet()
            clearCardActions()
            sharedControlsLease = null
            lastRender = null
            renderedSerial = 0L
            attemptedPlayingSerial = 0L
            heldStreamGeneration = null
            stopFirstRecovery = false
            needsFreshFallbackObservation = true
            lastConnectedAt = 0L
            observedAt = 0L
            lastStatus = null
            lastPlaying = false
            foregroundStarted = false
            foregroundUp = false
            fgId = NOTIF_ID
            mainHandler.removeCallbacks(reevaluateFreshness)
            if (!MediaControls.canDiscover()) stopSelf()
            else if (!(BuildConfig.DEBUG && disablePeriodicPoll)) refreshNow()
            return
        }
        if (!wasServing) {
            // A refused or pre-server start may have temporarily posted on 4101.
            // At most restore the old check for its original remaining window.
            if (postStreamCheckUntil != 0L) {
                pollVersion.incrementAndGet()
                if (!endExpiredPostStreamCheck() && showPostStreamCheck() && !(BuildConfig.DEBUG && disablePeriodicPoll)) refreshNow()
            } else if (foregroundStarted && fgId == MediaControlsStream.notificationId) withdrawCard()
            return
        }
        if (fgId == MediaControlsStream.notificationId || stopFirstRecovery) {
            // Never migrate cached pre-stop Playing or retain a dead Stop action.
            stopFirstRecovery = false
            needsFreshFallbackObservation = true
            lastRender = null
            pollVersion.incrementAndGet()
            commandEpoch.incrementAndGet()
            clearCardActions()
            sharedControlsLease = null
            renderedSerial = 0L
            attemptedPlayingSerial = 0L
            lastConnectedAt = 0L
            observedAt = 0L
            lastStatus = null
            lastPlaying = false
            mainHandler.removeCallbacks(reevaluateFreshness)
            if (foregroundStarted && fgId == MediaControlsStream.notificationId) {
                postStreamCheckUntil = android.os.SystemClock.elapsedRealtime() + POST_STREAM_CHECK_MS
                if (!showPostStreamCheck()) return
                if (endExpiredPostStreamCheck()) return
                val remaining = postStreamCheckUntil - android.os.SystemClock.elapsedRealtime()
                mainHandler.postDelayed(expirePostStreamCheck, remaining.coerceAtLeast(1L))
            }
            if (!(BuildConfig.DEBUG && disablePeriodicPoll)) refreshNow()
        }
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
        PhoneSwitches.release(this, "controls")
        synchronized(this) {
            destroyed = true
            prototypeSoloReceipts.retire()
            pollVersion.incrementAndGet()
            commandEpoch.incrementAndGet()
        }
        // Unregister FIRST: after this line no stream-side peer call can reach this instance.
        if (activeCtl === this) activeCtl = null
        foregroundUp = false
        val keepStreamCard = fgId == MediaControlsStream.notificationId && MediaControlsStream.active
        // Do not cancel a different service's live foreground notification. The stream
        // owns the retained ID and will remove it on its own stop.
        if (keepStreamCard) {
            if (!MediaControlsStream.hostedPrototypeEnabled() || prototypeSoloForeground) stopForeground(STOP_FOREGROUND_DETACH)
            // This instance genuinely relinquished a foreground hold; it is
            // a distinct local event even if the platform never showed a row.
            // Only its captured live stream may receive the bounded repair.
            heldStreamGeneration?.let(MediaControlsStream::ownerRelinquished)
        } else if (!MediaControlsStream.hostedPrototypeEnabled() || prototypeSoloForeground) stopForeground(STOP_FOREGROUND_REMOVE)
        prototypeSoloForeground = false
        mainHandler.removeCallbacks(reevaluateFreshness)
        clearPostStreamCheck()
        scope.cancel()
        super.onDestroy()
        if (BuildConfig.DEBUG) { testServiceAlive = false; requestTestPoll = null; requestObservedPoll = null; observeHeldPoll = null; serviceDestroyed?.invoke() }
    }
}
