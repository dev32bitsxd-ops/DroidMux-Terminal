package com.droidmux.app;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.os.PowerManager;

import org.tukaani.xz.SeekableFileInputStream;
import org.tukaani.xz.SeekableXZInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * droidmux-flash: writes disk images to USB flash drives and SD card readers.
 * Never touches internal storage: only devices that identify as USB mass storage are offered. Every write is
 * preceded by a backup of the first 16 MiB and a typed confirmation, and there is no switch to skip either.
 */
final class Flasher {
    private static final long BACKUP_BYTES = 16L * 1024 * 1024;
    private static final long BIG_DEVICE = 256L * 1024 * 1024 * 1024;
    private static final long TINY_IMAGE = 1024L * 1024;
    private static final int BUF = 1 << 20;

    private Flasher() {
    }

    // ------------------------------------------------------------------ helpers

    static String size(long b) {
        if (b < 1024) return b + " B";
        String[] u = {"KiB", "MiB", "GiB", "TiB", "PiB"};
        double v = b;
        int i = -1;
        do {
            v /= 1024;
            i++;
        } while (v >= 1024 && i < u.length - 1);
        return String.format(Locale.US, "%.1f %s", v, u[i]);
    }

    private static String hex(byte[] d) {
        StringBuilder sb = new StringBuilder();
        for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        return sb.toString();
    }

    private static MessageDigest sha() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    private static int readFully(InputStream in, byte[] b) throws IOException {
        int n = 0;
        while (n < b.length) {
            int r = in.read(b, n, b.length - n);
            if (r < 0) break;
            n += r;
        }
        return n;
    }

    private static int bufFor(UsbMass u) {
        return Math.max(u.blockSize, (BUF / u.blockSize) * u.blockSize);
    }

    private static final class Slot {
        final int no;
        final UsbMass u;

        Slot(int no, UsbMass u) {
            this.no = no;
            this.u = u;
        }
    }

    /** Throttled progress line. */
    private static final class Meter {
        final DmCommands.Console con;
        final String verb;
        final long total;
        final long start = System.currentTimeMillis();
        long last;

        Meter(DmCommands.Console con, String verb, long total) {
            this.con = con;
            this.verb = verb;
            this.total = total;
        }

        void update(long done, boolean force) {
            long now = System.currentTimeMillis();
            if (!force && now - last < 500) return;
            last = now;
            double secs = Math.max(0.001, (now - start) / 1000.0);
            String speed = size((long) (done / secs)) + "/s";
            if (total > 0) {
                con.progress(I18n.t("flash.progress", verb, size(done), size(total),
                        Math.min(100, (int) (done * 100 / total)), speed));
            } else {
                con.progress(I18n.t("flash.progress_unknown", verb, size(done), speed));
            }
        }
    }

    // ------------------------------------------------------------------ image file

    private static final class Image {
        final File file;
        final int kind; // 0 raw, 1 gzip, 2 xz
        long size = -1;
        boolean approx;

        Image(File f) throws IOException {
            file = f;
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (n.endsWith(".zip")) throw new IOException(I18n.t("flash.zip"));
            kind = n.endsWith(".xz") ? 2 : n.endsWith(".gz") ? 1 : 0;
            if (!f.isFile()) throw new IOException(I18n.t("flash.not_found", f.getPath()));
            if (kind == 0) {
                size = f.length();
            } else if (kind == 2) {
                try (SeekableXZInputStream s = new SeekableXZInputStream(new SeekableFileInputStream(f))) {
                    size = s.getUncompressedSize();
                }
            } else {
                // The gzip trailer holds the size modulo 4 GiB: a hint, never smaller than the truth only if it is non-zero.
                try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
                    if (r.length() >= 4) {
                        r.seek(r.length() - 4);
                        byte[] b = new byte[4];
                        r.readFully(b);
                        long v = (b[0] & 0xFFL) | ((b[1] & 0xFFL) << 8) | ((b[2] & 0xFFL) << 16) | ((b[3] & 0xFFL) << 24);
                        if (v > 0) size = v;
                    }
                }
                approx = true;
            }
            if (size == 0) throw new IOException(I18n.t("flash.empty_image"));
        }

