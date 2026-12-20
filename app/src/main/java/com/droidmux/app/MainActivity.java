package com.droidmux.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.drawerlayout.widget.DrawerLayout;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TextStyle;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

public final class MainActivity extends Activity {
    private static final int DIALOG_THEME = android.R.style.Theme_Material_Dialog_Alert;
    private static final int GREEN = 0xFF3DDC84;
    private static final int KEY_TEXT = 0xFFDDDDDD;

    /** Kept in statics so sessions survive the activity being recreated. */
    private static final ArrayList<TerminalSession> SESSIONS = new ArrayList<>();
    private static int counter;

    private Prefs prefs;
    private DrawerLayout drawer;
    private TerminalView terminal;
    private LinearLayout sessionList;
    private Button btnCtrl;
    private Button btnAlt;
    private boolean ctrl;
    private boolean alt;
    private TerminalSession current;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        DLog.init(this);
        DLog.i("app", "onCreate " + BuildConfig.VERSION_NAME + ", sessions kept=" + SESSIONS.size());
        prefs = new Prefs(this);

        int[] dc = TerminalColors.COLOR_SCHEME.mDefaultColors;
        dc[TextStyle.COLOR_INDEX_FOREGROUND] = 0xFFCCCCCC;
        dc[TextStyle.COLOR_INDEX_BACKGROUND] = 0xFF0C0C0C;

        buildUi();

        if (SESSIONS.isEmpty()) {
            Diagnostics.run(this);
            String d = prefs.defaultShell();
            newSession(d.equals(Prefs.ASK) ? Prefs.CMD : d);
        } else {
            for (TerminalSession s : SESSIONS) s.updateTerminalSessionClient(sessionClient);
            switchTo(SESSIONS.get(SESSIONS.size() - 1));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        terminal.requestFocus();
        terminal.onScreenUpdated();
        if (!hasAllFiles() && !prefs.permAsked()) {
            prefs.setPermAsked(true);
            new AlertDialog.Builder(this, DIALOG_THEME)
                    .setTitle("Izin akses file")
                    .setMessage("DroidMux perlu akses semua file supaya C:\\ bisa membaca dan menulis penyimpanan HP "
                            + "dan Tempat Sampah bisa bekerja. Izin ini bisa dicabut kapan saja di pengaturan Android.")
                    .setPositiveButton("Beri izin", (d, w) -> requestAllFiles())
                    .setNegativeButton("Nanti", null)
                    .show();
        }
    }

    @Override
    public void onBackPressed() {
        if (drawer.isDrawerOpen(Gravity.START)) drawer.closeDrawers();
        else moveTaskToBack(true);
    }

    // ------------------------------------------------------------------ UI

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private int fontPx() {
        return (int) (prefs.fontSize() * getResources().getDisplayMetrics().density);
    }

