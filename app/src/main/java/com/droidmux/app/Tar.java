package com.droidmux.app;

import android.system.ErrnoException;
import android.system.Os;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import org.tukaani.xz.XZInputStream;

/** Minimal .tar.gz / .tar.xz extractor (ustar, GNU long names, PAX paths, symlinks, hard links). No dependencies. */
final class Tar {
    private Tar() {
    }

    /** Called a few times per second while extracting. */
    interface Progress {
        void update(long compressedBytesRead, int entries);
    }

    private static final class Counting extends FilterInputStream {
        long read;

        Counting(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) read++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) read += n;
            return n;
        }
    }

    static int extractGz(InputStream raw, File dest) throws IOException {
        return extractGz(raw, dest, null);
    }

    static int extractGz(InputStream raw, File dest, Progress progress) throws IOException {
        Counting counting = new Counting(new BufferedInputStream(raw, 262144));
        try (InputStream in = new BufferedInputStream(new GZIPInputStream(counting, 262144), 262144)) {
            return extract(in, dest, progress, counting);
        }
    }

    /** Same as {@link #extractGz} for .tar.xz archives (pure Java decoder). */
    static int extractXz(InputStream raw, File dest, Progress progress) throws IOException {
        Counting counting = new Counting(new BufferedInputStream(raw, 262144));
        try (InputStream in = new BufferedInputStream(new XZInputStream(counting), 262144)) {
            return extract(in, dest, progress, counting);
        }
    }

    private static int extract(InputStream in, File dest, Progress progress, Counting counting) throws IOException {
        Set<String> verified = new HashSet<>();
        long lastTick = 0;
        byte[] h = new byte[512];
        String paxPath = null, paxLink = null, longName = null, longLink = null;
        int count = 0;
        String destCanon = dest.getCanonicalPath();
        while (readFully(in, h)) {
            if (isZero(h)) break;
            if (progress != null) {
                long now = System.currentTimeMillis();
                if (now - lastTick >= 300) {
                    lastTick = now;
                    progress.update(counting.read, count);
                }
            }
            String name = str(h, 0, 100);
            String prefix = str(h, 345, 155);
            if (str(h, 257, 5).equals("ustar") && !prefix.isEmpty()) name = prefix + "/" + name;
            long size = num(h, 124, 12);
            int mode = (int) num(h, 100, 8);
            char type = (char) (h[156] & 0xFF);
            if (type == 0) type = '0';
            String link = str(h, 157, 100);

            if (type == 'x' || type == 'g') {
                byte[] data = readData(in, size);
                if (type == 'x') {
                    String[] pax = parsePax(data);
                    if (pax[0] != null) paxPath = pax[0];
                    if (pax[1] != null) paxLink = pax[1];
                }
                continue;
            }
            if (type == 'L') {
                longName = cstr(readData(in, size));
                continue;
            }
            if (type == 'K') {
                longLink = cstr(readData(in, size));
                continue;
            }
            if (paxPath != null) name = paxPath;
            else if (longName != null) name = longName;
            if (paxLink != null) link = paxLink;
            else if (longLink != null) link = longLink;
            paxPath = paxLink = longName = longLink = null;

            String rel = clean(name);
            File f = rel == null ? null : new File(dest, rel);
            if (f != null) { // path escape check, cached per parent directory (canonical paths are slow)
                File par = f.getParentFile();
                String pp = par == null ? null : par.getPath();
                if (pp != null && !verified.contains(pp)) {
                    if (!par.getCanonicalPath().startsWith(destCanon)) f = null;
                    else verified.add(pp);
                }
            }
            long pad = (512 - (size % 512)) % 512;

            if (f == null || rel.isEmpty()) {
                skip(in, size + pad);
                continue;
            }
            switch (type) {
                case '5':
                    f.mkdirs();
                    chmod(f, mode | 0700);
                    skip(in, size + pad);
                    break;
                case '0':
                case '7': {
                    File parent = f.getParentFile();
                    if (parent != null) parent.mkdirs();
                    if (f.exists() || isLink(f)) f.delete();
                    try (OutputStream o = new FileOutputStream(f)) {
                        copy(in, o, size);
                    }
                    skip(in, pad);
                    chmod(f, mode | 0600);
                    count++;
                    break;
                }
                case '2': {
                    File parent = f.getParentFile();
                    if (parent != null) parent.mkdirs();
                    if (f.exists() || isLink(f)) f.delete();
                    try {
                        Os.symlink(link, f.getPath());
                    } catch (ErrnoException e) {
                        throw new IOException("symlink " + rel + " -> " + link + ": " + e.getMessage());
                    }
                    skip(in, size + pad);
                    count++;
                    break;
                }
                case '1': {
                    String lrel = clean(link);
                    File target = lrel == null ? null : new File(dest, lrel);
                    File parent = f.getParentFile();
                    if (parent != null) parent.mkdirs();
                    if (target != null && target.isFile()) {
                        WinFs.copyTree(target, f);
                        chmod(f, mode | 0600);
                        count++;
                    }
                    skip(in, size + pad);
                    break;
                }
                default:
                    skip(in, size + pad);
            }
        }
        return count;
    }

    private static boolean isLink(File f) {
        try {
            Os.lstat(f.getPath());
            return true;
        } catch (ErrnoException e) {
            return false;
        }
    }

    private static void chmod(File f, int mode) {
        try {
            Os.chmod(f.getPath(), mode & 07777);
        } catch (ErrnoException ignored) {
            // best effort
        }
    }

    private static String clean(String n) {
        if (n == null) return null;
        String s = n;
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.equals(".")) return "";
        for (String part : s.split("/")) if (part.equals("..")) return null;
        return s;
    }

    private static boolean readFully(InputStream in, byte[] b) throws IOException {
        int n = 0;
        while (n < b.length) {
            int r = in.read(b, n, b.length - n);
            if (r < 0) return false;
            n += r;
        }
        return true;
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static String str(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static String cstr(byte[] b) {
        int end = 0;
        while (end < b.length && b[end] != 0) end++;
        return new String(b, 0, end, StandardCharsets.UTF_8);
    }

    private static long num(byte[] b, int off, int len) {
        if ((b[off] & 0x80) != 0) {
            long v = 0;
            for (int i = 1; i < len; i++) v = (v << 8) | (b[off + i] & 0xFF);
            return v;
        }
        long v = 0;
        for (int i = off; i < off + len; i++) {
            int c = b[i];
            if (c == 0 || c == ' ') {
                if (v == 0 && i == off) continue;
                break;
            }
            if (c < '0' || c > '7') break;
            v = v * 8 + (c - '0');
        }
        return v;
    }

    private static byte[] readData(InputStream in, long size) throws IOException {
        if (size > 1024 * 1024) throw new IOException("tar header block too large");
        byte[] d = new byte[(int) size];
        int n = 0;
        while (n < d.length) {
            int r = in.read(d, n, d.length - n);
            if (r < 0) throw new IOException("unexpected end of archive");
            n += r;
        }
        skip(in, (512 - (size % 512)) % 512);
        return d;
    }

    private static String[] parsePax(byte[] data) {
        String[] out = new String[2];
        String s = new String(data, StandardCharsets.UTF_8);
        for (String line : s.split("\n")) {
            int sp = line.indexOf(' ');
            int eq = line.indexOf('=');
            if (sp < 0 || eq < sp) continue;
            String k = line.substring(sp + 1, eq);
            String v = line.substring(eq + 1);
            if (k.equals("path")) out[0] = v;
            else if (k.equals("linkpath")) out[1] = v;
        }
        return out;
    }

    private static void copy(InputStream in, OutputStream out, long size) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long left = size;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) throw new IOException("unexpected end of archive");
            out.write(buf, 0, r);
            left -= r;
        }
    }

    private static void skip(InputStream in, long n) throws IOException {
        byte[] buf = new byte[8192];
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) throw new IOException("unexpected end of archive");
            left -= r;
        }
    }
}
