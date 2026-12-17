package com.orion.emu.library

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.orion.emu.services.NotificationService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keeps the phone and the app awake while [PackageDownloads] works, and shows how far it is. */
class PackageDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationService.createChannel(this)
        startForeground(ID, notification(running()))
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orion:packages").apply { acquire(LIMIT_MS) }
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "orion:packages").apply { acquire() }
        }
        if (watcher?.isActive != true) watcher = scope.launch {
            while (true) {
                delay(1000)
                val now = running()
                if (now.isEmpty()) break
                // without the permission the notice is simply not renewed
                runCatching { NotificationManagerCompat.from(this@PackageDownloadService).notify(ID, notification(now)) }
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { wake?.release() }
        runCatching { wifi?.release() }
        super.onDestroy()
    }

    private fun running() = PackageDownloads.state.value.values.filter { it.running }

    private fun notification(tasks: List<PackageTask>): Notification {
        val open = PendingIntent.getActivity(this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        val first = tasks.firstOrNull { it.step == PackageTask.Step.DOWNLOADING } ?: tasks.firstOrNull()
        val percent = first?.takeIf { it.total > 0 }?.let { (it.done * 100 / it.total).toInt() }
        return NotificationCompat.Builder(this, NotificationService.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(com.orion.emu.i18n.Tr.t(if (tasks.size > 1) "Adding ${tasks.size} packages" else first?.offer?.verName ?: "Orion Emu"))
            .setContentText(com.orion.emu.i18n.Tr.t(
                when (first?.step) {
                    PackageTask.Step.DOWNLOADING -> "Downloading" + (percent?.let { " · $it%" } ?: "")
                    PackageTask.Step.UNPACKING -> "Unpacking"
                    else -> "Preparing"
                },
            ))
            .setProgress(100, percent ?: 0, percent == null)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val ID = 102
        private const val LIMIT_MS = 3L * 60 * 60 * 1000

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, PackageDownloadService::class.java))
        }
    }
}
