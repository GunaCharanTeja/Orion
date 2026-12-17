package com.orion.emu.steam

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
import com.orion.emu.R
import com.orion.emu.services.NotificationService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keeps the phone and the app awake while [SteamDownloads] works, and shows how far it is. */
class SteamDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationService.createChannel(this)
        if (intent?.action == ACTION_PAUSE) SteamDownloads.pause(this, intent.getIntExtra(EXTRA_APP, 0))
        startForeground(ID, notification(SteamDownloads.state.value.values.firstOrNull { it.running }))
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orion:steam-download").apply { acquire(LIMIT_MS) }
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "orion:steam-download").apply { acquire() }
        }
        if (watcher?.isActive != true) watcher = scope.launch {
            while (true) {
                delay(1000)
                val current = SteamDownloads.state.value.values.let { all -> all.firstOrNull { it.running && it.step != Download.Step.WAITING } ?: all.firstOrNull { it.running } }
                if (current == null) break
                // without the permission the notice is simply not renewed
                runCatching { NotificationManagerCompat.from(this@SteamDownloadService).notify(ID, notification(current)) }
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

    private fun notification(download: Download?): Notification {
        val open = PendingIntent.getActivity(this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        val percent = download?.progress?.let { (it * 100).toInt() }
        val builder = NotificationCompat.Builder(this, NotificationService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_steam)
            .setContentTitle(download?.name ?: "Orion Emu")
            .setContentText(com.orion.emu.i18n.Tr.t(
                when (download?.step) {
                    Download.Step.CLIENT -> "Getting Valve's client files"
                    Download.Step.CHECKING -> (if (download.verify) "Verifying files" else "Checking files") + (percent?.let { " · $it%" } ?: "")
                    Download.Step.GAME -> (if (download.verify) "Repairing" else "Downloading from Steam") + (percent?.let { " · $it%" } ?: "") +
                        if (download.speed > 0) " · ${SteamDownloads.speed(download.speed)}" else ""
                    Download.Step.OFFLINE -> "Waiting for the network"
                    Download.Step.FINISHING -> "Finishing"
                    else -> "Preparing"
                },
            ))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (download != null) {
            builder.setProgress(100, percent ?: 0, percent == null)
            val pause = Intent(this, SteamDownloadService::class.java).setAction(ACTION_PAUSE).putExtra(EXTRA_APP, download.appId)
            builder.addAction(0, "Pause", PendingIntent.getService(this, download.appId, pause, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        return builder.build()
    }

    companion object {
        private const val ID = 101
        private const val ENDED = 10_000_000
        private const val ACTION_PAUSE = "com.orion.emu.steam.PAUSE"
        private const val EXTRA_APP = "app"
        private const val LIMIT_MS = 12L * 60 * 60 * 1000

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, SteamDownloadService::class.java))
        }

        /** Says how a download ended: its running notice goes away, and without this nothing would be left. */
        fun tell(context: Context, appId: Int, name: String, what: String) {
            val app = context.applicationContext
            // without the permission nothing is said
            runCatching {
                NotificationService.createChannel(app)
                val open = PendingIntent.getActivity(app, 0, app.packageManager.getLaunchIntentForPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)
                val notice = NotificationCompat.Builder(app, NotificationService.CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_steam).setContentTitle(name).setContentText(com.orion.emu.i18n.Tr.t(what))
                    .setStyle(NotificationCompat.BigTextStyle().bigText(com.orion.emu.i18n.Tr.t(what)))
                    .setContentIntent(open).setAutoCancel(true).build()
                NotificationManagerCompat.from(app).notify(ENDED + appId, notice)
            }
        }
    }
}
