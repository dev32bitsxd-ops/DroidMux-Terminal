package com.droidmux.app;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Pauses the Linux processes of DroidMux (SIGSTOP) for 15 seconds when the phone is too hot, memory or battery is
 * low, or the system is so busy that DroidMux is scheduled late. After a pause there is a 30 s cool-down in which
 * no new pause starts, so servers always get running time. Shells themselves are never paused.
 *
 * Recovery: only PIDs this guard stopped are resumed (SIGCONT), when the pause ends, on "Resume now", when the
 * guard stops, and (for leftovers of a killed earlier run) once when it starts.
 */
final class ThermalGuard {
    static final int PAUSE_SECONDS = 15;
    static final int COOLDOWN_SECONDS = 30;
    static final int WARN_AFTER = 5;
    private static final String[] KEEP_RUNNING = {"sh", "bash", "ash", "dash", "libproot.so", "libproot-loader"};

    interface Notice {
        void show(String text);
    }

    static final List<Notice> LISTENERS = new CopyOnWriteArrayList<>();

    enum State {IDLE, PAUSED, COOLDOWN}

    private static final Object LOCK = new Object();
    private static Thread thread;
    private static volatile boolean running;
    private static volatile State state = State.IDLE;
    private static volatile long pausedUntil;
    private static volatile long cooldownUntil;
    private static volatile long lastResume;
    private static volatile int consecutive;
    private static volatile int pauseCount;
    private static volatile String lastReason = "-";
    private static final Set<Integer> STOPPED = new HashSet<>();

    // last readings (for status)
    private static volatile float temp = -1;
    private static volatile int batLevel = -1;
    private static volatile boolean plugged;
    private static volatile int memFree = -1;
    private static volatile long delayMs;
    private static final long[] DELAYS = new long[10];
    private static int delayN;

    private ThermalGuard() {
    }

    static boolean running() {
        return running;
    }

    /** True while the guard has paused things because the phone is too hot, low on memory or on low battery. */
    static boolean paused() {
        return running && state == State.PAUSED;
    }

    static void addListener(Notice n) {
        if (!LISTENERS.contains(n)) LISTENERS.add(n);
    }

    static void removeListener(Notice n) {
        LISTENERS.remove(n);
    }

    private static void notice(String s) {
        DLog.i("thermal", s);
        for (Notice n : LISTENERS) {
            try {
                n.show(s);
            } catch (RuntimeException ignored) {
                // a closed session must not break the guard
            }
        }
    }

    // ------------------------------------------------------------------ lifecycle

