package com.droidmux.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * droidmux-plugin: plugins for DroidMux. A plugin is a folder with plugin.json and scripts that run INSIDE a Linux
 * distro (proot). Plugin code is never loaded into the DroidMux app.
 *
 * <ul>
 * <li>Files live in the distro: /boot/droidmux/plugins/NAME. Data lives in the app's private folder and is shown to
 * the plugin only while it runs. The approved level, the approved file hash and the "remember" answers are also private,
 * so nothing inside the distro can raise a plugin's level or approve itself.</li>
 * <li>Levels: 1 Standar (own folders and C:\DroidMux), 2 Layanan (plus notifications, keep-alive, Windows, autostart),
 * 3 Aplikasi (plus app level functions; sensitive ones ask you every time unless you chose "always").</li>
 * <li>A plugin never gets Shizuku or ADB, at any level. DroidMux exports no service, binder or file for other apps.</li>
 * <li>What a plugin asks of DroidMux goes through a request folder that only that plugin run can see; DroidMux decides.</li>
 * </ul>
 * proot cannot block the network or make a folder read-only, so "network" and "readonly" in plugin.json are only
 * statements shown at install time.
 */
final class PluginManager {
    private PluginManager() {
    }

    static final int STANDAR = 1;
    static final int LAYANAN = 2;
    static final int APLIKASI = 3;

    private static final String GUEST_DIR = "/boot/droidmux/plugins/";
    private static final String GUEST_DATA = "/boot/droidmux/plugin-data";
    private static final String GUEST_BROKER = "/boot/droidmux/broker";
    private static final int MAX_FILES = 2000;
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final long MAX_DOWNLOAD = 20L * 1024 * 1024;
    private static final SecureRandom RND = new SecureRandom();

    /** A sandbox for one plugin: the extra binds that proot adds (see AlpineManager.command). */
    static final class Box {
        final List<String> binds;

        Box(List<String> binds) {
            this.binds = binds;
        }
    }

    // ------------------------------------------------------------------ levels

    static String levelName(int l) {
        return l == STANDAR ? "Standar" : l == LAYANAN ? "Layanan" : l == APLIKASI ? "Aplikasi" : "?";
    }

