package com.droidmux.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * DMIS, DroidMux Multi-Instance System. Instance N keeps everything of its own in files/Apps/N: the distros
 * (root file systems), the Windows home, the Trash, plugin state and data, API undo history and so on.
 *
 * <p>The trick that keeps the rest of the code unchanged: an instance is a {@link Wrapper} around the application
 * context whose getFilesDir() is files/Apps/N. Everything that builds its paths from getFilesDir() therefore lands in the
 * instance folder by itself. A session created for instance N is given that wrapper (and keeps it for good), so sessions
 * of different instances run side by side without a global "current instance" that could change under a running one.
 *
 * <p>Instances are separate sets of processes and files. They are NOT a security boundary: without root every instance
 * runs as the same Android user, on the same kernel and the same network (two instances cannot both listen on port 8080).
 * C:\ (shared storage) is common to all instances.
 */
final class Inst {
    private Inst() {
    }

    static final int MAX_INSTANCES = 8;
    private static final String PREF = "droidmux_inst";
    private static final String META = "instances.json";

    /** Folders and files of the pre-DMIS layout that move into Apps/0 (logs, diag and language files stay global). */
    private static List<String> legacyNames() {
        List<String> n = new ArrayList<>();
        for (Distro d : Distro.values()) n.add(d.id);
        n.add("home");
        n.add("shm");
        n.add("procfix");
        n.add("trash");
        n.add("api-undo.json");
        n.add("plugin-state");
        n.add("plugin-data");
        n.add("plugin-ipc");
        return n;
    }

    // ------------------------------------------------------------------ the context of an instance

    static final class Wrapper extends ContextWrapper {
        final int id;
        private final File root;

        Wrapper(Context app, int id, File root) {
            super(app);
            this.id = id;
            this.root = root;
        }

        /** Code that keeps "the application context" must keep the instance too. */
        @Override
        public Context getApplicationContext() {
            return this;
        }

        @Override
        public File getFilesDir() {
            root.mkdirs();
            return root;
        }
    }

    private static final Map<Integer, Wrapper> CACHE = new HashMap<>();

    /** The real application context, whatever kind of context c is. */
    static Context app(Context c) {
        Context a = c.getApplicationContext();
        while (a instanceof Wrapper) a = ((Wrapper) a).getBaseContext();
        return a;
    }

    static synchronized Context of(Context c, int n) {
        Wrapper w = CACHE.get(n);
        if (w == null) {
            Context a = app(c);
            w = new Wrapper(a, n, rootOf(a, n));
            CACHE.put(n, w);
        }
        return w;
    }

    static int idOf(Context c) {
        return c instanceof Wrapper ? ((Wrapper) c).id : 0;
    }

    // ------------------------------------------------------------------ folders

    static File files(Context c) {
        return app(c).getFilesDir();
    }

    static File appsDir(Context c) {
        return new File(files(c), "Apps");
    }

    static boolean migrated(Context c) {
        return new File(appsDir(c), ".migrated").exists();
    }

    /**
     * The folder of instance n. Until the one-time move of the old data has succeeded, instance 0 simply keeps using
     * the old layout (the files folder itself), so a failed move can never hide anything.
     */
    static File rootOf(Context c, int n) {
        if (n == 0 && !migrated(c)) return files(c);
        return new File(appsDir(c), Integer.toString(n));
    }

    // ------------------------------------------------------------------ one-time move of the old data to Apps/0

