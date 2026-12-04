package io.github.project.vault.core.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import io.github.project.vault.R
import io.github.project.vault.ui.MainActivity

/**
 * Holds the process at foreground priority while a backup or restore runs.
 *
 * Without a foreground service Android drops the app to cached as soon as it is
 * backgrounded or the screen locks, and freezes the process. A frozen process stops
 * mid-`tar`: the progress dialog stops advancing and the archive being written is left
 * truncated. The manifest already requested FOREGROUND_SERVICE_DATA_SYNC, but no service
 * was ever declared to use it.
 */
class BackupService : Service() {

    companion object {
        private const val CHANNEL_ID = "vault_backup"
        private const val NOTIFICATION_ID = 4211
        private const val EXTRA_TITLE = "title"

        fun start(context: Context, title: String) {
            val intent = Intent(context, BackupService::class.java)
                .putExtra(EXTRA_TITLE, title)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BackupService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Backup running"
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification(title))
        return START_NOT_STICKY
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Backup",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps FrostBackup running while it backs up or restores app data"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText("FrostBackup is working. Keep this running until it finishes.")
            .setSmallIcon(R.drawable.ic_frost_brand_logo)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openApp)
            .build()
    }
}
