package com.techgenius.tvoslauncher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/** Garde le launcher éveillé pendant les 10 minutes d'attente du code d'association ADB (voir AdbSansFil). */
public class AttenteAdbService extends Service {
    private volatile boolean lance;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel("adb", "ADB", NotificationManager.IMPORTANCE_LOW));
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, "adb") : new Notification.Builder(this);
            Notification n = b.setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle("Attente du code d'association ADB").build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(7101, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(7101, n);
            }
        } catch (Throwable e) {
            AdbSansFil.journal(this, "Service d'attente : " + e);
        }
        if (!lance) {
            lance = true;
            new Thread(() -> {
                AdbSansFil.attendre(getApplicationContext());
                lance = false;
                stopSelf();
            }, "adb-sans-fil-attente").start();
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
