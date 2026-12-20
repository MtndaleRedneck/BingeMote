package com.bingemote

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri

internal const val SHADE_PREFS = "playback_shade"

/** Actual user-clear evidence, independent of any controls service lifetime.
 *  A missing foreground row can also mean an ordinary OS/service cancellation. */
internal object PlaybackCardDismissal {
    private const val KEY = "dismissed_until_playing"
    private const val COHORT = "delete_cohort"
    private const val SCHEME = "playback-dismiss"
    private fun prefs(context: Context) = context.getSharedPreferences(SHADE_PREFS, Context.MODE_PRIVATE)
    fun isDismissed(context: Context): Boolean = prefs(context).getBoolean(KEY, false)

    fun pendingIntent(context: Context): PendingIntent {
        val state = prefs(context)
        val cohort = state.getString(COHORT, null) ?: newCohort().also { state.edit().putString(COHORT, it).apply() }
        return PendingIntent.getBroadcast(context, 0,
            Intent(context, PlaybackCardDismissReceiver::class.java).setData(Uri.fromParts(SCHEME, cohort, null)),
            PendingIntent.FLAG_IMMUTABLE)
    }

    /** Retire the accepted delete signal only on a new verified Playing render. */
    fun rearm(context: Context) {
        if (isDismissed(context)) prefs(context).edit().putBoolean(KEY, false).putString(COHORT, newCohort()).apply()
    }

    fun accept(context: Context, data: Uri?): Boolean {
        val state = prefs(context)
        if (data?.scheme != SCHEME || data.schemeSpecificPart != state.getString(COHORT, null) || isDismissed(context)) return false
        state.edit().putBoolean(KEY, true).apply()
        return true
    }

    private fun newCohort() = java.util.UUID.randomUUID().toString()
}

/** An explicit, non-exported notification callback may run after service teardown.
 *  It records the swipe but never starts a foreground or playback service. */
class PlaybackCardDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (BuildConfig.DEBUG && MediaControlsService.ignoreDeleteDeliveryForTest) return
        if (PlaybackCardDismissal.accept(context, intent.data)) MediaControlsService.confirmedCardDismissal()
    }
}