    static int parseLevel(Object v) {
        if (v == null) return 0;
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "1":
            case "standar":
            case "standard":
                return STANDAR;
            case "2":
            case "layanan":
            case "service":
                return LAYANAN;
            case "3":
            case "aplikasi":
            case "app":
                return APLIKASI;
            default:
                return 0;
        }
    }

    // ------------------------------------------------------------------ paths

    static File pluginsDir(Context c, Distro d) {
        return new File(BootManager.dmDir(c, d), "plugins");
    }

    static File pluginDir(Context c, Distro d, String name) {
        return new File(pluginsDir(c, d), name);
    }

    /** Private store shared by every instance: files/Plugins. */
    static File sharedStore(Context c) {
        return new File(Inst.files(c), "Plugins");
    }

    /** Private store of one instance: files/Apps/N/Plugins. */
    static File instanceStore(Context c) {
        return new File(c.getFilesDir(), "Plugins");
    }

    private static File storeDir(Context c, boolean local) {
        return local ? instanceStore(c) : sharedStore(c);
    }

    /** Android/data/com.droidmux.id/files/<sub>, or null when external storage is not available. */
    static File externalSub(Context c, String sub) {
        try {
            File e = Inst.app(c).getExternalFilesDir(null);
            if (e == null) return null;
            File f = new File(e, sub);
            f.mkdirs();
            return f.isDirectory() ? f : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** The store a plugin is found in: the instance first, then the shared one; null when it is in neither. */
    private static File findInStore(Context c, String name) {
        File a = new File(instanceStore(c), name);
        if (isRegular(new File(a, "plugin.json"))) return a;
        File b = new File(sharedStore(c), name);
        if (isRegular(new File(b, "plugin.json"))) return b;
        return null;
    }

    private static String storeLayer(Context c, String name) {
        File f = findInStore(c, name);
        if (f == null) return "-";
        return f.getParentFile().equals(instanceStore(c)) ? "instance" : "shared";
    }

    private static File stateFile(Context c, Distro d, String name) {
        return new File(c.getFilesDir(), "plugin-state/" + d.id + "/" + name + ".json");
    }

    private static File dataDir(Context c, Distro d, String name) {
        return new File(c.getFilesDir(), "plugin-data/" + d.id + "/" + name);
    }

    private static File ipcDir(Context c, Distro d, String name) {
        return new File(c.getFilesDir(), "plugin-ipc/" + d.id + "/" + name);
    }

    private static File viewDir(Context c, Distro d, String name) {
        return new File(c.getCacheDir(), "plugin-view/" + d.id + "/" + name + "/boot");
    }

    private static boolean validName(String n) {
        return n != null && n.matches("[a-z0-9][a-z0-9_-]{0,31}");
    }

    // ------------------------------------------------------------------ manifest

    static final class Manifest {
        String name;
        String version = "";
        String description = "";
        int level = STANDAR;
        final Map<String, String> commands = new LinkedHashMap<>();
        boolean network;
        boolean readonly;
        String boot;
        int timeout = 300;
    }

    private static boolean validRel(String p) {
        if (p == null || p.isEmpty() || p.length() > 120 || p.startsWith("/") || !p.matches("[A-Za-z0-9._/-]+")) return false;
        for (String part : p.split("/")) if (part.isEmpty() || part.equals("..") || part.equals(".")) return false;
        return true;
    }

    static Manifest parse(File dir) throws IOException {
        File f = new File(dir, "plugin.json");
        if (!isRegular(f)) throw new IOException(I18n.t("plugin.no_manifest"));
        if (f.length() > 64 * 1024) throw new IOException(I18n.t("plugin.bad_manifest", "plugin.json is too big"));
        try {
            JSONObject o = new JSONObject(I18n.readText(f));
            Manifest m = new Manifest();
            m.name = o.optString("name", "");
            if (!validName(m.name)) throw new IOException(I18n.t("plugin.bad_manifest", "name must be 1-32 characters: a-z 0-9 _ -"));
            m.version = o.optString("version", "").trim();
            if (m.version.length() > 20) m.version = m.version.substring(0, 20);
            m.description = o.optString("description", "").trim();
            if (m.description.length() > 200) m.description = m.description.substring(0, 200);
            if (o.has("level")) {
                m.level = parseLevel(o.get("level"));
                if (m.level == 0) throw new IOException(I18n.t("plugin.bad_manifest", "level must be 1 (standar), 2 (layanan) or 3 (aplikasi)"));
            }
            m.network = o.optBoolean("network", false);
            m.readonly = o.optBoolean("readonly", false);
            m.timeout = Math.max(5, Math.min(3600, o.optInt("timeout", 300)));
            JSONObject cm = o.optJSONObject("commands");
            if (cm != null) {
                Iterator<String> it = cm.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = cm.optString(k, "");
                    if (!k.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,31}") || !validRel(v)) {
                        throw new IOException(I18n.t("plugin.bad_manifest", "bad command entry: " + k));
                    }
                    if (!isRegular(new File(dir, v))) throw new IOException(I18n.t("plugin.bad_manifest", "missing file: " + v));
                    m.commands.put(k, v);
                }
            }
            String b = o.optString("boot", "");
            if (!b.isEmpty()) {
                if (!validRel(b) || !isRegular(new File(dir, b))) throw new IOException(I18n.t("plugin.bad_manifest", "bad boot script: " + b));
                m.boot = b;
            }
            if (m.commands.isEmpty() && m.boot == null) throw new IOException(I18n.t("plugin.bad_manifest", "no commands"));
            return m;
        } catch (JSONException e) {
            throw new IOException(I18n.t("plugin.bad_manifest", e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ files: checks and hash

    private static boolean isRegular(File f) {
        try {
            return OsConstants.S_ISREG(Os.lstat(f.getPath()).st_mode);
        } catch (ErrnoException e) {
            return false;
        }
    }

    private static boolean isRealDir(File f) {
        try {
            return OsConstants.S_ISDIR(Os.lstat(f.getPath()).st_mode);
        } catch (ErrnoException e) {
            return false;
        }
    }

    static final class Tree {
        String hash = "";
        int files;
        long bytes;
    }

    /** SHA-256 over every path and file of a plugin folder. Refuses links and special files (never follows them). */
    static Tree scan(File root) throws IOException {
        List<String> rels = new ArrayList<>();
        Tree t = new Tree();
        walk(root, "", rels, t);
        Collections.sort(rels);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            for (String r : rels) {
                boolean dir = r.startsWith("D:");
                String rel = r.substring(2);
                md.update(r.getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                if (!dir) {
                    File f = new File(root, rel);
                    md.update(Long.toString(f.length()).getBytes(StandardCharsets.UTF_8));
                    md.update((byte) 0);
                    try (InputStream in = new FileInputStream(f)) {
                        int n;
                        while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
                    }
                }
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format(Locale.US, "%02x", b));
            t.hash = sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        return t;
    }

    private static void walk(File dir, String rel, List<String> out, Tree t) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String r = rel.isEmpty() ? k.getName() : rel + "/" + k.getName();
            int mode;
            try {
                mode = Os.lstat(k.getPath()).st_mode;
            } catch (ErrnoException e) {
                throw new IOException(r + ": " + e.getMessage());
            }
            if (OsConstants.S_ISLNK(mode)) throw new IOException(I18n.t("plugin.has_link", r));
            if (out.size() >= MAX_FILES) throw new IOException(I18n.t("plugin.too_big"));
            if (OsConstants.S_ISDIR(mode)) {
                out.add("D:" + r);
                walk(k, r, out, t);
            } else if (OsConstants.S_ISREG(mode)) {
                out.add("F:" + r);
                t.files++;
                t.bytes += k.length();
                if (t.bytes > MAX_BYTES) throw new IOException(I18n.t("plugin.too_big"));
            } else {
                throw new IOException(I18n.t("plugin.has_link", r));
            }
        }
    }

    // ------------------------------------------------------------------ private record (approval)

    static final class Rec {
        int level = STANDAR;
        String hash = "";
        boolean enabled = true;
        boolean autostart;
        long approved;
        String source = "";
        final Set<String> remember = new HashSet<>();
    }

    static Rec load(Context c, Distro d, String name) {
        File f = stateFile(c, d, name);
        if (!f.isFile()) return null;
        try {
            JSONObject o = new JSONObject(I18n.readText(f));
            Rec r = new Rec();
            r.level = Math.max(STANDAR, Math.min(APLIKASI, o.optInt("level", STANDAR)));
            r.hash = o.optString("hash", "");
            r.enabled = o.optBoolean("enabled", true);
            r.autostart = o.optBoolean("autostart", false);
            r.approved = o.optLong("approved", 0);
            r.source = o.optString("source", "");
            org.json.JSONArray a = o.optJSONArray("remember");
            if (a != null) for (int i = 0; i < a.length(); i++) r.remember.add(a.optString(i));
            return r;
        } catch (IOException | JSONException e) {
            DLog.e("plugin", "bad state for " + name, e);
            return null;
        }
    }

    static void save(Context c, Distro d, String name, Rec r) throws IOException {
        File f = stateFile(c, d, name);
        f.getParentFile().mkdirs();
        try {
            JSONObject o = new JSONObject();
            o.put("level", r.level);
            o.put("hash", r.hash);
            o.put("enabled", r.enabled);
            o.put("autostart", r.autostart);
            o.put("approved", r.approved);
            o.put("source", r.source);
            o.put("remember", new org.json.JSONArray(new ArrayList<>(r.remember)));
            BootManager.write(f, o.toString());
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private static void audit(String msg) {
        DLog.i("plugin-audit", msg);
    }

    private static boolean yes(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase(Locale.ROOT);
        return t.equals("y") || t.equals("yes");
    }

    // ------------------------------------------------------------------ sandbox

    /** The proot binds for one plugin: only its own folders are visible under /boot. */
    static Box box(Context c, Distro d, String name, boolean broker) {
        File view = viewDir(c, d, name);
        new File(view, "droidmux/plugins/" + name).mkdirs();
        new File(view, "droidmux/plugin-data").mkdirs();
        new File(view, "droidmux/broker").mkdirs();
        File data = dataDir(c, d, name);
        data.mkdirs();
        List<String> b = new ArrayList<>();
        b.add(view.getAbsolutePath() + ":/boot");
        b.add(pluginDir(c, d, name).getAbsolutePath() + ":" + GUEST_DIR + name);
        b.add(data.getAbsolutePath() + ":" + GUEST_DATA);
        // the app's bridges live in /tmp: hide them, or a plugin could leave its sandbox through them
        for (String hidden : new String[]{CliBridge.DIR, "/tmp/.droidmux-ipc"}) {
            File empty = new File(view, "hidden" + hidden);
            empty.mkdirs();
            b.add(empty.getAbsolutePath() + ":" + hidden);
        }
        if (broker) b.add(ipcDir(c, d, name).getAbsolutePath() + ":" + GUEST_BROKER);
        return new Box(b);
    }

    private static final String DMCALL = "#!/bin/sh\n"
            + "# dmcall ACTION [ARGS...]: asks DroidMux for something. DroidMux decides; the answer is printed.\n"
            + "# Exit status: 0 ok, 13 denied, 1 error, 124 no answer.\n"
            + "B=" + GUEST_BROKER + "\n"
            + "[ $# -ge 1 ] || { echo 'usage: dmcall ACTION [ARGS...]' >&2; exit 64; }\n"
            + "mkdir -p \"$B/req\" \"$B/res\" 2>/dev/null\n"
            + "id=\"$$.$(date +%s)\"\n"
            + "{ printf '%s\\n' \"$1\"; shift; for a in \"$@\"; do printf '%s\\n' \"$a\" | tr '\\n\\r' '  '; done; } > \"$B/req/$id.tmp\"\n"
            + "mv \"$B/req/$id.tmp\" \"$B/req/$id\"\n"
            + "i=0\n"
            + "while [ $i -lt 400 ]; do\n"
            + "  if [ -f \"$B/res/$id\" ]; then\n"
            + "    st=$(head -n 1 \"$B/res/$id\")\n"
            + "    tail -n +2 \"$B/res/$id\"\n"
            + "    rm -f \"$B/res/$id\"\n"
            + "    case \"$st\" in ok) exit 0;; denied) exit 13;; *) exit 1;; esac\n"
            + "  fi\n"
            + "  sleep 0.2 2>/dev/null || sleep 1\n"
            + "  i=$((i+1))\n"
            + "done\n"
            + "echo 'dmcall: no answer from DroidMux' >&2\n"
            + "exit 124\n";

    private static void prepareIpc(Context c, Distro d, String name) throws IOException {
        File ipc = ipcDir(c, d, name);
        ipc.mkdirs();
        fixDir(new File(ipc, "req"));
        fixDir(new File(ipc, "res"));
        File script = new File(ipc, "dmcall");
        BootManager.write(script, DMCALL);
        try {
            Os.chmod(script.getPath(), 0755);
        } catch (ErrnoException ignored) {
            // it is started with /bin/sh anyway
        }
    }

    /** A request folder must be a real folder: a plugin could replace it with a link to something private. */
    private static void fixDir(File f) {
        if (isRealDir(f)) return;
        WinFs.deleteTree(f);
        f.mkdirs();
    }

    private static String shq(String a) {
        return "'" + a.replace("'", "'\\''") + "'";
    }

    private static List<String> envAssign(String name, int level) {
        List<String> g = new ArrayList<>();
        g.add("PLUGIN_NAME=" + name);
        g.add("PLUGIN_LEVEL=" + level);
        g.add("PLUGIN_DATA=" + GUEST_DATA);
        g.add("DM_CALL=" + GUEST_BROKER + "/dmcall");
        return g;
    }

    // ------------------------------------------------------------------ running a plugin

    private static final class Session {
        final Context ctx;
        final Distro d;
        final String name;
        final int level;
        final Rec rec;
        final File ipc;
        final List<Long> all = new ArrayList<>();
        final List<Long> sensitive = new ArrayList<>();
        final List<Long> notes = new ArrayList<>();
        final List<Long> windows = new ArrayList<>();
        boolean kill;
        int strikes;
        boolean kept;

        Session(Context ctx, Distro d, String name, Rec rec) {
            this.ctx = ctx;
            this.d = d;
            this.name = name;
            this.level = rec.level;
            this.rec = rec;
            this.ipc = ipcDir(ctx, d, name);
        }
    }

    /** Returns false (and counts a strike) when more than {@code max} requests came within a minute. */
    private static boolean allow(Session s, List<Long> times, int max) {
        long now = System.currentTimeMillis();
        for (Iterator<Long> it = times.iterator(); it.hasNext(); ) if (now - it.next() > 60000) it.remove();
        if (times.size() >= max) {
            s.strikes++;
            if (s.strikes >= 3) s.kill = true;
            return false;
        }
        times.add(now);
        return true;
    }

    /**
     * Runs one script of a plugin inside its sandbox and serves its requests until it ends. {@code con} may be null
     * (autostart); then the output only goes to {@code capture}. Returns the exit code (-2 time limit, -3 stopped).
     */
    private static int execute(final Context ctx, final DmCommands.Console con, Distro d, String name, Rec rec,
                               String rel, List<String> sargs, int timeout, final StringBuilder capture) {
        Session s = new Session(ctx, d, name, rec);
        try {
            BootManager.ensureLayout(ctx, d);
            prepareIpc(ctx, d, name);
            Box box = box(ctx, d, name, true);
            List<String> guest = new ArrayList<>(envAssign(name, rec.level));
            guest.add("/bin/sh");
            guest.add(GUEST_DIR + name + "/" + rel);
            guest.addAll(sargs);
            List<String> argv = AlpineManager.command(ctx, d, Accounts.resolve(ctx, d), GUEST_DIR + name, guest, box.binds, false);
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.directory(ctx.getFilesDir());
            pb.redirectErrorStream(true);
            pb.environment().clear();
            pb.environment().putAll(AlpineManager.hostEnv(ctx, new Prefs(ctx).prootNoSeccomp()));
            final Process p = pb.start();
            try {
                p.getOutputStream().close(); // plugins are not interactive
            } catch (IOException ignored) {
                // nothing to close
            }
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (InputStreamReader in = new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)) {
                        char[] b = new char[2048];
                        int n;
                        while ((n = in.read(b)) > 0) {
                            String t = new String(b, 0, n);
                            if (con != null) con.raw(t);
                            if (capture != null && capture.length() < 32 * 1024) capture.append(t);
                        }
                    } catch (IOException ignored) {
                        // the process ended
                    }
                }
            }, "plugin-out");
            reader.setDaemon(true);
            reader.start();

            long end = System.currentTimeMillis() + timeout * 1000L;
            int code = -1;
            while (true) {
                try {
                    code = p.exitValue();
                    break;
                } catch (IllegalThreadStateException running) {
                    // still running
                }
                serve(s);
                if (s.kill) {
                    p.destroy();
                    code = -3;
                    audit(d.id + " " + name + " stopped: too many requests");
                    note(con, capture, I18n.t("plugin.killed_rate"));
                    break;
                }
                if (System.currentTimeMillis() > end) {
                    p.destroy();
                    code = -2;
                    audit(d.id + " " + name + " stopped: time limit " + timeout + "s");
                    note(con, capture, I18n.t("plugin.killed_time", timeout));
                    break;
                }
                if (con != null && con.cancelled()) {
                    p.destroy();
                    code = -3;
                    break;
                }
                if (ThermalGuard.paused()) {
                    p.destroy();
                    code = -3;
                    audit(d.id + " " + name + " stopped: phone too hot or low on resources");
                    note(con, capture, I18n.t("plugin.killed_hot"));
                    break;
                }
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    p.destroy();
                    break;
                }
            }
            try {
                reader.join(1500);
            } catch (InterruptedException ignored) {
                // continue
            }
            if (code >= 0) serve(s);
            return code;
        } catch (IOException | RuntimeException e) {
            DLog.e("plugin", "cannot run " + name, e);
            note(con, capture, I18n.t("err.generic", String.valueOf(e.getMessage())));
            return -1;
        } finally {
            if (s.kept) BootManager.release(ctx);
        }
    }

    private static void note(DmCommands.Console con, StringBuilder capture, String text) {
        if (con != null) con.print(text);
        if (capture != null) capture.append(text).append('\n');
    }

    // ------------------------------------------------------------------ the guard (broker)

    private static final Set<String> DANGEROUS = new HashSet<>(Arrays.asList(
            "shizuku", "adb", "api", "api-shell", "apishell", "flash", "dd", "level", "approve", "grant", "permission",
            "install", "install-apk", "uninstall", "su", "root", "sudo", "exec", "shell", "settings", "setting-set",
            "pm", "am", "wipe", "format", "delete", "rm", "reboot", "disable-security", "clear-data", "freeze", "kill"));

    private static boolean sensitiveAction(String a) {
        return a.equals("open-app") || a.equals("clipboard-get") || a.equals("clipboard-set");
    }

    private static int levelFor(String a) {
        switch (a) {
            case "ping":
            case "log":
                return STANDAR;
            case "notify":
            case "keepalive":
            case "window":
                return LAYANAN;
            case "open-app":
            case "clipboard-get":
            case "clipboard-set":
            case "setting-get":
                return APLIKASI;
            default:
                return 0;
        }
    }

    private static void serve(Session s) {
        File req = new File(s.ipc, "req");
        File res = new File(s.ipc, "res");
        if (!isRealDir(req) || !isRealDir(res)) {
            fixDir(req);
            fixDir(res);
            return;
        }
        String[] names = req.list();
        if (names == null) return;
        Arrays.sort(names);
        int handled = 0;
        for (String n : names) {
            if (n.endsWith(".tmp") || !n.matches("[A-Za-z0-9._-]{1,64}")) continue;
            if (handled++ >= 10) break;
            File f = new File(req, n);
            if (!isRegular(f) || f.length() > 4096) {
                WinFs.deleteTree(f);
                continue;
            }
            String text;
            try {
                text = I18n.readText(f);
            } catch (IOException e) {
                f.delete();
                continue;
            }
            f.delete();
            String[] lines = text.split("\n", -1);
            String action = lines.length > 0 ? lines[0].trim().toLowerCase(Locale.ROOT) : "";
            List<String> args = new ArrayList<>();
            for (int i = 1; i < lines.length && args.size() < 8; i++) if (!(i == lines.length - 1 && lines[i].isEmpty())) args.add(lines[i]);
            String[] ans = handle(s, action, args);
            audit(s.d.id + " " + s.name + " (" + levelName(s.level) + ") " + action + " "
                    + (args.isEmpty() ? "" : abbreviate(args.get(0))) + " -> " + ans[0]
                    + ("ok".equals(ans[0]) ? "" : " " + abbreviate(ans[1])));
            reply(res, n, ans[0], ans[1]);
        }
    }

    private static String abbreviate(String t) {
        String x = t.replace('\n', ' ');
        return x.length() > 80 ? x.substring(0, 80) + "..." : x;
    }

    private static void reply(File res, String id, String status, String text) {
        try {
            File tmp = new File(res, ".t" + Long.toHexString(RND.nextLong()));
            if (!tmp.createNewFile()) return;
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                o.write((status + "\n" + text + "\n").getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(new File(res, id))) tmp.delete();
        } catch (IOException e) {
            DLog.e("plugin", "cannot answer " + id, e);
        }
    }

    private static String[] deny(String why) {
        return new String[]{"denied", why};
    }

    private static String[] handle(Session s, String a, List<String> args) {
        if (a.isEmpty() || a.length() > 40) return deny("empty or bad action");
        if (!allow(s, s.all, 30)) return deny(I18n.t("plugin.rate"));
        if (DANGEROUS.contains(a) || a.contains("shizuku") || a.contains("adb")) {
            return deny(I18n.t("plugin.dangerous"));
        }
        int need = levelFor(a);
        if (need == 0) return deny(I18n.t("plugin.unknown_action", a));
        if (s.level < need) return deny(I18n.t("plugin.need_level", levelName(need), levelName(s.level)));
        Context c = s.ctx;
        switch (a) {
            case "ping":
                return new String[]{"ok", "pong " + s.name + " level " + s.level + " (" + levelName(s.level) + ")"};
            case "log": {
                String t = joined(args);
                BootManager.log(c, s.d, "plugin-" + s.name + ".log", t);
                return new String[]{"ok", ""};
            }
            case "notify": {
                if (args.isEmpty()) return new String[]{"error", "usage: notify TITLE [TEXT]"};
                if (!allow(s, s.notes, 5)) return deny(I18n.t("plugin.rate"));
                notifyUser(c, s.name, clip(args.get(0), 60), clip(joined(args.subList(1, args.size())), 200));
                return new String[]{"ok", ""};
            }
            case "keepalive": {
                String v = args.isEmpty() ? "" : args.get(0).toLowerCase(Locale.ROOT);
                if (v.equals("on") && !s.kept) {
                    BootManager.hold(c);
                    s.kept = true;
                } else if (v.equals("off") && s.kept) {
                    BootManager.release(c);
                    s.kept = false;
                } else if (!v.equals("on") && !v.equals("off")) {
                    return new String[]{"error", "usage: keepalive on|off"};
                }
                return new String[]{"ok", "keepalive " + v + " (released when the plugin ends)"};
            }
            case "window": {
                if (args.isEmpty()) return new String[]{"error", "usage: window COMMAND [ARGS...]"};
                if (!allow(s, s.windows, 3)) return deny(I18n.t("plugin.rate"));
                openWindow(c, s, args);
                return new String[]{"ok", "window opened (it runs inside this plugin's sandbox)"};
            }
            case "setting-get":
                return settingGet(c, args.isEmpty() ? "" : args.get(0));
            default:
                break;
        }
        // from here on: Aplikasi level, sensitive
        if (!allow(s, s.sensitive, 5)) return deny(I18n.t("plugin.rate"));
        if (a.equals("open-app")) {
            String pkg = args.isEmpty() ? "" : args.get(0).trim();
            if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) return new String[]{"error", "usage: open-app PACKAGE"};
            String low = pkg.toLowerCase(Locale.ROOT);
            if (low.contains("shizuku") || low.contains("packageinstaller") || pkg.equals(c.getPackageName())) {
                return deny(I18n.t("plugin.dangerous"));
            }
            if (!permit(s, "open-app:" + pkg, I18n.t("plugin.what_open", pkg))) return deny(I18n.t("plugin.refused"));
            return openApp(c, pkg);
        }
        if (a.equals("clipboard-get")) {
            if (!permit(s, "clipboard-get", I18n.t("plugin.what_clip_get"))) return deny(I18n.t("plugin.refused"));
            String t = clipboard(null);
            return t == null ? new String[]{"error", "the clipboard is not available now"} : new String[]{"ok", clip(t, 4000)};
        }
        if (a.equals("clipboard-set")) {
            String t = joined(args);
            if (t.isEmpty()) return new String[]{"error", "usage: clipboard-set TEXT"};
            if (!permit(s, "clipboard-set", I18n.t("plugin.what_clip_set", clip(t, 60)))) return deny(I18n.t("plugin.refused"));
            return clipboard(clip(t, 4000)) == null ? new String[]{"error", "the clipboard is not available now"} : new String[]{"ok", ""};
        }
        return deny("unknown action");
    }

    private static String joined(List<String> l) {
        StringBuilder b = new StringBuilder();
        for (String x : l) {
            if (b.length() > 0) b.append(' ');
            b.append(x);
        }
        return b.toString();
    }

    private static String clip(String t, int max) {
        return t.length() > max ? t.substring(0, max) : t;
    }

    /** Asks the user (unless they chose "always" before). 0 = deny. */
    private static boolean permit(Session s, String key, String what) {
        if (s.rec.remember.contains(key)) return true;
        int r = AppBridge.confirm(I18n.t("plugin.ask_title"), I18n.t("plugin.ask_msg", s.name, levelName(s.level), what),
                I18n.t("plugin.allow_once"), I18n.t("plugin.allow_always"), I18n.t("plugin.deny"));
        if (r == 2) {
            s.rec.remember.add(key);
            try {
                save(s.ctx, s.d, s.name, s.rec);
            } catch (IOException e) {
                DLog.e("plugin", "cannot save the answer", e);
            }
        }
        audit(s.d.id + " " + s.name + " asked: " + key + " -> " + (r == 0 ? "denied by user" : r == 1 ? "allowed once" : "allowed always"));
        return r != 0;
    }

    private static void notifyUser(Context c, String plugin, String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel("droidmux_plugin", "DroidMux plugins",
                        NotificationManager.IMPORTANCE_DEFAULT));
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, "droidmux_plugin") : new Notification.Builder(c);
            b.setSmallIcon(R.drawable.ic_launcher).setContentTitle("[" + plugin + "] " + title).setContentText(text).setAutoCancel(true);
            nm.notify(2000 + (plugin.hashCode() & 0xff), b.build());
        } catch (RuntimeException e) {
            DLog.e("plugin", "notify failed", e);
        }
    }

    private static void openWindow(Context c, Session s, List<String> args) {
        StringBuilder cmd = new StringBuilder();
        for (String e : envAssign(s.name, s.level)) {
            if (e.startsWith("DM_CALL=")) continue; // a Window has no request folder
            cmd.append(e).append(' ');
        }
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) cmd.append(' ');
            cmd.append(shq(args.get(i)));
        }
        AppBridge.openWindow(c, s.d, GUEST_DIR + s.name, cmd.toString(), box(c, s.d, s.name, false));
    }

    private static String[] openApp(Context c, String pkg) {
        try {
            Intent i = c.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) return new String[]{"error", "no such app, or it cannot be opened: " + pkg};
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return new String[]{"ok", "opened " + pkg};
        } catch (RuntimeException e) {
            return new String[]{"error", "cannot open " + pkg + ": " + e.getMessage()};
        }
    }

    private static String clipboard(final String set) {
        final MainActivity a = AppBridge.activity;
        if (a == null) return null;
        final String[] out = new String[1];
        final CountDownLatch done = new CountDownLatch(1);
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (set != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("DroidMux plugin", set));
                        out[0] = "";
                    } else {
                        ClipData cd = cm.getPrimaryClip();
                        out[0] = cd != null && cd.getItemCount() > 0 ? String.valueOf(cd.getItemAt(0).coerceToText(a)) : "";
                    }
                } catch (RuntimeException ignored) {
                    out[0] = null;
                } finally {
                    done.countDown();
                }
            }
        });
        try {
            done.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            return null;
        }
        return out[0];
    }

    private static String[] settingGet(Context c, String key) {
        Prefs p = new Prefs(c);
        switch (key) {
            case "keepalive":
                return new String[]{"ok", p.keepAlive() ? "on" : "off"};
            case "thermal":
                return new String[]{"ok", p.thermalEnabled() ? "on" : "off"};
            case "language":
                return new String[]{"ok", I18n.currentCode()};
            case "distro": {
                Distro m = AlpineManager.mainDistro(c);
                return new String[]{"ok", m == null ? "-" : m.id};
            }
            default:
                return new String[]{"error", "keys: keepalive, thermal, language, distro"};
        }
    }

    // ------------------------------------------------------------------ autostart (called by BootManager)

    static List<String> autostartNames(Context c, Distro d) {
        List<String> out = new ArrayList<>();
        File[] fs = pluginsDir(c, d).listFiles();
        if (fs == null) return out;
        Arrays.sort(fs);
        for (File f : fs) {
            if (!validName(f.getName())) continue;
            Rec r = load(c, d, f.getName());
            if (r != null && r.enabled && r.autostart && r.level >= LAYANAN) out.add(f.getName());
        }
        return out;
    }

    static void bootRun(Context c, Distro d) {
        for (String n : autostartNames(c, d)) {
            try {
                File dir = pluginDir(c, d, n);
                Manifest m = parse(dir);
                Rec r = load(c, d, n);
                if (r == null || m.boot == null) continue;
                Tree t = scan(dir);
                if (!t.hash.equals(r.hash)) {
                    BootManager.log(c, d, "boot.log", "plugin " + n + ": files changed, run it once by hand to approve: droidmux-plugin run " + n);
                    continue;
                }
                StringBuilder out = new StringBuilder();
                long t0 = System.currentTimeMillis();
                int code = execute(c, null, d, n, r, m.boot, new ArrayList<String>(), m.timeout, out);
                audit(d.id + " " + n + " autostart exit " + code);
                BootManager.log(c, d, "boot.log", "plugin " + n + ": exit " + code + " (" + (System.currentTimeMillis() - t0) / 1000 + "s)"
                        + (out.length() == 0 ? "" : "\n" + out.toString().trim()));
            } catch (IOException | RuntimeException e) {
                BootManager.log(c, d, "boot.log", "plugin " + n + ": cannot autostart: " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ the command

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
            con.print(I18n.t("plugin.help"));
            return;
        }
        if (sub.equals("sample")) {
            sample(ctx, con);
            return;
        }
        if (sub.equals("store")) {
            storeCmd(ctx, con, args);
            return;
        }
        Distro d = chosen != null ? chosen : AlpineManager.mainDistro(ctx);
        if (d == null || !AlpineManager.installed(ctx, d) || !AlpineManager.prootAvailable(ctx)) {
            con.print(I18n.t("alp.not_installed_cmd"));
            return;
        }
        BootManager.ensureLayout(ctx, d);
        try {
            switch (sub) {
                case "list":
                    list(ctx, con, d);
                    break;
                case "info":
                    info(ctx, con, d, args);
                    break;
                case "install":
                    install(ctx, con, d, args);
                    break;
                case "deploy":
                    deploy(ctx, con, d, args);
                    break;
                case "inbox":
                    inbox(ctx, con, d, args);
                    break;
                case "run":
                    run(ctx, con, d, args);
                    break;
                case "enable":
                case "disable":
                    enable(ctx, con, d, args, sub.equals("enable"));
                    break;
                case "level":
                    level(ctx, con, d, args);
                    break;
                case "autostart":
                    autostart(ctx, con, d, args);
                    break;
                case "forget":
                    forget(ctx, con, d, args);
                    break;
                case "remove":
                    remove(ctx, con, d, args);
                    break;
                case "edit":
                    edit(ctx, con, d, args);
                    break;
                case "export":
                    export(ctx, con, d, args);
                    break;
                case "data-import":
                    dataImport(ctx, con, d, args);
                    break;
                case "audit":
                    auditCmd(con, args);
                    break;
                default:
                    con.print(I18n.t("plugin.help"));
            }
        } catch (IOException e) {
            con.print(I18n.t("err.generic", String.valueOf(e.getMessage())));
        }
    }

    private static List<String> installed(Context c, Distro d) {
        List<String> out = new ArrayList<>();
        File[] fs = pluginsDir(c, d).listFiles();
        if (fs == null) return out;
        for (File f : fs) if (f.isDirectory() && validName(f.getName())) out.add(f.getName());
        Collections.sort(out);
        return out;
    }

    private static String need(Context ctx, DmCommands.Console con, Distro d, List<String> args, String verb) {
        if (args.isEmpty() || !validName(args.get(0))) {
            con.print(I18n.t("plugin.usage_name", verb));
            return null;
        }
        String n = args.get(0);
        if (!pluginDir(ctx, d, n).isDirectory() || load(ctx, d, n) == null) {
            con.print(I18n.t("plugin.not_installed", n));
            return null;
        }
        return n;
    }

    private static void list(Context ctx, DmCommands.Console con, Distro d) {
        List<String> names = installed(ctx, d);
        con.print(I18n.t("plugin.header", d.label));
        if (names.isEmpty()) {
            con.print(I18n.t("plugin.none"));
            return;
        }
        for (String n : names) {
            Rec r = load(ctx, d, n);
            String ver = "?";
            String state = "ok";
            try {
                Manifest m = parse(pluginDir(ctx, d, n));
                ver = m.version.isEmpty() ? "-" : m.version;
                if (r != null && !scan(pluginDir(ctx, d, n)).hash.equals(r.hash)) state = I18n.t("plugin.state_changed");
            } catch (IOException e) {
                state = I18n.t("plugin.state_broken");
            }
            if (r == null) state = I18n.t("plugin.state_unapproved");
            else if (!r.enabled) state = "off";
            String layer = storeLayer(ctx, n);
            con.print(I18n.t("plugin.row", n, ver, r == null ? "-" : r.level + " " + levelName(r.level),
                    state + ("-".equals(layer) ? "" : "  [" + layer + "]")));
        }
    }

    private static void info(Context ctx, DmCommands.Console con, Distro d, List<String> args) throws IOException {
        String n = need(ctx, con, d, args, "info");
        if (n == null) return;
        Rec r = load(ctx, d, n);
        Manifest m = parse(pluginDir(ctx, d, n));
        Tree t = scan(pluginDir(ctx, d, n));
        con.print(I18n.t("plugin.info", n, m.version.isEmpty() ? "-" : m.version, m.description.isEmpty() ? "-" : m.description,
                r.level + " " + levelName(r.level), levelName(m.level), r.enabled ? "on" : "off",
                r.autostart ? "on" : "off", t.hash.equals(r.hash) ? "unchanged since you approved it" : "CHANGED since you approved it",
                t.files, t.bytes / 1024, m.network ? "yes" : "no", m.readonly ? "yes" : "no"));
        StringBuilder cs = new StringBuilder();
        for (String k : m.commands.keySet()) cs.append(cs.length() > 0 ? ", " : "").append(k);
        con.print(I18n.t("plugin.info_cmds", cs.length() == 0 ? "-" : cs.toString(), m.boot == null ? "-" : m.boot));
        if (!r.remember.isEmpty()) con.print(I18n.t("plugin.info_remember", r.remember.toString()));
        con.print(I18n.t("plugin.info_where", GUEST_DIR + n, GUEST_DATA));
    }

    // ------------------------------------------------------------------ install

    private static String levelText(int l) {
        return I18n.t("plugin.level" + l);
    }

    private static void install(Context ctx, DmCommands.Console con, Distro d, List<String> args) throws IOException {
        if (args.isEmpty()) {
            con.print(I18n.t("plugin.usage_install"));
            return;
        }
        final boolean local = args.remove("--instance");
        if (args.isEmpty()) {
            con.print(I18n.t("plugin.usage_install"));
            return;
        }
        String src = args.get(0);
        File stage = new File(ctx.getCacheDir(), "plugin-stage/" + Long.toHexString(RND.nextLong()));
        stage.mkdirs();
        try {
            boolean web = src.regionMatches(true, 0, "https://", 0, 8);
            if (src.regionMatches(true, 0, "http://", 0, 7)) {
                con.print(I18n.t("plugin.https_only"));
                return;
            }
            if (web) {
                con.print(I18n.t("plugin.downloading", src));
                File tmp = new File(stage, "download.tar.gz");
                download(src, tmp);
                File ex = new File(stage, "x");
                ex.mkdirs();
                try (InputStream in = new FileInputStream(tmp)) {
                    Tar.extractGz(in, ex);
                }
                tmp.delete();
                stage = finishStage(stage, ex);
            } else {
                File f = WinFs.resolve(ctx, con.cwd(), src);
                File ex = new File(stage, "x");
                ex.mkdirs();
                if (f.isDirectory()) {
                    copyChecked(f, ex, new int[]{0}, new long[]{0});
                } else if (f.isFile() && (f.getName().endsWith(".tar.gz") || f.getName().endsWith(".tgz"))) {
                    try (InputStream in = new FileInputStream(f)) {
                        Tar.extractGz(in, ex);
                    }
                } else {
                    con.print(I18n.t("plugin.src_missing", src));
                    return;
                }
                stage = finishStage(stage, ex);
            }
            installFrom(ctx, con, d, stage, web ? "url" : "folder", local);
        } catch (IOException e) {
            con.print(I18n.t("err.generic", String.valueOf(e.getMessage())));
        } finally {
            WinFs.deleteTree(new File(ctx.getCacheDir(), "plugin-stage"));
        }
    }

    /** The folder with plugin.json: the extracted folder itself, or its only subfolder. */
    private static File finishStage(File stage, File ex) throws IOException {
        if (isRegular(new File(ex, "plugin.json"))) return ex;
        File[] kids = ex.listFiles();
        if (kids != null && kids.length == 1 && isRealDir(kids[0]) && isRegular(new File(kids[0], "plugin.json"))) return kids[0];
        throw new IOException(I18n.t("plugin.no_manifest"));
    }

    private static void copyChecked(File src, File dst, int[] count, long[] bytes) throws IOException {
        if (isRealDir(src)) {
            dst.mkdirs();
            File[] kids = src.listFiles();
            if (kids != null) for (File k : kids) copyChecked(k, new File(dst, k.getName()), count, bytes);
        } else if (isRegular(src)) {
            if (++count[0] > MAX_FILES || (bytes[0] += src.length()) > MAX_BYTES) throw new IOException(I18n.t("plugin.too_big"));
            WinFs.copyTree(src, dst);
        } else {
            throw new IOException(I18n.t("plugin.has_link", src.getName()));
        }
    }

    private static void download(String url, File to) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(20000);
        h.setReadTimeout(30000);
        h.setRequestProperty("User-Agent", "DroidMux/" + BuildConfig.VERSION_NAME);
        h.setInstanceFollowRedirects(true);
        if (h.getResponseCode() != 200) throw new IOException("HTTP " + h.getResponseCode());
        long total = 0;
        try (InputStream in = h.getInputStream(); FileOutputStream o = new FileOutputStream(to)) {
            byte[] b = new byte[16384];
            int n;
            while ((n = in.read(b)) > 0) {
                total += n;
                if (total > MAX_DOWNLOAD) throw new IOException(I18n.t("plugin.too_big"));
                o.write(b, 0, n);
            }
        } finally {
            h.disconnect();
        }
        if (!h.getURL().getProtocol().equalsIgnoreCase("https")) throw new IOException(I18n.t("plugin.https_only"));
    }

    private static void installFrom(Context ctx, DmCommands.Console con, Distro d, File root, String source, boolean local) throws IOException {
        Manifest m = parse(root);
        Tree t = scan(root);
        // the outside folder can be changed by other apps, so it never carries a plugin above Layanan
        if (source.equals("external") && m.level > LAYANAN) throw new IOException(I18n.t("plugin.ext_level3", m.name));
        File target = pluginDir(ctx, d, m.name);
        Rec old = load(ctx, d, m.name);
        boolean fromWeb = source.equals("url");
        int level = fromWeb ? STANDAR : m.level;

        con.print(I18n.t("plugin.summary", m.name, m.version.isEmpty() ? "-" : m.version,
                m.description.isEmpty() ? "-" : m.description, t.files, t.bytes / 1024, t.hash.substring(0, 12),
                m.network ? "yes" : "no", m.readonly ? "yes" : "no"));
        StringBuilder cs = new StringBuilder();
        for (String k : m.commands.keySet()) cs.append(cs.length() > 0 ? ", " : "").append(k);
        con.print(I18n.t("plugin.info_cmds", cs.length() == 0 ? "-" : cs.toString(), m.boot == null ? "-" : m.boot));
        con.print(I18n.t("plugin.net_note"));
        if (fromWeb) con.print(I18n.t("plugin.web_note", m.level > STANDAR ? levelName(m.level) : ""));
        if (old != null) con.print(I18n.t("plugin.update_note", old.level + " " + levelName(old.level)));
        con.print(I18n.t("plugin.asks_level", level + " " + levelName(level)));
        con.print(levelText(level));
        if (!yes(con.ask(I18n.t("plugin.ask_install", m.name, level + " " + levelName(level))))) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        boolean auto = false;
        if (m.boot != null && level >= LAYANAN) auto = yes(con.ask(I18n.t("plugin.ask_autostart", m.boot)));

        if (target.exists()) Trash.moveToTrash(ctx, target); // the old files stay recoverable in the Trash
        target.mkdirs();
        WinFs.copyTree(root, target);
        Tree check = scan(target);
        if (!check.hash.equals(t.hash)) {
            WinFs.deleteTree(target);
            throw new IOException(I18n.t("plugin.copy_mismatch"));
        }
        Rec r = new Rec();
        r.level = level;
        r.hash = check.hash;
        r.approved = System.currentTimeMillis();
        r.source = source;
        r.autostart = auto;
        if (old != null && old.level == level) r.remember.addAll(old.remember);
        save(ctx, d, m.name, r);
        dataDir(ctx, d, m.name).mkdirs();
        audit(d.id + " install " + m.name + " " + m.version + " level " + level + " source " + source + " hash " + check.hash.substring(0, 12)
                + (auto ? " autostart" : ""));
        con.print(I18n.t("plugin.installed", m.name, level + " " + levelName(level), GUEST_DIR + m.name));
        if (!source.startsWith("store")) {
            // the private store keeps a verified copy: other apps cannot change it, and it can be put into other distros or instances
            try {
                File sd = new File(storeDir(ctx, local), m.name);
                if (sd.exists()) Trash.moveToTrash(ctx, sd);
                sd.mkdirs();
                WinFs.copyTree(target, sd);
                con.print(I18n.t("plugin.stored", m.name, local ? "instance" : "shared", m.name));
            } catch (IOException e) {
                con.print(I18n.t("plugin.store_failed", String.valueOf(e.getMessage())));
            }
        }
        if (!m.commands.isEmpty()) con.print(I18n.t("plugin.try_run", m.name));
    }

    // ------------------------------------------------------------------ store, deploy, inbox

    private static void storeCmd(Context ctx, DmCommands.Console con, List<String> args) {
        String v = args.isEmpty() ? "list" : args.remove(0).toLowerCase(Locale.ROOT);
        if (v.equals("list")) {
            con.print(I18n.t("plugin.store_header"));
            int n = 0;
            for (boolean local : new boolean[]{false, true}) {
                File[] fs = storeDir(ctx, local).listFiles();
                if (fs == null) continue;
                Arrays.sort(fs);
                for (File f : fs) {
                    if (!f.isDirectory() || !validName(f.getName())) continue;
                    String ver = "?";
                    String lvl = "?";
                    try {
                        Manifest m = parse(f);
                        ver = m.version.isEmpty() ? "-" : m.version;
                        lvl = m.level + " " + levelName(m.level);
                    } catch (IOException ignored) {
                        // shown with question marks
                    }
                    con.print(I18n.t("plugin.store_row", f.getName(), ver, local ? "instance" : "shared", lvl));
                    n++;
                }
            }
            if (n == 0) con.print(I18n.t("plugin.store_none"));
            return;
        }
        if (v.equals("remove")) {
            boolean local = args.remove("--instance");
            if (args.isEmpty() || !validName(args.get(0))) {
                con.print(I18n.t("plugin.store_usage"));
                return;
            }
            String n = args.get(0);
            File f = new File(storeDir(ctx, local), n);
            if (!f.isDirectory()) {
                con.print(I18n.t("plugin.store_missing", n, local ? "instance" : "shared"));
                return;
            }
            con.print(I18n.t("plugin.store_remove_info", n, local ? "instance" : "shared"));
            if (!yes(con.ask(I18n.t("plugin.remove_ask", n)))) {
                con.print(I18n.t("common.cancelled"));
                return;
            }
            try {
                Trash.moveToTrash(ctx, f);
            } catch (IOException e) {
                con.print(I18n.t("err.generic", String.valueOf(e.getMessage())));
                return;
            }
            audit("store remove " + n + " " + (local ? "instance" : "shared"));
            con.print(I18n.t("plugin.store_removed", n));
            return;
        }
        con.print(I18n.t("plugin.store_usage"));
    }

    /** Puts a plugin from the private store into this distro (asks like a normal install). */
    private static void deploy(Context ctx, DmCommands.Console con, Distro d, List<String> args) throws IOException {
        if (args.isEmpty() || !validName(args.get(0))) {
            con.print(I18n.t("plugin.deploy_usage"));
            return;
        }
        String n = args.get(0);
        File src = findInStore(ctx, n);
        if (src == null) {
            con.print(I18n.t("plugin.deploy_missing", n));
            return;
        }
        installFrom(ctx, con, d, src, "store-" + storeLayer(ctx, n), false);
    }

    /** Plugins that were put into Android/data/com.droidmux.id/files/plugins (folders or .tar.gz files). */
    private static void inbox(Context ctx, DmCommands.Console con, Distro d, List<String> args) throws IOException {
        final boolean local = args.remove("--instance");
        File dir = externalSub(ctx, "plugins");
        if (dir == null) {
            con.print(I18n.t("plugin.ext_unavailable"));
            return;
        }
        if (args.isEmpty()) {
            con.print(I18n.t("plugin.inbox_header", dir.getAbsolutePath()));
            File[] fs = dir.listFiles();
            int n = 0;
            if (fs != null) {
                Arrays.sort(fs);
                for (File f : fs) {
                    String kind;
                    if (isRealDir(f) && isRegular(new File(f, "plugin.json"))) kind = "folder";
                    else if (isRegular(f) && (f.getName().endsWith(".tar.gz") || f.getName().endsWith(".tgz"))) kind = "archive";
                    else continue;
                    con.print(I18n.t("plugin.inbox_row", f.getName(), kind));
                    n++;
                }
            }
            if (n == 0) con.print(I18n.t("plugin.inbox_none"));
            else con.print(I18n.t("plugin.inbox_hint"));
            return;
        }
        String name = args.get(0);
        if (name.contains("/") || name.contains("\\") || name.equals("..") || name.startsWith(".")) {
            con.print(I18n.t("plugin.src_missing", name));
            return;
        }
        File f = new File(dir, name);
        File stage = new File(ctx.getCacheDir(), "plugin-stage/" + Long.toHexString(RND.nextLong()));
        stage.mkdirs();
        try {
            File ex = new File(stage, "x");
            ex.mkdirs();
            if (isRealDir(f)) {
                copyChecked(f, ex, new int[]{0}, new long[]{0});
            } else if (isRegular(f) && (name.endsWith(".tar.gz") || name.endsWith(".tgz"))) {
                try (InputStream in = new FileInputStream(f)) {
                    Tar.extractGz(in, ex);
                }
            } else {
                con.print(I18n.t("plugin.src_missing", name));
                return;
            }
            File root = finishStage(stage, ex);
            installFrom(ctx, con, d, root, "external", local);
        } catch (IOException e) {
            con.print(I18n.t("err.generic", String.valueOf(e.getMessage())));
        } finally {
            WinFs.deleteTree(new File(ctx.getCacheDir(), "plugin-stage"));
        }
    }

    // ------------------------------------------------------------------ run

    private static void run(Context ctx, DmCommands.Console con, Distro d, List<String> args) throws IOException {
        int timeoutOverride = 0;
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i).equals("--timeout") && i + 1 < args.size()) {
                try {
                    timeoutOverride = Math.max(5, Math.min(3600, Integer.parseInt(args.get(i + 1))));
                } catch (NumberFormatException e) {
                    con.print(I18n.t("plugin.usage_run"));
                    return;
                }
                args.remove(i + 1);
                args.remove(i);
                break;
            }
        }
        String n = need(ctx, con, d, args, "run");
        if (n == null) return;
        args.remove(0);
        Rec r = load(ctx, d, n);
        File dir = pluginDir(ctx, d, n);
        Manifest m = parse(dir);
        if (!r.enabled) {
            con.print(I18n.t("plugin.is_disabled", n, n));
            return;
        }
        Tree t = scan(dir);
        if (!t.hash.equals(r.hash)) {
            if (r.level >= LAYANAN) {
                con.print(I18n.t("plugin.changed", n, r.level + " " + levelName(r.level)));
                if (!yes(con.ask(I18n.t("plugin.ask_reapprove")))) {
                    con.print(I18n.t("common.cancelled"));
                    return;
                }
                audit(d.id + " " + n + " files changed, approved again (level " + r.level + ")");
            } else {
                audit(d.id + " " + n + " files changed (level 1, accepted)");
            }
            r.hash = t.hash;
            r.approved = System.currentTimeMillis();
            save(ctx, d, n, r);
        }
        if (m.level > r.level) con.print(I18n.t("plugin.declares_more", levelName(m.level), levelName(r.level), n));
        String cmd;
        if (!args.isEmpty() && m.commands.containsKey(args.get(0))) {
            cmd = args.remove(0);
        } else if (m.commands.size() == 1) {
            cmd = m.commands.keySet().iterator().next();
        } else if (!args.isEmpty() || m.commands.isEmpty()) {
            con.print(I18n.t("plugin.unknown_command", n, m.commands.keySet().toString()));
            return;
        } else {
            con.print(I18n.t("plugin.pick_command", n, m.commands.keySet().toString(), n));
            return;
        }
        String rel = m.commands.get(cmd);
        audit(d.id + " " + n + " run " + cmd + " level " + r.level);
        long t0 = System.currentTimeMillis();
        int code = execute(ctx, con, d, n, r, rel, args, timeoutOverride > 0 ? timeoutOverride : m.timeout, null);
        con.print(I18n.t("plugin.finished", n, code, (System.currentTimeMillis() - t0) / 1000));
        audit(d.id + " " + n + " exit " + code);
    }

    // ------------------------------------------------------------------ switches, levels

    private static void enable(Context ctx, DmCommands.Console con, Distro d, List<String> args, boolean on) throws IOException {
        String n = need(ctx, con, d, args, on ? "enable" : "disable");
        if (n == null) return;
        Rec r = load(ctx, d, n);
        r.enabled = on;
        save(ctx, d, n, r);
        audit(d.id + " " + n + (on ? " enabled" : " disabled"));
        con.print(I18n.t(on ? "plugin.enabled" : "plugin.disabled", n));
    }

    private static void level(Context ctx, DmCommands.Console con, Distro d, List<String> args) throws IOException {
        String n = need(ctx, con, d, args, "level");
        if (n == null) return;
        Rec r = load(ctx, d, n);
        if (args.size() < 2) {
            con.print(I18n.t("plugin.level_now", n, r.level + " " + levelName(r.level)));
            con.print(levelText(r.level));
            return;
        }
        int l = parseLevel(args.get(1));
        if (l == 0) {
            con.print(I18n.t("plugin.usage_level"));
            return;
        }
        if (l == r.level) {
            con.print(I18n.t("plugin.level_same", n));
            return;
        }
        if (l > r.level) {
            con.print(I18n.t("plugin.raise_info", n, l + " " + levelName(l)));
            con.print(levelText(l));
            if (!yes(con.ask(I18n.t("plugin.raise_ask", n, l + " " + levelName(l))))) {
                con.print(I18n.t("common.cancelled"));
                return;
            }
        }
        int was = r.level;
        r.level = l;
        r.remember.clear();
        if (l < LAYANAN) r.autostart = false;
        save(ctx, d, n, r);
        audit(d.id + " " + n + " level " + was + " -> " + l);
        con.print(I18n.t("plugin.level_set", n, l + " " + levelName(l)));
    }

    private static void autostart(Context ctx, DmCommands.Console con, Distro d, List<String> args) throws IOException {
        String n = need(ctx, con, d, args, "autostart");
        if (n == null) return;
        if (args.size() < 2 || !(args.get(1).equalsIgnoreCase("on") || args.get(1).equalsIgnoreCase("off"))) {
            con.print(I18n.t("plugin.usage_autostart"));
            return;
        }
        Rec r = load(ctx, d, n);
        Manifest m = parse(pluginDir(ctx, d, n));
        boolean on = args.get(1).equalsIgnoreCase("on");
        if (on) {
            if (m.boot == null) {
                con.print(I18n.t("plugin.no_boot", n));
                return;
            }
            if (r.level < LAYANAN) {
                con.print(I18n.t("plugin.autostart_level", n));
                return;
            }
            if (!yes(con.ask(I18n.t("plugin.ask_autostart", m.boot)))) {
                con.print(I18n.t("common.cancelled"));
                return;
            }
        }
        r.autostart = on;
        save(ctx, d, n, r);
        audit(d.id + " " + n + " autostart " + (on ? "on" : "off"));
        con.print(I18n.t("plugin.autostart_set", n, on ? "on" : "off"));
    }

    private static void forget(Context ctx, DmCommands.Console con, Distro d, List<String> args) throws IOException {
        String n = need(ctx, con, d, args, "forget");
        if (n == null) return;
        Rec r = load(ctx, d, n);
        int c = r.remember.size();
        r.remember.clear();
        save(ctx, d, n, r);
        audit(d.id + " " + n + " forgot " + c + " remembered answer(s)");
        con.print(I18n.t("plugin.forgot", n, c));
    }

    private static void remove(Context ctx, DmCommands.Console con, Distro d, List<String> args) throws IOException {
        boolean withData = args.remove("--data");
        String n = need(ctx, con, d, args, "remove");
        if (n == null) return;
        con.print(I18n.t(withData ? "plugin.remove_info_data" : "plugin.remove_info", n));
        if (!yes(con.ask(I18n.t("plugin.remove_ask", n)))) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        if (withData) {
            String typed = con.ask(I18n.t("plugin.remove_type", n));
            if (typed == null || !typed.trim().equals(n)) {
                con.print(I18n.t("common.cancelled"));
                return;
            }
        }
        Trash.moveToTrash(ctx, pluginDir(ctx, d, n));
        stateFile(ctx, d, n).delete();
        WinFs.deleteTree(ipcDir(ctx, d, n));
        WinFs.deleteTree(viewDir(ctx, d, n).getParentFile());
        if (withData) WinFs.deleteTree(dataDir(ctx, d, n));
        audit(d.id + " remove " + n + (withData ? " with data" : ""));
        con.print(I18n.t("plugin.removed", n));
    }

    private static void edit(Context ctx, DmCommands.Console con, Distro d, List<String> args) {
        String n = need(ctx, con, d, args, "edit");
        if (n == null) return;
        String file = args.size() > 1 ? args.get(1) : "plugin.json";
        if (!validRel(file)) {
            con.print(I18n.t("plugin.usage_name", "edit"));
            return;
        }
        con.print(I18n.t("plugin.editing", n, GUEST_DIR + n + "/" + file));
        AppBridge.openWindow(ctx, d, GUEST_DIR + n, "exec ${EDITOR:-vi} " + shq(file));
    }

    // ------------------------------------------------------------------ export, data, audit

    private static void export(Context ctx, DmCommands.Console con, Distro d, List<String> args) {
        String n = need(ctx, con, d, args, "export");
        if (n == null) return;
        File dir = new File(WinFs.userDir(ctx), "plugin-export");
        dir.mkdirs();
        String gdir = "/sdcard/DroidMux/plugin-export";
        Box box = box(ctx, d, n, false);
        boolean ns = new Prefs(ctx).prootNoSeccomp();
        AlpineManager.Result a = AlpineManager.runCapture(ctx, d, Arrays.asList("/bin/sh", "-c",
                "tar czf " + shq(gdir + "/" + n + "-files.tar.gz") + " -C /boot/droidmux/plugins " + shq(n)), 120, ns, box.binds, false);
        AlpineManager.Result b = AlpineManager.runCapture(ctx, d, Arrays.asList("/bin/sh", "-c",
                "tar czf " + shq(gdir + "/" + n + "-data.tar.gz") + " -C " + GUEST_DATA + " ."), 120, ns, box.binds, false);
        audit(d.id + " export " + n + " files " + a.code + " data " + b.code);
        if (a.code != 0 || b.code != 0) {
            con.print(I18n.t("plugin.export_failed", (a.output + " " + b.output).trim()));
            return;
        }
        con.print(I18n.t("plugin.exported", WinFs.display(ctx, new File(dir, n + "-files.tar.gz")),
                WinFs.display(ctx, new File(dir, n + "-data.tar.gz"))));
    }

    private static void dataImport(Context ctx, DmCommands.Console con, Distro d, List<String> args) throws IOException {
        String n = need(ctx, con, d, args, "data-import");
        if (n == null) return;
        if (args.size() < 2) {
            con.print(I18n.t("plugin.usage_dataimport"));
            return;
        }
        File f = WinFs.resolve(ctx, con.cwd(), args.get(1));
        if (!f.isFile()) {
            con.print(I18n.t("plugin.src_missing", args.get(1)));
            return;
        }
        con.print(I18n.t("plugin.dataimport_info", n));
        if (!yes(con.ask(I18n.t("plugin.dataimport_ask")))) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        File data = dataDir(ctx, d, n);
        File before = new File(WinFs.userDir(ctx), "plugin-export/" + n + "-data-before-import.tar.gz");
        if (data.isDirectory() && data.list() != null && data.list().length > 0) {
            Box box = box(ctx, d, n, false);
            before.getParentFile().mkdirs();
            AlpineManager.Result b = AlpineManager.runCapture(ctx, d, Arrays.asList("/bin/sh", "-c",
                    "tar czf " + shq("/sdcard/DroidMux/plugin-export/" + before.getName()) + " -C " + GUEST_DATA + " ."), 120,
                    new Prefs(ctx).prootNoSeccomp(), box.binds, false);
            if (b.code != 0) {
                con.print(I18n.t("plugin.export_failed", b.output.trim()));
                return;
            }
        }
        data.mkdirs();
        try (InputStream in = new FileInputStream(f)) {
            Tar.extractGz(in, data);
        }
        audit(d.id + " " + n + " data-import " + f.getName());
        con.print(I18n.t("plugin.dataimported", n, WinFs.display(ctx, before)));
    }

    private static void auditCmd(DmCommands.Console con, List<String> args) {
        String filter = args.isEmpty() ? null : args.get(0);
        String[] lines = DLog.tail(256 * 1024).split("\n");
        List<String> hit = new ArrayList<>();
        for (String l : lines) {
            if (l.contains("/plugin-audit:") && (filter == null || l.contains(" " + filter + " "))) hit.add(l);
        }
        if (hit.isEmpty()) {
            con.print(I18n.t("plugin.audit_none"));
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, hit.size() - 30); i < hit.size(); i++) sb.append(hit.get(i)).append('\n');
        con.print(sb.toString().trim());
    }

    // ------------------------------------------------------------------ sample plugin

    private static final String SAMPLE_JSON = "{\n"
            + "  \"name\": \"hello\",\n"
            + "  \"version\": \"1.0\",\n"
            + "  \"description\": \"Sample plugin: says hello, counts its runs and shows what each level may do\",\n"
            + "  \"level\": \"standar\",\n"
            + "  \"network\": false,\n"
            + "  \"readonly\": false,\n"
            + "  \"timeout\": 60,\n"
            + "  \"commands\": {\n"
            + "    \"hello\": \"hello.sh\",\n"
            + "    \"broker-test\": \"broker-test.sh\"\n"
            + "  }\n"
            + "}\n";

    private static final String SAMPLE_HELLO = "#!/bin/sh\n"
            + "# Sample DroidMux plugin. $PLUGIN_DATA is this plugin's private data folder (it survives updates).\n"
            + "n=0\n"
            + "[ -f \"$PLUGIN_DATA/count\" ] && n=$(cat \"$PLUGIN_DATA/count\")\n"
            + "n=$((n+1))\n"
            + "echo \"$n\" > \"$PLUGIN_DATA/count\"\n"
            + "echo \"Hello from plugin $PLUGIN_NAME (level $PLUGIN_LEVEL). This is run number $n.\"\n"
            + "echo \"Items in C:\\\\DroidMux: $(ls /sdcard/DroidMux 2>/dev/null | wc -l)\"\n"
            + "sh \"$DM_CALL\" log \"hello ran $n times\"\n";

    private static final String SAMPLE_TEST = "#!/bin/sh\n"
            + "# Shows what the guard answers at this plugin's level. Raise it with: droidmux-plugin level hello 2\n"
            + "try() { echo \"> dmcall $*\"; sh \"$DM_CALL\" \"$@\"; echo \"  (exit $?)\"; }\n"
            + "try ping\n"
            + "try notify \"Hello\" \"Notification from the hello plugin\"\n"
            + "try keepalive on\n"
            + "try setting-get keepalive\n"
            + "try open-app com.android.settings\n"
            + "try shizuku start\n"
            + "try keepalive off\n";

    private static void sample(Context ctx, DmCommands.Console con) {
        File dir = new File(WinFs.userDir(ctx), "plugins-inbox/hello");
        try {
            if (new File(dir, "plugin.json").exists()) {
                con.print(I18n.t("plugin.sample_exists", WinFs.display(ctx, dir)));
                return;
            }
            dir.mkdirs();
            BootManager.write(new File(dir, "plugin.json"), SAMPLE_JSON);
            BootManager.write(new File(dir, "hello.sh"), SAMPLE_HELLO);
            BootManager.write(new File(dir, "broker-test.sh"), SAMPLE_TEST);
            con.print(I18n.t("plugin.sample_made", WinFs.display(ctx, dir), WinFs.display(ctx, dir)));
        } catch (IOException e) {
            con.print(I18n.t("err.generic", String.valueOf(e.getMessage())));
        }
    }
}
