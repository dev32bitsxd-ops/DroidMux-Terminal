package com.droidmux.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * API providers: apps that can run shell commands for DroidMux with more privileges than DroidMux has.
 * DroidMux is only ever a CLIENT of a provider. It never exports a service, binder or file that lets another
 * app use a provider through DroidMux (hard rule: no Shizuku/ADB access for other apps).
 *
 * Built-in adapter: Shizuku. Any other app can be a provider by exposing a bound service with the action
 * {@link #ACTION} that speaks the Messenger contract described in docs/PROVIDER-API.md.
 */
final class ApiProviders {
    static final String ACTION = "com.droidmux.action.API_PROVIDER";
    static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
    static final String SHIZUKU_ID = "shizuku";

    static final int MSG_EXEC = 1;
    static final int MSG_OUTPUT = 2;
    static final int MSG_DONE = 3;

    interface Sink {
        void text(String s);
    }

    interface Cancel {
        boolean cancelled();
    }

    interface Provider {
        String id();

        String label();

        /** Short state for lists, e.g. "ready". */
        String status(Context c);

        boolean ready(Context c);

        /** Asks for permission if needed; blocks up to timeoutMs. Returns true when usable afterwards. */
        boolean ensurePermission(Context c, long timeoutMs);

        /** Runs a shell command with the provider's privileges (merged stdout and stderr). Returns the exit code. */
        int exec(Context c, String command, Sink out, Cancel cancel);
    }

    private ApiProviders() {
    }

    // ------------------------------------------------------------------ lookup

    static Provider forId(String id) {
        if (id == null || id.isEmpty()) return null;
        if (id.equals(SHIZUKU_ID)) return new ShizukuAdapter();
        return new ContractAdapter(id);
    }

    static Provider current(Context c) {
        return forId(new Prefs(c).apiProvider());
    }

    /** Shizuku (always listed) plus every installed app that declares a service for {@link #ACTION}. */
    static List<Provider> scan(Context c) {
        List<Provider> out = new ArrayList<>();
        out.add(new ShizukuAdapter());
        PackageManager pm = c.getPackageManager();
        List<ResolveInfo> found = pm.queryIntentServices(new Intent(ACTION), 0);
        if (found != null) {
            for (ResolveInfo ri : found) {
                if (ri.serviceInfo == null || !ri.serviceInfo.exported) continue;
                String pkg = ri.serviceInfo.packageName;
                if (pkg.equals(c.getPackageName()) || pkg.equals(SHIZUKU_PKG)) continue;
                out.add(new ContractAdapter(pkg));
            }
        }
        return out;
    }

    static boolean installed(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static String appLabel(Context c, String pkg) {
        try {
            CharSequence l = c.getPackageManager().getApplicationLabel(
                    c.getPackageManager().getApplicationInfo(pkg, 0));
            return l == null ? pkg : l.toString();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    // ------------------------------------------------------------------ Shizuku

    static final class ShizukuAdapter implements Provider {
        @Override
        public String id() {
            return SHIZUKU_ID;
        }

        @Override
        public String label() {
            return "Shizuku";
        }

        private boolean running() {
            try {
                return Shizuku.pingBinder();
            } catch (Throwable t) {
                return false;
            }
        }

        private boolean granted() {
            try {
                return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
            } catch (Throwable t) {
                return false;
            }
        }

        @Override
        public String status(Context c) {
            if (!installed(c, SHIZUKU_PKG)) return I18n.t("api.state.not_installed");
            if (!running()) return I18n.t("api.state.not_running");
            if (!granted()) return I18n.t("api.state.needs_permission");
            return I18n.t("api.state.ready");
        }

        @Override
        public boolean ready(Context c) {
            return running() && granted();
        }

        @Override
        public boolean ensurePermission(Context c, long timeoutMs) {
            if (!running()) return false;
            if (granted()) return true;
            final CountDownLatch latch = new CountDownLatch(1);
            Shizuku.OnRequestPermissionResultListener l = new Shizuku.OnRequestPermissionResultListener() {
                @Override
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    latch.countDown();
                }
            };
            Shizuku.addRequestPermissionResultListener(l);
            try {
                Shizuku.requestPermission(4242);
                latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (Throwable t) {
                DLog.e("api", "shizuku permission request failed", t);
            } finally {
                try {
                    Shizuku.removeRequestPermissionResultListener(l);
                } catch (Throwable ignored) {
                    // nothing to do
                }
            }
            return granted();
        }

        @Override
        public int exec(Context c, String command, Sink out, Cancel cancel) {
            if (!ready(c)) {
                out.text(I18n.t("api.exec_failed", status(c)) + "\n");
                return -1;
            }
            Process p;
            try {
                // Shizuku.newProcess is private since API 13; the reflection route is the documented workaround.
                Method m = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
                m.setAccessible(true);
                p = (Process) m.invoke(null, new Object[]{new String[]{"sh", "-c", "(" + command + ") 2>&1"}, null, null});
            } catch (Throwable t) {
                DLog.e("api", "shizuku newProcess failed", t);
                out.text(I18n.t("api.exec_failed", String.valueOf(t.getCause() != null ? t.getCause() : t)) + "\n");
                return -1;
            }
            final Process proc = p;
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (InputStream in = proc.getInputStream()) {
                        byte[] b = new byte[4096];
                        int n;
                        while ((n = in.read(b)) > 0) out.text(new String(b, 0, n, StandardCharsets.UTF_8));
                    } catch (IOException ignored) {
                        // stream closed
                    }
                }
            }, "shizuku-reader");
            reader.start();
            int code = -1;
            while (true) {
                try {
                    code = proc.exitValue();
                    break;
                } catch (IllegalThreadStateException running) {
                    if (cancel.cancelled()) {
                        proc.destroy();
                        break;
                    }
                    try {
                        Thread.sleep(80);
                    } catch (InterruptedException e) {
                        proc.destroy();
                        break;
                    }
                }
            }
            try {
                reader.join(1500);
            } catch (InterruptedException ignored) {
                // continue
            }
            return code;
        }
    }

    // ------------------------------------------------------------------ contract (any app)

    static final class ContractAdapter implements Provider {
        private final String pkg;

        ContractAdapter(String pkg) {
            this.pkg = pkg;
        }

        @Override
        public String id() {
            return pkg;
        }

        @Override
        public String label() {
            return pkg;
        }

        String labelFor(Context c) {
            return appLabel(c, pkg) + " (" + pkg + ")";
        }

        private Intent intent() {
            return new Intent(ACTION).setPackage(pkg);
        }

        boolean declared(Context c) {
            List<ResolveInfo> l = c.getPackageManager().queryIntentServices(intent(), 0);
            if (l == null) return false;
            for (ResolveInfo ri : l) {
                if (ri.serviceInfo != null && ri.serviceInfo.exported && pkg.equals(ri.serviceInfo.packageName)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public String status(Context c) {
            if (!installed(c, pkg)) return I18n.t("api.state.not_installed");
            return declared(c) ? I18n.t("api.state.ready") : I18n.t("api.state.no_service");
        }

        @Override
        public boolean ready(Context c) {
            return installed(c, pkg) && declared(c);
        }

        @Override
        public boolean ensurePermission(Context c, long timeoutMs) {
            return ready(c);
        }

        @Override
        public int exec(Context c, String command, final Sink out, Cancel cancel) {
            if (!ready(c)) {
                out.text(I18n.t("api.exec_failed", status(c)) + "\n");
                return -1;
            }
            final Context app = c.getApplicationContext();
            final CountDownLatch bound = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(1);
            final Messenger[] svc = new Messenger[1];
            final int[] exit = {-1};
            HandlerThread ht = new HandlerThread("api-reply");
            ht.start();
            Handler h = new Handler(ht.getLooper()) {
                @Override
                public void handleMessage(Message m) {
                    Bundle d = m.getData();
                    if (m.what == MSG_OUTPUT && d != null) {
                        String t = d.getString("text");
                        if (t != null) out.text(t);
                    } else if (m.what == MSG_DONE) {
                        exit[0] = d == null ? 0 : d.getInt("exit", 0);
                        done.countDown();
                    }
                }
            };
            ServiceConnection sc = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                    svc[0] = new Messenger(binder);
                    bound.countDown();
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    done.countDown();
                }
            };
            boolean did = false;
            try {
                if (!app.bindService(intent(), sc, Context.BIND_AUTO_CREATE)) {
                    out.text(I18n.t("api.exec_failed", "bindService refused") + "\n");
                    return -1;
                }
                did = true;
                if (!bound.await(10, TimeUnit.SECONDS) || svc[0] == null) {
                    out.text(I18n.t("api.exec_failed", "service did not connect") + "\n");
                    return -1;
                }
                Message m = Message.obtain(null, MSG_EXEC);
                Bundle b = new Bundle();
                b.putString("command", command);
                m.setData(b);
                m.replyTo = new Messenger(h);
                svc[0].send(m);
                while (!done.await(80, TimeUnit.MILLISECONDS)) {
                    if (cancel.cancelled()) return -1;
                }
                return exit[0];
            } catch (Exception e) {
                DLog.e("api", "contract exec failed", e);
                out.text(I18n.t("api.exec_failed", String.valueOf(e)) + "\n");
                return -1;
            } finally {
                if (did) {
                    try {
                        app.unbindService(sc);
                    } catch (RuntimeException ignored) {
                        // already unbound
                    }
                }
                ht.quit();
            }
        }
    }
}
