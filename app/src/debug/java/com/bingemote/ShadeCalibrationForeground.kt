package com.bingemote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder

/** Non-exported debug-only comparator with real framework FGS flags. */
class ShadeCalibrationForeground : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT != 34 || Build.HARDWARE != "ranchu" || intent?.action != ACTION) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startForeground(FGS_ID, notification(getSystemService(NotificationManager::class.java), this, FGS_TITLE))
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val ACTION = "com.bingemote.shade.calibration.FOREGROUND"
        const val STOCK_ID = 6410
        const val FGS_ID = 6411
        const val STOCK_TITLE = "Swipe calibration ordinary"
        const val FGS_TITLE = "Swipe calibration foreground"
        private const val CHANNEL = "shade_calibration_debug_v1"

        fun notification(nm: NotificationManager, context: android.content.Context, title: String): Notification {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Swipe calibration", NotificationManager.IMPORTANCE_LOW))
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText("Synthetic notification for a horizontal swipe")
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .setOnlyAlertOnce(true)
                .setOngoing(false)
                .build()
        }
    }
}
