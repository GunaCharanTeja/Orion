package com.orion.emu.epic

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

/** Keeps the phone and the app awake while [EpicDownloads] works, and shows how far it is. */
class EpicDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationService.createChannel(this)
        if (intent?.action == ACTION_PAUSE) EpicDownloads.pause(intent.getStringExtra(EXTRA_APP).orEmpty())
        startForeground(ID, notification(EpicDownloads.state.value.values.let { all -> all.firstOrNull { it.running && it.step != EpicDownload.Step.WAITING } ?: all.firstOrNull { it.running } }))
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orion:epic-download").apply { acquire(LIMIT_MS) }
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "orion:epic-download").apply { acquire() }
        }
        if (watcher?.isActive != true) watcher = scope.launch {
            while (true) {
                delay(1000)
                val current = EpicDownloads.state.value.values.let { all -> all.firstOrNull { it.running && it.step != EpicDownload.Step.WAITING } ?: all.firstOrNull { it.running } } ?: break
                // without the permission the notice is simply not renewed
                runCatching { NotificationManagerCompat.from(this@EpicDownloadService).notify(ID, notification(current)) }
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

    private fun notification(download: EpicDownload?): Notification {
        val open = PendingIntent.getActivity(this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        val percent = download?.progress?.let { (it * 100).toInt() }
        val builder = NotificationCompat.Builder(this, NotificationService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(download?.name ?: "Orion Emu")
            .setContentText(com.orion.emu.i18n.Tr.t(
                when (download?.step) {
                    EpicDownload.Step.DOWNLOADING -> "Downloading from Epic" + (percent?.let { " · $it%" } ?: "") + if (download.speed > 0) " · ${EpicDownloads.speed(download.speed)}" +
                        (if (download.secondsLeft > 0) " · ${com.orion.emu.steam.SteamDownloads.timeLeft(download.secondsLeft)}" else "") else ""
                    EpicDownload.Step.OFFLINE -> "Waiting for the network"
                    EpicDownload.Step.CHECKING -> "Checking files" + (percent?.let { " · $it%" } ?: "")
                    EpicDownload.Step.WAITING -> "Waiting its turn"
                    EpicDownload.Step.FINISHING -> "Finishing"
                    else -> "Asking Epic"
                },
            ))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (download != null) {
            builder.setProgress(100, percent ?: 0, percent == null)
            val pause = Intent(this, EpicDownloadService::class.java).setAction(ACTION_PAUSE).putExtra(EXTRA_APP, download.app)
            builder.addAction(0, "Pause", PendingIntent.getService(this, download.app.hashCode(), pause, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        return builder.build()
    }

    companion object {
        private const val ID = 103
        private const val ENDED = 30_000_000
        private const val ACTION_PAUSE = "com.orion.emu.epic.PAUSE"
        private const val EXTRA_APP = "app"
        private const val LIMIT_MS = 12L * 60 * 60 * 1000

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, EpicDownloadService::class.java))
        }

        /** Says how a download ended: its running notice goes away, and without this nothing would be left. */
        fun tell(context: Context, app: String, name: String, what: String) {
            val applicationContext = context.applicationContext
            // without the permission nothing is said
            runCatching {
                NotificationService.createChannel(applicationContext)
                val open = PendingIntent.getActivity(applicationContext, 0, applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName), PendingIntent.FLAG_IMMUTABLE)
                val notice = NotificationCompat.Builder(applicationContext, NotificationService.CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_download).setContentTitle(name).setContentText(com.orion.emu.i18n.Tr.t(what))
                    .setStyle(NotificationCompat.BigTextStyle().bigText(com.orion.emu.i18n.Tr.t(what)))
                    .setContentIntent(open).setAutoCancel(true).build()
                NotificationManagerCompat.from(applicationContext).notify(ENDED + (app.hashCode() and 0xfffff), notice)
            }
        }
    }
}