    private void buildUi() {
        drawer = new DrawerLayout(this);
        drawer.setBackgroundColor(0xFF0C0C0C);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(0xFF0C0C0C);

        terminal = new TerminalView(this, null);
        terminal.setTerminalViewClient(viewClient);
        terminal.setTextSize(fontPx());
        terminal.setFocusable(true);
        terminal.setFocusableInTouchMode(true);
        content.addView(terminal, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        content.addView(buildKeyRows(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        drawer.addView(content, new DrawerLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        drawer.addView(buildSidebar(), new DrawerLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START));
        applyEdgeSwipe();
        setContentView(drawer);
    }

    private void applyEdgeSwipe() {
        drawer.setDrawerLockMode(prefs.edgeSwipe() ? DrawerLayout.LOCK_MODE_UNLOCKED
                : DrawerLayout.LOCK_MODE_LOCKED_CLOSED);
    }

    private Button key(LinearLayout row, String label, final Runnable action) {
        Button bt = new Button(this);
        bt.setText(label);
        bt.setAllCaps(false);
        bt.setTextSize(12);
        bt.setTextColor(KEY_TEXT);
        bt.setBackgroundColor(0xFF262626);
        bt.setMinWidth(0);
        bt.setMinimumWidth(0);
        bt.setMinHeight(0);
        bt.setMinimumHeight(0);
        bt.setPadding(0, 0, 0, 0);
        bt.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        lp.setMargins(dp(1), dp(1), dp(1), dp(1));
        row.addView(bt, lp);
        return bt;
    }

    private LinearLayout buildKeyRows() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xFF111111);

        LinearLayout r1 = new LinearLayout(this);
        key(r1, "\u2630", () -> drawer.openDrawer(Gravity.START));
        key(r1, "ESC", () -> sendKey(KeyEvent.KEYCODE_ESCAPE));
        key(r1, "\\", () -> sendChar('\\'));
        key(r1, ":", () -> sendChar(':'));
        key(r1, "/", () -> sendChar('/'));
        key(r1, "\u2191", () -> sendKey(KeyEvent.KEYCODE_DPAD_UP));
        key(r1, "HOME", () -> sendKey(KeyEvent.KEYCODE_MOVE_HOME));
        key(r1, "PGUP", () -> sendKey(KeyEvent.KEYCODE_PAGE_UP));
        box.addView(r1);

        LinearLayout r2 = new LinearLayout(this);
        key(r2, "TAB", () -> sendChar(9));
        btnCtrl = key(r2, "CTRL", () -> {
            ctrl = !ctrl;
            updateStickyColors();
        });
        btnAlt = key(r2, "ALT", () -> {
            alt = !alt;
            updateStickyColors();
        });
        key(r2, "\u2190", () -> sendKey(KeyEvent.KEYCODE_DPAD_LEFT));
        key(r2, "\u2193", () -> sendKey(KeyEvent.KEYCODE_DPAD_DOWN));
        key(r2, "\u2192", () -> sendKey(KeyEvent.KEYCODE_DPAD_RIGHT));
        key(r2, "END", () -> sendKey(KeyEvent.KEYCODE_MOVE_END));
        key(r2, "PGDN", () -> sendKey(KeyEvent.KEYCODE_PAGE_DOWN));
        box.addView(r2);
        return box;
    }

    private boolean canType() {
        return terminal.getCurrentSession() != null && terminal.mEmulator != null;
    }

    private void sendKey(int keyCode) {
        if (!canType()) return;
        int mod = (ctrl ? KeyHandler.KEYMOD_CTRL : 0) | (alt ? KeyHandler.KEYMOD_ALT : 0);
        clearSticky();
        terminal.handleKeyCode(keyCode, mod);
    }

    private void sendChar(int cp) {
        if (!canType()) return;
        terminal.inputCodePoint(cp, false, false);
    }

    private void clearSticky() {
        if (!ctrl && !alt) return;
        ctrl = false;
        alt = false;
        updateStickyColors();
    }

    private void updateStickyColors() {
        btnCtrl.setTextColor(ctrl ? GREEN : KEY_TEXT);
        btnAlt.setTextColor(alt ? GREEN : KEY_TEXT);
    }

    private TextView sideItem(String text, View.OnClickListener l) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(0xFFEEEEEE);
        t.setTextSize(15);
        t.setPadding(dp(16), dp(13), dp(16), dp(13));
        t.setClickable(true);
        t.setOnClickListener(l);
        return t;
    }

