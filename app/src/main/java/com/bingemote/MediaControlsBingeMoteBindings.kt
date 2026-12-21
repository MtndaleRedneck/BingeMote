package com.bingemote

import com.bingemote.stream.StreamService
import com.bingemote.stream.StreamTls

/** App bindings for the shared notification lifecycle. */
internal object MediaControlsStream {
    const val notificationId = StreamService.NOTIF_ID
    val active get() = StreamService.serving
    fun hostedPrototypeEnabled() = StreamService.hostedPrototypeEnabled()
    fun prototypeConsiderDelete(generation: String, serial: Long) = StreamService.prototypeConsiderDelete(generation, serial)
    fun platformNotificationId(logicalId: Int): Int = if (hostedPrototypeEnabled()) notificationId else logicalId
    fun prototypeStartPoll(generation: String) = StreamService.prototypeStartPoll(generation)
    fun canRestoreVisiblePause(ticket: HostedShadeWriter.PollTicket) = StreamService.canRestoreVisiblePause(ticket)
    fun keepsPausedRestore(ticket: HostedShadeWriter.PollTicket, serial: Long) = StreamService.keepsPausedRestore(ticket, serial)
    fun prototypePollCurrent(ticket: HostedShadeWriter.PollTicket) = StreamService.prototypePollCurrent(ticket)
    fun prototypeEpisodeMismatch(ticket: HostedShadeWriter.PollTicket, confirmedDifferent: Boolean) =
        StreamService.prototypeEpisodeMismatch(ticket, confirmedDifferent)
    fun prototypeObservedPlayback(ticket: HostedShadeWriter.PollTicket, playing: Boolean) =
        StreamService.prototypeObservedPlayback(ticket, playing)
    fun prototypePublishControls(ticket: HostedShadeWriter.PollTicket, serial: Long, playing: Boolean,
                                 seen: HostedShadeWriter.SeenRow, frame: android.app.Notification) =
        StreamService.prototypePublishControls(ticket, serial, playing, seen, frame)
    fun identityPin() = StreamTls.pinHex()
    fun attached() = StreamService.controlsAttached()
    fun detached(generation: String) = StreamService.controlsDetached(generation)
    fun ownerRelinquished(generation: String) = StreamService.controlsOwnerRelinquished(generation)
    fun controlsLeaseEnded(generation: String, serial: Long) = StreamService.sharedControlsLeaseEnded(generation, serial)
    fun generation() = StreamService.currentNotificationGeneration()
    fun beginStopFirst(generation: String, serial: Long) = StreamService.controlsSwiped(generation, serial)
    fun interacted(generation: String, serial: Long) = StreamService.controlsInteracted(generation, serial)
    fun stopFirstActive() = StreamService.controlsReplacementBlocked()
    fun observedPlayback(generation: String, playback: SharedStopBudget.VerifiedPlayback) =
        StreamService.observedControlsPlayback(generation, playback)
}

/** Routes controls to this app's existing playback targets. */
internal object MediaControlsPlayback {
    fun configured(store: Store): Boolean = store.isConfigured

    /** Relative volume on the record owned by the rendered card. Recheck after every
     *  blocking read and never rediscover/reselect a target between a read and a write. */
    fun volumeBy(record: PairedCredential, delta: Int, stillCurrent: () -> Boolean): Boolean {
        if (!stillCurrent()) return false
        val helper = try { HelperClient.volumeGet(record.host, record.port, record.token, record) }
            catch (_: Exception) { null }
        if (!stillCurrent()) return false
        if (helper != null) {
            val next = (helper.volume + if (delta > 0) 5 else -5).coerceIn(0, 100)
            HelperClient.volumeSet(record.host, record.port, record.token, next, record)
            if (helper.mute && stillCurrent()) HelperClient.volumeMute(record.host, record.port, record.token, false, record)
        } else {
            val next = (Vlc.mixerVolumeHeld(record) + delta).coerceIn(0, Vlc.VOLUME_100)
            if (!stillCurrent()) return false
            Vlc.setVolumeHeld(record, next)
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

    fun statusQuery(store: Store, generation: Long): MediaControlsStatusQuery {
        val held = store.moviePlayTarget(generation)
        return MediaControlsStatusQuery(
            retry = true,
            status = { Vlc.statusHeld(held?.record ?: throw Vlc.Unreachable("Could not reach VLC.")) },
            heal = { held != null && VlcAuthRepair.healNotificationTarget(store, held, generation) },
        )
    }
}
