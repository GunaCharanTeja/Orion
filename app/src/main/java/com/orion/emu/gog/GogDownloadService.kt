package com.orion.emu.gog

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

/** Keeps the phone and the app awake while [GogDownloads] works, and shows how far it is. */
class GogDownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationService.createChannel(this)
        if (intent?.action == ACTION_PAUSE) GogDownloads.pause(intent.getStringExtra(EXTRA_PRODUCT).orEmpty())
        startForeground(ID, notification(GogDownloads.state.value.values.let { all -> all.firstOrNull { it.running && it.step != GogDownload.Step.WAITING } ?: all.firstOrNull { it.running } }))
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orion:gog-download").apply { acquire(LIMIT_MS) }
            wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "orion:gog-download").apply { acquire() }
        }
        if (watcher?.isActive != true) watcher = scope.launch {
            while (true) {
                delay(1000)
                val current = GogDownloads.state.value.values.let { all -> all.firstOrNull { it.running && it.step != GogDownload.Step.WAITING } ?: all.firstOrNull { it.running } } ?: break
                // without the permission the notice is simply not renewed
                runCatching { NotificationManagerCompat.from(this@GogDownloadService).notify(ID, notification(current)) }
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

    private fun notification(download: GogDownload?): Notification {
        val open = PendingIntent.getActivity(this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        val percent = download?.progress?.let { (it * 100).toInt() }
        val builder = NotificationCompat.Builder(this, NotificationService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(download?.name ?: "Orion Emu")
            .setContentText(com.orion.emu.i18n.Tr.t(
                when (download?.step) {
                    GogDownload.Step.DOWNLOADING -> "Downloading from GOG" + (percent?.let { " · $it%" } ?: "") + if (download.speed > 0) " · ${GogDownloads.speed(download.speed)}" +
                        (if (download.secondsLeft > 0) " · ${com.orion.emu.steam.SteamDownloads.timeLeft(download.secondsLeft)}" else "") else ""
                    GogDownload.Step.OFFLINE -> "Waiting for the network"
                    GogDownload.Step.CHECKING -> "Checking files" + (percent?.let { " · $it%" } ?: "")
                    GogDownload.Step.WAITING -> "Waiting its turn"
                    GogDownload.Step.FINISHING -> "Finishing"
                    else -> "Asking GOG"
                },
            ))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (download != null) {
            builder.setProgress(100, percent ?: 0, percent == null)
            val pause = Intent(this, GogDownloadService::class.java).setAction(ACTION_PAUSE).putExtra(EXTRA_PRODUCT, download.product)
            builder.addAction(0, "Pause", PendingIntent.getService(this, download.product.hashCode(), pause, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        return builder.build()
    }

    companion object {
        private const val ID = 102
        private const val ENDED = 20_000_000
        private const val ACTION_PAUSE = "com.orion.emu.gog.PAUSE"
        private const val EXTRA_PRODUCT = "product"
        private const val LIMIT_MS = 12L * 60 * 60 * 1000

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, GogDownloadService::class.java))
        }

        /** Says how a download ended: its running notice goes away, and without this nothing would be left. */
        fun tell(context: Context, product: String, name: String, what: String) {
            val app = context.applicationContext
            // without the permission nothing is said
            runCatching {
                NotificationService.createChannel(app)
                val open = PendingIntent.getActivity(app, 0, app.packageManager.getLaunchIntentForPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE)
                val notice = NotificationCompat.Builder(app, NotificationService.CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_download).setContentTitle(name).setContentText(com.orion.emu.i18n.Tr.t(what))
                    .setStyle(NotificationCompat.BigTextStyle().bigText(com.orion.emu.i18n.Tr.t(what)))
                    .setContentIntent(open).setAutoCancel(true).build()
                NotificationManagerCompat.from(app).notify(ENDED + (product.toLongOrNull()?.rem(1_000_000)?.toInt() ?: 0), notice)
            }
        }
    }
}
