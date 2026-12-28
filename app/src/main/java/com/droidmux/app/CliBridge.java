package com.droidmux.app;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Makes the droidmux-* commands work inside every Linux distro. A small script in /usr/local/bin drops a request
 * folder into /tmp/.droidmux-cmd; this thread runs the command in the app and streams the output back.
 * Anything that can change something needs a tap on a dialog on the phone, which no program in Linux can answer.
 */
final class CliBridge {
    static final String DIR = "/tmp/.droidmux-cmd";
    private static final String MARK = "# droidmux-bridge";
    private static final String APPROVE = "droidmux-approve";
    private static final Object DIALOG = new Object();
    private static Thread thread;

    private static final String SCRIPT = "#!/bin/sh\n"
            + MARK + "\n"
            + "B=" + DIR + "\n"
            + "mkdir -p \"$B\" || exit 1\n"
            + "d=\"$B/$$.$(date +%s)\"\n"
            + "mkdir \"$d\" || exit 1\n"
            + "{ printf '%s\\n' \"${0##*/}\" \"$(pwd)\"; for a in \"$@\"; do printf '%s' \"$a\" | tr '\\n\\r' '  '; echo; done; } > \"$d/req.tmp\"\n"
            + "mv \"$d/req.tmp\" \"$d/req\"\n"
            + "trap ': > \"$d/cancel\"; exit 130' INT TERM HUP\n"
            + "s=0; q=0; i=0\n"
            + "while :; do\n"
            + "  end=; [ -f \"$d/exit\" ] && end=1\n"
            + "  if [ -f \"$d/out\" ]; then\n"
            + "    z=$(($(wc -c < \"$d/out\")))\n"
            + "    if [ $z -gt $s ]; then tail -c +$((s+1)) \"$d/out\" | head -c $((z-s)); s=$z; fi\n"
            + "  fi\n"
            + "  [ -n \"$end\" ] && break\n"
            + "  if [ -f \"$d/ask$q\" ]; then\n"
            + "    cat \"$d/ask$q\"; a=; IFS= read -r a\n"
            + "    printf '%s\\n' \"$a\" > \"$d/ans.tmp\"; mv \"$d/ans.tmp\" \"$d/ans$q\"; q=$((q+1)); continue\n"
            + "  fi\n"
            + "  if [ ! -f \"$d/out\" ] && [ $i -gt 50 ]; then echo 'droidmux: no answer from the app' >&2; rm -rf \"$d\"; exit 124; fi\n"
            + "  i=$((i+1)); sleep 0.2 2>/dev/null || sleep 1\n"
            + "done\n"
            + "st=$(cat \"$d/exit\"); rm -rf \"$d\"; exit $st\n";

    private CliBridge() {
    }

    /** Writes the scripts into a distro. A file of the same name that is not ours is left alone. */
    static void install(Context c, Distro d) {
        File bin = new File(AlpineManager.rootfs(c, d), "usr/local/bin");
        bin.mkdirs();
        List<String> names = new ArrayList<>(Arrays.asList(DmCommands.NAMES));
        names.add(APPROVE);
        for (String name : names) {
            if (!name.startsWith("droidmux")) continue;
            File f = new File(bin, name);
            try {
                if (isLink(f)) continue;
                if (f.exists() && !I18n.readText(f).contains(MARK)) continue;
                try (OutputStream o = new FileOutputStream(f)) {
                    o.write(SCRIPT.getBytes(StandardCharsets.UTF_8));
                }
                Os.chmod(f.getPath(), 0755);
            } catch (IOException | ErrnoException e) {
                DLog.e("cli", "cannot install " + name + " in " + d.id, e);
            }
        }
    }

    private static boolean isLink(File f) {
        try {
            return OsConstants.S_ISLNK(Os.lstat(f.getPath()).st_mode);
        } catch (ErrnoException e) {
            return false;
        }
    }

