package com.droidmux.app;

import android.content.Context;
import android.os.Build;
import android.system.Os;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Alpine Linux (minirootfs) running under proot. proot, its loader and libtalloc are bundled by CI as
 * lib*.so files in jniLibs so Android extracts them to nativeLibraryDir, where they may be executed.
 */
final class AlpineManager {
    /** Where install progress is printed. */
    interface Out {
        void line(String s);

        /** Overwrites the current line (progress). */
        void progress(String s);

        boolean cancelled();
    }

    static final String BASE = "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/";
    static final String[] GUEST_PATH = {"/usr/local/sbin", "/usr/local/bin", "/usr/sbin", "/usr/bin", "/sbin", "/bin"};

    private AlpineManager() {
    }

    // ------------------------------------------------------------------ paths and state

    static File base(Context c) {
        return new File(c.getFilesDir(), "alpine");
    }

    static File rootfs(Context c) {
        return new File(base(c), "rootfs");
    }

    static File marker(Context c) {
        return new File(rootfs(c), ".droidmux-installed");
    }

    static boolean installed(Context c) {
        return marker(c).isFile();
    }

    static File libDir(Context c) {
        return new File(c.getApplicationInfo().nativeLibraryDir);
    }

    static File proot(Context c) {
        return new File(libDir(c), "libproot.so");
    }

    static File loader(Context c) {
        return new File(libDir(c), "libproot-loader.so");
    }

    static boolean cpuSupported() {
        for (String a : Build.SUPPORTED_ABIS) if (a.equals("arm64-v8a")) return true;
        return false;
    }

    static String cpuName() {
        return Arrays.toString(Build.SUPPORTED_ABIS);
    }

    static boolean prootAvailable(Context c) {
        return cpuSupported() && proot(c).isFile() && loader(c).isFile();
    }

    // ------------------------------------------------------------------ guest paths

    /** Host path of the phone storage as seen in Alpine: /sdcard. Home (D:\) is /root. */
    static String guestPath(Context c, File host) {
        String p = host.getAbsolutePath();
        String sd = WinFs.cRoot().getAbsolutePath();
        String home = WinFs.home(c).getAbsolutePath();
        if (p.equals(sd)) return "/sdcard";
        if (p.startsWith(sd + "/")) return "/sdcard" + p.substring(sd.length());
        if (p.equals(home)) return "/root";
        if (p.startsWith(home + "/")) return "/root" + p.substring(home.length());
        return "/root";
    }

    // ------------------------------------------------------------------ command building

    static Map<String, String> hostEnv(Context c, boolean noSeccomp) {
        Map<String, String> env = new HashMap<>();
        File tmp = new File(c.getCacheDir(), "proot-tmp");
        tmp.mkdirs();
        env.put("PROOT_LOADER", loader(c).getAbsolutePath());
        env.put("PROOT_TMP_DIR", tmp.getAbsolutePath());
        env.put("LD_LIBRARY_PATH", libDir(c).getAbsolutePath());
        env.put("TMPDIR", tmp.getAbsolutePath());
        env.put("PATH", "/system/bin:/system/xbin");
        env.put("ANDROID_ROOT", "/system");
        env.put("ANDROID_DATA", "/data");
        if (noSeccomp) env.put("PROOT_NO_SECCOMP", "1");
        return env;
    }

    static String[] envArray(Map<String, String> env) {
        String[] r = new String[env.size()];
        int i = 0;
        for (Map.Entry<String, String> e : env.entrySet()) r[i++] = e.getKey() + "=" + e.getValue();
        return r;
    }