    private LinearLayout buildSidebar() {
        LinearLayout side = new LinearLayout(this);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setBackgroundColor(0xFF1B1B1B);
        side.setClickable(true); // swallow touches so the terminal behind does not get them

        TextView title = new TextView(this);
        title.setText("DroidMux  " + BuildConfig.VERSION_NAME);
        title.setTextColor(GREEN);
        title.setTextSize(16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(16), dp(20), dp(16), dp(12));
        side.addView(title);

        ScrollView sv = new ScrollView(this);
        sessionList = new LinearLayout(this);
        sessionList.setOrientation(LinearLayout.VERTICAL);
        sv.addView(sessionList);
        side.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout btns = new LinearLayout(this);
        Button nb = new Button(this);
        nb.setText("Sesi Baru");
        nb.setAllCaps(false);
        nb.setOnClickListener(v -> {
            drawer.closeDrawers();
            newSessionFromDefault();
        });
        Button kb = new Button(this);
        kb.setText("Keyboard");
        kb.setAllCaps(false);
        kb.setOnClickListener(v -> {
            drawer.closeDrawers();
            toggleKeyboard();
        });
        btns.addView(nb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btns.addView(kb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        side.addView(btns);

        View div = new View(this);
        div.setBackgroundColor(0xFF333333);
        side.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        side.addView(sideItem("Tempat Sampah", v -> {
            drawer.closeDrawers();
            showTrash();
        }));
        side.addView(sideItem("Linux (Alpine)", v -> {
            drawer.closeDrawers();
            showAlpine();
        }));
        side.addView(sideItem("Pengaturan", v -> {
            drawer.closeDrawers();
            showSettings();
        }));
        return side;
    }

    private void refreshSessionList() {
        sessionList.removeAllViews();
        for (final TerminalSession s : SESSIONS) {
            TextView t = sideItem((s == current ? "\u25B6  " : "     ") + s.mSessionName, v -> {
                switchTo(s);
                drawer.closeDrawers();
            });
            if (s == current) t.setBackgroundColor(0xFF2A2A2A);
            t.setOnLongClickListener(v -> {
                sessionMenu(s);
                return true;
            });
            sessionList.addView(t);
        }
    }

    private void sessionMenu(final TerminalSession s) {
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(s.mSessionName)
                .setItems(new String[]{"Tutup sesi"}, (d, w) -> {
                    DLog.i("session", "close " + s.mSessionName);
                    s.finishIfRunning();
                })
                .show();
    }

    private void toggleKeyboard() {
        terminal.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.toggleSoftInput(InputMethodManager.SHOW_IMPLICIT, 0);
    }

    private void showKeyboard() {
        terminal.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(terminal, InputMethodManager.SHOW_IMPLICIT);
    }

    // ------------------------------------------------------------------ sessions

    private void newSessionFromDefault() {
        String d = prefs.defaultShell();
        if (d.equals(Prefs.ASK)) pickShell();
        else newSession(d);
    }

    private void pickShell() {
        final String[] labels = {"Command Prompt", "PowerShell (dasar)", "Linux (sh Android)"};
        final String[] kinds = {Prefs.CMD, Prefs.PS, Prefs.LINUX};
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle("Select the Shell you want to use.")
                .setItems(labels, (d, w) -> newSession(kinds[w]))
                .show();
    }

    private String[] linuxEnv() {
        Map<String, String> env = new HashMap<>(System.getenv());
        env.put("HOME", WinFs.home(this).getAbsolutePath());
        env.put("TERM", "xterm-256color");
        env.put("LANG", "en_US.UTF-8");
        env.put("TMPDIR", getCacheDir().getAbsolutePath());
        env.put("EXTERNAL_STORAGE", WinFs.cRoot().getAbsolutePath());
        env.put("PS1", "droidmux:$PWD $ ");
        String path = System.getenv("PATH");
        env.put("PATH", "/system/bin:/system/xbin:/vendor/bin" + (path == null ? "" : ":" + path));
        String[] r = new String[env.size()];
        int i = 0;
        for (Map.Entry<String, String> e : env.entrySet()) r[i++] = e.getKey() + "=" + e.getValue();
        return r;
    }

    private void newSession(String kind) {
        counter++;
        TerminalSession s;
        String label;
        if (kind.equals(Prefs.LINUX)) {
            label = "Linux " + counter;
            s = new TerminalSession("/system/bin/sh", WinFs.home(this).getAbsolutePath(), new String[]{"sh"},
                    linuxEnv(), 2000, sessionClient);
        } else {
            WinShell.Mode m = kind.equals(Prefs.PS) ? WinShell.Mode.POWERSHELL : WinShell.Mode.CMD;
            label = (m == WinShell.Mode.CMD ? "CMD " : "PS ") + counter;
            s = new TerminalSession(new WinShell(this, m), 2000, sessionClient);
        }
        s.mSessionName = label;
        SESSIONS.add(s);
        DLog.i("session", "new " + label);
        switchTo(s);
    }

    private void switchTo(TerminalSession s) {
        current = s;
        terminal.attachSession(s);
        terminal.onScreenUpdated();
        terminal.requestFocus();
        refreshSessionList();
    }

    private final TerminalSessionClient sessionClient = new TerminalSessionClient() {
        @Override
        public void onTextChanged(TerminalSession changed) {
            if (changed == current) terminal.onScreenUpdated();
        }

        @Override
        public void onTitleChanged(TerminalSession changed) {
        }

        @Override
        public void onSessionFinished(TerminalSession finished) {
            DLog.i("session", "finished " + finished.mSessionName + " status=" + finished.getExitStatus());
            int idx = SESSIONS.indexOf(finished);
            SESSIONS.remove(finished);
            if (SESSIONS.isEmpty()) {
                finish();
            } else if (finished == current) {
                switchTo(SESSIONS.get(Math.max(0, Math.min(idx, SESSIONS.size() - 1))));
            } else {
                refreshSessionList();
            }
        }

        @Override
        public void onCopyTextToClipboard(TerminalSession session, String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("DroidMux", text));
        }

        @Override
        public void onPasteTextFromClipboard(TerminalSession session) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return;
            ClipData d = cm.getPrimaryClip();
            if (d == null || d.getItemCount() == 0) return;
            CharSequence t = d.getItemAt(0).coerceToText(MainActivity.this);
            if (t != null && t.length() > 0 && session.getEmulator() != null) {
                session.getEmulator().paste(t.toString());
            }
        }

        @Override
        public void onBell(TerminalSession session) {
        }

        @Override
        public void onColorsChanged(TerminalSession session) {
            if (session == current) terminal.invalidate();
        }

        @Override
        public void onTerminalCursorStateChange(boolean state) {
        }

        @Override
        public Integer getTerminalCursorStyle() {
            return null;
        }

        @Override
        public void logError(String tag, String message) {
            DLog.e(tag, message, null);
        }

        @Override
        public void logWarn(String tag, String message) {
            DLog.w(tag, message);
        }

        @Override
        public void logInfo(String tag, String message) {
            android.util.Log.i(tag, message);
        }

        @Override
        public void logDebug(String tag, String message) {
            android.util.Log.d(tag, message);
        }

        @Override
        public void logVerbose(String tag, String message) {
            android.util.Log.v(tag, message);
        }

        @Override
        public void logStackTraceWithMessage(String tag, String message, Exception e) {
            DLog.e(tag, message, e);
        }

        @Override
        public void logStackTrace(String tag, Exception e) {
            DLog.e(tag, "exception", e);
        }
    };

