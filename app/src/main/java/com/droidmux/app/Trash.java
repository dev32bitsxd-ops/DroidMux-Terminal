package com.droidmux.app;

import android.content.Context;
import android.os.Environment;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Recycle bin used by del / rmdir / Remove-Item. Items live in
 * {@code <root>/<id>/payload} with {@code <root>/<id>/meta.txt} (name, original path, time).
 * Files on shared storage go to /storage/emulated/0/DroidMux/.Trash (same volume, so a rename is enough);
 * everything else goes to the app's private folder.
 */
final class Trash {
    static final class Item {
        String id;
        File dir;
        String name;
        String originalPath;
        long time;
    }

    private static int counter;

    private Trash() {
    }

    static File sharedRoot() {
        return new File(Environment.getExternalStorageDirectory(), "DroidMux/.Trash");
    }

    static File privateRoot(Context c) {
        return new File(c.getFilesDir(), "trash");
    }

    private static boolean onShared(File f) {
        String base = Environment.getExternalStorageDirectory().getAbsolutePath();
        String p = f.getAbsolutePath();
        return p.equals(base) || p.startsWith(base + "/");
    }

    /** Moves f to the trash and returns the item id. */
    static synchronized String moveToTrash(Context c, File f) throws IOException {
        File root = onShared(f) ? sharedRoot() : privateRoot(c);
        String id = System.currentTimeMillis() + "-" + (counter++);
        File dir = new File(root, id);
        if (!dir.mkdirs()) throw new IOException("Tidak bisa membuat folder tempat sampah: " + root);
        File payload = new File(dir, "payload");
        if (!f.renameTo(payload)) {
            WinFs.copyTree(f, payload);
            if (!WinFs.deleteTree(f)) {
                WinFs.deleteTree(payload);
                WinFs.deleteTree(dir);
                throw new IOException("Gagal menghapus (dilindungi?): " + f.getName());
            }
        }
        try (OutputStream o = new FileOutputStream(new File(dir, "meta.txt"))) {
            String meta = f.getName() + "\n" + f.getAbsolutePath() + "\n" + System.currentTimeMillis() + "\n";
            o.write(meta.getBytes(StandardCharsets.UTF_8));
        }
        return id;
    }

    static List<Item> list(Context c) {
        List<Item> out = new ArrayList<>();
        for (File root : new File[]{sharedRoot(), privateRoot(c)}) {
            File[] dirs = root.listFiles();
            if (dirs == null) continue;
            for (File d : dirs) {
                File meta = new File(d, "meta.txt");
                if (!meta.isFile() || !new File(d, "payload").exists()) continue;
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(new FileInputStream(meta), StandardCharsets.UTF_8))) {
                    Item it = new Item();
                    it.id = d.getName();
                    it.dir = d;
                    it.name = r.readLine();
                    it.originalPath = r.readLine();
                    String t = r.readLine();
                    it.time = t == null ? 0 : Long.parseLong(t.trim());
                    out.add(it);
                } catch (Exception ignored) {
                    // skip unreadable entry
                }
            }
        }
        Collections.sort(out, new Comparator<Item>() {
            @Override
            public int compare(Item a, Item b) {
                return Long.compare(b.time, a.time);
            }
        });
        return out;
    }

    /** Restores the item; returns the final path. */
    static String restore(Item it) throws IOException {
        File target = new File(it.originalPath);
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Folder asal tidak bisa dibuat: " + parent);
        }
        int n = 1;
        while (target.exists()) {
            target = new File(parent, it.name + " (dipulihkan " + n++ + ")");
        }
        File payload = new File(it.dir, "payload");
        if (!payload.renameTo(target)) {
            WinFs.copyTree(payload, target);
            WinFs.deleteTree(payload);
        }
        WinFs.deleteTree(it.dir);
        return target.getAbsolutePath();
    }

    static void deleteForever(Item it) {
        WinFs.deleteTree(it.dir);
    }

    static int empty(Context c) {
        int n = 0;
        for (Item it : list(c)) {
            WinFs.deleteTree(it.dir);
            n++;
        }
        return n;
    }

    static Item find(Context c, String idOrPrefix) {
        for (Item it : list(c)) {
            if (it.id.equals(idOrPrefix) || it.id.startsWith(idOrPrefix)) return it;
        }
        return null;
    }
}
