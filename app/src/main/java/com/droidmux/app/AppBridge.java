package com.droidmux.app;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Lets the shell (a worker thread) ask the activity for things such as a file picker or a UI refresh. */
final class AppBridge {
    static volatile MainActivity activity;
    private static final BlockingQueue<String> PICK = new LinkedBlockingQueue<>();

    private AppBridge() {
    }

    /** Opens the Android file picker and returns the chosen file's text, or null if cancelled. */
    static String pickText() {
        final MainActivity a = activity;
        if (a == null) return null;
        PICK.clear();
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                a.openPicker();
            }
        });
        try {
            String r = PICK.poll(5, TimeUnit.MINUTES);
            return r == null || r.isEmpty() ? null : r;
        } catch (InterruptedException e) {
            return null;
        }
    }

    static void deliverPick(String text) {
        PICK.offer(text == null ? "" : text);
    }

    static void openBatterySettings() {
        final MainActivity a = activity;
        if (a == null) return;
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                a.openBatterySettings();
            }
        });
    }

    /** Opens a Window session that runs {@code cmdline} (already shell-quoted) in a distro. */
    static void openWindow(final Distro d, final String guestCwd, final String cmdline) {
        final MainActivity a = activity;
        if (a == null) return;
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                a.openWindow(d, guestCwd, cmdline);
            }
        });
    }

    static void openApiSession() {
        final MainActivity a = activity;
        if (a == null) return;
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                a.openApiSession();
            }
        });
    }

    static void languageChanged() {
        final MainActivity a = activity;
        if (a == null) return;
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                a.onLanguageChanged();
            }
        });
    }
}
