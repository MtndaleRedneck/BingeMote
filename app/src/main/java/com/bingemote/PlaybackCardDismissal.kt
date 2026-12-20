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

    fun pendingIntent(context: Context, freshPlayingCohort: String?): PendingIntent {
        val state = prefs(context)
        val cohort = freshPlayingCohort ?: state.getString(COHORT, null)
            ?: newPlayingCohort().also { state.edit().putString(COHORT, it).apply() }
        return PendingIntent.getBroadcast(context, 0,
            Intent(context, PlaybackCardDismissReceiver::class.java).setData(Uri.fromParts(SCHEME, cohort, null)),
            PendingIntent.FLAG_IMMUTABLE)
    }

    fun newPlayingCohort() = java.util.UUID.randomUUID().toString()

    /** Retire earlier delete signals after a new verified Playing post succeeds.
     *  Also applies to the first Playing post on a replacement service. */
    fun commitPlayingPost(context: Context, cohort: String) {
        prefs(context).edit().putBoolean(KEY, false).putString(COHORT, cohort).apply()
    }

    fun accept(context: Context, data: Uri?): Boolean {
        val state = prefs(context)
        if (data?.scheme != SCHEME || data.schemeSpecificPart != state.getString(COHORT, null) || isDismissed(context)) return false
        state.edit().putBoolean(KEY, true).apply()
        return true
    }

}

/** An explicit, non-exported notification callback may run after service teardown.
 *  It records the swipe but never starts a foreground or playback service. */
class PlaybackCardDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (BuildConfig.DEBUG && MediaControlsService.ignoreDeleteDeliveryForTest) return
        val accepted = PlaybackCardDismissal.accept(context, intent.data)
        if (accepted) MediaControlsService.confirmedCardDismissal()
        if (BuildConfig.DEBUG) MediaControlsService.deleteDispositionForTest?.invoke(accepted)
    }
}