        InputStream open() throws IOException {
            switch (kind) {
                case 1:
                    return new GZIPInputStream(new BufferedInputStream(new FileInputStream(file), 1 << 16), 1 << 16);
                case 2:
                    return new SeekableXZInputStream(new SeekableFileInputStream(file));
                default:
                    return new BufferedInputStream(new FileInputStream(file), 1 << 16);
            }
        }

        String sizeText() {
            if (size < 0) return "?";
            return (approx ? "~" : "") + size(size);
        }
    }

    // ------------------------------------------------------------------ entry point

    static void command(Context ctx, DmCommands.Console con, List<String> args) {
        String sub = args.isEmpty() ? "help" : args.get(0).toLowerCase(Locale.ROOT);
        List<String> rest = args.isEmpty() ? new ArrayList<String>() : new ArrayList<>(args.subList(1, args.size()));
        try {
            switch (sub) {
                case "list":
                    list(ctx, con);
                    break;
                case "write":
                    write(ctx, con, rest);
                    break;
                case "verify":
                    verify(ctx, con, rest);
                    break;
                case "restore":
                    restore(ctx, con, rest);
                    break;
                default:
                    con.print(I18n.t("flash.help"));
                    break;
            }
        } catch (IOException e) {
            DLog.e("flash-audit", "failed: " + e.getMessage(), e);
            con.print(I18n.t("flash.error", String.valueOf(e.getMessage())));
        } catch (RuntimeException e) {
            DLog.e("flash-audit", "crashed", e);
            con.print(I18n.t("flash.error", e.toString()));
        }
    }

    // ------------------------------------------------------------------ device selection

    private static void openDevices(Context ctx, DmCommands.Console con, int only, List<Slot> out) {
        List<UsbDevice> devs = UsbMass.find(ctx);
        if (devs.isEmpty()) {
            con.print(I18n.t("flash.no_device"));
            return;
        }
        if (only > devs.size()) {
            con.print(I18n.t("flash.bad_device_no", only));
            return;
        }
        for (int i = 0; i < devs.size(); i++) {
            int no = i + 1;
            if (only > 0 && only != no) continue;
            UsbDevice d = devs.get(i);
            con.print(I18n.t("flash.permission", no));
            if (!UsbMass.permission(ctx, d, 60000)) {
                con.print(I18n.t("flash.denied", no));
                continue;
            }
            try {
                out.add(new Slot(no, UsbMass.open(ctx, d)));
            } catch (IOException e) {
                con.print(I18n.t("flash.open_failed", no, String.valueOf(e.getMessage())));
            }
        }
    }

    private static void closeAll(List<Slot> slots) {
        for (Slot s : slots) s.u.close();
    }

    private static String row(Slot s) {
        return I18n.t("flash.row", s.no, s.u.label(), s.u.vendorId(), s.u.productId());
    }

    private static Slot pick(DmCommands.Console con, List<Slot> slots) {
        if (slots.isEmpty()) return null;
        if (slots.size() == 1) return slots.get(0);
        for (Slot s : slots) con.print(row(s));
        String a = con.ask(I18n.t("flash.pick"));
        if (a == null || a.trim().isEmpty()) return null;
        try {
            int n = Integer.parseInt(a.trim());
            for (Slot s : slots) if (s.no == n) return s;
        } catch (NumberFormatException ignored) {
            // falls through
        }
        con.print(I18n.t("flash.bad_pick"));
        return null;
    }

    /** Parses "--device N"; returns 0 when absent, -1 when malformed. */
    private static int deviceFlag(List<String> args) {
        int i = args.indexOf("--device");
        if (i < 0) return 0;
        if (i + 1 >= args.size()) return -1;
        try {
            int n = Integer.parseInt(args.get(i + 1));
            return n > 0 ? n : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static List<String> positional(List<String> args) {
        List<String> p = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("--device")) {
                i++;
            } else if (!a.startsWith("--")) {
                p.add(a);
            }
        }
        return p;
    }

    // ------------------------------------------------------------------ list

    private static void list(Context ctx, DmCommands.Console con) {
        List<Slot> slots = new ArrayList<>();
        try {
            openDevices(ctx, con, 0, slots);
            for (Slot s : slots) con.print(row(s));
            if (!slots.isEmpty()) con.print(I18n.t("flash.eject_hint"));
        } finally {
            closeAll(slots);
        }
    }

    // ------------------------------------------------------------------ guards: wake lock and service

    private static final class Guard {
        private final Context ctx;
        private PowerManager.WakeLock wl;
        private final boolean stopService;

        Guard(Context ctx) {
            this.ctx = ctx;
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "droidmux:flash");
                wl.acquire(4 * 60 * 60 * 1000L);
            }
            stopService = !new Prefs(ctx).keepAlive();
            KeepAliveService.start(ctx);
        }

        void release() {
            if (wl != null && wl.isHeld()) wl.release();
            if (stopService) KeepAliveService.stop(ctx);
        }
    }

    // ------------------------------------------------------------------ confirmation

    private static boolean confirm(DmCommands.Console con, UsbMass u, List<String> extras) {
        con.print(I18n.t("flash.warning"));
        String a = con.ask(I18n.t("flash.type_name", u.name()));
        if (a == null || !a.trim().equals(u.name())) {
            con.print(I18n.t("flash.mismatch"));
            return false;
        }
        if (!extras.isEmpty()) {
            for (String x : extras) con.print(x);
            String b = con.ask(I18n.t("flash.type_erase"));
            if (b == null || !b.trim().equals("ERASE")) {
                con.print(I18n.t("flash.mismatch"));
                return false;
            }
        }
        return true;
    }

    private static boolean hasPartitionTable(UsbMass u) throws IOException {
        byte[] b = new byte[u.blockSize];
        u.read(0, 1, b, 0);
        return u.blockSize >= 512 && (b[510] & 0xFF) == 0x55 && (b[511] & 0xFF) == 0xAA;
    }

    // ------------------------------------------------------------------ write

    private static void write(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        boolean verify = !args.contains("--no-verify");
        boolean dry = args.contains("--dry-run");
        int only = deviceFlag(args);
        List<String> pos = positional(args);
        if (only < 0 || pos.size() != 1) {
            con.print(I18n.t("flash.usage_write"));
            return;
        }
        Image img = new Image(WinFs.resolve(ctx, con.cwd(), pos.get(0)));

        Guard guard = new Guard(ctx);
        List<Slot> slots = new ArrayList<>();
        File backup = null;
        boolean started = false;
        try {
            openDevices(ctx, con, only, slots);
            Slot s = pick(con, slots);
            if (s == null) {
                con.print(I18n.t("flash.cancelled_nothing"));
                return;
            }
            UsbMass u = s.u;
            long devSize = u.sizeBytes();
            if (img.size > devSize) {
                con.print(I18n.t("flash.too_big", size(img.size), size(devSize)));
                return;
            }
            boolean table = hasPartitionTable(u);

            File dir = new File(WinFs.userDir(ctx), "flash-backup");
            con.print(I18n.t("flash.summary", img.file.getName(), img.sizeText(), u.label(),
                    String.format(Locale.US, "%04x:%04x", u.vendorId(), u.productId()),
                    I18n.t(verify ? "flash.yes" : "flash.no"), "C:\\DroidMux\\flash-backup"));
            if (dry) {
                con.print(I18n.t("flash.dry_done"));
                return;
            }

            List<String> extras = new ArrayList<>();
            if (devSize > BIG_DEVICE) extras.add(I18n.t("flash.extra_big", size(devSize)));
            if (table) extras.add(I18n.t("flash.extra_table"));
            if (img.size >= 0 && !img.approx && img.size < TINY_IMAGE) extras.add(I18n.t("flash.extra_tiny", size(img.size)));
            if (!confirm(con, u, extras)) {
                con.print(I18n.t("flash.cancelled_nothing"));
                return;
            }
            DLog.i("flash-audit", "confirmed write image=" + img.file.getName() + " device=" + u.label()
                    + " vidpid=" + String.format(Locale.US, "%04x:%04x", u.vendorId(), u.productId()) + " verify=" + verify);

            backup = backupFirst(ctx, con, u, dir, img.file.getName());
            if (backup == null) return;

            started = true;
            String digest = writeImage(con, u, img);
            if (digest == null) {
                interrupted(con, backup);
                return;
            }
            u.syncCache();
            if (verify) {
                String back = hashDevice(con, u, lastTotal, I18n.t("flash.verb_verify"));
                if (back == null) {
                    interrupted(con, backup);
                    return;
                }
                if (!back.equals(digest)) {
                    DLog.e("flash-audit", "verify FAILED", null);
                    con.print(I18n.t("flash.verify_fail", winPath(backup)));
                    return;
                }
                con.print(I18n.t("flash.verify_ok", digest.substring(0, 16)));
            }
            DLog.i("flash-audit", "write finished bytes=" + lastTotal);
            con.print(I18n.t("flash.write_done", size(lastTotal)));
            con.print(I18n.t("flash.finished_hint"));
        } catch (IOException e) {
            DLog.e("flash-audit", "write error", e);
            con.print(I18n.t("flash.write_error", String.valueOf(e.getMessage())));
            if (started && backup != null) con.print(I18n.t("flash.interrupted", winPath(backup)));
        } finally {
            closeAll(slots);
            guard.release();
        }
    }

    private static long lastTotal;

    private static void interrupted(DmCommands.Console con, File backup) {
        DLog.i("flash-audit", "interrupted by user");
        con.print(I18n.t("flash.interrupted", winPath(backup)));
    }

    private static String winPath(File f) {
        String p = f.getPath();
        String root = "/storage/emulated/0";
        if (p.startsWith(root)) return "C:" + p.substring(root.length()).replace('/', '\\');
        return p;
    }

    /** Streams the image onto the device. Returns the SHA-256 of what was written, or null if cancelled. */
    private static String writeImage(DmCommands.Console con, UsbMass u, Image img) throws IOException {
        long devSize = u.sizeBytes();
        byte[] buf = new byte[bufFor(u)];
        MessageDigest md = sha();
        Meter m = new Meter(con, I18n.t("flash.verb_write"), img.size);
        long total = 0;
        long lba = 0;
        int chunkBlocks = UsbMass.CHUNK / u.blockSize;
        try (InputStream in = img.open()) {
            while (true) {
                if (con.cancelled()) return null;
                int n = readFully(in, buf);
                if (n <= 0) break;
                if (total + n > devSize) throw new IOException(I18n.t("flash.overflow"));
                int blocks = (n + u.blockSize - 1) / u.blockSize;
                if (blocks * u.blockSize > n) Arrays.fill(buf, n, blocks * u.blockSize, (byte) 0);
                md.update(buf, 0, n);
                int done = 0;
                while (done < blocks) {
                    int c = Math.min(chunkBlocks, blocks - done);
                    u.write(lba + done, c, buf, done * u.blockSize);
                    done += c;
                }
                lba += blocks;
                total += n;
                m.update(total, false);
                if (n < buf.length) break;
            }
        }
        m.update(total, true);
        con.print("");
        lastTotal = total;
        return hex(md.digest());
    }

    /** SHA-256 of the first {@code bytes} bytes of the device, or null if cancelled. */
    private static String hashDevice(DmCommands.Console con, UsbMass u, long bytes, String verb) throws IOException {
        byte[] buf = new byte[bufFor(u)];
        MessageDigest md = sha();
        Meter m = new Meter(con, verb, bytes);
        long done = 0;
        long lba = 0;
        int chunkBlocks = UsbMass.CHUNK / u.blockSize;
        while (done < bytes) {
            if (con.cancelled()) return null;
            long want = Math.min(buf.length, bytes - done);
            int blocks = (int) ((want + u.blockSize - 1) / u.blockSize);
            int got = 0;
            while (got < blocks) {
                int c = Math.min(chunkBlocks, blocks - got);
                u.read(lba + got, c, buf, got * u.blockSize);
                got += c;
            }
            md.update(buf, 0, (int) want);
            lba += blocks;
            done += want;
            m.update(done, false);
        }
        m.update(done, true);
        con.print("");
        return hex(md.digest());
    }

    // ------------------------------------------------------------------ backup and restore

    /** Saves the first 16 MiB of the device. Returns the .bin file, or null (after telling the user) on failure. */
    private static File backupFirst(Context ctx, DmCommands.Console con, UsbMass u, File dir, String imageName) {
        long bytes = Math.min(BACKUP_BYTES, u.sizeBytes());
        bytes = (bytes / u.blockSize) * u.blockSize;
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String base = u.name().replaceAll("[^A-Za-z0-9._-]", "_") + "-" + stamp;
        File bin = new File(dir, base + ".bin");
        File txt = new File(dir, base + ".txt");
        con.print(I18n.t("flash.backup_start", size(bytes)));
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(I18n.t("flash.no_dir", dir.getPath()));
            if (dir.getUsableSpace() < bytes + (1 << 20)) throw new IOException(I18n.t("flash.no_space"));
            byte[] buf = new byte[bufFor(u)];
            int chunkBlocks = UsbMass.CHUNK / u.blockSize;
            Meter m = new Meter(con, I18n.t("flash.verb_backup"), bytes);
            long done = 0;
            long lba = 0;
            try (FileOutputStream fo = new FileOutputStream(bin)) {
                while (done < bytes) {
                    if (con.cancelled()) {
                        fo.close();
                        bin.delete();
                        con.print("");
                        con.print(I18n.t("flash.cancelled_nothing"));
                        return null;
                    }
                    long want = Math.min(buf.length, bytes - done);
                    int blocks = (int) (want / u.blockSize);
                    int got = 0;
                    while (got < blocks) {
                        int c = Math.min(chunkBlocks, blocks - got);
                        u.read(lba + got, c, buf, got * u.blockSize);
                        got += c;
                    }
                    fo.write(buf, 0, (int) want);
                    lba += blocks;
                    done += want;
                    m.update(done, false);
                }
                fo.flush();
                fo.getFD().sync();
            }
            m.update(done, true);
            con.print("");
            if (bin.length() != bytes) throw new IOException(I18n.t("flash.backup_short"));
            String meta = "name=" + u.name() + "\n"
                    + "vidpid=" + String.format(Locale.US, "%04x:%04x", u.vendorId(), u.productId()) + "\n"
                    + "device_bytes=" + u.sizeBytes() + "\n"
                    + "block_size=" + u.blockSize + "\n"
                    + "backup_bytes=" + bytes + "\n"
                    + "created=" + stamp + "\n"
                    + "image=" + imageName + "\n";
            try (FileOutputStream fo = new FileOutputStream(txt)) {
                fo.write(meta.getBytes(StandardCharsets.UTF_8));
                fo.getFD().sync();
            }
        } catch (IOException e) {
            bin.delete();
            txt.delete();
            DLog.e("flash-audit", "backup failed", e);
            con.print(I18n.t("flash.backup_failed", String.valueOf(e.getMessage())));
            return null;
        }
        DLog.i("flash-audit", "backup saved " + bin.getPath());
        con.print(I18n.t("flash.backup_saved", winPath(bin)));
        return bin;
    }

    private static void restore(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        int only = deviceFlag(args);
        List<String> pos = positional(args);
        if (only < 0 || pos.size() != 1) {
            con.print(I18n.t("flash.usage_restore"));
            return;
        }
        File bin = WinFs.resolve(ctx, con.cwd(), pos.get(0));
        if (!bin.isFile()) throw new IOException(I18n.t("flash.not_found", bin.getPath()));
        String n = bin.getName();
        File txt = new File(bin.getParentFile(), (n.endsWith(".bin") ? n.substring(0, n.length() - 4) : n) + ".txt");
        if (!txt.isFile()) throw new IOException(I18n.t("flash.sidecar_missing", txt.getName()));
        Map<String, String> meta = new HashMap<>();
        for (String line : I18n.readText(txt).split("\n")) {
            int i = line.indexOf('=');
            if (i > 0) meta.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
        }
        long devBytes;
        int blockSize;
        long bytes;
        try {
            devBytes = Long.parseLong(meta.get("device_bytes"));
            blockSize = Integer.parseInt(meta.get("block_size"));
            bytes = Long.parseLong(meta.get("backup_bytes"));
        } catch (NumberFormatException | NullPointerException e) {
            throw new IOException(I18n.t("flash.sidecar_bad", txt.getName()));
        }
        if (bin.length() != bytes || bytes % blockSize != 0) throw new IOException(I18n.t("flash.sidecar_bad", txt.getName()));

        Guard guard = new Guard(ctx);
        List<Slot> slots = new ArrayList<>();
        try {
            openDevices(ctx, con, only, slots);
            Slot s = pick(con, slots);
            if (s == null) {
                con.print(I18n.t("flash.cancelled_nothing"));
                return;
            }
            UsbMass u = s.u;
            if (u.sizeBytes() != devBytes || u.blockSize != blockSize) {
                con.print(I18n.t("flash.size_mismatch", size(devBytes), size(u.sizeBytes())));
                return;
            }
            con.print(I18n.t("flash.restore_summary", bin.getName(), size(bytes), u.label()));
            if (!confirm(con, u, new ArrayList<String>())) {
                con.print(I18n.t("flash.cancelled_nothing"));
                return;
            }
            DLog.i("flash-audit", "confirmed restore " + bin.getName() + " device=" + u.label());
            byte[] buf = new byte[bufFor(u)];
            int chunkBlocks = UsbMass.CHUNK / u.blockSize;
            Meter m = new Meter(con, I18n.t("flash.verb_restore"), bytes);
            long done = 0;
            long lba = 0;
            try (InputStream in = new BufferedInputStream(new FileInputStream(bin), 1 << 16)) {
                while (done < bytes) {
                    if (con.cancelled()) {
                        con.print("");
                        con.print(I18n.t("flash.restore_cancelled"));
                        return;
                    }
                    int want = (int) Math.min(buf.length, bytes - done);
                    byte[] part = want == buf.length ? buf : new byte[want];
                    if (readFully(in, part) != want) throw new IOException(I18n.t("flash.backup_short"));
                    int blocks = want / u.blockSize;
                    int w = 0;
                    while (w < blocks) {
                        int c = Math.min(chunkBlocks, blocks - w);
                        u.write(lba + w, c, part, w * u.blockSize);
                        w += c;
                    }
                    lba += blocks;
                    done += want;
                    m.update(done, false);
                }
            }
            m.update(done, true);
            con.print("");
            u.syncCache();
            DLog.i("flash-audit", "restore finished");
            con.print(I18n.t("flash.restore_done"));
        } finally {
            closeAll(slots);
            guard.release();
        }
    }

    // ------------------------------------------------------------------ verify an existing drive against an image

    private static void verify(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        int only = deviceFlag(args);
        List<String> pos = positional(args);
        if (only < 0 || pos.size() != 1) {
            con.print(I18n.t("flash.usage_verify"));
            return;
        }
        Image img = new Image(WinFs.resolve(ctx, con.cwd(), pos.get(0)));
        Guard guard = new Guard(ctx);
        List<Slot> slots = new ArrayList<>();
        try {
            openDevices(ctx, con, only, slots);
            Slot s = pick(con, slots);
            if (s == null) {
                con.print(I18n.t("flash.cancelled_nothing"));
                return;
            }
            UsbMass u = s.u;
            MessageDigest md = sha();
            long total = 0;
            Meter m = new Meter(con, I18n.t("flash.verb_image"), img.size);
            byte[] buf = new byte[BUF];
            try (InputStream in = img.open()) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (con.cancelled()) {
                        con.print("");
                        con.print(I18n.t("flash.cancelled_nothing"));
                        return;
                    }
                    md.update(buf, 0, n);
                    total += n;
                    m.update(total, false);
                }
            }
            m.update(total, true);
            con.print("");
            if (total > u.sizeBytes()) {
                con.print(I18n.t("flash.too_big", size(total), size(u.sizeBytes())));
                return;
            }
            String want = hex(md.digest());
            String have = hashDevice(con, u, total, I18n.t("flash.verb_verify"));
            if (have == null) {
                con.print(I18n.t("flash.cancelled_nothing"));
            } else if (have.equals(want)) {
                con.print(I18n.t("flash.verify_same", size(total)));
            } else {
                con.print(I18n.t("flash.verify_differs"));
            }
        } finally {
            closeAll(slots);
            guard.release();
        }
    }
}
