package com.bingemote

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Live connection to VLC: polls status about once a second while the app is open,
 * rediscovers the PC over UDP when the address goes stale, and turns two failed
 * polls in a row into the error card.
 */
class RemoteState(
    private val app: Context,
    val store: Store,
    private val scope: CoroutineScope,
    // Test seam for the heal probe below: production keeps the real helper call (same IO hop,
    // same swallow - a probe failure must never break the poll); unit tests inject a probe that
    // mutates the store mid-flight to prove the generation fence drops the stale cycle.
    // Test seam for rediscovery admission (Zephyr's RediscoverAdmission: one attempt in flight plus a
    // 60 s gap, so a dead PC cannot mean a UDP broadcast every failed poll). Production keeps the default.
    internal val rediscoverAdmission: RediscoverAdmission = RediscoverAdmission(),
    internal val healKeyChangeProbe: suspend (String) -> Unit = { pcId ->
        withContext(Dispatchers.IO) { runCatching { HelperClient.healKeyChange(pcId) } }
    },
) {
    var status by mutableStateOf<VlcStatus?>(null)
        private set
    /** True while VLC's current item is proven to be another app's phone stream
     *  (VlcStatus.suppressPlayback). Transport commands are dropped while set (volume rides the
     *  PC mixer and stays); any non-foreign status answer clears it. Never set from a guess:
     *  only the helper's explicit "own":false puts it here. */
    @Volatile internal var foreignPlayback = false
        private set
    // The pairing generation that PRODUCED the displayed status (its subtitle track
    // list): a displayed track choice belongs to the listing's pairing, not the tap's.
    // -1L = screenshot-rig demo seed sentinel; null = no provenance (fail closed on use).
    var statusGen by mutableStateOf<Long?>(null)
        private set
    var unreachable by mutableStateOf(false)
        private set

    /** Either service answering proves the PC is reachable, independently of VLC playback.
     *  A helper that ANSWERS 401 (unpaired) is not reachability for any green claim: the PC
     *  refuses this phone, so screens must say so, never "Everything is set up". */
    val pcReachable: Boolean get() = !pairAgain && !unpaired && (!unreachable || (store.helperToken.isNotBlank() && !helperDown))

    /** Status as the home screen presents it. The raw status is the last good poll and
     *  survives a dropped connection so a blip loses nothing; but once the PC is
     *  unreachable (or VLC itself is gone/refused) the seek bar, times and play glyph
     *  must read zero/play instead of that stale playback. The cached status itself stays
     *  for an instant recovery when the connection returns. */
    val shownStatus: VlcStatus?
        get() = if (unreachable || vlcClosed || vlcRefused) null else status

    /** VLC didn't answer but the helper did: the PC is fine, VLC just isn't open.
     *  Seeded from the last-known state so screen entry never flashes the wrong hero text. */
    var vlcClosed by mutableStateOf(store.vlcWasClosed)
        internal set // tests seed it directly; production writes go through setVlcClosed
    /** VLC refused the password and the one automatic heal (the adoption fetch) is spent:
     *  the card says so and points at re-pair or the PC-side setting. */
    var vlcRefused by mutableStateOf(false)
    /** The helper just started VLC: hide the error card while it comes up. */
    var expectingVlc by mutableStateOf(false)
        private set

    private fun setVlcClosed(v: Boolean) {
        vlcClosed = v
        store.vlcWasClosed = v
    }

    /** The helper just started VLC: hide the error card for up to 20s while it comes up. */
    fun expectVlcStarting() {
        expectingVlc = true
        scope.launch {
            kotlinx.coroutines.delay(20_000)
            expectingVlc = false
        }
    }
    var connecting by mutableStateOf(false)
        private set

    /** Local mute: VLC has no mute command, so we send volume 0 and remember where we were. */
    var muted by mutableStateOf(false)
        private set

    /** Windows system volume 0-100 from the helper; null when the helper is unreachable, and VLC volume is used instead. */
    var winVolume by mutableStateOf<Int?>(null)
        private set

    /** True when the helper is paired but not answering, so the volume row fell back to VLC volume. */
    var helperDown by mutableStateOf(false)
        private set
    // The PC answered 401: this phone's pairing was removed. Definitive, not a blip.
    var unpaired by mutableStateOf(false)
    /** The stored pairing can never connect again (old plain-HTTP record or blocked store): pair again. */
    var pairAgain by mutableStateOf(false)
    /** The pairAgain case that is an old PC app: say "update the PC app", not just "pair again". */
    var needsPcUpdate by mutableStateOf(false)
        private set
    /** The newer helper version the PC says is waiting (from /volume/get, every poll).
     *  Non-null while connected with a PC update pending; the home hero shows the note. */
    var pcUpdateVersion by mutableStateOf<String?>(null)
        private set
    /** The PC presented a different security key than the one remembered at pairing. Never cleared by a retry: only a fresh pairing replaces the record. */
    var keyChanged by mutableStateOf(false)
        private set
    // The helper-down NOTICE waits ~5s of continuous failure; the VLC volume
    // fallback (2 strikes) still kicks in immediately - a brief blip falls back
    // quietly without nagging.
    var helperNotice by mutableStateOf(false)
        private set
    private var helperDownAt = 0L
    // The pairing token the notice state above belongs to (see pollOnce).
    private var noticeToken: String? = null
    private var preMuteRaw = 0

    /** Last subtitle track picked in the app, per media title. VLC's status doesn't report the current track on all versions. */
    var pickedSubtitle by mutableStateOf<Int?>(null)

    /** The address the live mouse connection uses. Store.host is plain preferences, so a
     *  rediscovery while the mouse screen is open never recomposes it - publish here instead.
     *  Starts BLANK (B2: no Main secure reads at construction); the init below publishes the
     *  stored address from one locked IO snapshot+generation capture. */
    var liveHost by mutableStateOf(""); private set
    var livePort by mutableStateOf(HelperClient.DEFAULT_PORT); private set
    var liveToken by mutableStateOf(""); private set

    /** Pairing, re-pairing or rediscovery learned an address: open screens reconnect to it. */
    fun publishAddress(host: String, port: Int, token: String) {
        liveHost = host; livePort = port; liveToken = token
    }

    /** Screenshot-rig only: a fake playing video so seek-drag captures show real times. */
    fun debugSeedStatus() {
        // tapStamp: the redesign's mutations (loadSubtitleFile/pickSubtitle) fail closed without
        // one; the debug-seeded status must carry a stamp or every fixture that mutates after
        // seeding silently no-ops. The -1L statusGen sentinel already marks this as rig state.
        if (BuildConfig.DEBUG) { status = VlcStatus("playing", "Demo", 1500, 6624, 128, false, emptyList(), tapStamp = "debug-seed"); statusGen = -1L }
    }

    /** Screenshot-rig only: seeds the PC-update note for the review captures. Never set outside the rig. */
    fun debugSeedPcUpdateNote(version: String?) { if (BuildConfig.DEBUG) pcUpdateVersion = version }

    /** Screenshot-rig only: mock hero note line for the status-notice proposal
     * renders (the proposed E/unpaired subtitle). Never set outside the rig. */
    var mockHeroNote by mutableStateOf<String?>(null)

    /** Screenshot-rig only: force the connection surfaces so captures show the real
     * status UI in each review scenario. */
    fun debugForceStatus(unreachable: Boolean, helperDown: Boolean, helperNotice: Boolean = false, unpaired: Boolean = false) {
        if (BuildConfig.DEBUG) {
            this.unreachable = unreachable; this.helperDown = helperDown
            this.helperNotice = helperNotice; this.unpaired = unpaired
        }
    }

    private var pollJob: Job? = null
    private var lastConnectedAt = 0L
    private var failures = 0
    private var helperFailures = 0
    private var closedPolls = 0
    private var lastMediaKey: String? = null

    private companion object {
        /** Consecutive failed polls before the Disconnected card shows; one success clears it. */
        const val UNREACHABLE_AFTER = 2
    }

    /** One immediate retry on a network blip: a single dropped packet must not count as a failure.
     *  A connect timeout is not a blip - the PC is gone - so it is not retried (would double the wait). */
    private suspend fun <T> twiceIO(block: () -> T): T = withContext(Dispatchers.IO) {
        try { block() }
        catch (e: Vlc.BadAuth) { throw e }
        catch (e: Vlc.ConnectTimeout) { throw e }
        catch (e: HelperClient.ConnectTimeout) { throw e }
        catch (e: Exception) { block() }
    }

    fun start() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                pollOnce()
                delay(1000)
            }
        }
    }

    internal val mouseButtonOwners = MouseButtonOwners()
    internal fun releaseOwnedMouseButtons() {
        val epoch = mouseButtonOwners.invalidate()
        HelperClient.io.execute { mouseButtonOwners.releaseBefore(epoch) }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    suspend fun pollOnce() {
        // ONE locked pairing snapshot per cycle, captured on IO so Main never waits on
        // pairingLock. The storage-free mutation generation brackets the capture AND is
        // re-checked at EVERY async outcome's publish moment below: a re-pair, forget,
        // rediscovery or heal landing anywhere in the cycle drops that outcome - no
        // IO-check-then-unguarded-publish, and no stale outcome applied to a new pairing.
        val gen0 = store.pairingGeneration
        val snap = withContext(Dispatchers.IO) { store.pollSnapshot() }
        if (store.pairingGeneration != gen0) return
        pairAgain = snap.pairAgain
        needsPcUpdate = snap.needsPcUpdate
        // The helper-notice state belongs to the pairing it was learned from: a new
        // or cleared token makes it stale. Reset it here so a re-paired phone never
        // sees "pair again" (or a leftover helper warning) about its NEW pairing.
        // Runs before the isConfigured early-return so a cleared token also resets.
        if (noticeToken != snap.helperToken) {
            noticeToken = snap.helperToken
            unpaired = false
            helperNotice = false
            helperDown = false
            helperFailures = 0
            helperDownAt = 0L
            pcUpdateVersion = null
        }
        // The same four conditions as Store.isConfigured, from the one snapshot; a poisoned
        // store is never configured (no false green from partially-"" reads).
        if (snap.broken || !(store.setupDone && snap.secure && snap.host.isNotBlank() && snap.vlcPassword.isNotBlank())) return
        // Status and Windows volume in parallel: a blocked helper used to stall the whole
        // poll (time and seek bar only updated every ~11s when VLC answered but the helper didn't).
        // While VLC is closed, re-check it every 4th cycle instead of every cycle (fewer
        // dead-end requests); the helper ping still runs every cycle either way.
        val skipVlc = vlcClosed && (closedPolls++ % CmdPolicy.CLOSED_POLL_EVERY != 0)
        // The cycle's VLC target comes from the SAME locked snapshot as the helper identity:
        // an old cycle never consumes a fresh new-pairing target mid-flight.
        val pollRecord = snap.encode?.let(PairedCredential::decode) ?: return
        val vlcDeferred = if (skipVlc) null
            else scope.async { twiceIO { Vlc.statusHeld(pollRecord) } }
        val volDeferred = if (snap.helperToken.isNotBlank())
            scope.async {
                try { twiceIO { HelperClient.volumeGet(snap.host, snap.helperPort, snap.helperToken, expectedRecord = pollRecord) } }
                catch (e: HelperClient.BadToken) { throw e }
                catch (e: HelperClient.KeyChanged) { throw e }
                catch (e: Exception) { null }
            }
        else null
        // The helper's answer counts even when VLC's does not: the volume reading used to
        // be thrown away on the VLC-failure path, leaving the row stuck at its last value.
        if (volDeferred != null) {
            var volBadToken = false; var volKeyChanged = false; var volKeyChangedLocal = false
            val vm = try { volDeferred.await() } catch (e: HelperClient.BadToken) { volBadToken = true; null } catch (e: HelperClient.KeyChanged) { volKeyChanged = true; volKeyChangedLocal = e.localGate; null }
            // Generation re-check at THIS outcome's publish moment: a re-pair/forget/rediscovery
            // completing while the volume call was in flight makes every result above stale.
            if (store.pairingGeneration != gen0) return
            // A latch set by a passing LAN impostor heals when a handshake-only probe sees the stored key again.
            // The probe suspends, so it is bound to THIS cycle's pairing generation: a re-pair, forget or
            // rediscovery landing while the probe is in flight makes its outcome belong to the old pairing.
            // Restore the latch the probe may have cleared and drop the whole stale cycle BEFORE anything
            // below publishes - the same generation fence every other outcome in this cycle already has.
            if (KeyChangeState.isChanged(snap.pcId)) {
                snap.pcId?.let { healKeyChangeProbe(it) }
                if (store.pairingGeneration != gen0) {
                    snap.pcId?.let { KeyChangeState.mark(it) }   // inert when the new pairing has a new pcId; restores the latch when it does not
                    return
                }
            }
            keyChanged = KeyChangeState.isChanged(snap.pcId)   // from the cycle's own snapshot; only a proven stored key lifts it
            if (volBadToken) unpaired = true
            // Only the PC reporting a key change sets this: a LOCAL gate refusal (the latch was set at
            // call time) is stale the moment this cycle's probe lifts the latch - line 237 already
            // reflects a latch that is still set, so a proven heal must not flash "pair again" for a cycle.
            if (volKeyChanged && !volKeyChangedLocal) keyChanged = true
            if (vm != null) {
                helperFailures = 0
                val (displayedMute, remainingGrace) = muteGrace.resolve(gen0, android.os.SystemClock.elapsedRealtime(), vm.mute)
                muteGrace = remainingGrace
                muted = displayedMute
                helperDown = false
                helperDownAt = 0L
                helperNotice = false
                unpaired = false
                // Fresh every successful poll: an installed update drops the note on its own.
                pcUpdateVersion = vm.updateVersion
                // Trust the phone's own taps briefly: the poll doesn't overwrite a volume
                // change that is still landing (that overwrite made the number jump back).
                if (System.currentTimeMillis() - localVolumeAt > 1500) winVolume = vm.volume
            } else {
                val health = helperPollMiss(helperFailures, helperDownAt, helperDown, unpaired,
                    System.currentTimeMillis())
                helperFailures = health.misses
                helperDownAt = health.downAt
                helperDown = health.down
                if (health.misses >= 2) winVolume = null
                helperNotice = health.showNotice
            }
        } else winVolume = null
        // A cached VLC-closed state must not mask a subsequent loss of the PC.
        // Helper liveness is checked on every poll, including the skipped VLC cycles.
        if (helperDown && vlcClosed) setVlcClosed(false)
        if (skipVlc) return
        var vlcErr: Exception? = null
        val s = try { vlcDeferred!!.await() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { vlcErr = e; null }
        // Generation re-check at THIS outcome's publish moment: a re-pair/forget/rediscovery
        // completing while the VLC status call was in flight makes the result stale - the old
        // cycle drops it (no heal, no rediscovery) instead of consuming a fresh target.
        if (store.pairingGeneration != gen0) return
        if (s != null) {
            // Video identity keys on the input URL, not the title (Vlc.mediaKey): a
            // phone-served movie's title flips from the helper's relay id to the file's
            // embedded tag seconds into playback, and treating that flip as a new video
            // wiped the subtitle pick and folder mid-startup. The title shown is the
            // remembered hand-off name for phone serves (Vlc.displayTitle).
            // Another app's helper provably serves the current item: this app shows no active
            // playback for it and claims no title. VLC itself is never stopped from here - the
            // owning app (or the PC) decides when its movie ends.
            foreignPlayback = s.suppressPlayback
            status = if (s.suppressPlayback) null else s.copy(title = Vlc.displayTitle(s))
            statusGen = gen0
            lastConnectedAt = if (s.suppressPlayback) 0L else android.os.SystemClock.elapsedRealtime()
            // A new video clears the remembered subtitle pick; the sheet then shows the
            // file's own selected track instead of a checkmark from the previous video.
            val mediaKey = Vlc.mediaKey(s)
            if (mediaKey != lastMediaKey) {
                lastMediaKey = mediaKey
                subtitleRequest++
                subtitleListRequest++
                subtitleListLoading = false
                subtitleMutationLoading = false
                pickedSubtitle = null
                pickedSubtitleFile = null
                subtitleFolder = null
                subtitleFolderGen = null
            }
            failures = 0
            unreachable = false
            vlcRefused = false
            setVlcClosed(false)
            closedPolls = 0
            connecting = false
            expectingVlc = false
        } else if (vlcErr is Vlc.BadAuth) {
            // The one automatic heal: adopt the PC's current password once. The phone never
            // pushes its stored copy at the PC - a refusal can be an intentional PC change.
            val healOutcome = withContext(Dispatchers.IO) {
                val heal = VlcAuthRepair.tryHealWithEvidence(store, expectedRecord = snap.encode, expectedPassword = snap.vlcPassword)
                // Atomically after the heal: is the store a state THIS CYCLE owns? The
                // ORIGINAL full record encode (pcId|pin|host|port|token) from this cycle's
                // snapshot, plus exactly the password this cycle owns - the captured original
                // when the heal wrote nothing, or THIS heal's adopted value when it wrote. A
                // same-encode newer-password save (before or after the heal's write) and an
                // original restored by another writer both fail: no outcome may be stamped
                // current for a store state this cycle never proved. The generation rides
                // along ONLY to guard the IO->Main hop (re-checked below).
                synchronized(pairingLock) {
                    val enc = (store.helperPairing() as? PairedCredential.State.Secure)?.credential?.encode()
                    val pw = store.helperVlcSnapshot()?.vlcPassword
                    Triple(heal.committed, VlcAuthRepair.postHealOwnershipOk(snap.encode, snap.vlcPassword, heal.ownWrite, enc, pw), store.pairingGeneration)
                }
            }
            // Publish only when the locked section above proved a state this cycle OWNS AND
            // nothing newer landed on the way to Main.
            if (!healOutcome.second || store.pairingGeneration != healOutcome.third) return
            lastConnectedAt = 0L
            if (healOutcome.first) { vlcRefused = false; return } // healed: the next poll uses the fresh password
            vlcRefused = true
            failures = UNREACHABLE_AFTER
            unreachable = true
        } else {
            lastConnectedAt = 0L
            failures++
            if (failures >= UNREACHABLE_AFTER) {
                // The PC answering its helper but not VLC means VLC simply isn't open.
                // The ping is a nested IO await after this cycle's guards: re-check the
                // generation before ANY publish below, or vlcClosed/unreachable would
                // describe the old pairing.
                val helperUp = withContext(Dispatchers.IO) { heldHelperAnswers(pollRecord) }
                if (store.pairingGeneration != gen0) return
                unreachable = true
                setVlcClosed(helperUp)
                rediscover() // always on since 1.9 (the toggle is gone: nobody had a reason to shut it off)
            }
        }
    }

    /** The laptop's IP changes with DHCP: ask the network for the helper and update the address.
     *  One attempt in flight plus a 60 s gap through the shared atomic admission (Zephyr parity); the
     *  admission's completion handler is the only release, so a cancelled-before-start job cannot wedge it.
     *  The returned Job is a test seam (null when the call was not admitted). */
    fun rediscover(): Job? {
        return rediscoverAdmission.launchIfAdmitted(scope, Dispatchers.IO) {
            // One attempt, the same rule as Zephyr (HelperMove): the saved endpoint is pinged first (pinned, the token goes only to the
            // SAVED endpoint). Otherwise discovered helpers are handshake-checked against the STORED key with no token and no application
            // bytes, and only a key match can move the stored address. The token is never sent to a discovered host. The record is the
            // identity, never the discovery data. A legacy (non-secure) record reads as "pair again": nothing moves for it.
            val r = rediscoverOnce(store, pingSaved = { c -> HelperClient.ping(c.host, c.port, c.token) }, discover = { HelperClient.discover(3000) })
            when (r) {
                is RediscoveryResult.SavedEndpointSeen -> failures = 0
                is RediscoveryResult.Moved -> withContext(Dispatchers.Main) {
                    // Check+publish are ONE atomic section under pairingLock (the generation was captured under that same lock
                    // with the write): a repair or forget can never slip between them and lend the old address and token to the new pairing.
                    if (store.runIfPairingCurrent(r.generation) { publishAddress(r.host, r.port, r.token) } != null) {
                        failures = 0
                    }
                }
                null -> Unit
            }
        }
    }

    /** A refused token is a pairing state, not an ordinary playback failure. */
    fun onHelperBadToken() {
        unpaired = true
        unreachable = false
        failures = 0
    }

    fun retry() {
        failures = 0
        connecting = true
        scope.launch { pollOnce() }
    }

    /** Set when the phone itself changes Windows volume; the poll trusts the phone for 1.5s. */
    private var localVolumeAt = 0L
    private var muteGrace = HelperMuteGrace()

    // One ordered queue for playback/volume commands: rapid volume taps and the phone's
    // volume keys land in tap order instead of racing each other in parallel coroutines.
    // Taps carry their time: a play/pause/skip/seek queued more than about 2 s (a dead
    // PC, a stalled request) is a tap he no longer expects, so it is dropped - and a
    // burst of volume steps folds into the newest one.
    private class Cmd(val kind: String, val ts: Long, val subtitleGeneration: Int = -1, val block: () -> Unit)
    private val cmds = Channel<Cmd>(Channel.UNLIMITED)
    @Volatile private var pushback: Cmd? = null // one non-volume command held while volume folds
    init {
        // B2: the stored address publishes from ONE locked snapshot+generation capture; the
        // generation check and the Main publish are ONE atomic section under pairingLock, so a
        // re-pair during startup never shows the old pairing's address as current. On drift
        // the capture repeats on IO (bounded, 3 recaptures): a single mid-startup heal write
        // is absorbed. On persistent drift the address stays blank - LiveWs already fails
        // closed on blank, and the rediscovery-driven publish is the only later recovery
        // (named residual: a reachable-but-never-republished PC needs a process restart).
        scope.launch(Dispatchers.IO) {
            var capture = store.helperVlcSnapshotWithGeneration()
            var attempts = 0
            while (true) {
                val (snap, gen) = capture
                if (snap == null) return@launch
                val published = withContext(Dispatchers.Main) {
                    store.runIfPairingCurrent(gen) { publishAddress(snap.host, snap.helperPort, snap.helperToken) } != null
                }
                if (published || attempts >= 3) return@launch
                attempts++
                capture = store.helperVlcSnapshotWithGeneration()
            }
        }
    }
    init {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                var c = pushback?.also { pushback = null } ?: cmds.receive()
                if (c.kind == "sub" && c.subtitleGeneration != subtitleRequest) continue
                if (c.kind == "volume") {
                    while (true) {
                        val nxt = cmds.tryReceive().getOrNull() ?: break
                        if (nxt.kind == "volume") { Diag.volumeCoalesced.incrementAndGet(); c = nxt }
                        else { pushback = nxt; break }
                    }
                } else if (c.kind != "sub" && System.currentTimeMillis() - c.ts > CmdPolicy.EXPIRY_MS) {
                    Diag.cmdsExpired.incrementAndGet()
                    if (c.kind == "sub") scope.launch { subtitleMutationLoading = false }
                    continue
                }
                try { c.block() }
                catch (e: HelperClient.KeyChanged) { keyChanged = true }
                catch (_: Exception) { failures++; if (failures >= UNREACHABLE_AFTER) unreachable = true }
            }
        }
    }

    private fun fire(kind: String, block: (PairingSequence) -> Unit) {
        // Another app owns what VLC is playing right now: transport taps must not reach it.
        // Volume is the PC's mixer as much as the movie's (deliberately broad) and stays. A
        // deliberate new play is not a fire() command, so takeover stays possible.
        if (foreignPlayback && kind != "volume") { Diag.cmdsForeignDropped.incrementAndGet(); return }
        // First press while the PC's screen is dark only wakes it - the tap itself does
        // nothing. VLC-direct commands are gated here; helper-routed
        // ones are also swallowed PC-side, so one tap never half-lands. When the screen
        // state can't be learned, the tap is wake-only too (fail-safe).
        // ONE capture owns the whole command: the gate and the command target the SAME
        // pairing, and a re-pair between gate and send drops the command like an expired
        // tap instead of redirecting it onto the new pairing. A null sequence (poisoned
        // store, no host) maps to the same honest unreachable a dead VLC produces.
        val gated: () -> Unit = gated@ {
            if (foreignPlayback && kind != "volume") return@gated
            val seq = store.pairingSequence() ?: throw Vlc.Unreachable("Could not reach VLC.")
            val s = seq.snapshot
            if (HelperClient.screenIsDark(s.host, s.helperPort, s.helperToken)) {
                HelperClient.wakeDisplay(s.host, s.helperPort, s.helperToken)
            } else {
                if (!seq.isCurrent()) { Diag.cmdsPairingDropped.incrementAndGet(); return@gated }
                block(seq)
            }
        }
        cmds.trySend(Cmd(kind, System.currentTimeMillis(), block = gated))
    }

    private fun queueVlcItem(kind: String, tap: VlcStatus?, command: String, pauseIntent: String? = null) {
        if (tap?.tapStamp == null || tap.suppressPlayback) return
        val record = (store.helperPairing() as? PairedCredential.State.Secure)?.credential ?: return
        val generation = store.pairingGeneration
        fire(kind) { _ ->
            if (store.pairingGeneration == generation) Vlc.sendItemCommand(record, tap, command, pauseIntent)
        }
    }

    fun togglePause() {
        // A disconnected tap is intentionally inert, without disabled styling.
        if (unreachable || vlcClosed || vlcRefused || lastConnectedAt == 0L ||
            android.os.SystemClock.elapsedRealtime() - lastConnectedAt > 5000) return
        if (BuildConfig.DEBUG) Log.i("BMSeek", "togglePause")
        // Flip the icon at once; the next status poll (about a second out) confirms or corrects it.
        val s = status
        if (s != null) {
            status = when (s.state.lowercase()) {
                "playing" -> s.copy(state = "paused")
                "paused" -> s.copy(state = "playing")
                else -> s
            }
        }
        queueVlcItem("playpause", s, "command=pl_pause", if (s?.playing == true) "pause" else "resume")
    }
    fun toggleFullscreen() = queueVlcItem("fullscreen", status, "command=fullscreen")
    fun skip(seconds: Int) = queueVlcItem("skip", status, Vlc.relativeSeekCommand(seconds))
    fun seekTo(seconds: Long) {
        if (BuildConfig.DEBUG) Log.i("BMSeek", "seekTo seconds=$seconds")
        queueVlcItem("seek", status, "command=seek&val=${seconds.coerceAtLeast(0)}")
    }

    fun volumeStep(up: Boolean) {
        val win = winVolume
        if (win != null) {
            // Windows system volume via the helper (recommended pick; the default was chosen).
            val base = win
            val wasMuted = muted
            if (wasMuted) {
                muteGrace = HelperMuteGrace.request(false, store.pairingGeneration, android.os.SystemClock.elapsedRealtime())
                muted = false
            }
            val next = (base + if (up) 5 else -5).coerceIn(0, 100)
            winVolume = next
            localVolumeAt = System.currentTimeMillis()
            fire("volume") { seq ->
                val s = seq.snapshot
                if (!seq.isCurrent()) { Diag.cmdsPairingDropped.incrementAndGet(); return@fire }
                HelperClient.volumeSet(s.host, s.helperPort, s.helperToken, next)
                // Unmute only when it WAS muted - a plain volume step must not touch the mute switch.
                if (wasMuted) {
                    if (!seq.isCurrent()) { Diag.cmdsPairingDropped.incrementAndGet(); return@fire }
                    HelperClient.volumeMute(s.host, s.helperPort, s.helperToken, false)
                }
            }
            return
        }
        val mixer = store.folderPickerRecord() ?: return
        val s = status
        if (muted) {
            // Restore-then-step: unmute to where we were, then one step from there.
            val base = preMuteRaw
            muted = false
            val next = (base + if (up) Vlc.VOLUME_STEP else -Vlc.VOLUME_STEP).coerceIn(0, Vlc.VOLUME_100)
            status?.let { status = it.copy(volumeRaw = next) }
            fire("volume") { if (store.pairingGeneration == mixer.second) Vlc.setVolumeHeld(mixer.first, next) }
        } else {
            val cur = s?.volumeRaw ?: return
            val next = (cur + if (up) Vlc.VOLUME_STEP else -Vlc.VOLUME_STEP).coerceIn(0, Vlc.VOLUME_100)
            // Echo the tap on the row right away - with the PC unreachable the poll can't
            // do it, and a tap that changes nothing feels dead. The next good poll overwrites.
            status = s.copy(volumeRaw = next)
            fire("volume") { if (store.pairingGeneration == mixer.second) Vlc.setVolumeHeld(mixer.first, next) }
        }
    }

    fun toggleMute() {
        if (winVolume != null) {
            val next = !muted
            muteGrace = HelperMuteGrace.request(next, store.pairingGeneration, android.os.SystemClock.elapsedRealtime())
            muted = next
            localVolumeAt = System.currentTimeMillis()
            fire("volume") { seq -> val s = seq.snapshot; if (!seq.isCurrent()) { Diag.cmdsPairingDropped.incrementAndGet(); return@fire }; HelperClient.volumeMute(s.host, s.helperPort, s.helperToken, next) }
            return
        }
        val mixer = store.folderPickerRecord() ?: return
        if (muted) {
            muted = false
            val back = preMuteRaw.coerceIn(1, Vlc.VOLUME_100)
            fire("volume") { if (store.pairingGeneration == mixer.second) Vlc.setVolumeHeld(mixer.first, back) }
        } else {
            preMuteRaw = (status?.volumeRaw ?: Vlc.VOLUME_100 / 2).coerceIn(1, Vlc.VOLUME_100 * 2)
            muted = true
            fire("volume") { if (store.pairingGeneration == mixer.second) Vlc.setVolumeHeld(mixer.first, 0) }
        }
    }

    var subtitleFolder by mutableStateOf<HelperClient.SubtitleFolder?>(null); private set
    // The pairing generation that PRODUCED the displayed folder listing (same origin rule
    // as statusGen; both mirror the MoviesScreen listingGen binding).
    var subtitleFolderGen by mutableStateOf<Long?>(null); private set
    private var subtitleListLoading by mutableStateOf(false)
    private var subtitleMutationLoading by mutableStateOf(false)
    val subtitleFilesLoading get() = subtitleListLoading || subtitleMutationLoading
    private var subtitleListError by mutableStateOf<String?>(null)
    private var subtitleMutationError by mutableStateOf<String?>(null)
    val subtitleFileError get() = subtitleMutationError ?: subtitleListError
    private var confirmedSubtitleMedia: String? = null
    // Lazy: constructed on first subtitle use, so unit tests never need a live Context.
    private val subtitleJournal by lazy { SubtitleJournal(app) }
    private val subtitleWarningKey: String get() = subtitleWarningKeyFor(store.helperToken)
    var subtitleOutcomeUnknown by mutableStateOf(false); private set
    private var uncertainFolderMedia: String? = null
    private var uncertainSubtitleMedia: Set<String> = emptySet()
    private var loadedWarningKey: String? = null
    private var warningReadInFlight = false
    private var warningReadAgain = false
    @Volatile private var warningGeneration = 0
    private suspend fun readSubtitleWarnings(key:String,current:String?): Pair<List<SubtitleJournal.Entry>,Boolean> = withContext(Dispatchers.IO){
        try{
            subtitleJournal.entries(key) to subtitleJournal.isDegraded(key)
        }catch(_:Exception){emptyList<SubtitleJournal.Entry>() to true}
    }
    private fun applySubtitleWarnings(key:String,current:String?,result:Pair<List<SubtitleJournal.Entry>,Boolean>): Boolean {
        if(key!=subtitleWarningKey || current!=confirmedSubtitleMedia)return false
        val summary = subtitleWarningSummary(current, result.first, result.second)
        val wasUnknown = subtitleOutcomeUnknown
        subtitleOutcomeUnknown = summary.unknown
        uncertainSubtitleMedia = summary.media
        uncertainFolderMedia = summary.folderMedia
        if (summary.message != null) subtitleMutationError = summary.message
        else if (wasUnknown) subtitleMutationError = null
        return true
    }
    private fun reconcileSubtitleWarnings() {
        val key=subtitleWarningKey
        if(loadedWarningKey!=key){
            loadedWarningKey=key;confirmedSubtitleMedia=null;pickedSubtitle=null;pickedSubtitleFile=null
            subtitleFolder=null;subtitleFolderGen=null;subtitleRequest++;subtitleListRequest++;warningGeneration++
            subtitleListLoading=false;subtitleMutationLoading=false;subtitleMutationError=null
            subtitleOutcomeUnknown=false;uncertainFolderMedia=null;uncertainSubtitleMedia=emptySet()
        }
        if(warningReadInFlight){warningReadAgain=true;return}
        warningReadInFlight=true
        scope.launch {
            try {
                do {
                    warningReadAgain=false
                    val readKey=subtitleWarningKey;val current=confirmedSubtitleMedia
                    val generation=warningGeneration;val mutation=subtitleRequest
                    val result=readSubtitleWarnings(readKey,current)
                    if(generation==warningGeneration && mutation==subtitleRequest)applySubtitleWarnings(readKey,current,result)
                    else warningReadAgain=true
                } while(warningReadAgain)
            } finally { warningReadInFlight=false }
        }
    }
    private fun beginSubtitleMutation(media: String?, key: String, folderLoad:Boolean=false): String = try { subtitleJournal.begin(key,media,folderLoad) }
        catch (_: Exception) { throw HelperClient.SubtitleRejected("Couldn't save subtitle safety state. Try again.") }
    private fun finishSubtitleMutation(id: String?, unknown: Boolean) {
        if (id != null) { subtitleJournal.finish(id,unknown);warningGeneration++ }
    }
    var pickedSubtitleFile by mutableStateOf<String?>(null); private set
    @Volatile private var subtitleRequest = 0
    private var subtitleListRequest = 0
    private val subtitleListFlight = VlcSubtitleFlight()
    init { reconcileSubtitleWarnings() }

    internal fun debugSubtitlePreview() {
        if (!BuildConfig.DEBUG) return
        status = VlcStatus("playing", "Demo", 30, 3600, 128, false,
            listOf(SubTrack(1, "English", false), SubTrack(2, "Spanish", false)))
        statusGen = -1L
        subtitleFolder = HelperClient.SubtitleFolder("demo", listOf(
            HelperClient.SubtitleFile("demo-en", "Movie.en.srt"),
            HelperClient.SubtitleFile("demo-es", "Movie.es.srt")), false)
        subtitleFolderGen = -1L
        pickedSubtitleFile = "demo-en"
    }
    /** Screenshot-rig only: seeds the leftover list message a prior unavailable/
     *  truncated result would have set, so tests can prove a later failed check
     *  clears it. Debug builds only. */
    internal fun debugSeedSubtitleListError() {
        if (!BuildConfig.DEBUG) return
        subtitleListError = "Can't check subtitle files right now."
    }
    fun refreshSubtitleFiles(quiet: Boolean = false) {
        reconcileSubtitleWarnings()
        if (BuildConfig.DEBUG && subtitleFolder?.mediaId == "demo") return
        val flight = subtitleListFlight.begin() ?: return
        val request = ++subtitleListRequest
        val mutationAtStart = subtitleRequest
        val generation = store.pairingGeneration
        if (!quiet) { subtitleListLoading = true; subtitleListError = null }
        // Start on the UI caller until the first suspension so even immediate cancellation
        // enters the ownership cleanup. Never let an older flight clear a newer one.
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                val result = withContext(Dispatchers.IO) {
                    val target = store.folderPickerRecord()?.takeIf { it.second == generation }?.first
                    readVlcSubtitleFolder(target)
                }
                if (!subtitleListFlight.owns(flight) || request != subtitleListRequest ||
                    mutationAtStart != subtitleRequest || generation != store.pairingGeneration) return@launch
                val folder = result.folder
                if (folder != null && !folder.unavailable && folder.mediaId.isNotEmpty()) {
                    if (confirmedSubtitleMedia != folder.mediaId) { pickedSubtitleFile = null; pickedSubtitle = null }
                    confirmedSubtitleMedia = folder.mediaId
                    reconcileSubtitleWarnings()
                }
                subtitleFolder = folder
                subtitleFolderGen = if (folder == null) null else generation
                subtitleListError = result.error
            } finally {
                if (subtitleListFlight.finish(flight) && request == subtitleListRequest) subtitleListLoading = false
            }
        }
    }
    fun loadSubtitleFile(file: HelperClient.SubtitleFile) {
        if (foreignPlayback) return   // another app owns the playing item: not ours to subtitle
        reconcileSubtitleWarnings()
        val tappedItem = status?.takeUnless { it.suppressPlayback } ?: return
        val tapStamp = tappedItem.tapStamp ?: return
        val folder = subtitleFolder ?: return
        // The file names an entry in the DISPLAYED listing, so the binding generation is
        // the listing's ORIGIN, never a fresh tap capture: an off-Main writer landing
        // between the check and a fresh capture would stamp this old-listing item with
        // the NEW pairing's generation (the MoviesScreen listingGen rule). Null origin =
        // no PC provenance: fail closed. The -1L demo sentinel and a live origin pass.
        val tapGen = subtitleTapGeneration(subtitleFolderGen, store.pairingGeneration)
        if (tapGen == null) {
            subtitleMutationError = "This subtitle list is out of date. Tap Retry to refresh it."
            return
        }
        if (folder.mediaId in uncertainSubtitleMedia || "" in uncertainSubtitleMedia) {
            subtitleMutationError = "Couldn't confirm the file load. Existing subtitle controls are still available."
            return
        }
        val request = ++subtitleRequest
        fun isCurrent() = store.pairingGeneration == tapGen
        subtitleMutationError = null
        subtitleMutationLoading = true
        // Same ordered command lane as Off/loaded-track selection. A later Off cannot
        // overtake a slow add and then be undone when that add eventually lands.
        cmds.trySend(Cmd("sub", System.currentTimeMillis(), request) {
            var journalId: String? = null
            try {
                // Capture on IO and bind every stage, including the fallback, to this record.
                val record = store.folderPickerRecord()?.takeIf { it.second == tapGen }?.first
                    ?: throw HelperClient.SubtitleRejected("pairing changed")
                if (!isCurrent()) throw HelperClient.SubtitleRejected("pairing or source changed")
                val host = record.host; val port = record.port; val token = record.token
                val warningKey = subtitleWarningKeyFor(token)
                journalId = beginSubtitleMutation(folder.mediaId,warningKey,true)
                if (!isCurrent()) throw HelperClient.SubtitleRejected("pairing or source changed")
                val loaded = HelperClient.loadSubtitle(host, port, token, folder.mediaId, file.id, record, tapStamp)
                finishSubtitleMutation(journalId,false)
                val refreshed = if (loaded && isCurrent()) try { HelperClient.subtitleFiles(host, port, token, record) } catch (_: Exception) { null } else null
                scope.launch {
                    if (request == subtitleRequest && isCurrent()) {
                        val current=confirmedSubtitleMedia
                        val result=readSubtitleWarnings(warningKey,current)
                        if(request!=subtitleRequest || !isCurrent())return@launch
                        if(!applySubtitleWarnings(warningKey,current,result))return@launch
                        if (loaded) {
                            pickedSubtitle = null
                            pickedSubtitleFile = if (refreshed?.mediaId == folder.mediaId) file.id else null
                            subtitleFolder = refreshed
                            subtitleFolderGen = if (refreshed == null) null else tapGen
                            if (refreshed == null || refreshed.unavailable) subtitleMutationError = "Subtitle loaded. Couldn't refresh the list. Tap Retry."
                        } else subtitleMutationError = "Screen woken. Tap the subtitle again to load it."
                        subtitleMutationLoading = false
                    }
                }
            } catch (rejection: HelperClient.SubtitleRejected) {
                finishSubtitleMutation(journalId,false)
                scope.launch { if (isCurrent() && request == subtitleRequest) {
                    subtitleMutationError = when {
                        rejection.partial -> "VLC added the subtitle, but the track was not selected. Refresh the list before trying again."
                        rejection.status == 422 -> "VLC rejected its password. Refresh the connection before trying again."
                        rejection.status == 503 -> "VLC is temporarily unavailable. No subtitle change was sent."
                        else -> "That subtitle selection changed. Refresh the list and try again."
                    }
                    subtitleMutationLoading = false
                } }
            } catch (_: Exception) {
                finishSubtitleMutation(journalId,true)
                scope.launch {
                    // A newer intent can hide an old success, but cannot erase an
                    // uncertain mutation that may already have reached VLC.
                    if (isCurrent() && (confirmedSubtitleMedia == null || confirmedSubtitleMedia == folder.mediaId)) {
                        subtitleOutcomeUnknown = true
                        uncertainFolderMedia = folder.mediaId
                        uncertainSubtitleMedia = uncertainSubtitleMedia + folder.mediaId
                        subtitleMutationError = "Couldn't confirm the file load. Existing subtitle controls are still available."
                    }
                    if (isCurrent() && request == subtitleRequest) subtitleMutationLoading = false
                }
            }
        })
    }

    fun pickSubtitle(trackId: Int) {
        if (foreignPlayback) return   // another app owns the playing item: not ours to subtitle
        val tappedItem = status?.takeUnless { it.suppressPlayback } ?: return
        val tapStamp = tappedItem.tapStamp ?: return
        reconcileSubtitleWarnings()
        subtitleRequest++
        subtitleMutationLoading = false
        val request = subtitleRequest
        // A TRACK choice names a row of the DISPLAYED status track list, so its binding
        // generation is the status's ORIGIN (same rule as the folder listing above).
        // Off (-1) is not listing-derived and keeps a live capture. Null origin = no
        // provenance: fail closed. The -1L demo sentinel and a live origin pass.
        val tapGen = subtitleTapGeneration(if (trackId == -1) -1L else statusGen, store.pairingGeneration)
        if (tapGen == null) {
            // The sheet's Retry refreshes the FOLDER list, not the track status (tracks
            // come from the poll) - so no Retry promise here, just an honest retry-later.
            subtitleMutationError = "This subtitle list is out of date. Try again in a moment."
            return
        }
        fun isCurrent() = store.pairingGeneration == tapGen
        val mediaId = confirmedSubtitleMedia
        if (!subtitleOutcomeUnknown) subtitleMutationError = null
        subtitleMutationLoading = true
        cmds.trySend(Cmd("sub", System.currentTimeMillis(), request) {
            var journalId: String? = null
            var dispatched = false
            var dispatchedMedia: String? = null
            try {
                // Capture on IO and bind every stage, including the fallback, to this record.
                val record = store.folderPickerRecord()?.takeIf { it.second == tapGen }?.first
                    ?: throw HelperClient.SubtitleRejected("pairing changed")
                if (!isCurrent()) throw HelperClient.SubtitleRejected("pairing or source changed")
                val host = record.host; val port = record.port; val token = record.token
                val warningKey = subtitleWarningKeyFor(token)
                val currentMedia = try { HelperClient.subtitleMedia(host, port, token, record) } catch (_: HelperClient.MissingRoute) { null }
                if (trackId != -1 && mediaId != null && currentMedia != null && mediaId != currentMedia) throw HelperClient.SubtitleRejected("movie changed")
                if (currentMedia.isNullOrBlank()) throw HelperClient.SubtitleRejected("update the PC helper and refresh the movie")
                dispatchedMedia = currentMedia
                try { journalId = beginSubtitleMutation(dispatchedMedia,warningKey) }
                catch (_: HelperClient.SubtitleRejected) {
                    // Existing track controls remain usable when history storage is
                    // unavailable, but cannot claim a confirmed durable outcome.
                    subtitleJournal.markDegraded(warningKey)
                    scope.launch { if(isCurrent()){
                        subtitleOutcomeUnknown=true
                        subtitleMutationError="Subtitle history couldn't be saved. Existing controls are best-effort; the selected state is unconfirmed."
                    } }
                }
                if (!isCurrent()) throw HelperClient.SubtitleRejected("pairing or source changed")
                dispatched = true
                if (!HelperClient.selectSubtitle(host, port, token, trackId, currentMedia, record, tapStamp))
                    throw HelperClient.SubtitleRejected("update the PC helper and try again")
                finishSubtitleMutation(journalId,false)
                scope.launch {
                    if (isCurrent() && request == subtitleRequest) {
                        val current=confirmedSubtitleMedia
                        val result=readSubtitleWarnings(warningKey,current)
                        if(request!=subtitleRequest || !isCurrent())return@launch
                        if(!applySubtitleWarnings(warningKey,current,result))return@launch
                        pickedSubtitleFile=null;if(!subtitleOutcomeUnknown)pickedSubtitle=trackId
                        subtitleMutationLoading=false
                    }
                }
            } catch (rejection: HelperClient.SubtitleRejected) {
                finishSubtitleMutation(journalId,false)
                scope.launch { if (isCurrent() && request == subtitleRequest) {
                    subtitleMutationError = when {
                        rejection.partial -> "VLC added the subtitle, but the track was not selected. Refresh the list before trying again."
                        rejection.status == 422 -> "VLC rejected its password. Refresh the connection before trying again."
                        rejection.status == 503 -> "VLC is temporarily unavailable. No subtitle change was sent."
                        else -> "The movie or subtitle selection changed. Try again."
                    }
                    subtitleMutationLoading = false
                } }
            } catch (_: Exception) {
                if (dispatched) finishSubtitleMutation(journalId,true)
                scope.launch {
                    if (isCurrent() && dispatched && (mediaId == null || confirmedSubtitleMedia == null || confirmedSubtitleMedia == mediaId)) {
                        subtitleOutcomeUnknown = true
                        uncertainFolderMedia = dispatchedMedia
                        uncertainSubtitleMedia = uncertainSubtitleMedia + dispatchedMedia.orEmpty()
                        subtitleMutationError = "Couldn't confirm the subtitle change. You can try the existing controls again."
                    }
                    if (isCurrent() && !dispatched && request == subtitleRequest) subtitleMutationError = "Can't reach the PC to change subtitles. Try again."
                    if (isCurrent() && request == subtitleRequest) subtitleMutationLoading = false
                }
            }
        })
    }
}


