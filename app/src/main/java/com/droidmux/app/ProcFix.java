package com.droidmux.app;

import android.content.Context;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Android (SELinux) stops normal apps from reading /proc/uptime, /proc/loadavg, /proc/stat and /proc/vmstat, so
 * ps, top, free and uptime fail inside proot. For the files that really are unreadable on this phone we write
 * plausible replacements and bind them over the real paths. Nothing outside proot changes.
 */
final class ProcFix {
    private static final String[] FILES = {"uptime", "loadavg", "stat", "vmstat"};
    private static final String[] PROBE = {"version", "meminfo", "cpuinfo", "sys/kernel/random/boot_id", "net/dev"};
    private static final Map<String, Boolean> readable = new HashMap<>();
    private static boolean logged;

    private ProcFix() {
    }

    private static boolean canRead(String rel) {
        try (InputStream in = new FileInputStream("/proc/" + rel)) {
            return in.read() >= -1;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static synchronized void probe() {
        if (!readable.isEmpty()) return;
        StringBuilder log = new StringBuilder();
        for (String f : FILES) {
            boolean ok = canRead(f);
            readable.put(f, ok);
            log.append(f).append('=').append(ok ? "ok " : "BLOCKED ");
        }
        for (String f : PROBE) log.append(f).append('=').append(canRead(f) ? "ok " : "BLOCKED ");
        DLog.i("procfix", log.toString().trim());
    }

    private static void write(File f, String text) {
        try (OutputStream o = new FileOutputStream(f)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            DLog.e("procfix", "cannot write " + f, e);
        }
    }

    /** proot arguments ("-b", "host:guest", ...) that replace the unreadable /proc files. Rewritten on every call. */
    static List<String> binds(Context c) {
        probe();
        List<String> out = new ArrayList<>();
        File dir = new File(c.getFilesDir(), "procfix");
        dir.mkdirs();
        double up = SystemClock.elapsedRealtime() / 1000.0;
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        long boot = System.currentTimeMillis() / 1000 - (long) up;
        for (String f : FILES) {
            if (Boolean.TRUE.equals(readable.get(f))) continue;
            File fake = new File(dir, f);
            switch (f) {
                case "uptime":
                    write(fake, String.format(Locale.US, "%.2f %.2f\n", up, up * cores * 0.7));
                    break;
                case "loadavg":
                    write(fake, "0.30 0.25 0.20 1/300 4242\n");
                    break;
                case "stat":
                    write(fake, statText(up, cores, boot));
                    break;
                default:
                    write(fake, vmstatText());
            }
            out.add("-b");
            out.add(fake.getAbsolutePath() + ":/proc/" + f);
        }
        if (!logged && !out.isEmpty()) {
            logged = true;
            DLog.i("procfix", "binding " + (out.size() / 2) + " fake /proc files");
        }
        return out;
    }

    private static String statText(double up, int cores, long boot) {
        long total = (long) (up * 100);
        long user = total * 15 / 100, sys = total * 10 / 100, idle = total - user - sys;
        StringBuilder b = new StringBuilder();
        b.append(String.format(Locale.US, "cpu  %d 0 %d %d 0 0 0 0 0 0\n", user * cores, sys * cores, idle * cores));
        for (int i = 0; i < cores; i++) {
            b.append(String.format(Locale.US, "cpu%d %d 0 %d %d 0 0 0 0 0 0\n", i, user, sys, idle));
        }
        b.append("intr 0\nctxt 0\nbtime ").append(boot).append("\nprocesses 1000\nprocs_running 1\nprocs_blocked 0\n");
        return b.toString();
    }

    private static String vmstatText() {
        return "nr_free_pages 100000\nnr_inactive_anon 0\nnr_active_anon 0\nnr_inactive_file 0\nnr_active_file 0\n"
                + "pgpgin 0\npgpgout 0\npswpin 0\npswpout 0\npgfault 0\npgmajfault 0\n";
    }
}
