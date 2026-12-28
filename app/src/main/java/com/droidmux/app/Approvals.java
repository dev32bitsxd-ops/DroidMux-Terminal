package com.droidmux.app;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.widget.Toast;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

/**
 * Allow / Deny as a notification. The receiver is not exported and every request has its own random token, so
 * neither another app nor a program in Linux can answer for the user. A locked phone cannot allow anything.
 */
public final class Approvals extends BroadcastReceiver {
    private static final String CHANNEL = "droidmux_approval";
    private static final int ID = 7001;
    /** A longer text would be cut off in the notification, so it can only be allowed inside the app. */
    private static final int MAX_CHARS = 300;
    private static final Map<String, Request> PENDING = new ConcurrentHashMap<>();

    static final class Request {
        final String token = UUID.randomUUID().toString();
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean allowed;

        synchronized void answer(boolean yes) {
            if (done.getCount() == 0) return;
            allowed = yes;
            done.countDown();
        }
    }

    /** Creates a request and shows its notification (if Android lets us). Always call {@link #close}. */
    static Request open(Context c, String title, String text) {
        Request r = new Request();
        PENDING.put(r.token, r);
        try {
            post(c.getApplicationContext(), r, title, text);
        } catch (RuntimeException e) {
            DLog.e("approval", "cannot show the notification", e);
        }
        return r;
    }

    static void close(Context c, Request r) {
        PENDING.remove(r.token);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.cancel(ID);
    }

    static boolean notificationsEnabled(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm.areNotificationsEnabled();
    }

    private static void post(Context c, Request r, String title, String text) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Command approval",
                    NotificationManager.IMPORTANCE_HIGH));
            b = new Notification.Builder(c, CHANNEL).setTimeoutAfter(60000);
        } else {
            b = new Notification.Builder(c).setPriority(Notification.PRIORITY_HIGH)
                    .setDefaults(Notification.DEFAULT_ALL);
        }
        boolean fits = text.length() <= MAX_CHARS;
        String shown = fits ? text : "This command is too long to show here. Tap to read it in DroidMux.";
        Intent openApp = new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        b.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(title)
                .setContentText(shown)
                .setStyle(new Notification.BigTextStyle().bigText(shown))
                .setContentIntent(PendingIntent.getActivity(c, 0, openApp, flags()))
                .setOngoing(true);
        if (fits) b.addAction(action(c, r, true, "Allow"));
        b.addAction(action(c, r, false, "Deny"));
        nm.notify(ID, b.build());
    }

    private static int flags() {
        return PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
    }

    @SuppressWarnings("deprecation")
    private static Notification.Action action(Context c, Request r, boolean allow, String label) {
        Intent i = new Intent(c, Approvals.class)
                .setData(Uri.parse("droidmux-approval:" + r.token + "/" + (allow ? "allow" : "deny")));
        return new Notification.Action.Builder(0, label, PendingIntent.getBroadcast(c, 0, i, flags())).build();
    }

    @Override
    public void onReceive(Context c, Intent i) {
        Uri u = i.getData();
        if (u == null) return;
        String[] p = u.getSchemeSpecificPart().split("/");
        Request r = p.length == 2 ? PENDING.get(p[0]) : null;
        if (r == null) return; // expired, or the app was restarted
        boolean allow = p[1].equals("allow");
        KeyguardManager k = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
        if (allow && k.isKeyguardLocked()) {
            Toast.makeText(c, "Unlock the phone first, then tap Allow again.", Toast.LENGTH_LONG).show();
            return;
        }
        DLog.i("approval", "notification: " + p[1]);
        r.answer(allow);
    }
}
