package com.example.octo.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.example.octo.R

/**
 * Status-bar notification for [DownloadVideoWorker]'s foreground service.
 *
 * WorkManager stops a non-foreground worker after ~10 minutes, which is plenty for a
 * Short but fatal for an hour-long class — long-form downloads call `setForeground()`
 * with this notification so the transfer may run to completion. The channel is LOW
 * importance (no sound); progress updates are posted to the same id.
 */
object DownloadNotifications {

    const val CHANNEL_ID = "video_downloads"
    const val NOTIFICATION_ID = 1001

    /** Creates the channel once; safe to call repeatedly. */
    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.download_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.download_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * Ongoing download notification. [fraction] is 0..1, or negative when the total is
     * unknown (indeterminate bar). Tapping opens the app via MainActivity's launcher intent.
     */
    fun progress(context: Context, title: String, fraction: Float): Notification {
        ensureChannel(context)
        val percentText = if (fraction >= 0f) {
            " ${(fraction * 100).toInt()}%"
        } else {
            ""
        }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.download_notification_text) + percentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .apply {
                if (fraction >= 0f) {
                    setProgress(100, (fraction * 100).toInt().coerceIn(0, 100), false)
                } else {
                    setProgress(0, 0, true)
                }
            }
            .setContentIntent(MainActivity.launchIntent(context))
            .build()
    }

    /** Posts/updates the progress notification directly (cheaper than re-calling setForeground). */
    fun postProgress(context: Context, title: String, fraction: Float) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.notify(NOTIFICATION_ID, progress(context, title, fraction))
    }

    /** Swaps the ongoing bar for a brief "done" notice so the status bar isn't left dangling. */
    fun showDone(context: Context, title: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.download_notification_done))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(MainActivity.launchIntent(context))
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    /** Cancels the progress notification (used when a download ultimately fails). */
    fun cancel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.cancel(NOTIFICATION_ID)
    }

    private object MainActivity {
        fun launchIntent(context: Context): android.app.PendingIntent {
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            val intent = launch ?: android.content.Intent(context, com.example.octo.MainActivity::class.java)
            return android.app.PendingIntent.getActivity(
                context,
                0,
                intent,
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
    }
}
