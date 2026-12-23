package com.droidmux.app;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A USB flash drive or card reader, driven with the USB mass-storage "bulk-only" protocol (SCSI commands over
 * USB bulk endpoints). Android gives apps no raw block access, so this is how DroidMux reads and writes whole
 * devices. Only used by droidmux-flash; nothing here is exposed to other apps.
 */
final class UsbMass implements Closeable {
    private static final String ACTION = "com.droidmux.id.USB_PERMISSION";
    private static final int TIMEOUT = 20000;
    /** Some Android versions limit a single bulkTransfer; a SCSI data stage is split into pieces of this size. */
    private static final int MAX_XFER = 16384;
    /** Bytes moved by one READ/WRITE command. */
    static final int CHUNK = 65536;

    final UsbDevice device;
    private final UsbDeviceConnection conn;
    private final UsbInterface iface;
    private final UsbEndpoint in;
    private final UsbEndpoint out;
    private int tag = 1;
    private int residue;

    int blockSize;
    long blocks;
    private String vendor = "";
    private String product = "";

    private UsbMass(UsbDevice d, UsbDeviceConnection c, UsbInterface f, UsbEndpoint in, UsbEndpoint out) {
        this.device = d;
        this.conn = c;
        this.iface = f;
        this.in = in;
        this.out = out;
    }

    // ------------------------------------------------------------------ discovery and permission