/** The decision of one rediscovery attempt, for the live state. */
internal sealed interface RediscoveryResult {
    /** The pinned check of the saved endpoint answered: nothing moved. */
    object SavedEndpointSeen : RediscoveryResult
    /** The stored PC moved to [host]:[port] after that address proved the STORED key (no token, no application bytes sent to it).
     *  [generation] was captured under the same lock as the write, for the publish gate. */
    class Moved(val host: String, val port: Int, val token: String, val generation: Long) : RediscoveryResult
}

/** One seam for the whole rediscovery decision, used by RemoteState.rediscover and by tests (BingeMote's own lock idiom around Zephyr's HelperMove).
 *  The stored token goes only to the SAVED endpoint (pingSaved); discovered hosts see a key handshake and nothing else. Null = nothing moved. Never publishes itself. */
internal fun rediscoverOnce(store: Store, pingSaved: (PairedCredential) -> Boolean, discover: () -> List<DiscoveredHelper>,
    addressOk: (String) -> Boolean = HelperRediscover::isPrivateLiteral): RediscoveryResult? {
    var gen: Long? = null
    val out = HelperMove.attempt(store.securePairStore, pingSaved = pingSaved, discover = discover, addressOk = addressOk,
        commit = { v -> store.moveVerifiedAddress(v) { gen = it } })
    return when (out) {
        is HelperMove.Outcome.SavedEndpointSeen -> RediscoveryResult.SavedEndpointSeen
        is HelperMove.Outcome.Moved -> gen?.let { RediscoveryResult.Moved(out.credential.host, out.credential.port, out.credential.token, it) }
        else -> null
    }
}
