package com.droidmux.app;

import android.content.Context;

import java.io.File;
import java.io.IOException;

/**
 * Lets the guest's "start" helper open a Window session: it drops a small request file into
 * /tmp/.droidmux-ipc inside the distro (a private folder of this app), and this thread picks it up.
 * Request: line 1 = working directory, line 2 = the shell-quoted command line.
 */
final class WindowBroker {
    private static Thread thread;

    private WindowBroker() {
    }

    static synchronized void start(final Context c) {
        if (thread != null && thread.isAlive()) return;
        final Context app = c.getApplicationContext();
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (true) {
                    try {
                        scan(app);
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        return;
                    } catch (RuntimeException e) {
                        DLog.e("window", "broker scan failed", e);
                    }
                }
            }
        }, "window-broker");
        thread.setDaemon(true);
        thread.start();
    }

    private static void scan(Context app) {
        for (Inst.Info in : Inst.list(app)) {
            scanInstance(Inst.of(app, in.id));
        }
    }

    private static void scanInstance(Context c) {
        for (Distro d : Distro.values()) {
            if (!AlpineManager.installed(c, d)) continue;
            File dir = new File(AlpineManager.rootfs(c, d), "tmp/.droidmux-ipc");
            File[] reqs = dir.listFiles();
            if (reqs == null) continue;
            for (File f : reqs) {
                if (!f.getName().startsWith("req.") || f.getName().endsWith(".tmp")) continue;
                boolean stale = System.currentTimeMillis() - f.lastModified() > 60000;
                if (AppBridge.activity == null) {
                    if (stale) f.delete(); // nobody can open it any more
                    continue;
                }
                try {
                    String[] lines = I18n.readText(f).split("\n");
                    f.delete();
                    if (stale) continue;
                    if (lines.length >= 2 && !lines[1].trim().isEmpty()) {
                        String cwd = lines[0].startsWith("/") ? lines[0] : null;
                        DLog.i("window", "request from " + d.id + ": " + lines[1].trim() + " in " + cwd);
                        AppBridge.openWindow(c, d, cwd, lines[1].trim());
                    }
                } catch (IOException e) {
                    DLog.e("window", "bad request " + f, e);
                    f.delete();
                }
            }
        }
    }
}