    /**
     * Moves the old layout into files/Apps/0 with renames (instant, no copy, no extra space). Each rename is atomic. If
     * anything fails, the moves already done are undone and the old layout stays in use; it is tried again at the next
     * start (three times at most).
     */
    static void migrate(Context appCtx) {
        try {
            File files = appCtx.getFilesDir();
            File apps = new File(files, "Apps");
            File marker = new File(apps, ".migrated");
            if (marker.exists()) return;
            File tries = new File(apps, ".migrate-tries");
            int t = readInt(tries);
            if (t >= 3) return;
            apps.mkdirs();
            writeText(tries, Integer.toString(t + 1));
            File zero = new File(apps, "0");
            zero.mkdirs();
            List<String> moved = new ArrayList<>();
            String err = null;
            for (String n : legacyNames()) {
                File src = new File(files, n);
                if (!src.exists()) continue;
                File dst = new File(zero, n);
                if (dst.exists()) {
                    err = "target exists: " + n;
                    break;
                }
                if (!src.renameTo(dst)) {
                    err = "cannot move " + n;
                    break;
                }
                moved.add(n);
            }
            if (err != null) {
                for (int i = moved.size() - 1; i >= 0; i--) new File(zero, moved.get(i)).renameTo(new File(files, moved.get(i)));
                writeText(new File(apps, ".migrate-error.txt"), err + "\n");
                android.util.Log.e("DroidMux", "DMIS migration undone: " + err);
                return;
            }
            writeText(marker, "ok " + moved + "\n");
            android.util.Log.i("DroidMux", "DMIS migration done: " + moved);
        } catch (IOException | RuntimeException e) {
            android.util.Log.e("DroidMux", "DMIS migration failed", e);
        }
    }

    private static int readInt(File f) {
        try {
            return Integer.parseInt(I18n.readText(f).trim());
        } catch (IOException | NumberFormatException e) {
            return 0;
        }
    }

    private static void writeText(File f, String s) throws IOException {
        f.getParentFile().mkdirs();
        BootManager.write(f, s);
    }

    // ------------------------------------------------------------------ list of instances

    static final class Info {
        int id;
        String name;
        long created;
    }

    static final class Gone {
        int id;
        String name;
        long when;
        String dir;
    }

    private static JSONObject meta(Context c) {
        File f = new File(appsDir(c), META);
        try {
            if (f.isFile()) return new JSONObject(I18n.readText(f));
        } catch (IOException | JSONException e) {
            android.util.Log.e("DroidMux", "bad " + META, e);
        }
        JSONObject m = new JSONObject();
        try {
            JSONArray l = new JSONArray();
            JSONObject z = new JSONObject();
            z.put("id", 0);
            z.put("name", "Main");
            z.put("created", System.currentTimeMillis());
            l.put(z);
            m.put("list", l);
            m.put("gone", new JSONArray());
            m.put("next", 1);
        } catch (JSONException ignored) {
            // cannot happen with these values
        }
        return m;
    }

    private static void saveMeta(Context c, JSONObject m) throws IOException {
        writeText(new File(appsDir(c), META), m.toString());
    }

