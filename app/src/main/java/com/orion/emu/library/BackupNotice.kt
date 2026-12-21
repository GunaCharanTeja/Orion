package com.orion.emu.library

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** The notification that shows a backup's percentage while it is written. */
class BackupNotice(private val context: Context) {

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val compat = NotificationManagerCompat.from(context)
    private var last = -1

    init {
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Backups", NotificationManager.IMPORTANCE_LOW))
        }
    }

    fun update(percent: Int) {
        if (percent == last) return
        last = percent
        post(
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Backing up Orion, keep the app open")
                .setContentText("$percent%")
                .setProgress(100, percent, false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build()
        )
    }

    fun done(name: String) = post(
        NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Backup saved")
            .setContentText(name)
            .setAutoCancel(true)
            .build()
    )

    fun failed(message: String?) = post(
        NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Backup failed")
            .setContentText(message ?: "Try again")
            .setAutoCancel(true)
            .build()
    )

    private fun post(notification: Notification) {
        if (compat.areNotificationsEnabled()) compat.notify(ID, notification)
    }

    companion object {
        private const val CHANNEL = "orion-backup"
        private const val ID = 7
    }
}