    private static UsbInterface massInterface(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            if (f.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE && f.getInterfaceSubclass() == 6
                    && f.getInterfaceProtocol() == 0x50) return f;
        }
        return null;
    }

    static List<UsbDevice> find(Context c) {
        List<UsbDevice> out = new ArrayList<>();
        UsbManager m = (UsbManager) c.getSystemService(Context.USB_SERVICE);
        if (m == null) return out;
        for (UsbDevice d : m.getDeviceList().values()) if (massInterface(d) != null) out.add(d);
        return out;
    }

    /** Asks Android for permission (a dialog the user answers) and waits. */
    static boolean permission(Context c, UsbDevice d, long timeoutMs) {
        final UsbManager m = (UsbManager) c.getSystemService(Context.USB_SERVICE);
        if (m == null) return false;
        if (m.hasPermission(d)) return true;
        final CountDownLatch latch = new CountDownLatch(1);
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                latch.countDown();
            }
        };
        c.registerReceiver(r, new IntentFilter(ACTION));
        try {
            Intent i = new Intent(ACTION);
            i.setPackage(c.getPackageName());
            m.requestPermission(d, PendingIntent.getBroadcast(c, 0, i, 0));
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            c.unregisterReceiver(r);
        }
        return m.hasPermission(d); // never trust the broadcast alone
    }

    static UsbMass open(Context c, UsbDevice d) throws IOException {
        UsbManager m = (UsbManager) c.getSystemService(Context.USB_SERVICE);
        UsbInterface f = massInterface(d);
        if (m == null || f == null) throw new IOException("not a USB storage device");
        UsbDeviceConnection cn = m.openDevice(d);
        if (cn == null) throw new IOException("Android refused to open the device");
        UsbEndpoint ein = null, eout = null;
        for (int i = 0; i < f.getEndpointCount(); i++) {
            UsbEndpoint e = f.getEndpoint(i);
            if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (e.getDirection() == UsbConstants.USB_DIR_IN) ein = e;
            else eout = e;
        }
        if (ein == null || eout == null) {
            cn.close();
            throw new IOException("no bulk endpoints (this drive may use an unsupported mode)");
        }
        if (!cn.claimInterface(f, true)) {
            cn.close();
            throw new IOException("cannot claim the device (is it mounted? eject it in Android first)");
        }
        UsbMass u = new UsbMass(d, cn, f, ein, eout);
        try {
            u.init();
        } catch (IOException | RuntimeException e) {
            u.close();
            throw e instanceof IOException ? (IOException) e : new IOException(e);
        }
        return u;
    }

    @Override
    public void close() {
        try {
            conn.releaseInterface(iface);
        } catch (RuntimeException ignored) {
            // already gone
        }
        conn.close();
    }

    // ------------------------------------------------------------------ description

    long sizeBytes() {
        return blocks * blockSize;
    }

    /** Short name without the size, e.g. "SanDisk Ultra". */
    String name() {
        String n = (vendor + " " + product).replaceAll("\\s+", " ").trim();
        if (n.isEmpty() && device.getProductName() != null) n = device.getProductName().trim();
        return n.isEmpty() ? "USB device" : n;
    }

    String label() {
        return name() + " (" + Flasher.size(sizeBytes()) + ")";
    }

    // ------------------------------------------------------------------ bulk-only transport

    private static void le32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }

    private static void be32(byte[] b, int off, long v) {
        b[off] = (byte) (v >> 24);
        b[off + 1] = (byte) (v >> 16);
        b[off + 2] = (byte) (v >> 8);
        b[off + 3] = (byte) v;
    }

    private static void be64(byte[] b, int off, long v) {
        be32(b, off, v >>> 32);
        be32(b, off + 4, v & 0xFFFFFFFFL);
    }

    private static long rbe32(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24) | ((b[off + 1] & 0xFFL) << 16) | ((b[off + 2] & 0xFFL) << 8) | (b[off + 3] & 0xFFL);
    }

    private void clearHalt(UsbEndpoint e) {
        conn.controlTransfer(0x02, 0x01, 0, e.getAddress(), null, 0, 1000);
    }

    private void resetRecovery() {
        conn.controlTransfer(0x21, 0xFF, 0, iface.getId(), null, 0, 1000);
        clearHalt(in);
        clearHalt(out);
    }

    /** One SCSI command. Returns the CSW status (0 = good). Throws on USB level errors. */
    private int exec(byte[] cb, int dataLen, boolean dataIn, byte[] data, int off) throws IOException {
        int t = tag++;
        byte[] cbw = new byte[31];
        cbw[0] = 0x55;
        cbw[1] = 0x53;
        cbw[2] = 0x42;
        cbw[3] = 0x43;
        le32(cbw, 4, t);
        le32(cbw, 8, dataLen);
        cbw[12] = (byte) (dataIn ? 0x80 : 0);
        cbw[13] = 0;
        cbw[14] = (byte) cb.length;
        System.arraycopy(cb, 0, cbw, 15, cb.length);
        int r = conn.bulkTransfer(out, cbw, 31, TIMEOUT);
        if (r != 31) {
            resetRecovery();
            throw new IOException("USB command failed (" + r + ")");
        }
        boolean stalled = false;
        int done = 0;
        while (done < dataLen) {
            int n = Math.min(MAX_XFER, dataLen - done);
            int got = conn.bulkTransfer(dataIn ? in : out, data, off + done, n, TIMEOUT);
            if (got < 0) {
                clearHalt(dataIn ? in : out);
                stalled = true;
                break;
            }
            if (got == 0) throw new IOException("USB transfer made no progress");
            done += got;
            if (dataIn && got < n) break; // short packet: the device sent less than asked
        }
        byte[] csw = new byte[13];
        r = conn.bulkTransfer(in, csw, 13, TIMEOUT);
        if (r < 0) {
            clearHalt(in);
            r = conn.bulkTransfer(in, csw, 13, TIMEOUT);
        }
        if (r != 13 || csw[0] != 0x55 || csw[1] != 0x53 || csw[2] != 0x42 || csw[3] != 0x53) {
            resetRecovery();
            throw new IOException("bad USB status block");
        }
        residue = (csw[8] & 0xFF) | ((csw[9] & 0xFF) << 8) | ((csw[10] & 0xFF) << 16) | ((csw[11] & 0xFF) << 24);
        int status = csw[12] & 0xFF;
        if (status == 2) {
            resetRecovery();
            throw new IOException("USB phase error");
        }
        if (status == 0 && stalled) throw new IOException("USB transfer stalled");
        if (status == 0 && done < dataLen) throw new IOException("short USB transfer (" + done + " of " + dataLen + ")");
        return status;
    }

    private String senseText() {
        byte[] b = new byte[18];
        try {
            cbSense(b);
            return "sense key " + (b[2] & 0x0F) + ", code " + String.format("%02x/%02x", b[12] & 0xFF, b[13] & 0xFF);
        } catch (IOException e) {
            return "no sense data";
        }
    }

    private void cbSense(byte[] b) throws IOException {
        exec(new byte[]{0x03, 0, 0, 0, 18, 0}, 18, true, b, 0);
    }

    private void run(byte[] cb, int dataLen, boolean dataIn, byte[] data, int off) throws IOException {
        if (exec(cb, dataLen, dataIn, data, off) != 0) throw new IOException("device error: " + senseText());
    }

    // ------------------------------------------------------------------ SCSI commands

    private void init() throws IOException {
        byte[] inq = new byte[36];
        run(new byte[]{0x12, 0, 0, 0, 36, 0}, 36, true, inq, 0);
        vendor = new String(inq, 8, 8, StandardCharsets.US_ASCII).trim();
        product = new String(inq, 16, 16, StandardCharsets.US_ASCII).trim();
        IOException last = null;
        for (int i = 0; i < 12; i++) {
            try {
                run(new byte[6], 0, false, null, 0);
                last = null;
                break;
            } catch (IOException e) {
                last = e;
                try {
                    Thread.sleep(400);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (last != null) throw last;
        byte[] cap = new byte[8];
        run(new byte[]{0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0}, 8, true, cap, 0);
        long lastLba = rbe32(cap, 0);
        blockSize = (int) rbe32(cap, 4);
        if (lastLba == 0xFFFFFFFFL) {
            byte[] c16 = new byte[32];
            byte[] cb = new byte[16];
            cb[0] = (byte) 0x9E;
            cb[1] = 0x10;
            be32(cb, 10, 32);
            run(cb, 32, true, c16, 0);
            lastLba = (rbe32(c16, 0) << 32) | rbe32(c16, 4);
            blockSize = (int) rbe32(c16, 8);
        }
        blocks = lastLba + 1;
        if (blockSize <= 0 || blockSize > CHUNK || blocks <= 0) throw new IOException("unsupported device geometry");
    }

    /** Reads {@code count} blocks starting at {@code lba} into buf at off. */
    void read(long lba, int count, byte[] buf, int off) throws IOException {
        run(rw(false, lba, count), count * blockSize, true, buf, off);
    }

    void write(long lba, int count, byte[] buf, int off) throws IOException {
        run(rw(true, lba, count), count * blockSize, false, buf, off);
    }

    private static byte[] rw(boolean write, long lba, int count) {
        if (lba + count <= 0xFFFFFFFFL && count <= 0xFFFF) {
            byte[] cb = new byte[10];
            cb[0] = (byte) (write ? 0x2A : 0x28);
            be32(cb, 2, lba);
            cb[7] = (byte) (count >> 8);
            cb[8] = (byte) count;
            return cb;
        }
        byte[] cb = new byte[16];
        cb[0] = (byte) (write ? 0x8A : 0x88);
        be64(cb, 2, lba);
        be32(cb, 10, count);
        return cb;
    }

    /** Flushes the device's own write cache. Not every drive supports it, so errors are ignored. */
    void syncCache() {
        try {
            exec(new byte[]{0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0}, 0, false, null, 0);
        } catch (IOException e) {
            DLog.i("flash", "sync cache not supported: " + e.getMessage());
        }
    }

    int vendorId() {
        return device.getVendorId();
    }

    int productId() {
        return device.getProductId();
    }
}
