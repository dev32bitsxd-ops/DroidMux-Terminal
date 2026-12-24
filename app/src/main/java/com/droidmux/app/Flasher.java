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
                    size = s.length();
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
                case "windows":
                    windows(ctx, con, rest);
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
        try {
            openDevices(ctx, con, only, slots);
            Slot s = pick(con, slots);
            if (s == null) {
                con.print(I18n.t("flash.cancelled_nothing"));
                return;
            }
            flashImage(ctx, con, s.u, img, img.file.getName(), verify, dry, false);
        } finally {
            closeAll(slots);
            guard.release();
        }
    }

    /**
     * Everything from the capacity check to the final verify, for a drive that is already chosen and open.
     * Returns true when the image was written (and verified, unless that was switched off).
     */
    private static boolean flashImage(Context ctx, DmCommands.Console con, UsbMass u, Image img, String shownName,
                                      boolean verify, boolean dry, boolean fixGpt) {
        File backup = null;
        boolean started = false;
        try {
            long devSize = u.sizeBytes();
            if (img.size > devSize) {
                con.print(I18n.t("flash.too_big", size(img.size), size(devSize)));
                return false;
            }
            boolean table = hasPartitionTable(u);

            File dir = new File(WinFs.userDir(ctx), "flash-backup");
            con.print(I18n.t("flash.summary", shownName, img.sizeText(), u.label(),
                    String.format(Locale.US, "%04x:%04x", u.vendorId(), u.productId()),
                    I18n.t(verify ? "flash.yes" : "flash.no"), "C:\\DroidMux\\flash-backup"));
            if (dry) {
                con.print(I18n.t("flash.dry_done"));
                return false;
            }

            List<String> extras = new ArrayList<>();
            if (devSize > BIG_DEVICE) extras.add(I18n.t("flash.extra_big", size(devSize)));
            if (table) extras.add(I18n.t("flash.extra_table"));
            if (img.size >= 0 && !img.approx && img.size < TINY_IMAGE) extras.add(I18n.t("flash.extra_tiny", size(img.size)));
            if (!confirm(con, u, extras)) {
                con.print(I18n.t("flash.cancelled_nothing"));
                return false;
            }
            DLog.i("flash-audit", "confirmed write image=" + shownName + " device=" + u.label()
                    + " vidpid=" + String.format(Locale.US, "%04x:%04x", u.vendorId(), u.productId()) + " verify=" + verify);

            backup = backupFirst(ctx, con, u, dir, shownName);
            if (backup == null) return false;

            started = true;
            String digest = writeImage(con, u, img);
            if (digest == null) {
                interrupted(con, backup);
                return false;
            }
            u.syncCache();
            if (verify) {
                String back = hashDevice(con, u, lastTotal, I18n.t("flash.verb_verify"));
                if (back == null) {
                    interrupted(con, backup);
                    return false;
                }
                if (!back.equals(digest)) {
                    DLog.e("flash-audit", "verify FAILED", null);
                    con.print(I18n.t("flash.verify_fail", winPath(backup)));
                    return false;
                }
                con.print(I18n.t("flash.verify_ok", digest.substring(0, 16)));
            }
            if (fixGpt) relocateGpt(con, u);
            DLog.i("flash-audit", "write finished bytes=" + lastTotal);
            con.print(I18n.t("flash.write_done", size(lastTotal)));
            con.print(I18n.t("flash.finished_hint"));
            return true;
        } catch (IOException e) {
            DLog.e("flash-audit", "write error", e);
            con.print(I18n.t("flash.write_error", String.valueOf(e.getMessage())));
            if (started && backup != null) con.print(I18n.t("flash.interrupted", winPath(backup)));
            return false;
        }
    }

    // ------------------------------------------------------------------ Windows installer

    private static String shared(File f) {
        String p = f.getAbsolutePath();
        String root = "/storage/emulated/0";
        if (p.equals(root)) return "/sdcard";
        if (p.startsWith(root + "/")) return "/sdcard" + p.substring(root.length());
        return null;
    }

    private static Map<String, Long> readMeta(File f) throws IOException {
        Map<String, Long> m = new HashMap<>();
        for (String line : I18n.readText(f).split("\n")) {
            int i = line.indexOf('=');
            if (i <= 0) continue;
            try {
                m.put(line.substring(0, i).trim(), Long.parseLong(line.substring(i + 1).trim()));
            } catch (NumberFormatException ignored) {
                // a text value such as the boot file name
            }
        }
        return m;
    }

    private static void copyAsset(Context ctx, String name, File dest) throws IOException {
        try (InputStream in = ctx.getAssets().open(name); FileOutputStream out = new FileOutputStream(dest)) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        }
    }

    /**
     * droidmux-flash windows: builds a GPT + FAT32 installer image from a Windows ISO inside the main Linux distro
     * (win-build.sh), then writes it with the normal safeguards. UEFI only.
     */
    private static void windows(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        boolean verify = !args.contains("--no-verify");
        boolean dry = args.contains("--dry-run");
        int only = deviceFlag(args);
        List<String> pos = positional(args);
        if (only < 0 || pos.size() != 1) {
            con.print(I18n.t("flash.usage_windows"));
            return;
        }
        File iso = WinFs.resolve(ctx, con.cwd(), pos.get(0));
        if (!iso.isFile()) throw new IOException(I18n.t("flash.not_found", iso.getPath()));
        if (!iso.getName().toLowerCase(Locale.ROOT).endsWith(".iso")) throw new IOException(I18n.t("flash.win_not_iso"));
        Distro d = AlpineManager.mainDistro(ctx);
        if (d == null) {
            con.print(I18n.t("flash.win_no_distro"));
            return;
        }
        File work = new File(WinFs.userDir(ctx), "flash-work");
        String gIso = shared(iso);
        String gWork = shared(work);
        if (gIso == null || gWork == null) {
            con.print(I18n.t("flash.win_path"));
            return;
        }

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
            if (u.blockSize != 512) {
                con.print(I18n.t("flash.win_block", u.blockSize));
                return;
            }
            WinFs.deleteTree(work);
            if (!work.mkdirs()) throw new IOException(I18n.t("flash.no_dir", work.getPath()));
            copyAsset(ctx, "win-build.sh", new File(work, "build.sh"));
            DLog.i("flash-audit", "windows mode iso=" + iso.getName() + " distro=" + d.id + " device=" + u.label());

            con.print(I18n.t("flash.win_intro", d.label));
            int rc = con.runLinux(d, Arrays.asList("sh", gWork + "/build.sh", "check", gIso, gWork));
            if (rc != 0 || con.cancelled()) {
                con.print(I18n.t("flash.win_check_failed"));
                return;
            }
            Map<String, Long> meta = readMeta(new File(work, "win.meta"));
            Long image = meta.get("image_bytes");
            Long need = meta.get("need_bytes");
            if (image == null || need == null) throw new IOException(I18n.t("flash.win_check_failed"));
            long free = work.getUsableSpace();
            if (free < need) {
                con.print(I18n.t("flash.win_no_space", size(need), size(free)));
                return;
            }
            if (image > u.sizeBytes()) {
                con.print(I18n.t("flash.too_big", size(image), size(u.sizeBytes())));
                return;
            }
            con.print(I18n.t("flash.win_plan", size(image), size(need)));
            if (dry) {
                con.print(I18n.t("flash.dry_done"));
                return;
            }

            rc = con.runLinux(d, Arrays.asList("sh", gWork + "/build.sh", "build", gIso, gWork));
            File imgFile = new File(work, "windows.img");
            if (rc != 0 || con.cancelled() || !imgFile.isFile()) {
                con.print(I18n.t("flash.win_build_failed"));
                return;
            }
            Image img = new Image(imgFile);
            if (flashImage(ctx, con, u, img, iso.getName(), verify, false, true)) con.print(I18n.t("flash.win_boot_hint"));
        } finally {
            closeAll(slots);
            guard.release();
            WinFs.deleteTree(work);
        }
    }

    // ------------------------------------------------------------------ GPT backup header

    private static long le(byte[] b, int off, int n) {
        long v = 0;
        for (int i = n - 1; i >= 0; i--) v = (v << 8) | (b[off + i] & 0xFFL);
        return v;
    }

    private static void putLe(byte[] b, int off, int n, long v) {
        for (int i = 0; i < n; i++) b[off + i] = (byte) (v >>> (8 * i));
    }

    private static void headerCrc(byte[] h, int hsz) {
        putLe(h, 16, 4, 0);
        java.util.zip.CRC32 c = new java.util.zip.CRC32();
        c.update(h, 0, hsz);
        putLe(h, 16, 4, c.getValue());
    }

    /**
     * The installer image carries its backup GPT at the end of the image, which is in the middle of a bigger drive.
     * Moves it to the last sectors of the drive (what a partitioning tool would do). Never fatal: the primary GPT
     * already works on its own.
     */
    private static void relocateGpt(DmCommands.Console con, UsbMass u) {
        try {
            int bs = u.blockSize;
            byte[] h = new byte[bs];
            u.read(1, 1, h, 0);
            if (h[0] != 'E' || h[1] != 'F' || h[2] != 'I' || h[3] != ' ' || h[4] != 'P' || h[5] != 'A' || h[6] != 'R' || h[7] != 'T') {
                con.print(I18n.t("flash.win_gpt_failed", "no GPT header"));
                return;
            }
            long last = u.blocks - 1;
            long alt = le(h, 32, 8);
            if (alt == last) return;
            long entriesLba = le(h, 72, 8);
            int num = (int) le(h, 80, 4);
            int esz = (int) le(h, 84, 4);
            int hsz = (int) le(h, 12, 4);
            long arrBytes = (long) num * esz;
            if (num <= 0 || esz < 128 || arrBytes > UsbMass.CHUNK || hsz < 92 || hsz > bs) {
                con.print(I18n.t("flash.win_gpt_failed", "unexpected GPT layout"));
                return;
            }
            int arrBlocks = (int) ((arrBytes + bs - 1) / bs);
            long newEntries = last - arrBlocks;
            long newLastUsable = newEntries - 1;
            if (alt >= newEntries) {
                con.print(I18n.t("flash.win_gpt_failed", "drive too small"));
                return;
            }
            byte[] arr = new byte[arrBlocks * bs];
            u.read(entriesLba, arrBlocks, arr, 0);
            for (int i = 0; i < num; i++) {
                boolean used = false;
                for (int k = 0; k < 16; k++) if (arr[i * esz + k] != 0) used = true;
                if (used && le(arr, i * esz + 40, 8) > newLastUsable) {
                    con.print(I18n.t("flash.win_gpt_failed", "partition reaches the end of the drive"));
                    return;
                }
            }
            byte[] b = h.clone();
            putLe(b, 24, 8, last);
            putLe(b, 32, 8, 1);
            putLe(b, 48, 8, newLastUsable);
            putLe(b, 72, 8, newEntries);
            headerCrc(b, hsz);
            putLe(h, 32, 8, last);
            putLe(h, 48, 8, newLastUsable);
            headerCrc(h, hsz);
            u.write(newEntries, arrBlocks, arr, 0);
            u.write(last, 1, b, 0);
            u.write(1, 1, h, 0);
            u.syncCache();
            DLog.i("flash-audit", "backup GPT moved to LBA " + last);
            con.print(I18n.t("flash.win_gpt_moved"));
        } catch (IOException e) {
            DLog.e("flash-audit", "gpt relocation failed", e);
            con.print(I18n.t("flash.win_gpt_failed", String.valueOf(e.getMessage())));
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
