package com.bingemote

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.MainThread

internal const val SHADE_PREFS = "playback_shade"

/** Each delete belongs to exactly one issued render. Neither submission nor the
 * app-facing notification query proves Android posted it. No candidate slot
 * can overwrite older delete evidence; scalar watermarks suffice across restarts. */
internal object PlaybackCardDismissal {
    private const val SERIAL = "render_serial"
    private const val INSTALL = "render_installation"
    private const val SWIPED = "swiped_through"
    private const val INTERACTED = "interacted_through"
    private const val INTERACTED_STREAM = "interacted_stream"
    private const val SCHEME = "playback-dismiss"
    private const val TEST_REPLAY = "playback-dismiss.test-replay"
    private object DeliveryFixture {
        val lock = Any()
        val issued = LinkedHashMap<PendingIntent, Uri>()
        val held = mutableSetOf<Uri>()
    }

    /** Debug fixtures can withhold natural callbacks for one exact issued token
     * while explicitly replaying its immutable identity through this receiver. */
    internal fun holdNaturalForTest(context: Context, original: PendingIntent): PendingIntent {
        check(BuildConfig.DEBUG)
        val data = synchronized(DeliveryFixture.lock) {
            checkNotNull(DeliveryFixture.issued[original]) { "delete token must come from the rendered card" }
                .also { DeliveryFixture.held.add(it) }
        }
        return PendingIntent.getBroadcast(context, 0,
            Intent(context, PlaybackCardDismissReceiver::class.java).setAction(TEST_REPLAY).setData(data),
            PendingIntent.FLAG_IMMUTABLE)
    }

    internal fun ignoreDeliveryForTest(intent: Intent): Boolean {
        val held = synchronized(DeliveryFixture.lock) { intent.data in DeliveryFixture.held }
        return if (intent.action == TEST_REPLAY) !held else held
    }

    internal fun resetDeliveryFixture() {
        if (!BuildConfig.DEBUG) return
        synchronized(DeliveryFixture.lock) {
            DeliveryFixture.issued.clear()
            DeliveryFixture.held.clear()
        }
    }
    private fun prefs(context: Context) = context.getSharedPreferences(SHADE_PREFS, Context.MODE_PRIVATE)

    fun dismissedThrough(context: Context): Long = prefs(context).getLong(SWIPED, 0L)
    fun isDismissed(context: Context): Boolean {
        val state = prefs(context)
        val through = state.getLong(SWIPED, 0L)
        return through > 0L && through >= state.getLong(INTERACTED, 0L)
    }

    data class DeleteAction(val serial: Long, val intent: PendingIntent)
    data class DismissedRender(val serial: Long, val streamGeneration: String?)

    /** Called on the same application main looper as onReceive() and interacting(). */
    @MainThread fun newAction(context: Context, streamGeneration: String?): DeleteAction {
        val state = prefs(context)
        val installation = state.getString(INSTALL, null) ?: java.util.UUID.randomUUID().toString()
        val serial = state.getLong(SERIAL, 0L) + 1L
        state.edit().putString(INSTALL, installation).putLong(SERIAL, serial).apply()
        val data = Uri.fromParts(SCHEME, "$installation/$serial/${streamGeneration ?: "solo"}", null)
        val intent = PendingIntent.getBroadcast(context, 0,
            Intent(context, PlaybackCardDismissReceiver::class.java).setData(data), PendingIntent.FLAG_IMMUTABLE)
        if (BuildConfig.DEBUG) synchronized(DeliveryFixture.lock) {
            DeliveryFixture.issued[intent] = data
            if (DeliveryFixture.issued.size > 256) DeliveryFixture.issued.remove(DeliveryFixture.issued.keys.first())
        }
        return DeleteAction(serial, intent)
    }

    /** Only a validated action from a real card is affirmative newer evidence. */
    @MainThread fun interacting(context: Context, serial: Long, streamGeneration: String?) {
        val state = prefs(context)
        if (serial > state.getLong(INTERACTED, 0L)) {
            state.edit().putLong(INTERACTED, serial).putString(INTERACTED_STREAM, streamGeneration).apply()
        }
    }

    fun interactedAfter(context: Context, render: DismissedRender): Boolean {
        val state = prefs(context)
        return state.getLong(INTERACTED, 0L) > render.serial &&
            state.getString(INTERACTED_STREAM, null) == render.streamGeneration
    }

    /** An explicit delete itself is posted evidence for that render, not evidence
     *  about any other render. A newer interaction can resolve Paused suppression
     *  without allowing a delayed older swipe to revive older in-flight actions. */
    @MainThread fun accept(context: Context, data: Uri?): DismissedRender? {
        if (data?.scheme != SCHEME) return null
        val parts = data.schemeSpecificPart?.split('/', limit = 3) ?: return null
        val state = prefs(context)
        if (parts.size != 3 || parts[0] != state.getString(INSTALL, null)) return null
        val streamGeneration = parts[2].takeUnless { it == "solo" }
        // A retired generation cannot change a different live stream. With
        // no stream live, record its genuine clear for ordinary solo recovery.
        val liveGeneration = MediaControlsStream.generation()
        if (streamGeneration != null && liveGeneration != null && streamGeneration != liveGeneration) return null
        val serial = parts[1].toLongOrNull() ?: return null
        if (serial <= state.getLong(SWIPED, 0L) || serial > state.getLong(SERIAL, 0L)) return null
        if (MediaControlsStream.hostedPrototypeEnabled()) {
            val exact = if (streamGeneration == null)
                liveGeneration == null && MediaControlsService.prototypeCanAcceptSoloDelete(serial)
            else streamGeneration == liveGeneration && MediaControlsStream.prototypeConsiderDelete(streamGeneration, serial) ==
                HostedShadeWriter.ClearDisposition.SUPPRESS_PAUSED
            if (!exact) return null
        }
        state.edit().putLong(SWIPED, serial).apply()
        return DismissedRender(serial, streamGeneration)
    }
}

/** A non-exported callback records an actual swipe even when no service exists. */
class PlaybackCardDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (BuildConfig.DEBUG && PlaybackCardDismissal.ignoreDeliveryForTest(intent)) return
        val render = PlaybackCardDismissal.accept(context, intent.data)
        if (render != null) MediaControlsService.confirmedCardDismissal(render)
        if (BuildConfig.DEBUG) MediaControlsService.deleteDispositionForTest?.invoke(render != null)
    }
}
