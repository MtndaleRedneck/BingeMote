package com.bingemote

import android.app.NotificationManager
import android.app.PendingIntent
import androidx.annotation.MainThread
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
    private const val CANDIDATE = "candidate_delete_cohort"
    private const val CANDIDATE_ID = "candidate_notification_id"
    private const val CANDIDATE_CHANNEL = "candidate_channel"
    const val EXTRA_COHORT = "com.bingemote.playback_shade.DELETE_COHORT"
    private fun prefs(context: Context) = context.getSharedPreferences(SHADE_PREFS, Context.MODE_PRIVATE)
    fun isDismissed(context: Context): Boolean = prefs(context).getBoolean(KEY, false)
    @MainThread fun isAcknowledged(context: Context, cohort: String): Boolean =
        prefs(context).getString(COHORT, null) == cohort && !isDismissed(context)

    @MainThread fun pendingIntent(context: Context, freshPlayingCohort: String?): PendingIntent {
        val state = prefs(context)
        val cohort = freshPlayingCohort ?: state.getString(COHORT, null)
            ?: newPlayingCohort().also { state.edit().putString(COHORT, it).apply() }
        return PendingIntent.getBroadcast(context, 0,
            Intent(context, PlaybackCardDismissReceiver::class.java).setData(Uri.fromParts(SCHEME, cohort, null)),
            PendingIntent.FLAG_IMMUTABLE)
    }

    fun newPlayingCohort() = java.util.UUID.randomUUID().toString()

    /** Issue and acknowledgement share the application main looper with accept().
     *  A return from notify/startForeground is not evidence the OS kept the post. */
    @MainThread fun stagePlayingPost(context: Context, cohort: String, id: Int, channel: String) {
        prefs(context).edit().putString(CANDIDATE, cohort).putInt(CANDIDATE_ID, id)
            .putString(CANDIDATE_CHANNEL, channel).apply()
    }

    @MainThread fun acknowledgeVisiblePost(context: Context): String? {
        val state = prefs(context)
        val token = state.getString(CANDIDATE, null) ?: return null
        val nm = context.getSystemService(NotificationManager::class.java)
        val id = state.getInt(CANDIDATE_ID, -1)
        val channel = state.getString(CANDIDATE_CHANNEL, null)
        if (nm.activeNotifications.none { it.packageName == context.packageName && it.id == id &&
                it.tag == null && it.notification.channelId == channel &&
                it.notification.extras.getString(EXTRA_COHORT) == token }) return null
        state.edit().putString(COHORT, token).putBoolean(KEY, false).remove(CANDIDATE).apply()
        return token
    }

    @MainThread fun accept(context: Context, data: Uri?): Boolean {
        if (data?.scheme != SCHEME) return false
        acknowledgeVisiblePost(context)
        val state = prefs(context)
        val token = data.schemeSpecificPart ?: return false
        if (token == state.getString(CANDIDATE, null)) {
            // The non-exported candidate's own system delete callback is evidence
            // it was posted and swiped faster than the receipt check could see it.
            state.edit().putString(COHORT, token).putBoolean(KEY, true).remove(CANDIDATE).apply()
            return true
        }
        if (token != state.getString(COHORT, null) || isDismissed(context)) return false
        // Still no newer acknowledged post. The old swipe is valid and retires
        // any unacknowledged pre-swipe submission, even if it becomes visible later.
        state.edit().putBoolean(KEY, true).remove(CANDIDATE).apply()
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
