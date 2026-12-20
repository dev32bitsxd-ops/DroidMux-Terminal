package com.droidmux.app;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Diagnostic log kept in the app's private folder, viewable and copyable from Settings. */
final class DLog {
    private static final long MAX_BYTES = 512 * 1024;
    private static File file;
    private static final SimpleDateFormat FMT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);

    private DLog() {
    }

    static synchronized void init(Context c) {
        File dir = new File(c.getFilesDir(), "logs");
        dir.mkdirs();
        file = new File(dir, "droidmux.log");
        if (file.length() > MAX_BYTES) {
            String tail = tail(MAX_BYTES / 2);
            try (FileWriter w = new FileWriter(file, false)) {
                w.write(tail);
            } catch (IOException ignored) {
                // nothing to do
            }
        }
    }

    static void i(String tag, String msg) {
        write("I", tag, msg);
    }

    static void w(String tag, String msg) {
        write("W", tag, msg);
    }

    static void e(String tag, String msg, Throwable t) {
        write("E", tag, msg + (t == null ? "" : " :: " + Log.getStackTraceString(t)));
    }

    private static synchronized void write(String level, String tag, String msg) {
        Log.println("E".equals(level) ? Log.ERROR : "W".equals(level) ? Log.WARN : Log.INFO, "DroidMux/" + tag, msg);
        if (file == null) return;
        try (FileWriter w = new FileWriter(file, true)) {
            w.write(FMT.format(new Date()) + " " + level + "/" + tag + ": " + msg + "\n");
        } catch (IOException ignored) {
            // logging must never crash the app
        }
    }

    static synchronized String tail(long maxBytes) {
        if (file == null || !file.exists()) return "";
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - maxBytes);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String s = new String(buf, StandardCharsets.UTF_8);
            if (start > 0) {
                int nl = s.indexOf('\n');
                if (nl >= 0) s = s.substring(nl + 1);
            }
            return s;
        } catch (IOException e) {
            return "";
        }
    }

    static synchronized void clear() {
        if (file == null) return;
        try (FileWriter w = new FileWriter(file, false)) {
            w.write("");
        } catch (IOException ignored) {
            // ignore
        }
    }
}
