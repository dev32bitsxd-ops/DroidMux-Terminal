package com.droidmux.app;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.system.Os;
import android.system.StructUtsname;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * One-shot system report written to the log at start-up. It answers, in advance, the questions that decide
 * whether Alpine through proot can work on this phone (build 2): kernel, seccomp, SELinux context,
 * and whether a binary copied into app data may be executed.
 */
final class Diagnostics {
    private Diagnostics() {
    }

    static void run(final Context ctx) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    report(ctx);
                } catch (Throwable e) {
                    DLog.e("diag", "report failed", e);
                }
            }
        }, "droidmux-diag");
        t.setDaemon(true);
        t.start();
    }

    private static void report(Context ctx) throws Exception {
        DLog.i("diag", "=== DroidMux " + BuildConfig.VERSION_NAME + " ===");
        DLog.i("diag", "device: " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE
                + " (SDK " + Build.VERSION.SDK_INT + "), ABI " + Arrays.toString(Build.SUPPORTED_ABIS));
        DLog.i("diag", "build: " + Build.DISPLAY + " / security patch " + Build.VERSION.SECURITY_PATCH);
        DLog.i("diag", "app targetSdk=" + ctx.getApplicationInfo().targetSdkVersion
                + " nativeLibraryDir=" + ctx.getApplicationInfo().nativeLibraryDir);
        File[] libs = new File(ctx.getApplicationInfo().nativeLibraryDir).listFiles();
        StringBuilder sb = new StringBuilder();
        if (libs != null) for (File l : libs) sb.append(l.getName()).append(' ');
        DLog.i("diag", "native libs extracted: " + sb);
        for (String n : new String[]{"libproot.so", "libproot-loader.so", "libtalloc.so"}) {
            File f = new File(ctx.getApplicationInfo().nativeLibraryDir, n);
            DLog.i("diag", "proot file " + n + ": exists=" + f.isFile() + " size=" + f.length()
                    + " exec=" + f.canExecute());
        }
        StructUtsname u = Os.uname();
        DLog.i("diag", "kernel: " + u.sysname + " " + u.release + " " + u.machine);
        for (String l : readLines("/proc/self/status")) {
            if (l.startsWith("Seccomp") || l.startsWith("NoNewPrivs") || l.startsWith("Uid")) {
                DLog.i("diag", "status: " + l.replace('\t', ' '));
            }
        }
        DLog.i("diag", "selinux context: " + first("/proc/self/attr/current"));
        File yama = new File("/proc/sys/kernel/yama/ptrace_scope");
        DLog.i("diag", "yama ptrace_scope: " + (yama.exists() ? first(yama.getPath()) : "(none)"));
        DLog.i("diag", "storage: root=" + Environment.getExternalStorageDirectory() + " readable="
                + (WinFs.cRoot().list() != null));
        DLog.i("diag", "shell: /system/bin/sh exists=" + new File("/system/bin/sh").exists()
                + ", linker64=" + new File("/system/bin/linker64").exists());

        // Can a binary living in app data be executed? (Needed to run proot later.)
        File dir = new File(ctx.getFilesDir(), "diag");
        dir.mkdirs();
        File copy = new File(dir, "sh-copy");
        try (InputStream in = new FileInputStream("/system/bin/sh"); OutputStream o = new FileOutputStream(copy)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        }
        copy.setExecutable(true, false);
        DLog.i("diag", "exec from app data: " + exec(copy.getAbsolutePath(), "-c", "echo exec-from-data-ok"));
        copy.delete();
        DLog.i("diag", "system sh: " + exec("/system/bin/sh", "-c", "id; id -Z 2>&1; uname -a"));
        DLog.i("diag", "=== end of report ===");
    }

    private static String exec(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = r.readLine()) != null) sb.append(l).append(" | ");
            }
            int code = p.waitFor();
            return "exit " + code + " -> " + sb;
        } catch (Exception e) {
            return "FAILED: " + e;
        }
    }

    private static String first(String path) {
        String[] l = readLines(path);
        return l.length == 0 ? "(empty)" : l[0].trim();
    }

    private static String[] readLines(String path) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(path),
                StandardCharsets.UTF_8))) {
            java.util.List<String> out = new java.util.ArrayList<>();
            String l;
            while ((l = r.readLine()) != null) out.add(l);
            return out.toArray(new String[0]);
        } catch (Exception e) {
            return new String[]{"(unreadable: " + e.getMessage() + ")"};
        }
    }
}