    static synchronized List<Info> list(Context c) {
        List<Info> out = new ArrayList<>();
        JSONArray a = meta(c).optJSONArray("list");
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                Info n = new Info();
                n.id = o.optInt("id");
                n.name = o.optString("name", "Instance " + n.id);
                n.created = o.optLong("created");
                out.add(n);
            }
        }
        boolean has0 = false;
        for (Info i : out) if (i.id == 0) has0 = true;
        if (!has0) {
            Info z = new Info();
            z.name = "Main";
            out.add(0, z);
        }
        return out;
    }

    static Info find(Context c, int id) {
        for (Info i : list(c)) if (i.id == id) return i;
        return null;
    }

    /** An instance by number or by name (not case sensitive); null when there is none. */
    static Info parse(Context c, String s) {
        if (s == null) return null;
        String t = s.trim();
        try {
            return find(c, Integer.parseInt(t));
        } catch (NumberFormatException e) {
            for (Info i : list(c)) if (i.name.equalsIgnoreCase(t)) return i;
            return null;
        }
    }

    static boolean validName(String n) {
        return n != null && n.matches("[A-Za-z0-9][A-Za-z0-9 _.-]{0,23}");
    }

    static synchronized int create(Context c, String name) throws IOException {
        try {
            JSONObject m = meta(c);
            JSONArray l = m.getJSONArray("list");
            if (l.length() >= MAX_INSTANCES) throw new IOException(I18n.t("inst.too_many", MAX_INSTANCES));
            int id = m.optInt("next", 1);
            for (Info i : list(c)) id = Math.max(id, i.id + 1);
            String nm = name == null || name.trim().isEmpty() ? "Instance " + id : name.trim();
            for (Info i : list(c)) if (i.name.equalsIgnoreCase(nm)) throw new IOException(I18n.t("inst.name_taken", nm));
            File root = new File(appsDir(c), Integer.toString(id));
            if (!root.isDirectory() && !root.mkdirs()) throw new IOException(I18n.t("err.mkdir_failed", root));
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", nm);
            o.put("created", System.currentTimeMillis());
            o.put("nit", newNitValue());
            l.put(o);
            m.put("next", id + 1);
            saveMeta(c, m);
            nit(c, id); // writes the same NIT into the instance folder
            return id;
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    static synchronized void rename(Context c, int id, String name) throws IOException {
        try {
            JSONObject m = meta(c);
            JSONArray l = m.getJSONArray("list");
            for (Info i : list(c)) if (i.id != id && i.name.equalsIgnoreCase(name)) throw new IOException(I18n.t("inst.name_taken", name));
            boolean found = false;
            for (int k = 0; k < l.length(); k++) {
                JSONObject o = l.getJSONObject(k);
                if (o.optInt("id") == id) {
                    o.put("name", name);
                    found = true;
                }
            }
            if (!found && id == 0) { // the implicit entry of instance 0
                JSONObject o = new JSONObject();
                o.put("id", 0);
                o.put("name", name);
                o.put("created", System.currentTimeMillis());
                l.put(o);
            }
            saveMeta(c, m);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    // ------------------------------------------------------------------ NIT (identity number)

    static final int NIT_LEN = 55;
    private static final String NIT_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    private static String newNitValue() {
        java.security.SecureRandom r = new java.security.SecureRandom();
        StringBuilder b = new StringBuilder(NIT_LEN);
        for (int i = 0; i < NIT_LEN; i++) b.append(NIT_CHARS.charAt(r.nextInt(NIT_CHARS.length())));
        return b.toString();
    }

    private static boolean validNit(String s) {
        if (s == null || s.length() != NIT_LEN) return false;
        for (int i = 0; i < s.length(); i++) if (NIT_CHARS.indexOf(s.charAt(i)) < 0) return false;
        return true;
    }

    private static File nitFile(Context c, int id) {
        return new File(rootOf(c, id), ".nit");
    }

    private static String fileNit(Context c, int id) {
        File f = nitFile(c, id);
        if (!f.isFile()) return null;
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[128];
            int n = in.read(b);
            String s = n <= 0 ? "" : new String(b, 0, n, StandardCharsets.UTF_8).trim();
            return validNit(s) ? s : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** The NIT written in the list of instances, or null. */
    static synchronized String metaNit(Context c, int id) {
        try {
            JSONArray l = meta(c).getJSONArray("list");
            for (int k = 0; k < l.length(); k++) {
                JSONObject o = l.getJSONObject(k);
                if (o.optInt("id") == id) {
                    String s = o.optString("nit", "");
                    return validNit(s) ? s : null;
                }
            }
        } catch (JSONException ignored) {
            // no NIT in the list
        }
        return null;
    }

    private static void setMetaNit(Context c, int id, String nit) throws IOException {
        try {
            JSONObject m = meta(c);
            JSONArray l = m.getJSONArray("list");
            boolean found = false;
            for (int k = 0; k < l.length(); k++) {
                JSONObject o = l.getJSONObject(k);
                if (o.optInt("id") == id) {
                    o.put("nit", nit);
                    found = true;
                }
            }
            if (!found && id == 0) { // the implicit entry of instance 0
                JSONObject o = new JSONObject();
                o.put("id", 0);
                o.put("name", "Main");
                o.put("created", System.currentTimeMillis());
                o.put("nit", nit);
                l.put(o);
            }
            saveMeta(c, m);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /**
     * The identity number of an instance: 55 letters and digits, made once and never changed. It lives in the
     * instance folder and in the list; if one of them is lost it is restored from the other.
     */
    static synchronized String nit(Context c, int id) {
        String f = fileNit(c, id);
        String m = metaNit(c, id);
        String v = f != null ? f : m;
        try {
            if (v == null) v = newNitValue();
            if (f == null) {
                File dir = rootOf(c, id);
                dir.mkdirs();
                writeText(nitFile(c, id), v + "\n");
            }
            if (m == null) setMetaNit(c, id, v);
        } catch (IOException e) {
            DLog.e("instance", "cannot save the NIT of " + id, e);
        }
        return v;
    }

    /** A new NIT for a copy (a clone is a different instance, so it must not share the NIT of its source). */
    static synchronized String resetNit(Context c, int id) throws IOException {
        String v = newNitValue();
        writeText(nitFile(c, id), v + "\n");
        setMetaNit(c, id, v);
        return v;
    }

    /** "ok", or what is wrong: the folder and the list disagree, or one of them has no NIT. */
    static synchronized String checkNit(Context c, int id) {
        File root = rootOf(c, id);
        if (!root.isDirectory()) return "folder missing";
        String f = fileNit(c, id);
        String m = metaNit(c, id);
        if (f == null && m == null) return "no NIT yet (it is made the first time it is shown)";
        if (f == null) return "missing in the folder (the list has it)";
        if (m == null) return "missing in the list (the folder has it)";
        return f.equals(m) ? "ok" : "MISMATCH between the folder and the list";
    }

    /** Takes the instance out of the list and moves its folder to Apps/.deleted (it can be brought back). */
    static synchronized void remove(Context c, int id) throws IOException {
        if (id == 0) throw new IOException(I18n.t("inst.no_delete_0"));
        try {
            JSONObject m = meta(c);
            JSONArray l = m.getJSONArray("list");
            JSONArray nl = new JSONArray();
            String name = "Instance " + id;
            for (int k = 0; k < l.length(); k++) {
                JSONObject o = l.getJSONObject(k);
                if (o.optInt("id") == id) name = o.optString("name", name);
                else nl.put(o);
            }
            File src = rootOf(c, id);
            File del = new File(appsDir(c), ".deleted");
            del.mkdirs();
            String dirName = id + "-" + System.currentTimeMillis();
            if (src.exists() && !src.renameTo(new File(del, dirName))) throw new IOException(I18n.t("inst.cannot_move", src));
            m.put("list", nl);
            JSONArray g = m.optJSONArray("gone");
            if (g == null) g = new JSONArray();
            JSONObject go = new JSONObject();
            go.put("id", id);
            go.put("name", name);
            go.put("when", System.currentTimeMillis());
            go.put("dir", dirName);
            g.put(go);
            m.put("gone", g);
            saveMeta(c, m);
            if (active(c) == id) setActive(c, 0);
            synchronized (Inst.class) {
                CACHE.remove(id);
            }
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** Deletes an instance for good without keeping it (used when a clone fails half way). */
    static synchronized void discard(Context c, int id) {
        try {
            JSONObject m = meta(c);
            JSONArray l = m.getJSONArray("list");
            JSONArray nl = new JSONArray();
            for (int k = 0; k < l.length(); k++) if (l.getJSONObject(k).optInt("id") != id) nl.put(l.getJSONObject(k));
            m.put("list", nl);
            saveMeta(c, m);
        } catch (JSONException | IOException e) {
            android.util.Log.e("DroidMux", "discard failed", e);
        }
        if (id != 0) WinFs.deleteTree(rootOf(c, id));
    }

    static synchronized List<Gone> gone(Context c) {
        List<Gone> out = new ArrayList<>();
        JSONArray g = meta(c).optJSONArray("gone");
        if (g != null) {
            for (int i = 0; i < g.length(); i++) {
                JSONObject o = g.optJSONObject(i);
                if (o == null) continue;
                Gone x = new Gone();
                x.id = o.optInt("id");
                x.name = o.optString("name");
                x.when = o.optLong("when");
                x.dir = o.optString("dir");
                out.add(x);
            }
        }
        return out;
    }

    /** Brings a deleted instance back under a new number if its old one is taken. Returns the number it has now. */
    static synchronized int restore(Context c, Gone x) throws IOException {
        try {
            JSONObject m = meta(c);
            JSONArray l = m.getJSONArray("list");
            if (l.length() >= MAX_INSTANCES) throw new IOException(I18n.t("inst.too_many", MAX_INSTANCES));
            int id = x.id;
            if (find(c, id) != null) id = Math.max(m.optInt("next", 1), 1);
            String nm = x.name;
            for (Info i : list(c)) if (i.name.equalsIgnoreCase(nm)) nm = nm + " (restored)";
            File from = new File(appsDir(c), ".deleted/" + x.dir);
            File to = new File(appsDir(c), Integer.toString(id));
            if (to.exists()) throw new IOException(I18n.t("inst.cannot_move", to));
            if (!from.renameTo(to)) throw new IOException(I18n.t("inst.cannot_move", from));
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", nm);
            o.put("created", System.currentTimeMillis());
            l.put(o);
            m.put("next", Math.max(m.optInt("next", 1), id + 1));
            JSONArray g = m.optJSONArray("gone");
            JSONArray ng = new JSONArray();
            if (g != null) for (int k = 0; k < g.length(); k++) if (!x.dir.equals(g.getJSONObject(k).optString("dir"))) ng.put(g.getJSONObject(k));
            m.put("gone", ng);
            saveMeta(c, m);
            return id;
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** Deletes everything in Apps/.deleted for good. */
    static synchronized void purge(Context c) throws IOException {
        WinFs.deleteTree(new File(appsDir(c), ".deleted"));
        try {
            JSONObject m = meta(c);
            m.put("gone", new JSONArray());
            saveMeta(c, m);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    // ------------------------------------------------------------------ settings: active instance, limit

    private static SharedPreferences sp(Context c) {
        return app(c).getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** The instance new sessions are opened in. */
    static int active(Context c) {
        int a = sp(c).getInt("active", 0);
        return find(c, a) == null ? 0 : a;
    }

    static void setActive(Context c, int id) {
        sp(c).edit().putInt("active", id).apply();
    }

    static int maxRunning(Context c) {
        return Math.max(1, Math.min(MAX_INSTANCES, sp(c).getInt("max_running", 3)));
    }

    static void setMaxRunning(Context c, int n) {
        sp(c).edit().putInt("max_running", Math.max(1, Math.min(MAX_INSTANCES, n))).apply();
    }

    // ------------------------------------------------------------------ processes of an instance

    /** proot processes of every instance (proot is the root of each process tree: killing it kills the rest). */
    static Map<Integer, List<Integer>> processes(Context c) {
        Map<Integer, List<Integer>> out = new HashMap<>();
        File[] all = new File("/proc").listFiles();
        if (all == null) return out;
        String prootName = AlpineManager.proot(c).getName();
        List<Info> infos = list(c);
        String appsPrefix = appsDir(c).getAbsolutePath() + "/";
        boolean mig = migrated(c);
        for (File f : all) {
            String nm = f.getName();
            if (!nm.matches("[0-9]+")) continue;
            String[] args = cmdline(new File(f, "cmdline"));
            if (args.length < 3 || !new File(args[0]).getName().equals(prootName)) continue;
            String root = null;
            for (int i = 1; i + 1 < args.length; i++) {
                if (args[i].equals("-r")) {
                    root = args[i + 1];
                    break;
                }
            }
            if (root == null) continue;
            for (Info in : infos) {
                String prefix = rootOf(c, in.id).getAbsolutePath() + "/";
                boolean hit = root.startsWith(prefix) && (in.id != 0 || mig || !root.startsWith(appsPrefix));
                if (hit) {
                    List<Integer> l = out.get(in.id);
                    if (l == null) {
                        l = new ArrayList<>();
                        out.put(in.id, l);
                    }
                    l.add(Integer.parseInt(nm));
                    break;
                }
            }
        }
        return out;
    }

    private static String[] cmdline(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[8192];
            int n = in.read(b);
            if (n <= 0) return new String[0];
            return new String(b, 0, n, StandardCharsets.UTF_8).split("\0");
        } catch (IOException e) {
            return new String[0];
        }
    }

    static List<Integer> pids(Context c, int n) {
        List<Integer> l = processes(c).get(n);
        return l == null ? new ArrayList<Integer>() : l;
    }

    static boolean running(Context c, int n) {
        return !pids(c, n).isEmpty();
    }

    /** A new session of instance n may start when n already runs, or when fewer than the limit run. */
    static boolean mayStart(Context c, int n) {
        Map<Integer, List<Integer>> p = processes(c);
        if (p.containsKey(n)) return true;
        return p.size() < maxRunning(c);
    }

    static void signal(List<Integer> pids, int sig) {
        for (int pid : pids) {
            try {
                Os.kill(pid, sig);
            } catch (ErrnoException ignored) {
                // already gone
            }
        }
    }

    /** SIGTERM, a short wait, then SIGKILL for what is left. Returns how many were still alive after SIGTERM. */
    static int stopProcesses(Context c, int n, boolean hard) {
        List<Integer> p = pids(c, n);
        if (p.isEmpty()) return 0;
        if (!hard) {
            signal(p, OsConstants.SIGTERM);
            for (int i = 0; i < 12 && running(c, n); i++) sleep(250);
        }
        List<Integer> left = pids(c, n);
        if (!left.isEmpty()) signal(left, OsConstants.SIGKILL);
        for (int i = 0; i < 8 && running(c, n); i++) sleep(250);
        return left.size();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            // the callers re-check
        }
    }

    // ------------------------------------------------------------------ last exit of a session

    private static final Map<Integer, long[]> LAST = new HashMap<>();

    static synchronized void noteExit(Context c, int status) {
        LAST.put(idOf(c), new long[]{status, System.currentTimeMillis()});
    }

    static synchronized boolean lastCrashed(int id) {
        long[] l = LAST.get(id);
        return l != null && l[0] > 128 && l[0] < 160;
    }

    /** "exit 0, 3 min ago", "crashed (signal 11), 1 min ago" or "" when nothing ended since the app started. */
    static synchronized String lastExit(int id) {
        long[] l = LAST.get(id);
        if (l == null) return "";
        long mins = Math.max(0, (System.currentTimeMillis() - l[1]) / 60000);
        int st = (int) l[0];
        String what = st > 128 && st < 160 ? I18n.t("inst.crashed", st - 128) : I18n.t("inst.exit", st);
        return what + ", " + I18n.t("inst.min_ago", mins);
    }

    // ------------------------------------------------------------------ size

    static long size(File f) {
        try {
            int mode = Os.lstat(f.getPath()).st_mode;
            if (OsConstants.S_ISLNK(mode)) return 0;
            if (!OsConstants.S_ISDIR(mode)) return f.length();
        } catch (ErrnoException e) {
            return 0;
        }
        long t = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) t += size(k);
        return t;
    }

    static String human(long b) {
        if (b < 1024 * 1024) return String.format(Locale.US, "%d KB", b / 1024);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%d MB", b / (1024 * 1024));
        return String.format(Locale.US, "%.1f GB", b / (1024.0 * 1024 * 1024));
    }
}
