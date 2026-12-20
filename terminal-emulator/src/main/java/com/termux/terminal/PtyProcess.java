package com.termux.terminal;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;

/**
 * DroidMux addition: a child process on its own pseudo terminal, used by the Java shell to run external
 * programs (python, nano, ...) with a real tty. Output and exit are reported through {@link Listener}
 * on background threads.
 */
public final class PtyProcess {

    public interface Listener {
        void onOutput(byte[] data, int length);

        void onExit(int status);
    }

    private final int mFd;
    private final int mPid;
    private final ByteQueue mToProcess = new ByteQueue(4096);
    private volatile boolean mClosed;

    private PtyProcess(int fd, int pid) {
        mFd = fd;
        mPid = pid;
    }

    public static PtyProcess start(String cmd, String cwd, String[] args, String[] env, int rows, int columns,
                                   final Listener listener) throws IOException {
        int[] pidOut = new int[1];
        int fd;
        try {
            fd = JNI.createSubprocess(cmd, cwd, args, env, pidOut, rows, columns);
        } catch (RuntimeException e) {
            throw new IOException(e.getMessage());
        }
        final PtyProcess p = new PtyProcess(fd, pidOut[0]);
        final FileDescriptor wrapped = wrap(fd);

        final Thread reader = new Thread("PtyReader[" + p.mPid + "]") {
            @Override
            public void run() {
                try (InputStream in = new FileInputStream(wrapped)) {
                    byte[] buf = new byte[4096];
                    while (true) {
                        int n = in.read(buf);
                        if (n == -1) return;
                        byte[] copy = new byte[n];
                        System.arraycopy(buf, 0, copy, 0, n);
                        listener.onOutput(copy, n);
                    }
                } catch (Exception ignored) {
                    // pty closed
                }
            }
        };
        reader.start();

        new Thread("PtyWriter[" + p.mPid + "]") {
            @Override
            public void run() {
                byte[] buf = new byte[4096];
                try (FileOutputStream out = new FileOutputStream(wrapped)) {
                    while (true) {
                        int n = p.mToProcess.read(buf, true);
                        if (n == -1) return;
                        out.write(buf, 0, n);
                    }
                } catch (IOException ignored) {
                    // closed
                }
            }
        }.start();

        new Thread("PtyWaiter[" + p.mPid + "]") {
            @Override
            public void run() {
                int status = JNI.waitFor(p.mPid);
                try {
                    reader.join(700);
                } catch (InterruptedException ignored) {
                }
                p.mClosed = true;
                p.mToProcess.close();
                JNI.close(p.mFd);
                listener.onExit(status);
            }
        }.start();
        return p;
    }

    public int getPid() {
        return mPid;
    }

    public void write(byte[] data, int offset, int count) {
        if (!mClosed) mToProcess.write(data, offset, count);
    }

    public void resize(int columns, int rows) {
        if (!mClosed) JNI.setPtyWindowSize(mFd, rows, columns);
    }

    public void kill() {
        try {
            Os.kill(mPid, OsConstants.SIGKILL);
        } catch (ErrnoException ignored) {
            // already gone
        }
    }

    private static FileDescriptor wrap(int fd) throws IOException {
        FileDescriptor result = new FileDescriptor();
        try {
            Field f;
            try {
                f = FileDescriptor.class.getDeclaredField("descriptor");
            } catch (NoSuchFieldException e) {
                f = FileDescriptor.class.getDeclaredField("fd");
            }
            f.setAccessible(true);
            f.set(result, fd);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new IOException("Cannot wrap file descriptor: " + e);
        }
        return result;
    }
}