    /**
     * Full argv (argv[0] = proot) that runs the complete guest command {@code guestArgs} (e.g. /bin/sh -c "...")
     * inside Alpine with a clean guest environment. An empty list starts an interactive login shell.
     */
    static List<String> command(Context c, String guestCwd, List<String> guestArgs) {
        List<String> a = new ArrayList<>();
        a.add(proot(c).getAbsolutePath());
        a.add("--kill-on-exit");
        a.add("--link2symlink");
        a.add("-0");
        a.add("-r");
        a.add(rootfs(c).getAbsolutePath());
        a.add("-b");
        a.add("/dev");
        a.add("-b");
        a.add("/proc");
        a.add("-b");
        a.add("/sys");
        a.add("-b");
        a.add(WinFs.cRoot().getAbsolutePath() + ":/sdcard");
        a.add("-b");
        a.add(WinFs.home(c).getAbsolutePath() + ":/root");
        a.add("-w");
        a.add(guestCwd);
        a.add("/usr/bin/env");
        a.add("-i");
        a.add("HOME=/root");
        a.add("USER=root");
        a.add("LOGNAME=root");
        a.add("SHELL=/bin/sh");
        a.add("TERM=xterm-256color");
        a.add("COLORTERM=truecolor");
        a.add("LANG=C.UTF-8");
        a.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        a.add("ENV=/etc/profile.d/droidmux.sh");
        a.add("PIP_BREAK_SYSTEM_PACKAGES=1");
        if (guestArgs.isEmpty()) {
            a.add("/bin/sh");
            a.add("-l");
        } else {
            a.addAll(guestArgs);
        }
        return a;
    }

    // ------------------------------------------------------------------ queries

