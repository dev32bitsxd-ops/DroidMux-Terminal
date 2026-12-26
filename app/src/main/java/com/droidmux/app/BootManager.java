package com.droidmux.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.Os;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * droidmux-boot: autostart for tools, scripts and services, per distro.
 *
 * <pre>
 * /boot/10-name.sh                 a script that runs once at boot
 * /boot/services/name/run          a service that is kept running (restarted a few times if it dies)
 * /boot/droidmux/config/boot.conf  switches, timeout, restart limit
 * /boot/droidmux/{data,support,logs,plugins}   DroidMux's own folder in the distro
 * </pre>
 *
 * "Boot" is the first time a session of the distro opens after DroidMux started (or, for entries marked appstart,
 * when the app opens). It never blocks a session: everything runs in the background with a time limit.
 * Nothing here changes Android, and nothing is exposed to other apps.
 */
final class BootManager {
    private BootManager() {
    }

    private static final int DEFAULT_TIMEOUT = 120;
    private static final int DEFAULT_RESTARTS = 3;
    private static final int MAX_FAILS = 3;
    private static final long LOG_MAX = 1024 * 1024;
    private static final int LOG_KEEP = 5;

    private static final Set<String> BOOTED = new HashSet<>();
    private static boolean appStarted;
    private static final Map<String, Svc> SERVICES = new ConcurrentHashMap<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);

    // ------------------------------------------------------------------ paths and layout

    static File boot(Context c, Distro d) {
        return new File(AlpineManager.rootfs(c, d), "boot");
    }

    static File dmDir(Context c, Distro d) {
        return new File(boot(c, d), "droidmux");
    }

    static File confFile(Context c, Distro d) {
        return new File(dmDir(c, d), "config/boot.conf");
    }

    static File logsDir(Context c, Distro d) {
        return new File(dmDir(c, d), "logs");
    }

    private static final String README = "DroidMux boot folder\n"
            + "\n"
            + "  /boot/*.sh                  scripts that run once at boot (in name order: 10-a.sh, 20-b.sh ...)\n"
            + "  /boot/services/<name>/run   services that are kept running\n"
            + "  /boot/droidmux/config/      boot.conf (switches, timeout, restart limit)\n"
            + "  /boot/droidmux/data/        extra data for your scripts, tools and services\n"
            + "  /boot/droidmux/support/     supporting files\n"
            + "  /boot/droidmux/logs/        boot and service logs\n"
            + "  /boot/droidmux/plugins/     plugin files (droidmux-plugin)\n"
            + "\n"
            + "Manage it with: droidmux-boot help\n"
            + "The Linux kernel is the phone's, so this folder is not a bootloader folder.\n";

    private static final String DEFAULT_CONF = "# DroidMux boot configuration for this distro.\n"
            + "# timeout=SECONDS      time limit for one script (10..600)\n"
            + "# restarts=N           how many times a service that keeps dying is restarted (0..10)\n"
            + "# off ENTRY            entry is switched off (script file name, or svc/NAME for a service)\n"
            + "# appstart ENTRY       run the entry when the app opens, instead of when a session opens\n"
            + "timeout=" + DEFAULT_TIMEOUT + "\n"
            + "restarts=" + DEFAULT_RESTARTS + "\n";

    /** Creates the folders (idempotent). Never overwrites anything. */
    static void ensureLayout(Context c, Distro d) {
        File b = boot(c, d);
        String[] dirs = {"", "services", "droidmux/config", "droidmux/data", "droidmux/support", "droidmux/logs",
                "droidmux/plugins", "droidmux/plugin-data", "droidmux/broker"};
        for (String s : dirs) {
            File f = s.isEmpty() ? b : new File(b, s);
            if (!f.isDirectory()) f.mkdirs();
        }
        new File(AlpineManager.rootfs(c, d), "sdcard/DroidMux").mkdirs();
        try {
            if (!confFile(c, d).exists()) write(confFile(c, d), DEFAULT_CONF);
            File rd = new File(b, "README.txt");
            if (!rd.exists()) write(rd, README);
        } catch (IOException e) {
            DLog.e("boot", "cannot write the boot files for " + d.id, e);
        }
    }

    static void write(File f, String text) throws IOException {
        File t = new File(f.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(t)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (!t.renameTo(f)) {
            t.delete();
            throw new IOException("cannot write " + f);
        }
    }

    // ------------------------------------------------------------------ global switches and state

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("droidmux_boot", Context.MODE_PRIVATE);
    }

    static boolean globalOn(Context c) {
        return sp(c).getBoolean("enabled", true);
    }

    /** True when the user created C:\DroidMux\no-boot: boot is skipped no matter what is configured. */
    static boolean noBootMarker(Context c) {
        try {
            return new File(WinFs.userDir(c), "no-boot").exists();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String failKey(Context c, Distro d, String entry) {
        int n = Inst.idOf(c);
        return "fail." + (n == 0 ? "" : n + ".") + d.id + "." + entry;
    }

    private static int fails(Context c, Distro d, String entry) {
        return sp(c).getInt(failKey(c, d, entry), 0);
    }

    private static void setFails(Context c, Distro d, String entry, int n) {
        sp(c).edit().putInt(failKey(c, d, entry), n).apply();
    }

    // ------------------------------------------------------------------ configuration file

    static final class Conf {
        int timeout = DEFAULT_TIMEOUT;
        int restarts = DEFAULT_RESTARTS;
        final Set<String> off = new HashSet<>();
        final Set<String> appstart = new HashSet<>();
        final List<String> other = new ArrayList<>(); // comments and unknown lines are kept as they are
    }

    static Conf loadConf(Context c, Distro d) {
        Conf cf = new Conf();
        File f = confFile(c, d);
        if (!f.isFile()) return cf;
        try {
            for (String raw : I18n.readText(f).split("\n")) {
                String l = raw.trim();
                if (l.startsWith("off ")) {
                    cf.off.add(l.substring(4).trim());
                } else if (l.startsWith("appstart ")) {
                    cf.appstart.add(l.substring(9).trim());
                } else if (l.startsWith("timeout=")) {
                    cf.timeout = clamp(l.substring(8), 10, 600, DEFAULT_TIMEOUT);
                } else if (l.startsWith("restarts=")) {
                    cf.restarts = clamp(l.substring(9), 0, 10, DEFAULT_RESTARTS);
                } else if (!l.isEmpty()) {
                    cf.other.add(raw);
                }
            }
        } catch (IOException e) {
            DLog.e("boot", "cannot read " + f, e);
        }
        return cf;
    }

    private static int clamp(String v, int lo, int hi, int def) {
        try {
            return Math.max(lo, Math.min(hi, Integer.parseInt(v.trim())));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** Saves the configuration. The previous file is kept as boot.conf.bak. */
    static void saveConf(Context c, Distro d, Conf cf) throws IOException {
        File f = confFile(c, d);
        if (f.isFile()) {
            File bak = new File(f.getPath() + ".bak");
            try (InputStream in = new FileInputStream(f); FileOutputStream o = new FileOutputStream(bak)) {
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) > 0) o.write(b, 0, n);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String l : cf.other) sb.append(l).append('\n');
        sb.append("timeout=").append(cf.timeout).append('\n');
        sb.append("restarts=").append(cf.restarts).append('\n');
        List<String> off = new ArrayList<>(cf.off);
        Collections.sort(off);
        for (String s : off) sb.append("off ").append(s).append('\n');
        List<String> as = new ArrayList<>(cf.appstart);
        Collections.sort(as);
        for (String s : as) sb.append("appstart ").append(s).append('\n');
        write(f, sb.toString());
    }

    // ------------------------------------------------------------------ entries

    private static boolean validName(String n) {
        return n != null && n.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,39}");
    }

    private static List<String> scripts(Context c, Distro d) {
        List<String> out = new ArrayList<>();
        File[] fs = boot(c, d).listFiles();
        if (fs == null) return out;
        for (File f : fs) if (f.isFile() && f.getName().endsWith(".sh") && validName(f.getName())) out.add(f.getName());
        Collections.sort(out);
        return out;
    }

    private static List<String> services(Context c, Distro d) {
        List<String> out = new ArrayList<>();
        File[] fs = new File(boot(c, d), "services").listFiles();
        if (fs == null) return out;
        for (File f : fs) if (f.isDirectory() && validName(f.getName()) && new File(f, "run").isFile()) out.add(f.getName());
        Collections.sort(out);
        return out;
    }

    // ------------------------------------------------------------------ log

    static synchronized void log(Context c, Distro d, String file, String text) {
        try {
            File dir = logsDir(c, d);
            dir.mkdirs();
            File f = new File(dir, file);
            if (f.length() > LOG_MAX) rotate(f);
            String t = text.length() > 4000 ? text.substring(0, 4000) + "..." : text;
            try (FileOutputStream o = new FileOutputStream(f, true)) {
                o.write((FMT.format(new Date()) + " " + t.replace("\r", "") + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException e) {
            DLog.e("boot", "cannot write the log", e);
        }
    }

    private static void rotate(File f) {
        new File(f.getPath() + "." + LOG_KEEP).delete();
        for (int i = LOG_KEEP - 1; i >= 1; i--) new File(f.getPath() + "." + i).renameTo(new File(f.getPath() + "." + (i + 1)));
        f.renameTo(new File(f.getPath() + ".1"));
    }

    private static String tail(File f, int lines) {
        if (!f.isFile()) return "";
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long len = r.length();
            long start = Math.max(0, len - 64 * 1024);
            r.seek(start);
            byte[] b = new byte[(int) (len - start)];
            r.readFully(b);
            String[] all = new String(b, StandardCharsets.UTF_8).split("\n");
            StringBuilder sb = new StringBuilder();
            for (int i = Math.max(start > 0 ? 1 : 0, all.length - lines); i < all.length; i++) sb.append(all[i]).append('\n');
            return sb.toString();
        } catch (IOException e) {
            return "";
        }
    }

    // ------------------------------------------------------------------ keep-alive shared by services and plugins

    private static int holders;
    private static boolean startedByUs;

    /** Makes sure the keep-alive service runs while something needs it; undone by {@link #release}. */
    static synchronized void hold(Context c) {
        holders++;
        if (holders == 1 && !new Prefs(c).keepAlive()) {
            KeepAliveService.start(c);
            startedByUs = true;
        }
    }

    static synchronized void release(Context c) {
        if (holders > 0) holders--;
        if (holders == 0 && startedByUs) {
            startedByUs = false;
            if (!new Prefs(c).keepAlive()) KeepAliveService.stop(c);
        }
    }

    // ------------------------------------------------------------------ running at boot

    static void onAppStart(final Context c) {
        final Context app = c.getApplicationContext();
        synchronized (BootManager.class) {
            if (appStarted) return;
            appStarted = true;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (Distro d : Distro.values()) {
                    if (AlpineManager.installed(app, d)) runBoot(app, d, true);
                }
            }
        }, "boot-app");
        t.setDaemon(true);
        t.start();
    }

    static void onSessionStart(final Context c, final Distro d) {
        final Context app = c.getApplicationContext();
        synchronized (BootManager.class) {
            if (!BOOTED.add(Inst.idOf(c) + "/" + d.id)) return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runBoot(app, d, false);
            }
        }, "boot-" + d.id);
        t.setDaemon(true);
        t.start();
    }

    private static void runBoot(Context c, Distro d, boolean appTrigger) {
        try {
            if (!AlpineManager.installed(c, d) || !AlpineManager.prootAvailable(c)) return;
            if (!globalOn(c)) return;
            if (noBootMarker(c)) {
                log(c, d, "boot.log", "skipped: C:\\DroidMux\\no-boot exists");
                return;
            }
            ensureLayout(c, d);
            Conf cf = loadConf(c, d);
            List<String> todo = new ArrayList<>();
            for (String s : scripts(c, d)) todo.add(s);
            List<String> svcs = services(c, d);
            boolean any = false;
            for (String s : todo) if (cf.appstart.contains(s) == appTrigger && !cf.off.contains(s)) any = true;
            for (String s : svcs) if (cf.appstart.contains("svc/" + s) == appTrigger && !cf.off.contains("svc/" + s)) any = true;
            if (!any && appTrigger) return;
            if (ThermalGuard.paused()) {
                log(c, d, "boot.log", "skipped: the phone is too hot or low on memory/battery");
                return;
            }
            DLog.i("boot-audit", d.id + " boot (" + (appTrigger ? "app" : "session") + ")");
            for (String s : todo) {
                if (cf.off.contains(s) || cf.appstart.contains(s) != appTrigger) continue;
                runScriptEntry(c, d, cf, s, null);
            }
            for (String s : svcs) {
                String key = "svc/" + s;
                if (cf.off.contains(key) || cf.appstart.contains(key) != appTrigger) continue;
                startService(c, d, cf, s);
            }
            if (!appTrigger) PluginManager.bootRun(c, d);
        } catch (RuntimeException e) {
            DLog.e("boot", "boot failed for " + d.id, e);
        }
    }

    /** Runs one script, counts failures, switches it off after {@link #MAX_FAILS} in a row. Returns the exit code. */
    private static int runScriptEntry(Context c, Distro d, Conf cf, String name, DmCommands.Console con) {
        if (fails(c, d, name) >= MAX_FAILS && con == null) {
            autoOff(c, d, name);
            return -1;
        }
        long t0 = System.currentTimeMillis();
        AlpineManager.Result r = AlpineManager.runCapture(c, d, Arrays.asList("/bin/sh", "/boot/" + name), cf.timeout,
                new Prefs(c).prootNoSeccomp());
        boolean ok = !r.timedOut && r.code == 0;
        String out = r.output.trim();
        log(c, d, "boot.log", name + ": " + (r.timedOut ? "timed out after " + cf.timeout + "s" : "exit " + r.code)
                + " (" + (System.currentTimeMillis() - t0) / 1000 + "s)" + (out.isEmpty() ? "" : "\n" + out));
        DLog.i("boot-audit", d.id + " script " + name + " " + (ok ? "ok" : "failed"));
        if (con != null && !out.isEmpty()) con.print(out);
        if (ok) {
            setFails(c, d, name, 0);
        } else {
            int n = fails(c, d, name) + 1;
            setFails(c, d, name, n);
            if (n >= MAX_FAILS) autoOff(c, d, name);
        }
        return r.timedOut ? -2 : r.code;
    }

    private static void autoOff(Context c, Distro d, String entry) {
        try {
            Conf cf = loadConf(c, d);
            if (cf.off.add(entry)) {
                saveConf(c, d, cf);
                log(c, d, "boot.log", entry + ": switched off after " + MAX_FAILS + " failures in a row. Fix it, then: droidmux-boot enable " + entry.replace("svc/", ""));
                DLog.i("boot-audit", d.id + " " + entry + " switched off (failed " + MAX_FAILS + " times)");
            }
        } catch (IOException e) {
            DLog.e("boot", "cannot switch off " + entry, e);
        }
    }

    // ------------------------------------------------------------------ services

    private static final class Svc {
        final Context ctx;
        final Distro d;
        final String name;
        final int maxRestarts;
        volatile Process proc;
        volatile boolean stop;
        volatile String state = "starting";
        volatile long since = System.currentTimeMillis();
        volatile int restarts;
        Thread thread;

        Svc(Context ctx, Distro d, String name, int maxRestarts) {
            this.ctx = ctx;
            this.d = d;
            this.name = name;
            this.maxRestarts = maxRestarts;
        }
    }

    private static String svcKey(Context c, Distro d, String name) {
        return Inst.idOf(c) + "/" + d.id + "/" + name;
    }

    private static boolean svcAlive(Svc s) {
        return s != null && s.thread != null && s.thread.isAlive();
    }

    private static boolean startService(Context c, Distro d, Conf cf, String name) {
        String key = svcKey(c, d, name);
        synchronized (SERVICES) {
            Svc old = SERVICES.get(key);
            if (svcAlive(old)) return false;
            final Svc s = new Svc(c.getApplicationContext(), d, name, cf.restarts);
            SERVICES.put(key, s);
            s.thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    supervise(s);
                }
            }, "svc-" + name);
            s.thread.setDaemon(true);
            s.thread.start();
        }
        DLog.i("boot-audit", d.id + " service " + name + " start");
        return true;
    }

    private static void supervise(Svc s) {
        Context c = s.ctx;
        String logName = "svc-" + s.name + ".log";
        hold(c);
        try {
            int quick = 0;
            while (!s.stop) {
                if (ThermalGuard.paused()) {
                    s.state = "paused (hot)";
                    sleep(5000);
                    continue;
                }
                long t0 = System.currentTimeMillis();
                s.since = t0;
                s.state = "running";
                File lf = new File(logsDir(c, s.d), logName);
                if (lf.length() > LOG_MAX) rotate(lf);
                log(c, s.d, "boot.log", "service " + s.name + ": starting");
                try {
                    ProcessBuilder pb = new ProcessBuilder(AlpineManager.command(c, s.d, "/boot/services/" + s.name,
                            Arrays.asList("/bin/sh", "/boot/services/" + s.name + "/run")));
                    pb.directory(c.getFilesDir());
                    pb.redirectErrorStream(true);
                    pb.environment().clear();
                    pb.environment().putAll(AlpineManager.hostEnv(c, new Prefs(c).prootNoSeccomp()));
                    s.proc = pb.start();
                    pump(s.proc, c, s.d, logName);
                } catch (IOException | RuntimeException e) {
                    log(c, s.d, "boot.log", "service " + s.name + ": cannot start: " + e);
                }
                boolean hot = false;
                while (!s.stop && s.proc != null) {
                    try {
                        s.proc.exitValue();
                        break;
                    } catch (IllegalThreadStateException running) {
                        if (ThermalGuard.paused()) {
                            hot = true;
                            s.proc.destroy();
                            log(c, s.d, "boot.log", "service " + s.name + ": stopped, the phone is too hot or low on resources");
                            sleep(1500);
                            break;
                        }
                        sleep(1000);
                    }
                }
                if (s.stop) break;
                if (hot) continue;
                long ran = System.currentTimeMillis() - t0;
                if (ran < 30000) quick++;
                else quick = 0;
                if (quick > s.maxRestarts) {
                    s.state = "failed";
                    log(c, s.d, "boot.log", "service " + s.name + ": keeps dying, giving up. See logs/" + logName);
                    DLog.i("boot-audit", s.d.id + " service " + s.name + " gave up");
                    setFails(c, s.d, "svc/" + s.name, fails(c, s.d, "svc/" + s.name) + 1);
                    if (fails(c, s.d, "svc/" + s.name) >= 1) autoOff(c, s.d, "svc/" + s.name);
                    return;
                }
                s.restarts++;
                s.state = "restarting";
                log(c, s.d, "boot.log", "service " + s.name + ": exited after " + ran / 1000 + "s, restart " + quick + "/" + s.maxRestarts);
                sleep(Math.min(30000, 3000L * Math.max(1, quick)));
            }
        } finally {
            Process p = s.proc;
            if (p != null) p.destroy();
            if (!s.state.equals("failed")) s.state = "stopped";
            release(c);
        }
    }

    private static void pump(final Process p, final Context c, final Distro d, final String logName) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                File f = new File(logsDir(c, d), logName);
                long written = 0;
                try (InputStream in = p.getInputStream(); FileOutputStream o = new FileOutputStream(f, true)) {
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        if (written < LOG_MAX) {
                            o.write(b, 0, n);
                            written += n;
                        }
                    }
                } catch (IOException ignored) {
                    // the process ended
                }
            }
        }, "svc-log");
        t.setDaemon(true);
        t.start();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            // the loop checks its flags
        }
    }

    static int stopAll(Context c, Distro only) {
        int n = 0;
        for (Map.Entry<String, Svc> e : SERVICES.entrySet()) {
            Svc s = e.getValue();
            if (only != null && s.d != only) continue;
            if (c != null && Inst.idOf(s.ctx) != Inst.idOf(c)) continue;
            if (svcAlive(s)) {
                s.stop = true;
                Process p = s.proc;
                if (p != null) p.destroy();
                n++;
            }
        }
        if (n > 0) DLog.i("boot-audit", "stopped " + n + " service(s)");
        return n;
    }

    /** Stops the services of every instance (the global switch). */
    static int stopEverything() {
        return stopAll(null, null);
    }

    /** One line per live service of an instance. */
    static java.util.List<String> serviceSummary(Context c) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Svc s : SERVICES.values()) {
            if (Inst.idOf(s.ctx) == Inst.idOf(c) && svcAlive(s)) out.add(s.d.id + "/" + s.name + " (" + s.state + ")");
        }
        return out;
    }

    /** Forgets that an instance was booted, so the next session boots it again. */
    static void forgetBoot(Context ic) {
        String pre = Inst.idOf(ic) + "/";
        synchronized (BootManager.class) {
            java.util.Iterator<String> it = BOOTED.iterator();
            while (it.hasNext()) {
                if (it.next().startsWith(pre)) it.remove();
            }
        }
    }

    /** Boots every installed distro of an instance now; returns how many were started. */
    static int bootInstance(Context ic) {
        forgetBoot(ic);
        int n = 0;
        for (Distro d : Distro.values()) {
            if (AlpineManager.installed(ic, d)) {
                onSessionStart(ic, d);
                n++;
            }
        }
        return n;
    }

    private static boolean stopOne(Context c, Distro d, String name) {
        Svc s = SERVICES.get(svcKey(c, d, name));
        if (!svcAlive(s)) return false;
        s.stop = true;
        Process p = s.proc;
        if (p != null) p.destroy();
        DLog.i("boot-audit", d.id + " service " + name + " stop");
        return true;
    }

    // ------------------------------------------------------------------ the command

    private static boolean yes(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase(Locale.ROOT);
        return t.equals("y") || t.equals("yes");
    }

    static void command(Context ctx, DmCommands.Console con, List<String> argsIn) {
        List<String> args = new ArrayList<>(argsIn);
        Distro chosen = null;
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i).equals("--distro") && i + 1 < args.size()) {
                chosen = Distro.byId(args.get(i + 1));
                if (chosen == null) {
                    con.print(I18n.t("profile.bad_distro", args.get(i + 1)));
                    return;
                }
                args.remove(i + 1);
                args.remove(i);
                break;
            }
        }
        String sub = args.isEmpty() ? "help" : args.remove(0).toLowerCase(Locale.ROOT);
        if (sub.equals("help") || sub.equals("-h") || sub.equals("--help")) {
            con.print(I18n.t("boot.help"));
            return;
        }
        if (sub.equals("on") || sub.equals("off")) {
            sp(ctx).edit().putBoolean("enabled", sub.equals("on")).apply();
            DLog.i("boot-audit", "global boot " + sub);
            con.print(I18n.t(sub.equals("on") ? "boot.global_on" : "boot.global_off"));
            if (sub.equals("off") && stopEverything() > 0) con.print(I18n.t("boot.stopped_all"));
            return;
        }
        Distro d = chosen != null ? chosen : AlpineManager.mainDistro(ctx);
        if (d == null || !AlpineManager.installed(ctx, d) || !AlpineManager.prootAvailable(ctx)) {
            con.print(I18n.t("alp.not_installed_cmd"));
            return;
        }
        ensureLayout(ctx, d);
        switch (sub) {
            case "list":
            case "status":
                list(ctx, con, d);
                break;
            case "add":
                add(ctx, con, d, args);
                break;
            case "enable":
            case "disable":
                enable(ctx, con, d, args, sub.equals("enable"));
                break;
            case "appstart":
                appstart(ctx, con, d, args);
                break;
            case "remove":
                remove(ctx, con, d, args);
                break;
            case "run":
                runNow(ctx, con, d, args);
                break;
            case "stop":
                stop(ctx, con, d, args);
                break;
            case "stop-all":
                con.print(I18n.t("boot.stopped_n", stopAll(ctx, null)));
                break;
            case "log":
                showLog(ctx, con, d, args);
                break;
            case "safe":
                safe(ctx, con, d);
                break;
            case "export":
                export(ctx, con, d);
                break;
            case "import":
                importBackup(ctx, con, d, args);
                break;
            default:
                con.print(I18n.t("boot.help"));
        }
    }

    private static void list(Context ctx, DmCommands.Console con, Distro d) {
        Conf cf = loadConf(ctx, d);
        con.print(I18n.t("boot.header", d.label, globalOn(ctx) ? "on" : "off") + (noBootMarker(ctx) ? "  " + I18n.t("boot.marker") : ""));
        int n = 0;
        for (String s : scripts(ctx, d)) {
            n++;
            int f = fails(ctx, d, s);
            con.print(I18n.t("boot.row", "script", s, cf.off.contains(s) ? "off" : "on",
                    (cf.appstart.contains(s) ? "app-start" : "session") + (f > 0 ? ", failed " + f + "x" : "")));
        }
        for (String s : services(ctx, d)) {
            n++;
            Svc sv = SERVICES.get(svcKey(ctx, d, s));
            String st = svcAlive(sv) ? sv.state + ", restarts " + sv.restarts : "not running";
            con.print(I18n.t("boot.row", "service", s, cf.off.contains("svc/" + s) ? "off" : "on",
                    (cf.appstart.contains("svc/" + s) ? "app-start, " : "") + st));
        }
        for (String p : PluginManager.autostartNames(ctx, d)) {
            n++;
            con.print(I18n.t("boot.row", "plugin", p, "on", "session"));
        }
        if (n == 0) con.print(I18n.t("boot.empty"));
        con.print(I18n.t("boot.timeouts", cf.timeout, cf.restarts));
    }

    private static String scriptName(String n) {
        return n.endsWith(".sh") ? n : n + ".sh";
    }

    /** The conf key for an entry given as typed (script name or service name); null when it does not exist. */
    private static String entryKey(Context c, Distro d, String typed) {
        String s = scriptName(typed);
        if (scripts(c, d).contains(s)) return s;
        if (services(c, d).contains(typed)) return "svc/" + typed;
        return null;
    }

    private static void add(Context ctx, DmCommands.Console con, Distro d, List<String> args) {
        boolean service = args.remove("--service");
        if (args.isEmpty() || !validName(args.get(0))) {
            con.print(I18n.t("boot.usage_add"));
            return;
        }
        String name = args.get(0);
        try {
            if (service) {
                File dir = new File(boot(ctx, d), "services/" + name);
                if (dir.exists()) {
                    con.print(I18n.t("boot.exists", name));
                    return;
                }
                dir.mkdirs();
                File run = new File(dir, "run");
                write(run, "#!/bin/sh\n# Service '" + name + "': keep a program running in the foreground.\n"
                        + "# If it exits, DroidMux restarts it a few times (see droidmux-boot help).\n"
                        + "# Example: exec nginx -g 'daemon off;'\n"
                        + "echo \"service " + name + " started\"\nexec sleep 100000000\n");
                Os.chmod(run.getPath(), 0755);
                con.print(I18n.t("boot.created_service", name, "/boot/services/" + name + "/run"));
            } else {
                String fn = scriptName(name);
                File f = new File(boot(ctx, d), fn);
                if (f.exists()) {
                    con.print(I18n.t("boot.exists", fn));
                    return;
                }
                write(f, "#!/bin/sh\n# Boot script '" + fn + "': runs once when " + d.label + " boots.\n"
                        + "# It must finish by itself (put long-running programs in a service).\n"
                        + "echo \"" + fn + " ran\"\n");
                Os.chmod(f.getPath(), 0755);
                con.print(I18n.t("boot.created_script", fn, "/boot/" + fn));
            }
            DLog.i("boot-audit", d.id + " add " + name + (service ? " (service)" : ""));
        } catch (IOException | android.system.ErrnoException e) {
            con.print(I18n.t("err.generic", e.getMessage()));
        }
    }

    private static void enable(Context ctx, DmCommands.Console con, Distro d, List<String> args, boolean on) {
        if (args.isEmpty()) {
            con.print(I18n.t("boot.usage_name", on ? "enable" : "disable"));
            return;
        }
        String key = entryKey(ctx, d, args.get(0));
        if (key == null) {
            con.print(I18n.t("boot.unknown", args.get(0)));
            return;
        }
        try {
            Conf cf = loadConf(ctx, d);
            if (on) {
                cf.off.remove(key);
                setFails(ctx, d, key, 0);
            } else {
                cf.off.add(key);
                if (key.startsWith("svc/")) stopOne(ctx, d, key.substring(4));
            }
            saveConf(ctx, d, cf);
            DLog.i("boot-audit", d.id + " " + (on ? "enable " : "disable ") + key);
            con.print(I18n.t(on ? "boot.enabled" : "boot.disabled", args.get(0)));
        } catch (IOException e) {
            con.print(I18n.t("err.generic", e.getMessage()));
        }
    }

    private static void appstart(Context ctx, DmCommands.Console con, Distro d, List<String> args) {
        if (args.size() < 2 || !(args.get(1).equalsIgnoreCase("on") || args.get(1).equalsIgnoreCase("off"))) {
            con.print(I18n.t("boot.usage_appstart"));
            return;
        }
        String key = entryKey(ctx, d, args.get(0));
        if (key == null) {
            con.print(I18n.t("boot.unknown", args.get(0)));
            return;
        }
        try {
            Conf cf = loadConf(ctx, d);
            if (args.get(1).equalsIgnoreCase("on")) cf.appstart.add(key);
            else cf.appstart.remove(key);
            saveConf(ctx, d, cf);
            DLog.i("boot-audit", d.id + " appstart " + key + " " + args.get(1));
            con.print(I18n.t("boot.appstart_set", args.get(0), args.get(1).toLowerCase(Locale.ROOT)));
        } catch (IOException e) {
            con.print(I18n.t("err.generic", e.getMessage()));
        }
    }

    private static void remove(Context ctx, DmCommands.Console con, Distro d, List<String> args) {
        if (args.isEmpty()) {
            con.print(I18n.t("boot.usage_name", "remove"));
            return;
        }
        String key = entryKey(ctx, d, args.get(0));
        if (key == null) {
            con.print(I18n.t("boot.unknown", args.get(0)));
            return;
        }
        String r = con.ask(I18n.t("boot.ask_remove", args.get(0)));
        if (!yes(r)) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        try {
            File target = key.startsWith("svc/") ? new File(boot(ctx, d), "services/" + key.substring(4)) : new File(boot(ctx, d), key);
            if (key.startsWith("svc/")) stopOne(ctx, d, key.substring(4));
            Trash.moveToTrash(ctx, target);
            Conf cf = loadConf(ctx, d);
            cf.off.remove(key);
            cf.appstart.remove(key);
            saveConf(ctx, d, cf);
            setFails(ctx, d, key, 0);
            DLog.i("boot-audit", d.id + " remove " + key);
            con.print(I18n.t("boot.removed", args.get(0)));
        } catch (IOException e) {
            con.print(I18n.t("err.generic", e.getMessage()));
        }
    }

    private static void runNow(Context ctx, DmCommands.Console con, Distro d, List<String> args) {
        if (args.isEmpty()) {
            con.print(I18n.t("boot.usage_name", "run"));
            return;
        }
        String key = entryKey(ctx, d, args.get(0));
        if (key == null) {
            con.print(I18n.t("boot.unknown", args.get(0)));
            return;
        }
        Conf cf = loadConf(ctx, d);
        if (key.startsWith("svc/")) {
            con.print(I18n.t(startService(ctx, d, cf, key.substring(4)) ? "boot.svc_started" : "boot.svc_already", key.substring(4)));
            return;
        }
        con.print(I18n.t("boot.running", key));
        int rc = runScriptEntry(ctx, d, cf, key, con);
        con.print(I18n.t("boot.exit", rc));
    }

    private static void stop(Context ctx, DmCommands.Console con, Distro d, List<String> args) {
        if (args.isEmpty()) {
            con.print(I18n.t("boot.usage_name", "stop"));
            return;
        }
        con.print(I18n.t(stopOne(ctx, d, args.get(0)) ? "boot.stopped" : "boot.not_running", args.get(0)));
    }

    private static void showLog(Context ctx, DmCommands.Console con, Distro d, List<String> args) {
        int lines = 40;
        String name = null;
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i).equals("-n") && i + 1 < args.size()) {
                lines = clamp(args.get(++i), 1, 500, 40);
            } else if (validName(args.get(i))) {
                name = args.get(i);
            }
        }
        File f = new File(logsDir(ctx, d), name == null ? "boot.log" : "svc-" + name + ".log");
        String t = tail(f, lines);
        con.print(t.isEmpty() ? I18n.t("boot.no_log") : t.trim());
    }

    private static void safe(Context ctx, DmCommands.Console con, Distro d) {
        con.print(I18n.t("boot.safe_info", d.label));
        String r = con.ask(I18n.t("boot.safe_ask"));
        if (!yes(r)) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        stopAll(ctx, d);
        try {
            Conf cf = loadConf(ctx, d); // saveConf keeps boot.conf.bak, so the old settings can be restored by hand
            Conf fresh = new Conf();
            for (String s : scripts(ctx, d)) fresh.off.add(s);
            for (String s : services(ctx, d)) fresh.off.add("svc/" + s);
            fresh.other.addAll(cf.other);
            saveConf(ctx, d, fresh);
            DLog.i("boot-audit", d.id + " safe: everything switched off");
            con.print(I18n.t("boot.safe_done"));
        } catch (IOException e) {
            con.print(I18n.t("err.generic", e.getMessage()));
        }
    }

    private static File backupDir(Context ctx) {
        File f = new File(WinFs.userDir(ctx), "boot-backup");
        f.mkdirs();
        return f;
    }

    private static File makeBackup(Context ctx, Distro d, String tag) {
        String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File out = new File(backupDir(ctx), d.id + "-boot-" + tag + ts + ".tar.gz");
        String g = AlpineManager.guestPath(ctx, d, out);
        if (!g.startsWith("/sdcard")) return null;
        AlpineManager.Result r = AlpineManager.runCapture(ctx, d,
                Arrays.asList("/bin/sh", "-c", "tar czf '" + g.replace("'", "'\\''") + "' -C /boot ."), 120,
                new Prefs(ctx).prootNoSeccomp());
        return r.code == 0 && out.isFile() ? out : null;
    }

    private static void export(Context ctx, DmCommands.Console con, Distro d) {
        File f = makeBackup(ctx, d, "");
        if (f == null) {
            con.print(I18n.t("boot.export_failed"));
            return;
        }
        DLog.i("boot-audit", d.id + " export " + f.getName());
        con.print(I18n.t("boot.exported", WinFs.display(ctx, f)));
    }

    private static void importBackup(Context ctx, DmCommands.Console con, Distro d, List<String> args) {
        if (args.isEmpty()) {
            con.print(I18n.t("boot.usage_import"));
            return;
        }
        try {
            File f = WinFs.resolve(ctx, con.cwd(), args.get(0));
            String g = AlpineManager.guestPath(ctx, d, f);
            if (!f.isFile() || !g.startsWith("/sdcard")) {
                con.print(I18n.t("boot.import_missing", args.get(0)));
                return;
            }
            con.print(I18n.t("boot.import_info", f.getName(), d.label));
            if (!yes(con.ask(I18n.t("boot.import_ask")))) {
                con.print(I18n.t("common.cancelled"));
                return;
            }
            stopAll(ctx, d);
            File pre = makeBackup(ctx, d, "before-import-");
            if (pre == null) {
                con.print(I18n.t("boot.import_nosafety"));
                return;
            }
            AlpineManager.Result r = AlpineManager.runCapture(ctx, d,
                    Arrays.asList("/bin/sh", "-c", "tar xzf '" + g.replace("'", "'\\''") + "' -C /boot"), 120,
                    new Prefs(ctx).prootNoSeccomp());
            DLog.i("boot-audit", d.id + " import " + f.getName() + " exit " + r.code);
            if (r.code != 0) {
                con.print(I18n.t("boot.import_failed", r.output.trim()));
                return;
            }
            con.print(I18n.t("boot.imported", WinFs.display(ctx, pre)));
        } catch (IOException e) {
            con.print(I18n.t("err.generic", e.getMessage()));
        }
    }
}
