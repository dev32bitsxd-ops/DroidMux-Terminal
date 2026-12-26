package com.droidmux.app;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * User accounts inside a distro (profiles). proot cannot run setuid programs, so there is no real sudo:
 * <ul>
 * <li>"droidmux" is the built-in default account. It has uid 0 (like root), so apk/apt/pacman work, and its entry
 * is listed before "root" in /etc/passwd so tools print the name droidmux. Its home is /home/droidmux.</li>
 * <li>"root" stays available (home /root).</li>
 * <li>Accounts made with create get a normal uid (1000+) and run with proot --change-id: they are limited and
 * cannot install packages.</li>
 * </ul>
 * Everything here edits plain files in the rootfs and is safe to run again and again.
 */
final class Accounts {
    static final String DEFAULT = "droidmux";

    static final class Account {
        String name;
        int uid;
        int gid;
        String home;
        String shell;

        boolean fullRights() {
            return uid == 0;
        }
    }

    private static final Set<String> ensured = new HashSet<>();

    private static String ekey(Context c, Distro d) {
        return AlpineManager.rootfs(c, d).getAbsolutePath();
    }

    static synchronized void forget(Context c, Distro d) {
        ensured.remove(ekey(c, d));
    }

    private Accounts() {
    }

    private static File etc(Context c, Distro d, String name) {
        return new File(AlpineManager.rootfs(c, d), "etc/" + name);
    }

    private static List<String> readLines(File f) {
        List<String> out = new ArrayList<>();
        if (!f.isFile()) return out;
        try {
            String text = I18n.readText(f);
            for (String l : text.split("\n")) if (!l.isEmpty()) out.add(l);
        } catch (IOException e) {
            DLog.e("profile", "cannot read " + f, e);
        }
        return out;
    }