    static void start(final Context c) {
        synchronized (LOCK) {
            if (running) return;
            running = true;
            recoverLeftovers();
            final Context app = c.getApplicationContext();
            thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop(app);
                }
            }, "thermal-guard");
            thread.setDaemon(true);
            thread.start();
            DLog.i("thermal", "guard started");
        }
    }

    static void stop() {
        Thread t;
        synchronized (LOCK) {
            running = false;
            t = thread;
            thread = null;
        }
        if (t != null) {
            t.interrupt();
            try {
                t.join(1500);
            } catch (InterruptedException ignored) {
                // continue
            }
        }
        resumeStopped();
        state = State.IDLE;
        DLog.i("thermal", "guard stopped");
    }

    static void resumeNow() {
        resumeStopped();
        if (state == State.PAUSED) {
            state = State.COOLDOWN;
            cooldownUntil = SystemClock.elapsedRealtime() + COOLDOWN_SECONDS * 1000L;
            lastResume = SystemClock.elapsedRealtime();
            notice(I18n.t("thermal.resume"));
        }
    }

    // ------------------------------------------------------------------ main loop

    private static void loop(Context c) {
        ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        Prefs prefs = new Prefs(c);
        while (running) {
            long t0 = SystemClock.elapsedRealtime();
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                break;
            }
            long late = Math.max(0, SystemClock.elapsedRealtime() - t0 - 1000);
            DELAYS[delayN++ % DELAYS.length] = late;
            delayMs = late;
            try {
                tick(c, am, prefs);
            } catch (RuntimeException e) {
                DLog.e("thermal", "tick failed", e);
            }
        }
        resumeStopped();
    }

    private static long median() {
        if (delayN < DELAYS.length) return 0; // not enough samples yet
        long[] s = Arrays.copyOf(DELAYS, DELAYS.length);
        Arrays.sort(s);
        return s[s.length / 2];
    }

    private static void tick(Context c, ActivityManager am, Prefs prefs) {
        Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) {
            int t = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
            temp = t < 0 ? -1 : t / 10f;
            int lvl = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            batLevel = lvl < 0 || scale <= 0 ? -1 : lvl * 100 / scale;
            plugged = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
        }
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        memFree = mi.totalMem > 0 ? (int) (mi.availMem * 100 / mi.totalMem) : -1;

        long now = SystemClock.elapsedRealtime();
        switch (state) {
            case PAUSED:
                if (now >= pausedUntil) {
                    resumeNow();
                }
                return;
            case COOLDOWN:
                if (now >= cooldownUntil) state = State.IDLE;
                return;
            default:
        }
        String reason = null;
        if (temp >= 0 && temp >= prefs.tempLimit()) {
            reason = I18n.t("thermal.r.temp", String.format(java.util.Locale.US, "%.1f", temp));
        } else if (memFree >= 0 && (memFree < prefs.memMinPct() || mi.lowMemory)) {
            reason = I18n.t("thermal.r.mem", memFree);
        } else if (!plugged && batLevel >= 0 && batLevel < prefs.batMinPct()) {
            reason = I18n.t("thermal.r.bat", batLevel);
        } else if (median() > 250) {
            reason = I18n.t("thermal.r.lat", median());
        }
        if (reason != null) pause(reason, now);
    }

    private static void pause(String reason, long now) {
        List<Integer> pids = targets();
        if (pids.isEmpty()) return; // nothing to pause: stay silent
        int n = 0;
        synchronized (STOPPED) {
            for (int pid : pids) {
                try {
                    Os.kill(pid, OsConstants.SIGSTOP);
                    STOPPED.add(pid);
                    n++;
                } catch (Exception e) {
                    DLog.e("thermal", "SIGSTOP " + pid + " failed", e);
                }
            }
        }
        if (n == 0) return;
        consecutive = now - lastResume < 90000 ? consecutive + 1 : 1;
        pauseCount++;
        lastReason = reason;
        state = State.PAUSED;
        pausedUntil = now + PAUSE_SECONDS * 1000L;
        notice(I18n.t("thermal.pause", n, PAUSE_SECONDS, reason));
        if (consecutive >= WARN_AFTER && consecutive % WARN_AFTER == 0) {
            notice(I18n.t("thermal.warn", consecutive));
        }
    }

    // ------------------------------------------------------------------ processes

    private static String[] statOf(int pid) {
        try {
            String s = I18n.readText(new File("/proc/" + pid + "/stat"));
            int a = s.indexOf('(');
            int z = s.lastIndexOf(')');
            if (a < 0 || z < a || z + 2 >= s.length()) return null;
            return new String[]{s.substring(a + 1, z), s.substring(z + 2, z + 3)};
        } catch (IOException e) {
            return null;
        }
    }

    /** Own-uid processes except this app, shells and proot itself. */
    private static List<Integer> targets() {
        List<Integer> out = new ArrayList<>();
        File[] all = new File("/proc").listFiles();
        if (all == null) return out;
        int me = Process.myPid();
        int uid = Process.myUid();
        for (File f : all) {
            String n = f.getName();
            if (!n.matches("[0-9]+")) continue;
            int pid = Integer.parseInt(n);
            if (pid == me) continue;
            try {
                if (Os.stat(f.getPath()).st_uid != uid) continue;
            } catch (Exception e) {
                continue;
            }
            String[] st = statOf(pid);
            if (st == null) continue;
            if (st[1].equals("T") || st[1].equals("Z") || st[1].equals("X")) continue;
            boolean keep = false;
            for (String k : KEEP_RUNNING) if (st[0].equals(k)) keep = true;
            if (!keep) out.add(pid);
        }
        return out;
    }

    private static void resumeStopped() {
        synchronized (STOPPED) {
            for (int pid : STOPPED) {
                try {
                    Os.kill(pid, OsConstants.SIGCONT);
                } catch (Exception ignored) {
                    // the process already ended
                }
            }
            STOPPED.clear();
        }
    }

    /** At start: processes of an earlier DroidMux run that are still stopped (state T) are resumed once. */
    private static void recoverLeftovers() {
        File[] all = new File("/proc").listFiles();
        if (all == null) return;
        int me = Process.myPid();
        int uid = Process.myUid();
        for (File f : all) {
            String n = f.getName();
            if (!n.matches("[0-9]+")) continue;
            int pid = Integer.parseInt(n);
            if (pid == me) continue;
            try {
                if (Os.stat(f.getPath()).st_uid != uid) continue;
                String[] st = statOf(pid);
                if (st != null && st[1].equals("T")) {
                    Os.kill(pid, OsConstants.SIGCONT);
                    DLog.i("thermal", "resumed leftover stopped process " + pid + " (" + st[0] + ")");
                }
            } catch (Exception ignored) {
                // not ours to touch
            }
        }
    }

    // ------------------------------------------------------------------ status

    static String stateName() {
        if (!running) return I18n.t("thermal.state.off");
        switch (state) {
            case PAUSED:
                return I18n.t("thermal.state.paused");
            case COOLDOWN:
                return I18n.t("thermal.state.cooldown");
            default:
                return I18n.t("thermal.state.idle");
        }
    }

    /** One short line for the notification. */
    static String shortStatus() {
        String t = temp < 0 ? "?" : String.format(java.util.Locale.US, "%.0f", temp);
        return I18n.t("notif.line", stateName(), t, memFree < 0 ? "?" : String.valueOf(memFree));
    }

    static String status(Context c) {
        Prefs p = new Prefs(c);
        return I18n.t("thermal.status",
                p.thermalEnabled() ? "on" : "off", stateName(),
                temp < 0 ? "?" : String.format(java.util.Locale.US, "%.1f", temp),
                batLevel < 0 ? "?" : String.valueOf(batLevel), plugged ? "charging" : "not charging",
                memFree < 0 ? "?" : String.valueOf(memFree), String.valueOf(delayMs),
                String.valueOf(p.tempLimit()), String.valueOf(p.memMinPct()), String.valueOf(p.batMinPct()),
                String.valueOf(pauseCount), lastReason);
    }
}
