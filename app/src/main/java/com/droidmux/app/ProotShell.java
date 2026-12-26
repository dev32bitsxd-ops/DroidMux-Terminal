package com.droidmux.app;

import android.content.Context;

import com.termux.terminal.PtyProcess;
import com.termux.terminal.VirtualShell;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * An interactive shell of a Linux distro under proot, on a real pseudo terminal. It is a VirtualShell so it can
 * show a loading spinner on the terminal until the distro prints its first byte.
 */
final class ProotShell implements VirtualShell {
    private static final String[] FRAMES = {"\u280B", "\u2819", "\u2839", "\u2838", "\u283C", "\u2834", "\u2826",
            "\u2827", "\u2807", "\u280F"};

    private final Context ctx;
    private final Distro distro;
    private final boolean asRoot;
    /** Window mode: run this command line instead of an interactive shell. Null for normal sessions. */
    private final String cmdline;
    private final String cwdGuest;
    private final PluginManager.Box box;
    private boolean waitKey;
    private int exitStatus;
    private final Object lock = new Object();
    private VirtualHost host;
    private volatile PtyProcess proc;
    private boolean gotOutput;
    private boolean exited;
    private final ThermalGuard.Notice notice = new ThermalGuard.Notice() {
        @Override
        public void show(String text) {
            if (host == null) return;
            synchronized (lock) {
                if (!gotOutput) return;
                send("\r\n\033[33m" + text + "\033[0m\r\n");
            }
        }
    };

    ProotShell(Context ctx, Distro distro, boolean asRoot) {
        this(ctx, distro, asRoot, null, null);
    }

    ProotShell(Context ctx, Distro distro, boolean asRoot, String cmdline, String cwdGuest) {
        this(ctx, distro, asRoot, cmdline, cwdGuest, null);
    }

    /** {@code box} is set for a Window opened by a plugin: then the program runs inside that plugin's sandbox. */
    ProotShell(Context ctx, Distro distro, boolean asRoot, String cmdline, String cwdGuest, PluginManager.Box box) {
        this.box = box;
        this.ctx = ctx.getApplicationContext();
        this.distro = distro;
        this.asRoot = asRoot;
        this.cmdline = cmdline;
        this.cwdGuest = cwdGuest;
    }

    private void send(String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        host.output(b, b.length);
    }

    @Override
    public void onStart(VirtualHost h, int columns, int rows) {
        host = h;
        ThermalGuard.addListener(notice);
        DLog.i("shell", "start " + distro.id + " " + columns + "x" + rows);
        Accounts.Account acct = asRoot ? Accounts.root(ctx, distro) : Accounts.resolve(ctx, distro);
        DLog.i("profile", "session " + distro.id + " as " + acct.name + " uid " + acct.uid + " home " + acct.home);
        AlpineManager.refreshProfile(ctx, distro);
        List<String> guest = new ArrayList<>();
        if (cmdline != null) {
            guest.add("/bin/sh");
            guest.add("-c");
            guest.add(cmdline);
        }
        List<String> argv = box == null
                ? AlpineManager.command(ctx, distro, acct, cwdGuest, guest)
                : AlpineManager.command(ctx, distro, acct, cwdGuest, guest, box.binds, false);
        if (box == null) BootManager.onSessionStart(ctx, distro);
        String[] env = AlpineManager.envArray(AlpineManager.hostEnv(ctx, new Prefs(ctx).prootNoSeccomp()));
        final String text = I18n.t("proot.starting", distro.label);
        Thread spinner = new Thread(new Runnable() {
            @Override
            public void run() {
                int i = 0;
                while (true) {
                    synchronized (lock) {
                        if (gotOutput) return;
                        send("\r\033[2K" + FRAMES[i++ % FRAMES.length] + " " + text);
                    }
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "proot-spinner");
        spinner.setDaemon(true);
        spinner.start();
        try {
            proc = PtyProcess.start(argv.get(0), ctx.getFilesDir().getAbsolutePath(), argv.toArray(new String[0]),
                    env, rows, columns, new PtyProcess.Listener() {
                        @Override
                        public void onOutput(byte[] data, int length) {
                            synchronized (lock) {
                                if (!gotOutput) {
                                    gotOutput = true;
                                    send("\r\033[2K");
                                }
                            }
                            host.output(data, length);
                        }

                        @Override
                        public void onExit(int status) {
                            DLog.i("shell", distro.id + " exit " + status);
                            Inst.noteExit(ctx, status);
                            boolean failed;
                            synchronized (lock) {
                                failed = !gotOutput;
                                if (failed) {
                                    gotOutput = true;
                                    send("\r\033[2K\033[31m" + I18n.t("proot.start_failed", distro.label, status)
                                            + "\033[0m\r\n");
                                }
                                if (cmdline != null && (failed || status != 0)) {
                                    // a Window that ended with an error stays until a key is pressed, so the message can be read
                                    send("\r\n\033[33m" + I18n.t("window.exit", status) + "\033[0m\r\n");
                                    waitKey = true;
                                    exitStatus = status;
                                    return;
                                }
                            }
                            if (!failed) finish(status);
                        }
                    });
        } catch (IOException | RuntimeException e) {
            DLog.e("shell", "cannot start " + distro.id, e);
            synchronized (lock) {
                gotOutput = true;
                send("\r\033[2K\033[31m" + I18n.t("proot.start_failed", distro.label, -1) + "\033[0m\r\n");
            }
        }
    }

    private void finish(int status) {
        ThermalGuard.removeListener(notice);
        synchronized (lock) {
            if (exited) return;
            exited = true;
        }
        host.exit(status);
    }

    @Override
    public void onInput(byte[] data, int offset, int count) {
        if (waitKey) {
            finish(exitStatus);
            return;
        }
        PtyProcess p = proc;
        if (p != null) p.write(data, offset, count);
    }

    @Override
    public void onResize(int columns, int rows) {
        PtyProcess p = proc;
        if (p != null) p.resize(columns, rows);
    }

    @Override
    public void onKill() {
        PtyProcess p = proc;
        if (p != null) p.kill();
        if (host != null) finish(0);
    }
}
