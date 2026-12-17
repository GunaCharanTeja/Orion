package com.orion.emu.services;

import android.content.Context;
import com.orion.emu.core.AppUtils;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import android.os.PowerManager;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import androidx.core.content.ContextCompat;
import com.orion.emu.R;
import com.orion.emu.core.ProcessHelper;

public class NotificationService extends Service {
    public static final String CHANNEL_ID = "Orion";
    private static final int NOTIFICATION_ID = 100;

    public static void createChannel(Context context) {
        AppUtils.createNotificationChannel(context, CHANNEL_ID, "Orion Emu", "Keeps a running game alive", NotificationManager.IMPORTANCE_LOW);
    }

    private static PowerManager.WakeLock wakeLock = null;
    private static boolean isRunning = false;
    
    public static void acquireLock() {
        if (wakeLock == null || (wakeLock != null && wakeLock.isHeld())) return;
        
        wakeLock.acquire();
    }
    
    public static void releaseLock() {
        if (wakeLock == null || (wakeLock != null && !wakeLock.isHeld())) return;
        
        wakeLock.release();
    }
    
    public static boolean isRunning() {
        return isRunning;
    }
    
	@Override
	public void onCreate() {
		super.onCreate();
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {	
		// tapping it brings Orion, with the game on top, back to the front
		PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, getPackageManager().getLaunchIntentForPackage(getPackageName()), PendingIntent.FLAG_IMMUTABLE);
		NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
			.setSmallIcon(R.drawable.ic_stat_ab_gear_0011)
			.setContentTitle("Orion Emu")
			.setContentText(com.orion.emu.i18n.Tr.t("Orion Emu is running, do not kill or swipe this notification"))
			.setPriority(NotificationCompat.PRIORITY_LOW)
        	.setContentIntent(pendingIntent)
		    .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
		    .setOngoing(true);
        
		Notification notification = builder.build();
		startForeground(NOTIFICATION_ID, notification);
        
        PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NotificationService::KeepAlive");
        
        isRunning = true;
        
		return START_NOT_STICKY;
	}

	@Override
	public void onTaskRemoved(Intent rootIntent) {
		stopForeground(STOP_FOREGROUND_REMOVE);
		stopSelf();
        releaseLock();
        ProcessHelper.killAllWineProcesses();
        isRunning = false;
	}
    
    @Override
    public void onDestroy() {
        super.onDestroy();
        releaseLock();
        isRunning = false;
    }

	@Nullable
	@Override
	public IBinder onBind(Intent intent) {
		return null;
	}
}
