package com.droidmux.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * Foreground service that keeps DroidMux (and the servers running in it) alive while the screen is off:
 * a partial wake lock and a Wi-Fi lock, plus the thermal/resource guard. Optional, switched in Settings.
 */
public class KeepAliveService extends Service {
    static final String ACTION_STOP = "com.droidmux.action.STOP_KEEPALIVE";
    static final String ACTION_RESUME = "com.droidmux.action.RESUME_NOW";
    private static final String CHANNEL = "droidmux_keepalive";
    private static final int ID = 7;

    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(ID, build());
            handler.postDelayed(this, 10000);
        }
    };

    static void start(Context c) {
        Intent i = new Intent(c, KeepAliveService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (RuntimeException e) {
            DLog.e("keepalive", "cannot start service", e);
        }
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, KeepAliveService.class));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification build() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), 0);
        PendingIntent resume = PendingIntent.getService(this, 1,
                new Intent(this, KeepAliveService.class).setAction(ACTION_RESUME), 0);
        PendingIntent stopIt = PendingIntent.getService(this, 2,
                new Intent(this, KeepAliveService.class).setAction(ACTION_STOP), 0);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(I18n.t("notif.title"))
                .setContentText(ThermalGuard.shortStatus())
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(0, I18n.t("notif.resume"), resume)
                .addAction(0, I18n.t("notif.stop"), stopIt);
        return b.build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            new Prefs(this).setKeepAlive(false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_RESUME.equals(action)) ThermalGuard.resumeNow();
        I18n.init(this);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "DroidMux", NotificationManager.IMPORTANCE_LOW));
        }
        startForeground(ID, build());
        if (wake == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidMux:keepalive");
            wake.setReferenceCounted(false);
            wake.acquire();
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DroidMux:wifi");
                wifi.setReferenceCounted(false);
                wifi.acquire();
            } catch (RuntimeException e) {
                DLog.e("keepalive", "wifi lock failed", e);
            }
            handler.postDelayed(refresh, 10000);
            DLog.i("keepalive", "service started");
        }
        if (new Prefs(this).thermalEnabled()) ThermalGuard.start(this);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(refresh);
        ThermalGuard.stop();
        if (wake != null && wake.isHeld()) wake.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        wake = null;
        wifi = null;
        DLog.i("keepalive", "service stopped");
        super.onDestroy();
    }
}