    private final TerminalViewClient viewClient = new TerminalViewClient() {
        @Override
        public float onScale(float scale) {
            if (scale < 0.9f || scale > 1.1f) {
                prefs.setFontSize(prefs.fontSize() + (scale > 1f ? 1 : -1));
                terminal.setTextSize(fontPx());
                return 1.0f;
            }
            return scale;
        }

        @Override
        public void onSingleTapUp(MotionEvent e) {
            showKeyboard();
        }

        @Override
        public boolean shouldBackButtonBeMappedToEscape() {
            return false;
        }

        @Override
        public boolean shouldEnforceCharBasedInput() {
            return false;
        }

        @Override
        public boolean shouldUseCtrlSpaceWorkaround() {
            return false;
        }

        @Override
        public boolean isTerminalViewSelected() {
            return true;
        }

        @Override
        public void copyModeChanged(boolean copyMode) {
        }

        @Override
        public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession session) {
            return false;
        }

        @Override
        public boolean onKeyUp(int keyCode, KeyEvent e) {
            return false;
        }

        @Override
        public boolean onLongPress(MotionEvent event) {
            return false;
        }

        @Override
        public boolean readControlKey() {
            return ctrl;
        }

        @Override
        public boolean readAltKey() {
            return alt;
        }

        @Override
        public boolean readShiftKey() {
            return false;
        }

