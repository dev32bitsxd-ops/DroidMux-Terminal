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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    static final String UBUNTU_ROOT = "https://cdimage.ubuntu.com/ubuntu-base/releases/";
    static final String LXC_ROOT = "https://images.linuxcontainers.org/images/";
    static final String[] GUEST_PATH = {"/usr/local/sbin", "/usr/local/bin", "/usr/sbin", "/usr/bin", "/sbin", "/bin"};

    private AlpineManager() {
    }

    // ------------------------------------------------------------------ paths and state

    static File base(Context c, Distro d) {
        return new File(c.getFilesDir(), d.id);
    }

    static File rootfs(Context c, Distro d) {
        return new File(base(c, d), "rootfs");
    }

    static File marker(Context c, Distro d) {
        return new File(rootfs(c, d), ".droidmux-installed");
    }

    static boolean installed(Context c, Distro d) {
        return marker(c, d).isFile();
    }

    /** The distro used for plain commands: the one chosen in Settings if installed, else the other one, else null. */
    static Distro mainDistro(Context c) {
        Distro m = Distro.of(new Prefs(c).mainDistro());
        if (installed(c, m)) return m;
        for (Distro o : Distro.values()) if (installed(c, o)) return o;
        return null;
    }

    /** The installed distro that has {@code name} (main distro first), or null. */
    static Distro forCommand(Context c, String name) {
        Distro m = mainDistro(c);
        if (m == null) return null;
        if (hasCommand(c, m, name)) return m;
        for (Distro o : Distro.values()) if (o != m && installed(c, o) && hasCommand(c, o, name)) return o;
        return null;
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

    /** Host path as seen inside a distro: the phone storage is /sdcard, anything else maps to the account's home. */
    static String guestPath(Context c, Distro d, File host) {
        String p = host.getAbsolutePath();
        String sd = WinFs.cRoot().getAbsolutePath();
        if (p.equals(sd)) return "/sdcard";
        if (p.startsWith(sd + "/")) return "/sdcard" + p.substring(sd.length());
        return Accounts.resolve(c, d).home;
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

    /** Full argv for the default account of the distro (see the other overload). */
    static List<String> command(Context c, Distro d, String guestCwd, List<String> guestArgs) {
        return command(c, d, Accounts.resolve(c, d), guestCwd, guestArgs);
    }

    /**
     * Full argv (argv[0] = proot) that runs the complete guest command {@code guestArgs} (e.g. /bin/sh -c "...")
     * inside the distro as {@code acct} with a clean guest environment. An empty list starts an interactive login
     * shell. A null {@code guestCwd} means the account's home.
     */
    static List<String> command(Context c, Distro d, Accounts.Account acct, String guestCwd, List<String> guestArgs) {
        return command(c, d, acct, guestCwd, guestArgs, null, true);
    }

    /**
     * Same as above, for sandboxed programs (plugins). {@code extraBinds} are "host:guest" pairs added last, so they
     * win over everything before them. When {@code fullSdcard} is false only C:\DroidMux is visible, as /sdcard/DroidMux.
     */
    static List<String> command(Context c, Distro d, Accounts.Account acct, String guestCwd, List<String> guestArgs,
                                List<String> extraBinds, boolean fullSdcard) {
        List<String> a = new ArrayList<>();
        a.add(proot(c).getAbsolutePath());
        a.add("--kill-on-exit");
        a.add("--link2symlink");
        if (acct.uid == 0) {
            a.add("-0");
        } else {
            a.add("-i");
            a.add(acct.uid + ":" + acct.gid);
        }
        a.add("-r");
        a.add(rootfs(c, d).getAbsolutePath());
        a.add("-b");
        a.add("/dev");
        a.add("-b");
        a.add("/proc");
        a.add("-b");
        a.add("/sys");
        a.add("-b");
        if (fullSdcard) {
            a.add(WinFs.cRoot().getAbsolutePath() + ":/sdcard");
        } else {
            new File(rootfs(c, d), "sdcard/DroidMux").mkdirs();
            a.add(WinFs.userDir(c).getAbsolutePath() + ":/sdcard/DroidMux");
        }
        File shm = new File(c.getFilesDir(), "shm"); // Android has no /dev/shm; Firefox and others want one
        shm.mkdirs();
        shm.setReadable(true, false);
        shm.setWritable(true, false);
        shm.setExecutable(true, false);
        a.add("-b");
        a.add(shm.getAbsolutePath() + ":/dev/shm");
        a.addAll(ProcFix.binds(c)); // after "-b /proc" so the fake files win
        if (extraBinds != null) {
            for (String b : extraBinds) {
                a.add("-b");
                a.add(b);
            }
        }
        a.add("-w");
        a.add(guestCwd == null ? acct.home : guestCwd);
        a.add("/usr/bin/env");
        a.add("-i");
        a.add("HOME=" + acct.home);
        a.add("USER=" + acct.name);
        a.add("LOGNAME=" + acct.name);
        a.add("SHELL=" + d.shell);
        a.add("TERM=xterm-256color");
        a.add("COLORTERM=truecolor");
        a.add("LANG=C.UTF-8");
        a.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        a.add("ENV=/etc/profile.d/droidmux.sh");
        a.add("PIP_BREAK_SYSTEM_PACKAGES=1");
        a.add("DEBIAN_FRONTEND=noninteractive");
        a.add("HOSTNAME=" + hostName());
        a.add("MOZ_DISABLE_CONTENT_SANDBOX=1");
        a.add("MOZ_DISABLE_GMP_SANDBOX=1");
        a.add("MOZ_DISABLE_RDD_SANDBOX=1");
        a.add("MOZ_DISABLE_SOCKET_PROCESS_SANDBOX=1");
        a.add("MOZ_DISABLE_UTILITY_SANDBOX=1");
        if (guestArgs.isEmpty()) {
            a.add(d.shell);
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
    static boolean hasCommand(Context c, Distro d, String name) {
        if (!installed(c, d) || !name.matches("[A-Za-z0-9._+-]+")) return false;
        File root = rootfs(c, d);
        for (String dir : GUEST_PATH) {
            if (lexists(new File(root, dir + "/" + name))) return true;
        }
        return false;
    }

    static boolean pkgInstalled(Context c, Distro d, String pkg) {
        if (d.pm == Distro.Pm.PACMAN) {
            String[] names = new File(rootfs(c, d), "var/lib/pacman/local").list();
            if (names == null) return false;
            for (String n : names) {
                if (n.startsWith(pkg + "-") && n.length() > pkg.length() + 1
                        && Character.isDigit(n.charAt(pkg.length() + 1))) return true;
            }
            return false;
        }
        boolean alpine = d == Distro.ALPINE;
        File db = new File(rootfs(c, d), alpine ? "lib/apk/db/installed" : "var/lib/dpkg/status");
        if (!db.isFile()) return false;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(db), StandardCharsets.UTF_8))) {
            String l;
            if (alpine) {
                String want = "P:" + pkg;
                while ((l = r.readLine()) != null) if (l.equals(want)) return true;
            } else {
                String want = "Package: " + pkg;
                boolean cur = false;
                while ((l = r.readLine()) != null) {
                    if (l.startsWith("Package: ")) cur = l.equals(want);
                    else if (cur && l.startsWith("Status: ")) return l.endsWith(" installed") && l.contains("install ok");
                }
            }
        } catch (IOException ignored) {
            // treat as not installed
        }
        return false;
    }

    static String version(Context c, Distro d) {
        try {
            if (d == Distro.ALPINE) return I18n.readText(new File(rootfs(c, d), "etc/alpine-release")).trim();
            Matcher m = Pattern.compile("PRETTY_NAME=\"?([^\"\n]+)").matcher(
                    I18n.readText(new File(rootfs(c, d), "etc/os-release")));
            return m.find() ? m.group(1).trim() : "?";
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
    static Result runCapture(Context c, Distro d, List<String> guestArgs, int seconds, boolean noSeccomp) {
        return runCapture(c, d, guestArgs, seconds, noSeccomp, null, true);
    }

    /** Same, inside a sandbox (extra binds, optionally only C:\\DroidMux visible). */
    static Result runCapture(Context c, Distro d, List<String> guestArgs, int seconds, boolean noSeccomp,
                             List<String> extraBinds, boolean fullSdcard) {
        final Result res = new Result();
        try {
            ProcessBuilder pb = new ProcessBuilder(command(c, d, Accounts.resolve(c, d), "/root", guestArgs,
                    extraBinds, fullSdcard));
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
        String url;
        String file;
        String sha256;
        long size;
        String version;
        boolean xz;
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

    private static String httpText(String url) throws IOException {
        HttpURLConnection h = open(url);
        try (InputStream in = h.getInputStream()) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) {
                o.write(b, 0, n);
                if (o.size() > 4 * 1024 * 1024) throw new IOException("response too large");
            }
            return new String(o.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Latest Ubuntu LTS (YY.04 with an even year) that has an arm64 base image. */
    private static Release fetchUbuntu() throws IOException {
        String idx = httpText(UBUNTU_ROOT);
        List<Integer> years = new ArrayList<>();
        Matcher m = Pattern.compile("href=\"(\\d{2})\\.04/\"").matcher(idx);
        while (m.find()) {
            int y = Integer.parseInt(m.group(1));
            if (y % 2 == 0 && !years.contains(y)) years.add(y);
        }
        java.util.Collections.sort(years, java.util.Collections.<Integer>reverseOrder());
        for (int i = 0; i < years.size() && i < 3; i++) {
            String ver = years.get(i) + ".04";
            String dir = UBUNTU_ROOT + ver + "/release/";
            try {
                String sums = httpText(dir + "SHA256SUMS");
                Matcher sm = Pattern.compile("(?m)^([0-9a-f]{64}) \\*?(ubuntu-base-([0-9.]+)-base-arm64\\.tar\\.gz)\\s*$")
                        .matcher(sums);
                if (sm.find()) {
                    Release r = new Release();
                    r.sha256 = sm.group(1);
                    r.file = sm.group(2);
                    r.version = sm.group(3);
                    r.url = dir + r.file;
                    return r;
                }
            } catch (IOException e) {
                DLog.i("alpine", "ubuntu " + ver + " not usable: " + e.getMessage());
            }
        }
        throw new IOException("no Ubuntu LTS base image found");
    }

    /** Debian, Kali and Arch rootfs (.tar.xz) from images.linuxcontainers.org, newest complete build first. */
    private static Release fetchLxc(String distro, String[] releases) throws IOException {
        IOException last = null;
        for (String rel : releases) {
            String base = LXC_ROOT + distro + "/" + rel + "/arm64/default/";
            try {
                String idx = httpText(base);
                Matcher m = Pattern.compile("href=\"(\\d{8}_\\d{2}(?::|%3A)\\d{2})/\"").matcher(idx);
                List<String> builds = new ArrayList<>();
                while (m.find()) if (!builds.contains(m.group(1))) builds.add(m.group(1));
                if (builds.isEmpty()) throw new IOException("no builds listed in " + base);
                java.util.Collections.sort(builds, java.util.Collections.<String>reverseOrder());
                for (int i = 0; i < builds.size() && i < 3; i++) {
                    String dir = base + builds.get(i) + "/";
                    try {
                        String sums = httpText(dir + "SHA256SUMS");
                        Matcher sm = Pattern.compile("(?m)^([0-9a-f]{64})\\s+\\*?rootfs\\.tar\\.xz\\s*$").matcher(sums);
                        if (!sm.find()) continue;
                        Release r = new Release();
                        r.sha256 = sm.group(1);
                        r.file = "rootfs.tar.xz";
                        r.url = dir + r.file;
                        r.version = rel + " " + builds.get(i).substring(0, 8);
                        r.xz = true;
                        return r;
                    } catch (IOException e) {
                        DLog.i("distro", distro + " build " + builds.get(i) + " not usable: " + e.getMessage());
                    }
                }
                throw new IOException("no usable build in " + base);
            } catch (IOException e) {
                last = e;
                DLog.i("distro", distro + "/" + rel + ": " + e.getMessage());
            }
        }
        throw last != null ? last : new IOException("no release found for " + distro);
    }

    private static long headLength(String url) {
        try {
            HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
            h.setRequestMethod("HEAD");
            h.setConnectTimeout(15000);
            h.setReadTimeout(15000);
            h.setRequestProperty("User-Agent", "DroidMux/" + BuildConfig.VERSION_NAME);
            h.setInstanceFollowRedirects(true);
            if (h.getResponseCode() == 200) return h.getContentLengthLong();
        } catch (Exception e) {
            DLog.i("distro", "HEAD failed: " + e.getMessage());
        }
        return 0;
    }

    private static Release fetchRelease() throws IOException {
        String text = httpText(BASE + "latest-releases.yaml");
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
            r.url = BASE + r.file;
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
    static boolean install(Context c, Distro d, Out out) {
        try {
            if (!prootAvailable(c)) {
                out.line(I18n.t("setup.no_proot", cpuName()));
                return false;
            }
            DLog.i("alpine", "install " + d.id + " start; proot=" + proot(c) + " loader=" + loader(c));
            out.line(I18n.t("alp.fetch_index", d.label));
            Release rel;
            try {
                switch (d) {
                    case ALPINE:
                        rel = fetchRelease();
                        break;
                    case UBUNTU:
                        rel = fetchUbuntu();
                        break;
                    case DEBIAN:
                        rel = fetchLxc("debian", new String[]{"trixie", "bookworm"});
                        break;
                    case KALI:
                        rel = fetchLxc("kali", new String[]{"current"});
                        break;
                    default:
                        rel = fetchLxc("archlinux", new String[]{"current"});
                }
            } catch (IOException e) {
                DLog.e("alpine", "index failed", e);
                out.line(I18n.t("alp.no_network", e.getMessage()));
                return false;
            }
            DLog.i("alpine", "release " + rel.version + " " + rel.file + " " + rel.size);

            if (rel.size <= 0) rel.size = headLength(rel.url);
            long estimate = rel.size > 0 ? rel.size : d.approxMb * 1048576L;
            long need = estimate + estimate * (rel.xz ? 8 : 4) + 50L * 1048576L;
            long free = c.getFilesDir().getUsableSpace();
            DLog.i("distro", d.id + " needs about " + human(need) + ", free " + human(free));
            if (free < need) {
                out.line(I18n.t("alp.no_space", human(need), human(free)));
                return false;
            }
            File dl = new File(base(c, d), rel.xz ? "download.tar.xz" : "download.tar.gz");
            base(c, d).mkdirs();
            out.line(I18n.t("alp.download", rel.file, rel.size > 0 ? human(rel.size) : "?"));
            String sum;
            try {
                sum = download(rel.url, dl, rel.size, out);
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
            out.line(I18n.t("alp.extract_hint"));
            File root = rootfs(c, d);
            if (root.exists()) {
                try { // a reinstall must not lose the user's files: homes go to the Trash first
                    int saved = Accounts.backupHomes(c, d);
                    if (saved > 0) out.line(I18n.t("alp.home_backup", saved));
                } catch (IOException e) {
                    DLog.e("distro", "home backup failed", e);
                    out.line(I18n.t("alp.backup_failed", e.getMessage()));
                    dl.delete();
                    return false;
                }
                WinFs.deleteTree(root);
            }
            Accounts.forget(c, d);
            root.mkdirs();
            int n;
            final long total = Math.max(1, dl.length());
            final Out po = out;
            try (InputStream in = new FileInputStream(dl)) {
                Tar.Progress prog = new Tar.Progress() {
                    @Override
                    public void update(long bytes, int entries) {
                        po.progress(I18n.t("alp.extracting", Math.min(99, bytes * 100 / total), entries));
                    }
                };
                n = rel.xz ? Tar.extractXz(in, root, prog) : Tar.extractGz(in, root, prog);
            }
            out.progress(I18n.t("alp.extracting", 100L, n));
            out.line("");
            DLog.i("alpine", "extracted " + n + " entries");
            dl.delete();

            out.line(I18n.t("alp.configure"));
            configure(c, d);

            out.line(I18n.t("alp.test"));
            if (!selfTest(c, d, out)) {
                out.line(I18n.t("alp.fail_test"));
                return false;
            }
            postInstall(c, d, out);
            try (OutputStream o = new FileOutputStream(marker(c, d))) {
                o.write((d.id + " " + rel.version + "\n").getBytes(StandardCharsets.UTF_8));
            }
            Accounts.ensure(c, d);
            out.line(I18n.t("alp.ok", d.label, version(c, d)));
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

    private static void configure(Context c, Distro d) throws IOException {
        File r = rootfs(c, d);
        new File(r, "etc/resolv.conf").delete(); // may be a dangling symlink
        write(new File(r, "etc/resolv.conf"), "nameserver 1.1.1.1\nnameserver 8.8.8.8\n");
        write(new File(r, "etc/hosts"), "127.0.0.1 localhost\n::1 localhost\n");
        refreshProfile(c, d);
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
        new File(r, "home").mkdirs();
        if (d.pm == Distro.Pm.APT) {
            // apt drops privileges to _apt, which proot cannot do; and no services may start in a chroot.
            write(new File(r, "etc/apt/apt.conf.d/99droidmux"),
                    "APT::Sandbox::User \"root\";\nAPT::Sandbox::Seccomp \"false\";\n");
            File policy = new File(r, "usr/sbin/policy-rc.d");
            write(policy, "#!/bin/sh\nexit 101\n");
            policy.setExecutable(true, false);
        } else if (d.pm == Distro.Pm.PACMAN) {
            configurePacman(r);
        }
    }

    /** DroidME-<Android version>, e.g. DroidME-13. Spaces are not allowed in host names. */
    static String hostName() {
        String v = Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE.replaceAll("[^A-Za-z0-9.]", "");
        return "DroidME-" + (v.isEmpty() ? String.valueOf(Build.VERSION.SDK_INT) : v);
    }

    /**
     * Rewrites the files that depend on settings or on the Android version: prompt, host name and the aliases that
     * open full-screen programs in a Window. Cheap; called every time a session starts.
     */
    static void refreshProfile(Context c, Distro d) {
        try {
            File r = rootfs(c, d);
            String h = hostName();
            Prefs p = new Prefs(c);
            StringBuilder sh = new StringBuilder();
            sh.append("export PS1='\\[\\e[32m\\]\\u@").append(h)
                    .append("\\[\\e[0m\\]:\\[\\e[34m\\]\\w\\[\\e[0m\\]\\$ '\n");
            sh.append("export LANG=C.UTF-8\nexport HOSTNAME=").append(h).append('\n');
            sh.append("alias ll='ls -la'\n");
            sh.append("run() { command \"$@\"; }\n");
            if (p.windowAuto()) {
                for (String name : p.windowAutoList().split(",")) {
                    if (name.matches("[A-Za-z0-9._+-]+")) sh.append("alias ").append(name).append("='start ")
                            .append(name).append("'\n");
                }
            }
            write(new File(r, "etc/profile.d/droidmux.sh"), sh.toString());
            CliBridge.install(c, d);
            write(new File(r, "etc/hostname"), h + "\n");
            write(new File(r, "etc/hosts"), "127.0.0.1 localhost " + h + "\n::1 localhost " + h + "\n");
        } catch (IOException | RuntimeException e) {
            DLog.e("profile", "refreshProfile failed", e);
        }
    }

    /** pacman under proot: no free-space check (statfs on bind mounts lies), no download sandbox (needs setuid). */
    private static void configurePacman(File r) throws IOException {
        File conf = new File(r, "etc/pacman.conf");
        if (!conf.isFile()) return;
        String text = I18n.readText(conf);
        StringBuilder b = new StringBuilder();
        boolean sandboxOk = pacmanAtLeast(r, 7, 1);
        for (String l : text.split("\n", -1)) {
            if (l.trim().equals("CheckSpace")) b.append("#CheckSpace\n");
            else if (l.trim().startsWith("DownloadUser")) b.append('#').append(l).append('\n');
            else b.append(l).append('\n');
            if (sandboxOk && l.trim().equals("[options]")) b.append("DisableSandbox\n");
        }
        write(conf, b.toString());
    }

    private static boolean pacmanAtLeast(File r, int major, int minor) {
        String[] names = new File(r, "var/lib/pacman/local").list();
        if (names == null) return false;
        for (String n : names) {
            Matcher m = Pattern.compile("^pacman-(\\d+)\\.(\\d+)").matcher(n);
            if (m.find()) {
                int a = Integer.parseInt(m.group(1)), bb = Integer.parseInt(m.group(2));
                return a > major || (a == major && bb >= minor);
            }
        }
        return false;
    }

    /** Extra one-time setup after the self-test. Failures only warn; the distro stays usable. */
    private static void postInstall(Context c, Distro d, Out out) {
        if (d.pm != Distro.Pm.PACMAN) return;
        out.line(I18n.t("alp.keyring"));
        Result r = runCapture(c, d, Arrays.asList("/bin/sh", "-c", "pacman-key --init && pacman-key --populate"),
                300, new Prefs(c).prootNoSeccomp());
        DLog.i("distro", "pacman keyring code=" + r.code + " timedOut=" + r.timedOut + " " + r.output.trim());
        if (r.code != 0) out.line(I18n.t("alp.keyring_failed"));
    }

    private static boolean selfTest(Context c, Distro d, Out out) {
        boolean noSeccomp = false;
        for (int attempt = 0; attempt < 2; attempt++) {
            Result r = runCapture(c, d, Arrays.asList("/bin/sh", "-c", "echo droidmux-proot-ok"), 40, noSeccomp);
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
