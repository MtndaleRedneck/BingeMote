package com.bingemote

import com.bingemote.stream.StreamService
import com.bingemote.stream.StreamTls

/** App bindings for the shared notification lifecycle. */
internal object MediaControlsStream {
    const val notificationId = StreamService.NOTIF_ID
    val active get() = StreamService.serving
    fun identityPin() = StreamTls.pinHex()
    fun attached() = StreamService.controlsAttached()
    fun detached() = StreamService.controlsDetached()
}

/** Routes controls to this app's existing playback targets. */
internal object MediaControlsPlayback {
    const val repostOnSync = true
    const val suppressStrikesWhileServing = true
    fun configured(store: Store): Boolean = store.isConfigured

    private fun currentPlayback(store: Store, lastStatus: VlcStatus?): VlcStatus = lastStatus
        ?: run { val vt = store.vlcTarget() ?: throw Vlc.Unreachable("Could not reach VLC."); Vlc.status(vt.host, vt.port, vt.password) }

    fun volumeBy(store: Store, delta: Int, lastStatus: VlcStatus?, onStatus: (VlcStatus) -> Unit): Boolean {
        // ONE capture owns the whole get->set sequence: a re-pair mid-sequence
        // drops the rest instead of redirecting it onto the new pairing.
        val seq = store.pairingSequence()
        val helper = if (seq != null)
            try { HelperClient.volumeGet(seq.snapshot.host, seq.snapshot.helperPort, seq.snapshot.helperToken) } catch (_: Exception) { null }
        else null
        if (helper != null && seq != null) {
            if (!seq.isCurrent()) { Diag.cmdsPairingDropped.incrementAndGet(); return false }
            val win = helper.volume; val winMuted = helper.mute
            val next = (win + if (delta > 0) 5 else -5).coerceIn(0, 100)
            HelperClient.volumeSet(seq.snapshot.host, seq.snapshot.helperPort, seq.snapshot.helperToken, next)
            if (winMuted) {
                if (!seq.isCurrent()) { Diag.cmdsPairingDropped.incrementAndGet(); return false }
                HelperClient.volumeMute(seq.snapshot.host, seq.snapshot.helperPort, seq.snapshot.helperToken, false)
            }
        } else {
            val st = currentPlayback(store, lastStatus)
            val next = (st.volumeRaw + delta).coerceIn(0, Vlc.VOLUME_100)
            val vt = store.vlcTarget() ?: throw Vlc.Unreachable("Could not reach VLC.")
            Vlc.setVolume(vt.host, vt.port, vt.password, next)
            onStatus(st.copy(volumeRaw = next))
        }
        return true
    }

    fun skip(store: Store, deltaSec: Int) {
        val target = store.vlcTarget() ?: throw Vlc.Unreachable("Could not reach VLC.")
        Vlc.skip(target.host, target.port, target.password, deltaSec)
    }

    fun togglePause(store: Store) {
        val target = store.vlcTarget() ?: throw Vlc.Unreachable("Could not reach VLC.")
        Vlc.togglePause(target.host, target.port, target.password)
    }

    fun statusQuery(store: Store): MediaControlsStatusQuery = MediaControlsStatusQuery(
        retry = true,
        status = {
            val target = store.vlcTarget() ?: throw Vlc.Unreachable("Could not reach VLC.")
            Vlc.status(target.host, target.port, target.password)
        },
        heal = { VlcAuthRepair.tryHealWithEvidence(store).committed },
    )
}
