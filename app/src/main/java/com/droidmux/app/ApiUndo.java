package com.droidmux.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Undo journal of the API Shell: every recorded change keeps the command that reverts it (newest last). */
final class ApiUndo {
    static final class Entry {
        long time;
        String desc;
        String cmd;
    }

    private static final int MAX = 50;

    private ApiUndo() {
    }

    private static File file(Context c) {
        return new File(c.getFilesDir(), "api-undo.json");
    }

    static synchronized List<Entry> list(Context c) {
        List<Entry> out = new ArrayList<>();
        File f = file(c);
        if (!f.isFile()) return out;
        try {
            JSONArray a = new JSONArray(I18n.readText(f));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Entry e = new Entry();
                e.time = o.optLong("t");
                e.desc = o.optString("d");
                e.cmd = o.optString("c");
                if (!e.cmd.isEmpty()) out.add(e);
            }
        } catch (IOException | JSONException e) {
            DLog.e("undo", "cannot read journal", e);
        }
        return out;
    }

    private static void save(Context c, List<Entry> l) {
        try {
            JSONArray a = new JSONArray();
            for (Entry e : l) {
                JSONObject o = new JSONObject();
                o.put("t", e.time);
                o.put("d", e.desc);
                o.put("c", e.cmd);
                a.put(o);
            }
            try (FileOutputStream out = new FileOutputStream(file(c))) {
                out.write(a.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | JSONException e) {
            DLog.e("undo", "cannot write journal", e);
        }
    }

    static synchronized void push(Context c, String desc, String cmd) {
        List<Entry> l = list(c);
        Entry e = new Entry();
        e.time = System.currentTimeMillis();
        e.desc = desc;
        e.cmd = cmd;
        l.add(e);
        while (l.size() > MAX) l.remove(0);
        save(c, l);
        DLog.i("api-audit", "undo recorded: " + desc + " => " + cmd);
    }

    /** Removes the entry at index (0 = oldest). */
    static synchronized void remove(Context c, int index) {
        List<Entry> l = list(c);
        if (index >= 0 && index < l.size()) {
            l.remove(index);
            save(c, l);
        }
    }
}
