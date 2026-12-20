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
    private const val SCHEME = "playback-dismiss"
    private fun prefs(context: Context) = context.getSharedPreferences(SHADE_PREFS, Context.MODE_PRIVATE)

    fun dismissedThrough(context: Context): Long = prefs(context).getLong(SWIPED, 0L)
    fun isDismissed(context: Context): Boolean {
        val state = prefs(context)
        val through = state.getLong(SWIPED, 0L)
        return through > 0L && through >= state.getLong(INTERACTED, 0L)
    }

    data class DeleteAction(val serial: Long, val intent: PendingIntent)
    data class DismissedRender(val serial: Long, val shared: Boolean)

    /** Called on the same application main looper as onReceive() and interacting(). */
    @MainThread fun newAction(context: Context, shared: Boolean): DeleteAction {
        val state = prefs(context)
        val installation = state.getString(INSTALL, null) ?: java.util.UUID.randomUUID().toString()
        val serial = state.getLong(SERIAL, 0L) + 1L
        state.edit().putString(INSTALL, installation).putLong(SERIAL, serial).apply()
        val data = Uri.fromParts(SCHEME, "$installation/$serial/${if (shared) 1 else 0}", null)
        val intent = PendingIntent.getBroadcast(context, 0,
            Intent(context, PlaybackCardDismissReceiver::class.java).setData(data), PendingIntent.FLAG_IMMUTABLE)
        return DeleteAction(serial, intent)
    }

    /** Only a validated action from a real card is affirmative newer evidence. */
    @MainThread fun interacting(context: Context, serial: Long) {
        val state = prefs(context)
        if (serial > state.getLong(INTERACTED, 0L)) state.edit().putLong(INTERACTED, serial).apply()
    }

    /** An explicit delete itself is posted evidence for that render, not evidence
     *  about any other render. A newer interaction can resolve Paused suppression
     *  without allowing a delayed older swipe to revive older in-flight actions. */
    @MainThread fun accept(context: Context, data: Uri?): DismissedRender? {
        if (data?.scheme != SCHEME) return null
        val parts = data.schemeSpecificPart?.split('/', limit = 3) ?: return null
        val state = prefs(context)
        if (parts.size !in 2..3 || parts[0] != state.getString(INSTALL, null)) return null
        val shared = when (parts.getOrNull(2)) { "1" -> true; "0", null -> false; else -> return null }
        val serial = parts[1].toLongOrNull() ?: return null
        if (serial <= state.getLong(SWIPED, 0L) || serial > state.getLong(SERIAL, 0L)) return null
        state.edit().putLong(SWIPED, serial).apply()
        return DismissedRender(serial, shared)
    }
}

/** A non-exported callback records an actual swipe even when no service exists. */
class PlaybackCardDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (BuildConfig.DEBUG && MediaControlsService.ignoreDeleteDeliveryForTest) return
        val render = PlaybackCardDismissal.accept(context, intent.data)
        if (render != null) MediaControlsService.confirmedCardDismissal(render)
        if (BuildConfig.DEBUG) MediaControlsService.deleteDispositionForTest?.invoke(render != null)
    }
}