    static synchronized void start(Context c) {
        if (thread != null && thread.isAlive()) return;
        final Context app = c.getApplicationContext();
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        for (Inst.Info in : Inst.list(app)) scan(Inst.of(app, in.id));
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        return;
                    } catch (RuntimeException e) {
                        DLog.e("cli", "scan failed", e);
                    }
                }
            }
        }, "cli-bridge");
        thread.setDaemon(true);
        thread.start();
    }

    private static void scan(final Context c) {
        for (final Distro d : Distro.values()) {
            if (!AlpineManager.installed(c, d)) continue;
            File base = new File(AlpineManager.rootfs(c, d), DIR.substring(1));
            if (isLink(base)) continue;
            File[] dirs = base.listFiles();
            if (dirs == null) continue;
            for (final File dir : dirs) {
                File req = new File(dir, "req");
                if (isLink(dir) || isLink(req) || !req.isFile()) continue;
                final String[] lines;
                try {
                    lines = I18n.readText(req).split("\n", -1);
                } catch (IOException e) {
                    DLog.e("cli", "bad request " + req, e);
                    req.delete();
                    continue;
                }
                boolean stale = System.currentTimeMillis() - req.lastModified() > 30000;
                if (!req.delete() || stale) continue;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        serve(c, d, dir, lines);
                    }
                }, "cli-command").start();
            }
        }
    }

    /** Writes into a request folder without ever following a link planted there. */
    private static void put(File f, String s, boolean append) {
        try {
            FileDescriptor fd = Os.open(f.getPath(), OsConstants.O_WRONLY | OsConstants.O_CREAT
                    | OsConstants.O_NOFOLLOW | (append ? OsConstants.O_APPEND : OsConstants.O_TRUNC), 0644);
            try (FileOutputStream o = new FileOutputStream(fd)) {
                o.write(s.getBytes(StandardCharsets.UTF_8));
            } finally {
                try {
                    Os.close(fd);
                } catch (ErrnoException ignored) {
                    // already closed by the stream
                }
            }
        } catch (ErrnoException | IOException e) {
            DLog.e("cli", "cannot write " + f, e);
        }
    }

    private static String join(String first, List<String> args) {
        StringBuilder b = new StringBuilder(first);
        for (String a : args) {
            if (b.length() > 0) b.append(' ');
            b.append(a);
        }
        return b.toString();
    }

    private static boolean readOnly(String name, List<String> args) {
        if (name.equals("droidmux") || name.equals("droidmux-intanceinfo") || name.equals("droidmux-instanceinfo")) {
            return true;
        }
        return name.equals("droidmux-keepalive")
                && (args.isEmpty() || args.get(0).matches("(?i)on|status|allow"));
    }

    private static File hostFile(Context c, Distro d, String guest) {
        if (guest.equals("/sdcard") || guest.startsWith("/sdcard/")) {
            return new File(WinFs.cRoot(), guest.substring(7));
        }
        return new File(AlpineManager.rootfs(c, d), guest);
    }

    private static void serve(final Context c, final Distro d, final File dir, String[] lines) {
        final File out = new File(dir, "out");
        put(out, "", false);
        int status = 1;
        try {
            if (lines.length < 3) return; // name, cwd, then one line per argument and a final empty one
            final String name = lines[0];
            final String guestCwd = lines[1];
            final List<String> args = new ArrayList<>();
            for (int i = 2; i < lines.length - 1; i++) {
                args.add(lines[i].startsWith("/sdcard") ? hostFile(c, d, lines[i]).getPath() : lines[i]);
            }
            if (name.equals(APPROVE)) {
                // only answers yes (exit 0) or no (13): for scripts and servers that want the user's consent
                status = !args.isEmpty() && approve(c, d, dir, join("", args)) ? 0 : 13;
                DLog.i("cli", "approval " + (status == 0 ? "granted" : "denied"));
                return;
            }
            if (!name.startsWith("droidmux") || !DmCommands.handles(name)) {
                put(out, "droidmux: unknown command\n", true);
                return;
            }
            DLog.i("cli", d.id + ": " + name + " " + args);
            if (name.equals("droidmux-setup-api") || name.equals("droidmux-undo")) {
                put(out, name + " controls the API Shell and only works in Command Prompt or PowerShell.\n", true);
                status = 13;
                return;
            }
            if (!readOnly(name, args) && !approve(c, d, dir, join(name, args))) {
                put(out, "Not allowed: the request was denied or not answered on the phone.\n", true);
                DLog.i("cli", "denied " + name);
                status = 13;
                return;
            }
            File cwd = hostFile(c, d, guestCwd);
            final File start = cwd.isDirectory() ? cwd : WinFs.userDir(c);
            DmCommands.run(c, console(c, d, dir, out, start), name, args);
            status = 0;
        } catch (RuntimeException e) {
            DLog.e("cli", "command failed", e);
            put(out, "droidmux: " + e.getMessage() + "\n", true);
        } finally {
            put(new File(dir, "exit"), status + "\n", false);
        }
    }

    /** Asks on the notification and, when the app is around, in a dialog. The first answer wins; silence is no. */
    private static boolean approve(Context c, Distro d, File dir, String command) {
        synchronized (DIALOG) {
            if (!dir.isDirectory() || new File(dir, "cancel").exists()) return false;
            final MainActivity a = AppBridge.activity;
            if (a == null && !Approvals.notificationsEnabled(c)) return false;
            final String title = d.label + " wants to run a command";
            // control and direction characters could make the text read differently from what runs
            final String text = command.replaceAll("[\\p{Cc}\\p{Cf}]", " ");
            final Approvals.Request r = Approvals.open(c, title, text);
            final AlertDialog[] shown = {null};
            if (a != null) {
                a.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (a.isFinishing() || r.done.getCount() == 0) return;
                        shown[0] = new AlertDialog.Builder(a)
                                .setTitle(title)
                                .setMessage(text + "\n\nAllow it only if you started this yourself.")
                                .setCancelable(false)
                                .setPositiveButton("Allow", new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface dialog, int which) {
                                        r.answer(true);
                                    }
                                })
                                .setNegativeButton("Deny", new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface dialog, int which) {
                                        r.answer(false);
                                    }
                                })
                                .show();
                    }
                });
            }
            try {
                for (int i = 0; i < 120; i++) {
                    if (r.done.await(500, TimeUnit.MILLISECONDS)) break;
                    if (!dir.isDirectory() || new File(dir, "cancel").exists()) break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            r.answer(false); // no effect if it was already answered
            Approvals.close(c, r);
            if (a != null) {
                a.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (shown[0] != null && shown[0].isShowing() && !a.isFinishing()) shown[0].dismiss();
                    }
                });
            }
            return r.allowed;
        }
    }

    private static DmCommands.Console console(final Context c, final Distro own, final File dir, final File out,
                                              final File cwd) {
        return new DmCommands.Console() {
            private int asked;

            @Override
            public void print(String s) {
                put(out, s + "\n", true);
            }

            @Override
            public void raw(String s) {
                put(out, s, true);
            }

            @Override
            public void progress(String s) {
                put(out, "\r\033[2K" + s, true);
            }

            @Override
            public String ask(String prompt) {
                int n = asked++;
                put(new File(dir, "ask" + n), prompt + " ", false);
                File ans = new File(dir, "ans" + n);
                for (int i = 0; i < 1500 && !cancelled(); i++) {
                    if (ans.isFile() && !isLink(ans)) {
                        try {
                            return I18n.readText(ans).replace("\n", "");
                        } catch (IOException e) {
                            return null;
                        }
                    }
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        return null;
                    }
                }
                return null;
            }

            @Override
            public boolean cancelled() {
                return new File(dir, "cancel").exists() || !dir.isDirectory();
            }

            @Override
            public File cwd() {
                return cwd;
            }

            @Override
            public int runLinux(Distro d, List<String> guestArgv) {
                try {
                    ProcessBuilder pb = new ProcessBuilder(AlpineManager.command(c, d,
                            AlpineManager.guestPath(c, d, cwd), guestArgv));
                    pb.directory(c.getFilesDir());
                    pb.redirectErrorStream(true);
                    pb.environment().clear();
                    pb.environment().putAll(AlpineManager.hostEnv(c, new Prefs(c).prootNoSeccomp()));
                    final Process p = pb.start();
                    p.getOutputStream().close();
                    Thread pump = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try (InputStream in = p.getInputStream()) {
                                byte[] b = new byte[4096];
                                int n;
                                while ((n = in.read(b)) > 0) {
                                    put(out, new String(b, 0, n, StandardCharsets.UTF_8), true);
                                }
                            } catch (IOException ignored) {
                                // the program ended
                            }
                        }
                    }, "cli-pump");
                    pump.start();
                    while (true) { // Process.waitFor with a timeout needs Android 8; we support 7
                        try {
                            int code = p.exitValue();
                            pump.join(2000);
                            return code;
                        } catch (IllegalThreadStateException stillRunning) {
                            if (cancelled()) p.destroy();
                            Thread.sleep(300);
                        }
                    }
                } catch (IOException e) {
                    print(I18n.t("err.start_failed", e.getMessage()));
                    return -1;
                } catch (InterruptedException e) {
                    return -1;
                }
            }
        };
    }
}
