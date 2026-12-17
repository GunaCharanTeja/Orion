package com.orion.emu.library

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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

/** Keeps the phone and the app awake while [GameMoves] copies, and shows how far it is. */
class DriveMoveService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationService.createChannel(this)
        startForeground(ID, notification(GameMoves.state.value))
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "orion:move").apply { acquire(LIMIT_MS) }
        }
        if (watcher?.isActive != true) watcher = scope.launch {
            while (true) {
                delay(1000)
                val now = GameMoves.state.value ?: break
                // without the permission the notice is simply not renewed
                runCatching { NotificationManagerCompat.from(this@DriveMoveService).notify(ID, notification(now)) }
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { wake?.release() }
        super.onDestroy()
    }

    private fun notification(move: GameMove?): Notification {
        val open = PendingIntent.getActivity(this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        val percent = move?.takeIf { it.total > 0 }?.let { (it.done * 100 / it.total).toInt() }
        return NotificationCompat.Builder(this, NotificationService.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(move?.name ?: "Orion Emu")
            .setContentText(com.orion.emu.i18n.Tr.t(
                if (move == null) "Preparing"
                else if (move.switching) "Removing the old copy"
                else (if (move.back) "Moving off drive C" else "Moving to drive C") + (percent?.let { " · $it%" } ?: ""),
            ))
            .setProgress(100, percent ?: 0, percent == null || move.switching)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val ID = 103
        private const val LIMIT_MS = 3L * 60 * 60 * 1000

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, DriveMoveService::class.java))
        }
    }
}