        @Override
        public boolean readFnKey() {
            return false;
        }

        @Override
        public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession session) {
            if (ctrl || alt) runOnUiThread(MainActivity.this::clearSticky);
            return false;
        }

        @Override
        public void onEmulatorSet() {
        }

        @Override
        public void logError(String tag, String message) {
            DLog.e(tag, message, null);
        }

        @Override
        public void logWarn(String tag, String message) {
            DLog.w(tag, message);
        }

        @Override
        public void logInfo(String tag, String message) {
            android.util.Log.i(tag, message);
        }

        @Override
        public void logDebug(String tag, String message) {
            android.util.Log.d(tag, message);
        }

        @Override
        public void logVerbose(String tag, String message) {
            android.util.Log.v(tag, message);
        }

        @Override
        public void logStackTraceWithMessage(String tag, String message, Exception e) {
            DLog.e(tag, message, e);
        }

        @Override
        public void logStackTrace(String tag, Exception e) {
            DLog.e(tag, "exception", e);
        }
    };

    // ------------------------------------------------------------------ permission

    private boolean hasAllFiles() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestAllFiles() {
        DLog.i("perm", "requesting all-files access");
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        }
    }

    // ------------------------------------------------------------------ dialogs

    private void showAlpine() {
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle("Linux (Alpine)")
                .setMessage("Belum terpasang. Pemasangan Alpine lewat proot ada di build 2.\n\n"
                        + "Sementara itu, pilih \"Linux (sh Android)\" di Sesi Baru untuk shell Android biasa. "
                        + "Laporan diagnostik di Pengaturan > Lihat log sudah mengecek apakah HP ini cocok untuk proot.")
                .setPositiveButton("OK", null)
                .show();
    }

    private void showTrash() {
        final List<Trash.Item> items = Trash.list(this);
        AlertDialog.Builder b = new AlertDialog.Builder(this, DIALOG_THEME).setTitle("Tempat Sampah");
        if (items.isEmpty()) {
            b.setMessage("Kosong. File yang dihapus dengan del, rmdir, atau Remove-Item muncul di sini.");
        } else {
            String[] rows = new String[items.size()];
            for (int i = 0; i < rows.length; i++) {
                Trash.Item it = items.get(i);
                rows[i] = it.name + "\n" + it.originalPath;
            }
            b.setItems(rows, (d, w) -> trashItemMenu(items.get(w)));
            b.setNeutralButton("Kosongkan", (d, w) -> new AlertDialog.Builder(MainActivity.this, DIALOG_THEME)
                    .setTitle("Kosongkan Tempat Sampah?")
                    .setMessage("Semua item dihapus permanen dan tidak bisa dipulihkan.")
                    .setPositiveButton("Kosongkan", (d2, w2) -> {
                        int n = Trash.empty(MainActivity.this);
                        DLog.i("trash", "emptied " + n);
                        toast(n + " item dihapus permanen");
                    })
                    .setNegativeButton("Batal", null)
                    .show());
        }
        b.setPositiveButton("Tutup", null);
        b.show();
    }

    private void trashItemMenu(final Trash.Item it) {
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(it.name)
                .setMessage(it.originalPath)
                .setPositiveButton("Pulihkan", (d, w) -> {
                    try {
                        String to = Trash.restore(it);
                        DLog.i("trash", "restored " + to);
                        toast("Dipulihkan: " + to);
                    } catch (Exception e) {
                        DLog.e("trash", "restore failed", e);
                        toast("Gagal memulihkan: " + e.getMessage());
                    }
                })
                .setNegativeButton("Hapus permanen", (d, w) -> {
                    Trash.deleteForever(it);
                    toast("Dihapus permanen");
                })
                .setNeutralButton("Batal", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private void showSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(8));

        LinearLayout fontRow = new LinearLayout(this);
        fontRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView fl = new TextView(this);
        fl.setText("Ukuran huruf");
        fl.setTextColor(0xFFEEEEEE);
        final TextView fv = new TextView(this);
        fv.setTextColor(GREEN);
        fv.setGravity(Gravity.CENTER);
        fv.setText(String.valueOf(prefs.fontSize()));
        Button minus = new Button(this);
        minus.setText("\u2212");
        Button plus = new Button(this);
        plus.setText("+");
        minus.setOnClickListener(v -> {
            prefs.setFontSize(prefs.fontSize() - 1);
            fv.setText(String.valueOf(prefs.fontSize()));
            terminal.setTextSize(fontPx());
        });
        plus.setOnClickListener(v -> {
            prefs.setFontSize(prefs.fontSize() + 1);
            fv.setText(String.valueOf(prefs.fontSize()));
            terminal.setTextSize(fontPx());
        });
        fontRow.addView(fl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        fontRow.addView(minus);
        fontRow.addView(fv, new LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT));
        fontRow.addView(plus);
        box.addView(fontRow);

        TextView sl = new TextView(this);
        sl.setText("Shell untuk Sesi Baru");
        sl.setTextColor(0xFFEEEEEE);
        sl.setPadding(0, dp(14), 0, 0);
        box.addView(sl);
        final String[] kinds = {Prefs.ASK, Prefs.CMD, Prefs.PS, Prefs.LINUX};
        String[] names = {"Tanya setiap kali", "Command Prompt", "PowerShell (dasar)", "Linux (sh Android)"};
        Spinner sp = new Spinner(this);
        sp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        int sel = 0;
        for (int i = 0; i < kinds.length; i++) if (kinds[i].equals(prefs.defaultShell())) sel = i;
        sp.setSelection(sel);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.setDefaultShell(kinds[pos]);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        box.addView(sp);

        Switch edge = new Switch(this);
        edge.setText("Buka sidebar dengan geser dari tepi kiri");
        edge.setTextColor(0xFFEEEEEE);
        edge.setChecked(prefs.edgeSwipe());
        edge.setPadding(0, dp(14), 0, dp(6));
        edge.setOnCheckedChangeListener((v, on) -> {
            prefs.setEdgeSwipe(on);
            applyEdgeSwipe();
        });
        box.addView(edge);

        Button perm = new Button(this);
        perm.setAllCaps(false);
        perm.setText(hasAllFiles() ? "Akses semua file: sudah diberikan" : "Beri akses semua file");
        perm.setOnClickListener(v -> requestAllFiles());
        box.addView(perm);

        Button log = new Button(this);
        log.setAllCaps(false);
        log.setText("Lihat log diagnostik");
        log.setOnClickListener(v -> showLog());
        box.addView(log);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle("Pengaturan")
                .setView(sv)
                .setPositiveButton("Tutup", null)
                .show();
    }

    private void showLog() {
        final String text = DLog.tail(40000);
        TextView tv = new TextView(this);
        tv.setText(text.isEmpty() ? "(log kosong)" : text);
        tv.setTextSize(10);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(0xFFDDDDDD);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(12), dp(8), dp(12), dp(8));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle("Log diagnostik")
                .setView(sv)
                .setPositiveButton("Tutup", null)
                .setNeutralButton("Salin", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("DroidMux log", DLog.tail(200000)));
                    toast("Log disalin");
                })
                .setNegativeButton("Hapus", (d, w) -> {
                    DLog.clear();
                    toast("Log dihapus");
                })
                .show();
    }
}