    private static boolean lexists(File f) {
        try {
            Os.lstat(f.getAbsolutePath());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** True when {@code name} is an executable name found in the guest PATH. Uses lstat: guest symlinks are absolute. */
    static boolean hasCommand(Context c, String name) {
        if (!installed(c) || !name.matches("[A-Za-z0-9._+-]+")) return false;
        File root = rootfs(c);
        for (String d : GUEST_PATH) {
            if (lexists(new File(root, d + "/" + name))) return true;
        }
        return false;
    }

    static boolean pkgInstalled(Context c, String pkg) {
        File db = new File(rootfs(c), "lib/apk/db/installed");
        if (!db.isFile()) return false;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(db), StandardCharsets.UTF_8))) {
            String l;
            String want = "P:" + pkg;
            while ((l = r.readLine()) != null) if (l.equals(want)) return true;
        } catch (IOException ignored) {
            // treat as not installed
        }
        return false;
    }

    static String version(Context c) {
        File f = new File(rootfs(c), "etc/alpine-release");
        try {
            return I18n.readText(f).trim();
        } catch (IOException e) {
            return "?";
        }
    }

    // ------------------------------------------------------------------ running things

    static final class Result {
        int code = -1;
        String output = "";
        boolean timedOut;
    }

    /** Runs a command in Alpine without a terminal and returns its output. Times out after {@code seconds}. */
    static Result runCapture(Context c, List<String> guestArgs, int seconds, boolean noSeccomp) {
        final Result res = new Result();
        try {
            ProcessBuilder pb = new ProcessBuilder(command(c, "/root", guestArgs));
            pb.directory(c.getFilesDir());
            pb.redirectErrorStream(true);
            pb.environment().clear();
            pb.environment().putAll(hostEnv(c, noSeccomp));
            final Process p = pb.start();
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (InputStream in = p.getInputStream()) {
                        byte[] b = new byte[4096];
                        int n;
                        while ((n = in.read(b)) > 0) {
                            synchronized (buf) {
                                if (buf.size() < 64 * 1024) buf.write(b, 0, n);
                            }
                        }
                    } catch (IOException ignored) {
                        // process ended
                    }
                }
            }, "alpine-capture");
            reader.start();
            long end = System.currentTimeMillis() + seconds * 1000L;
            boolean done = false;
            while (System.currentTimeMillis() < end) {
                try {
                    res.code = p.exitValue();
                    done = true;
                    break;
                } catch (IllegalThreadStateException running) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
            if (!done) {
                res.timedOut = true;
                p.destroy();
            }
            try {
                reader.join(1000);
            } catch (InterruptedException ignored) {
                // continue
            }
            synchronized (buf) {
                res.output = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (IOException | RuntimeException e) {
            res.output = "start failed: " + e;
            DLog.e("alpine", "runCapture failed", e);
        }
        return res;
    }

    // ------------------------------------------------------------------ install

    private static final class Release {
        String file;
        String sha256;
        long size;
        String version;
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(20000);
        h.setReadTimeout(30000);
        h.setRequestProperty("User-Agent", "DroidMux/" + BuildConfig.VERSION_NAME);
        h.setInstanceFollowRedirects(true);
        int code = h.getResponseCode();
        if (code != 200) throw new IOException("HTTP " + code + " for " + url);
        return h;
    }

    private static Release fetchRelease() throws IOException {
        HttpURLConnection h = open(BASE + "latest-releases.yaml");
        String text;
        try (InputStream in = h.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
            text = new String(o.toByteArray(), StandardCharsets.UTF_8);
        }
        Map<String, String> cur = new HashMap<>();
        List<Map<String, String>> blocks = new ArrayList<>();
        for (String l : text.split("\n")) {
            String t = l.trim();
            if (t.equals("-")) {
                if (!cur.isEmpty()) blocks.add(cur);
                cur = new HashMap<>();
                continue;
            }
            int i = t.indexOf(':');
            if (i > 0) cur.put(t.substring(0, i).trim(), t.substring(i + 1).trim());
        }
        if (!cur.isEmpty()) blocks.add(cur);
        for (Map<String, String> b : blocks) {
            if (!"alpine-minirootfs".equals(b.get("flavor"))) continue;
            Release r = new Release();
            r.file = b.containsKey("file") ? b.get("file") : b.get("iso");
            r.sha256 = b.get("sha256");
            r.version = b.get("version");
            try {
                r.size = Long.parseLong(b.get("size"));
            } catch (RuntimeException e) {
                r.size = 0;
            }
            if (r.file != null && r.sha256 != null && r.file.matches("[A-Za-z0-9._-]+")) return r;
        }
        throw new IOException("no alpine-minirootfs entry in the release index");
    }

    static String human(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.0f KB", n / 1024.0);
        return String.format(Locale.US, "%.1f MB", n / 1048576.0);
    }

    /** Downloads, verifies and unpacks Alpine, then tests it. Blocking; call from a worker thread. */
    static boolean install(Context c, Out out) {
        try {
            if (!prootAvailable(c)) {
                out.line(I18n.t("setup.no_proot", cpuName()));
                return false;
            }
            DLog.i("alpine", "install start; proot=" + proot(c) + " loader=" + loader(c));
            out.line(I18n.t("alp.fetch_index"));
            Release rel;
            try {
                rel = fetchRelease();
            } catch (IOException e) {
                DLog.e("alpine", "index failed", e);
                out.line(I18n.t("alp.no_network", e.getMessage()));
                return false;
            }
            DLog.i("alpine", "release " + rel.version + " " + rel.file + " " + rel.size);

            File dl = new File(base(c), "download.tar.gz");
            base(c).mkdirs();
            out.line(I18n.t("alp.download", rel.file, rel.size > 0 ? human(rel.size) : "?"));
            String sum;
            try {
                sum = download(BASE + rel.file, dl, rel.size, out);
            } catch (IOException e) {
                DLog.e("alpine", "download failed", e);
                out.line(I18n.t("alp.no_network", e.getMessage()));
                dl.delete();
                return false;
            }
            if (out.cancelled()) {
                dl.delete();
                out.line(I18n.t("common.cancelled"));
                return false;
            }
            out.line(I18n.t("alp.verify"));
            if (!sum.equalsIgnoreCase(rel.sha256)) {
                DLog.i("alpine", "checksum mismatch got " + sum + " want " + rel.sha256);
                out.line(I18n.t("alp.fail_checksum"));
                dl.delete();
                return false;
            }

            out.line(I18n.t("alp.extract"));
            File root = rootfs(c);
            if (root.exists()) WinFs.deleteTree(root);
            root.mkdirs();
            int n;
            try (InputStream in = new FileInputStream(dl)) {
                n = Tar.extractGz(in, root);
            }
            DLog.i("alpine", "extracted " + n + " entries");
            dl.delete();

            out.line(I18n.t("alp.configure"));
            configure(c);

            out.line(I18n.t("alp.test"));
            if (!selfTest(c, out)) {
                out.line(I18n.t("alp.fail_test"));
                return false;
            }
            try (OutputStream o = new FileOutputStream(marker(c))) {
                o.write(("alpine " + rel.version + "\n").getBytes(StandardCharsets.UTF_8));
            }
            out.line(I18n.t("alp.ok", version(c)));
            return true;
        } catch (IOException | RuntimeException e) {
            DLog.e("alpine", "install failed", e);
            out.line(I18n.t("setup.failed", e.getMessage() == null ? e.toString() : e.getMessage()));
            return false;
        }
    }

    private static String download(String url, File dest, long expected, Out out) throws IOException {
        HttpURLConnection h = open(url);
        long total = expected > 0 ? expected : h.getContentLength();
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException("SHA-256 not available");
        }
        long got = 0, lastShown = 0;
        try (InputStream in = h.getInputStream(); OutputStream o = new FileOutputStream(dest)) {
            byte[] b = new byte[32768];
            int n;
            while ((n = in.read(b)) > 0) {
                if (out.cancelled()) return "";
                o.write(b, 0, n);
                md.update(b, 0, n);
                got += n;
                if (got - lastShown >= 262144) {
                    lastShown = got;
                    out.progress(human(got) + (total > 0 ? " / " + human(total) + "  " + (got * 100 / total) + "%" : ""));
                }
            }
        }
        out.progress(human(got));
        out.line("");
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static void write(File f, String text) throws IOException {
        f.getParentFile().mkdirs();
        try (OutputStream o = new FileOutputStream(f)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void configure(Context c) throws IOException {
        File r = rootfs(c);
        write(new File(r, "etc/resolv.conf"), "nameserver 1.1.1.1\nnameserver 8.8.8.8\n");
        write(new File(r, "etc/hosts"), "127.0.0.1 localhost\n::1 localhost\n");
        write(new File(r, "etc/profile.d/droidmux.sh"),
                "export PS1='\\[\\e[32m\\]\\u@droidmux\\[\\e[0m\\]:\\[\\e[34m\\]\\w\\[\\e[0m\\]# '\n"
                        + "export LANG=C.UTF-8\n"
                        + "alias ll='ls -la'\n");
        new File(r, "tmp").mkdirs();
        new File(r, "tmp").setReadable(true, false);
        new File(r, "tmp").setWritable(true, false);
        new File(r, "tmp").setExecutable(true, false);
        try {
            Os.chmod(new File(r, "tmp").getAbsolutePath(), 01777);
        } catch (Exception e) {
            DLog.e("alpine", "chmod tmp failed", e);
        }
        new File(r, "root").mkdirs();
    }

    private static boolean selfTest(Context c, Out out) {
        boolean noSeccomp = false;
        for (int attempt = 0; attempt < 2; attempt++) {
            Result r = runCapture(c, Arrays.asList("/bin/sh", "-c", "echo droidmux-proot-ok"), 40, noSeccomp);
            DLog.i("alpine", "self-test attempt " + attempt + " noSeccomp=" + noSeccomp + " code=" + r.code
                    + " timedOut=" + r.timedOut + " output=" + r.output.trim());
            if (r.output.contains("droidmux-proot-ok")) {
                new Prefs(c).setProotNoSeccomp(noSeccomp);
                return true;
            }
            if (attempt == 0) {
                out.line(I18n.t("alp.test_retry"));
                noSeccomp = true;
            }
        }
        return false;
    }
}
