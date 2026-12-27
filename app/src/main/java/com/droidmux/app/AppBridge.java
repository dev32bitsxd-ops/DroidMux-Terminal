package com.droidmux.app;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;

import java.util.ArrayList;
import java.util.List;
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
    static void openWindow(Context ictx, Distro d, String guestCwd, String cmdline) {
        openWindow(ictx, d, guestCwd, cmdline, null);
    }

    /** Names of the open sessions of one instance (read on the UI thread; "-" entries are never returned). */
    static List<String> sessionNames(final int inst) {
        final MainActivity a = activity;
        final List<String> out = new java.util.concurrent.CopyOnWriteArrayList<>();
        if (a == null) return new ArrayList<>(out);
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                out.addAll(a.sessionNamesOf(inst));
                done.countDown();
            }
        });
        try {
            done.await(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return new ArrayList<>(out);
    }

    /** Closes every session that belongs to one instance (used when an instance is stopped). */
    static void closeSessions(final int inst) {
        final MainActivity a = activity;
        if (a == null) return;
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                a.closeSessionsOf(inst);
            }
        });
    }

    /** Same, for a sandboxed plugin program (see PluginManager.Box). */
    static void openWindow(Context ictx, final Distro d, final String guestCwd, final String cmdline, final PluginManager.Box box) {
        final int inst = Inst.idOf(ictx);
        final MainActivity a = activity;
        if (a == null) return;
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                a.openWindow(inst, d, guestCwd, cmdline, box);
            }
        });
    }

    private static final Object CONFIRM_LOCK = new Object();

    /**
     * Shows a dialog on the screen and waits for the answer: 0 = deny, 1 = allow once, 2 = allow and remember.
     * No visible app, no answer within a minute, or any error means deny.
     */
    static int confirm(final String title, final String message, final String once, final String always, final String deny) {
        final MainActivity a = activity;
        if (a == null) return 0;
        synchronized (CONFIRM_LOCK) {
            final BlockingQueue<Integer> answer = new LinkedBlockingQueue<>();
            try {
                a.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            AlertDialog.Builder b = new AlertDialog.Builder(a);
                            b.setTitle(title);
                            b.setMessage(message);
                            b.setCancelable(false);
                            b.setPositiveButton(once, new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    answer.offer(1);
                                }
                            });
                            if (always != null) {
                                b.setNeutralButton(always, new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface dialog, int which) {
                                        answer.offer(2);
                                    }
                                });
                            }
                            b.setNegativeButton(deny, new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    answer.offer(0);
                                }
                            });
                            b.show();
                        } catch (RuntimeException e) {
                            DLog.e("plugin", "cannot show the dialog", e);
                            answer.offer(0);
                        }
                    }
                });
                Integer r = answer.poll(60, TimeUnit.SECONDS);
                return r == null ? 0 : r;
            } catch (InterruptedException | RuntimeException e) {
                return 0;
            }
        }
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