    private static void writeLines(File f, List<String> lines) throws IOException {
        StringBuilder b = new StringBuilder();
        for (String l : lines) b.append(l).append('\n');
        f.getParentFile().mkdirs();
        try (OutputStream o = new FileOutputStream(f)) {
            o.write(b.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static Account parse(String line) {
        String[] p = line.split(":", -1);
        if (p.length < 7) return null;
        try {
            Account a = new Account();
            a.name = p[0];
            a.uid = Integer.parseInt(p[2]);
            a.gid = Integer.parseInt(p[3]);
            a.home = p[5];
            a.shell = p[6];
            return a;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Accounts people log in with: droidmux, root and the ones made with create. */
    static List<Account> list(Context c, Distro d) {
        List<Account> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String l : readLines(etc(c, d, "passwd"))) {
            Account a = parse(l);
            if (a == null || !seen.add(a.name)) continue;
            boolean human = a.name.equals("root") || a.name.equals(DEFAULT) || (a.uid >= 1000 && a.uid < 60000);
            if (human) out.add(a);
        }
        return out;
    }

    static Account find(Context c, Distro d, String name) {
        for (Account a : list(c, d)) if (a.name.equals(name)) return a;
        return null;
    }

    /** The account new sessions of this distro use: the one chosen with default, else droidmux, else root. */
    static Account resolve(Context c, Distro d) {
        ensure(c, d);
        Account a = find(c, d, new Prefs(c).account(d.id));
        if (a == null) a = find(c, d, DEFAULT);
        if (a == null) a = find(c, d, "root");
        if (a == null) {
            a = new Account();
            a.name = "root";
            a.home = "/root";
            a.shell = d.shell;
        }
        return a;
    }

    static Account root(Context c, Distro d) {
        ensure(c, d);
        Account a = find(c, d, "root");
        if (a == null) {
            a = new Account();
            a.name = "root";
            a.home = "/root";
            a.shell = d.shell;
        }
        return a;
    }

    // ------------------------------------------------------------------ built-in account

    /** Makes sure the droidmux account, its home and the sudo helper exist. Cheap after the first call. */
    static synchronized void ensure(Context c, Distro d) {
        if (!AlpineManager.installed(c, d) || ensured.contains(ekey(c, d))) return;
        try {
            File passwd = etc(c, d, "passwd");
            List<String> pw = readLines(passwd);
            boolean has = false;
            for (String l : pw) if (l.startsWith(DEFAULT + ":")) has = true;
            if (!has) {
                String line = DEFAULT + ":x:0:0:DroidMux:/home/" + DEFAULT + ":" + d.shell;
                int at = 0;
                for (int i = 0; i < pw.size(); i++) if (pw.get(i).startsWith("root:")) at = i;
                pw.add(at, line);
                writeLines(passwd, pw);
                List<String> sh = readLines(etc(c, d, "shadow"));
                boolean shHas = false;
                for (String l : sh) if (l.startsWith(DEFAULT + ":")) shHas = true;
                if (!shHas) {
                    sh.add(0, DEFAULT + ":*:19000:0:99999:7:::");
                    writeLines(etc(c, d, "shadow"), sh);
                }
                DLog.i("profile", d.id + ": created account " + DEFAULT);
            }
            File home = new File(AlpineManager.rootfs(c, d), "home/" + DEFAULT);
            home.mkdirs();
            new File(AlpineManager.rootfs(c, d), "root").mkdirs();
            if (d == AlpineManager.mainDistro(c)) migrateLegacy(c, home);
            skeleton(home);
            installHelpers(c, d);
            ensured.add(ekey(c, d));
        } catch (IOException | RuntimeException e) {
            DLog.e("profile", d.id + ": ensure failed", e);
        }
    }

    private static void writeIfMissing(File f, String text) throws IOException {
        if (f.exists()) return;
        try (OutputStream o = new FileOutputStream(f)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void skeleton(File home) throws IOException {
        writeIfMissing(new File(home, ".profile"),
                "[ -f /etc/profile.d/droidmux.sh ] && . /etc/profile.d/droidmux.sh\n"
                        + "if [ -n \"$BASH_VERSION\" ] && [ -f \"$HOME/.bashrc\" ]; then . \"$HOME/.bashrc\"; fi\n");
        writeIfMissing(new File(home, ".bashrc"),
                "[ -f /etc/profile.d/droidmux.sh ] && . /etc/profile.d/droidmux.sh\n");
    }

    private static void helper(Context c, Distro d, String name, String text) throws IOException {
        File f = new File(AlpineManager.rootfs(c, d), "usr/local/bin/" + name);
        f.getParentFile().mkdirs();
        try (OutputStream o = new FileOutputStream(f)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
        f.setExecutable(true, false);
        f.setReadable(true, false);
    }

    /** Small scripts in /usr/local/bin: sudo, start (opens a Window), uname and hostname (show the DroidMux name). */
    private static void installHelpers(Context c, Distro d) throws IOException {
        helper(c, d, "sudo", "#!/bin/sh\n"
                + "# DroidMux: proot cannot run real sudo (no setuid). The droidmux and root accounts already\n"
                + "# have full rights here, so this helper just runs the command.\n"
                + "while [ $# -gt 0 ]; do\n"
                + "  case \"$1\" in\n"
                + "    -i|-s) shift; if [ $# -eq 0 ]; then exec \"${SHELL:-/bin/sh}\" -l; else exec \"$@\"; fi ;;\n"
                + "    -u|-g) shift; [ $# -gt 0 ] && shift; echo 'sudo: DroidMux ignores -u/-g' >&2 ;;\n"
                + "    --) shift; break ;;\n"
                + "    -*) shift ;;\n"
                + "    *) break ;;\n"
                + "  esac\n"
                + "done\n"
                + "[ $# -gt 0 ] || { echo 'usage: sudo command' >&2; exit 1; }\n"
                + "exec \"$@\"\n");
        helper(c, d, "start", "#!/bin/sh\n"
                + "# DroidMux: open a program in its own Window session.\n"
                + "[ $# -gt 0 ] || { echo 'usage: start <program> [arguments]' >&2; exit 1; }\n"
                + "dir=/tmp/.droidmux-ipc\n"
                + "mkdir -p \"$dir\" || exit 1\n"
                + "line=''\n"
                + "for a in \"$@\"; do\n"
                + "  q=$(printf '%s' \"$a\" | sed \"s/'/'\\\\\\\\''/g\")\n"
                + "  line=\"$line '$q'\"\n"
                + "done\n"
                + "f=\"$dir/req.$$.$(date +%s)\"\n"
                + "{ printf '%s\\n' \"$PWD\"; printf '%s\\n' \"$line\"; } > \"$f.tmp\" && mv \"$f.tmp\" \"$f\"\n"
                + "echo \"[DroidMux] opening a Window: $1\"\n");
        String h = AlpineManager.hostName();
        helper(c, d, "hostname", "#!/bin/sh\n"
                + "# DroidMux: the kernel host name cannot be changed by apps, so report the DroidMux one.\n"
                + "cat /etc/hostname 2>/dev/null || echo " + h + "\n");
        helper(c, d, "uname", "#!/bin/sh\n"
                + "# DroidMux: like uname, but the node name shows as the DroidMux host name.\n"
                + "real=/usr/bin/uname; [ -x \"$real\" ] || real=/bin/uname\n"
                + "hit=0\n"
                + "for a in \"$@\"; do\n"
                + "  case \"$a\" in -a|--all|--nodename|-[!-]*[an]*) hit=1 ;; esac\n"
                + "done\n"
                + "[ $hit = 1 ] || exec \"$real\" \"$@\"\n"
                + "node=$(\"$real\" -n)\n"
                + "h=$(cat /etc/hostname 2>/dev/null || echo " + h + ")\n"
                + "\"$real\" \"$@\" | sed \"s/$node/$h/\"\n");
        new File(AlpineManager.rootfs(c, d), "tmp/.droidmux-ipc").mkdirs();
    }

    // ------------------------------------------------------------------ old shared home

    /**
     * Earlier builds shared one folder (D:\) as /root in every distro. Its entries are moved (not copied, not
     * deleted) into the main distro's /home/droidmux; name clashes keep both, the old one gets ".legacy".
     */
    private static void migrateLegacy(Context c, File dest) {
        File old = new File(c.getFilesDir(), "home");
        File marker = new File(old, ".droidmux-migrated");
        if (!old.isDirectory() || marker.exists()) return;
        File[] kids = old.listFiles();
        int moved = 0, failed = 0;
        if (kids != null) {
            for (File k : kids) {
                File to = new File(dest, k.getName());
                if (to.exists()) to = new File(dest, k.getName() + ".legacy");
                if (k.renameTo(to)) moved++;
                else failed++;
            }
        }
        DLog.i("profile", "legacy home -> " + dest + ": moved " + moved + ", failed " + failed);
        if (failed == 0) {
            try (OutputStream o = new FileOutputStream(marker)) {
                o.write("migrated\n".getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                DLog.e("profile", "cannot write migration marker", e);
            }
        }
    }

    // ------------------------------------------------------------------ safety copy before wiping a distro

    /** Moves every home folder of the distro into the Trash (recoverable). Throws when one cannot be moved. */
    static int backupHomes(Context c, Distro d) throws IOException {
        int n = 0;
        File root = AlpineManager.rootfs(c, d);
        for (String rel : new String[]{"home", "root"}) {
            File f = new File(root, rel);
            String[] kids = f.list();
            if (kids == null || kids.length == 0) continue;
            String id = Trash.moveToTrash(c, f);
            DLog.i("profile", d.id + ": " + rel + " moved to Trash as " + id);
            n++;
        }
        return n;
    }

    // ------------------------------------------------------------------ create / delete

    static boolean validName(String n) {
        return n != null && n.matches("[a-z_][a-z0-9_-]{0,30}");
    }

    /** Creates a limited account (normal uid). Returns the new account. */
    static Account create(Context c, Distro d, String name) throws IOException {
        ensure(c, d);
        if (!validName(name)) throw new IOException(I18n.t("profile.bad_name", name));
        if (find(c, d, name) != null) throw new IOException(I18n.t("profile.exists", name));
        File passwd = etc(c, d, "passwd");
        List<String> pw = readLines(passwd);
        int uid = 1000;
        for (String l : pw) {
            if (l.startsWith(name + ":")) throw new IOException(I18n.t("profile.exists", name));
            Account a = parse(l);
            if (a != null && a.uid >= uid && a.uid < 60000) uid = a.uid + 1;
        }
        List<String> gr = readLines(etc(c, d, "group"));
        int gid = uid;
        for (String l : gr) {
            String[] p = l.split(":", -1);
            if (p.length > 2 && p[0].equals(name)) throw new IOException(I18n.t("profile.exists", name));
        }
        pw.add(name + ":x:" + uid + ":" + gid + "::/home/" + name + ":" + d.shell);
        gr.add(name + ":x:" + gid + ":");
        List<String> sh = readLines(etc(c, d, "shadow"));
        sh.add(name + ":*:19000:0:99999:7:::");
        File home = new File(AlpineManager.rootfs(c, d), "home/" + name);
        home.mkdirs();
        skeleton(home);
        writeLines(passwd, pw);
        writeLines(etc(c, d, "group"), gr);
        writeLines(etc(c, d, "shadow"), sh);
        DLog.i("profile", d.id + ": created limited account " + name + " uid " + uid);
        return find(c, d, name);
    }

    /** Deletes a limited account; its home goes to the Trash. droidmux and root cannot be deleted. */
    static void delete(Context c, Distro d, String name) throws IOException {
        if (name.equals(DEFAULT) || name.equals("root")) throw new IOException(I18n.t("profile.builtin", name));
        Account a = find(c, d, name);
        if (a == null) throw new IOException(I18n.t("profile.not_found", name));
        File home = new File(AlpineManager.rootfs(c, d), a.home.startsWith("/") ? a.home.substring(1) : a.home);
        String[] kids = home.list();
        if (kids != null && kids.length > 0) {
            String id = Trash.moveToTrash(c, home);
            DLog.i("profile", d.id + ": home of " + name + " moved to Trash as " + id);
        }
        for (String f : new String[]{"passwd", "shadow", "group"}) {
            File file = etc(c, d, f);
            List<String> lines = readLines(file);
            List<String> keep = new ArrayList<>();
            for (String l : lines) if (!l.startsWith(name + ":")) keep.add(l);
            writeLines(file, keep);
        }
        Prefs p = new Prefs(c);
        if (p.account(d.id).equals(name)) p.setAccount(d.id, DEFAULT);
    }
}
