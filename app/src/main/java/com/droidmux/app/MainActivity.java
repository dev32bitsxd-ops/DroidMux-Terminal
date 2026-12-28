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
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
    /** Which instance each session belongs to (a missing entry means instance 0). */
    private static final Map<TerminalSession, Integer> SESSION_INST = new HashMap<>();
    /** The session each instance showed last, so a tab comes back as it was left. */
    private static final Map<Integer, TerminalSession> LAST_OF = new HashMap<>();
    private InstanceTabs tabs;

    TerminalSession currentSession() {
        return current;
    }

    /** The open sessions of one instance, in the order they were opened. */
    List<TerminalSession> sessionsOf(int inst) {
        List<TerminalSession> out = new ArrayList<>();
        for (TerminalSession t : SESSIONS) if (instOf(t) == inst) out.add(t);
        return out;
    }

    List<String> sessionNamesOf(int inst) {
        List<String> out = new ArrayList<>();
        for (TerminalSession t : sessionsOf(inst)) out.add(t.mSessionName);
        return out;
    }

    /** The last few lines of the terminal an instance showed last (for its card in the window switcher). */
    String previewOf(int inst) {
        TerminalSession s = LAST_OF.get(inst);
        if (s == null || !SESSIONS.contains(s)) {
            List<TerminalSession> l = sessionsOf(inst);
            s = l.isEmpty() ? null : l.get(l.size() - 1);
        }
        if (s == null || s.getEmulator() == null) return "";
        try {
            String[] lines = s.getEmulator().getScreen().getTranscriptText().split("\n");
            List<String> keep = new ArrayList<>();
            for (int i = lines.length - 1; i >= 0 && keep.size() < 6; i--) {
                String t = lines[i].replaceAll("\\s+$", "");
                if (t.isEmpty() && keep.isEmpty()) continue;
                keep.add(0, t.length() > 44 ? t.substring(0, 44) : t);
            }
            StringBuilder b = new StringBuilder();
            for (String t : keep) b.append(b.length() > 0 ? "\n" : "").append(t);
            return b.toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    boolean hasSessions(int inst) {
        for (TerminalSession t : SESSIONS) if (instOf(t) == inst) return true;
        return false;
    }

    /** Shows an instance: its last session, or a new default session when it has none. */
    void selectInstance(int n) {
        TerminalSession pick = LAST_OF.get(n);
        if (pick == null || !SESSIONS.contains(pick)) {
            pick = null;
            for (TerminalSession t : SESSIONS) if (instOf(t) == n) pick = t;
        }
        if (pick != null) {
            switchTo(pick);
        } else {
            Inst.setActive(this, n);
            newSessionFromDefault();
            tabs.refresh();
            refreshSessionList();
        }
    }

    /** The context of the instance new sessions are opened in. */
    private Context ictx() {
        return Inst.of(this, Inst.active(this));
    }

    private static int instOf(TerminalSession t) {
        Integer n = SESSION_INST.get(t);
        return n == null ? 0 : n;
    }

    private static String instTag(int n) {
        return n == 0 ? "" : " [" + n + "]";
    }

    /** Closes every session of one instance (called when the instance is stopped from the command line). */
    void closeSessionsOf(int n) {
        for (TerminalSession t : new ArrayList<>(SESSIONS)) {
            if (instOf(t) == n) t.finishIfRunning();
        }
    }
    private static int counter;
    private static final int REQ_PICK = 77;

    private Prefs prefs;
    private DrawerLayout drawer;
    private LinearLayout sidebar;
    private TerminalView terminal;
    private LinearLayout sessionList;
    private Button btnCtrl;
    private Button btnAlt;
    private boolean ctrl;
    private boolean alt;
    private TerminalSession current;
    private LinearLayout keyBox;
    private LinearLayout windowRow;
    private Button fsBtn;
    private boolean fullscreen;
    private boolean landscape;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        DLog.init(this);
        I18n.init(this);
        if (new Prefs(this).keepAlive()) KeepAliveService.start(this);
        WindowBroker.start(this);
        CliBridge.start(this);
        BootManager.onAppStart(Inst.of(this, 0));
        AppBridge.activity = this;
        DLog.i("app", "onCreate " + BuildConfig.VERSION_NAME + ", sessions kept=" + SESSIONS.size());
        prefs = new Prefs(this);

        int[] dc = TerminalColors.COLOR_SCHEME.mDefaultColors;
        dc[TextStyle.COLOR_INDEX_FOREGROUND] = 0xFFCCCCCC;
        dc[TextStyle.COLOR_INDEX_BACKGROUND] = 0xFF0C0C0C;

        buildUi();

        if (SESSIONS.isEmpty()) {
            Diagnostics.run(this);
            String d = prefs.defaultShell();
            if (d.equals(Prefs.ASK) || (kindDistro(d) != null && !distroReady(kindDistro(d)))
                    || (d.equals(Prefs.API) && !apiReady())) d = Prefs.CMD;
            newSession(d);
        } else {
            for (TerminalSession s : SESSIONS) s.updateTerminalSessionClient(sessionClient);
            switchTo(SESSIONS.get(SESSIONS.size() - 1));
        }
    }

    @Override
    protected void onPause() {
        if (tabs != null) tabs.stop();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (AppBridge.activity == this) AppBridge.activity = null;
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        AppBridge.activity = this;
        tabs.refresh();
        tabs.start();
        terminal.requestFocus();
        terminal.onScreenUpdated();
        if (!hasAllFiles() && !prefs.permAsked()) {
            prefs.setPermAsked(true);
            new AlertDialog.Builder(this, DIALOG_THEME)
                    .setTitle(I18n.t("app.permission.title"))
                    .setMessage(I18n.t("app.permission.message"))
                    .setPositiveButton(I18n.t("app.permission.grant"), (d, w) -> requestAllFiles())
                    .setNegativeButton(I18n.t("app.permission.later"), null)
                    .show();
        }
    }

    @Override
    public void onBackPressed() {
        if (fullscreen) setFullscreen(false);
        else if (drawer.isDrawerOpen(Gravity.START)) drawer.closeDrawers();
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
        tabs = new InstanceTabs(this);
        content.addView(tabs.view(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(terminal, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        keyBox = buildKeyRows();
        content.addView(keyBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout root = new FrameLayout(this);
        root.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        fsBtn = new Button(this);
        fsBtn.setText("\u2922");
        fsBtn.setAllCaps(false);
        fsBtn.setAlpha(0.5f);
        fsBtn.setVisibility(View.GONE);
        fsBtn.setOnClickListener(v -> setFullscreen(false));
        FrameLayout.LayoutParams fl = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP | Gravity.END);
        fl.setMargins(0, dp(4), dp(4), 0);
        root.addView(fsBtn, fl);

        drawer.addView(root, new DrawerLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        sidebar = buildSidebar();
        drawer.addView(sidebar, new DrawerLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.MATCH_PARENT,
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

        windowRow = new LinearLayout(this);
        key(windowRow, "A-", () -> windowFont(-1));
        key(windowRow, "A+", () -> windowFont(1));
        key(windowRow, "\u26F6", () -> setFullscreen(true));
        key(windowRow, "\u27F3", this::toggleLandscape);
        key(windowRow, "\u2715", () -> {
            if (current != null) current.finishIfRunning();
        });
        windowRow.setVisibility(View.GONE);
        box.addView(windowRow);
        return box;
    }

    static boolean isWindow(TerminalSession s) {
        return s != null && s.mSessionName != null && s.mSessionName.startsWith("Window ");
    }

    private void windowFont(int delta) {
        prefs.setWindowFont(prefs.windowFont() + delta);
        terminal.setTextSize((int) (prefs.windowFont() * getResources().getDisplayMetrics().density));
        terminal.onScreenUpdated();
    }

    private void setFullscreen(boolean on) {
        fullscreen = on;
        keyBox.setVisibility(on ? View.GONE : View.VISIBLE);
        fsBtn.setVisibility(on ? View.VISIBLE : View.GONE);
        getWindow().getDecorView().setSystemUiVisibility(on
                ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                : View.SYSTEM_UI_FLAG_VISIBLE);
        terminal.requestFocus();
    }

    private void toggleLandscape() {
        landscape = !landscape;
        setRequestedOrientation(landscape ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    /** Opens a Window session: one program, own number (the lowest free one), closes itself when it ends. */
    void openWindow(int inst, Distro d, String guestCwd, String cmdline, PluginManager.Box box) {
        final Context ic = Inst.of(this, inst);
        if (!distroReady(ic, d)) return;
        if (!Inst.mayStart(this, inst)) {
            toast(I18n.t("inst.limit_block", Inst.maxRunning(this)));
            return;
        }
        boolean[] used = new boolean[SESSIONS.size() + 2];
        for (TerminalSession t : SESSIONS) {
            if (!isWindow(t)) continue;
            try {
                String num = t.mSessionName.substring(7).split("[: ]")[0];
                int n = Integer.parseInt(num);
                if (n >= 1 && n < used.length) used[n] = true;
            } catch (RuntimeException ignored) {
                // not numbered, ignore
            }
        }
        int n = 1;
        while (n < used.length && used[n]) n++;
        String prog = cmdline.replace("'", "").trim().split("\\s+")[0];
        int slash = prog.lastIndexOf('/');
        if (slash >= 0) prog = prog.substring(slash + 1);
        TerminalSession s = new TerminalSession(new ProotShell(ic, d, false, cmdline, guestCwd, box), 2000, sessionClient);
        s.mSessionName = "Window " + n + ": " + prog + instTag(inst);
        SESSIONS.add(s);
        if (inst != 0) SESSION_INST.put(s, inst);
        DLog.i("window", "open " + s.mSessionName + " in " + d.id + " cwd " + guestCwd);
        switchTo(s);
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
        nb.setText(I18n.t("side.new_session"));
        nb.setAllCaps(false);
        nb.setOnClickListener(v -> {
            drawer.closeDrawers();
            newSessionFromDefault();
        });
        Button kb = new Button(this);
        kb.setText(I18n.t("side.keyboard"));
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

        side.addView(sideItem(I18n.t("side.instances") + instTag(Inst.active(this)), v -> {
            drawer.closeDrawers();
            tabs.showInstances();
        }));
        side.addView(sideItem(I18n.t("side.trash"), v -> {
            drawer.closeDrawers();
            showTrash();
        }));
        side.addView(sideItem(I18n.t("side.distros"), v -> {
            drawer.closeDrawers();
            showDistros();
        }));
        side.addView(sideItem(I18n.t("side.settings"), v -> {
            drawer.closeDrawers();
            showSettings();
        }));
        return side;
    }

    private void refreshSessionList() {
        sessionList.removeAllViews();
        boolean headed = false;
        final int shown = Inst.active(this);
        for (int pass = 0; pass < 2; pass++) for (final TerminalSession s : SESSIONS) {
            if (isWindow(s) != (pass == 1)) continue;
            if (instOf(s) != shown) continue;
            if (pass == 1 && !headed) {
                headed = true;
                TextView h = new TextView(this);
                h.setText(I18n.t("side.windows"));
                h.setTextColor(GREEN);
                h.setTextSize(13);
                h.setPadding(dp(16), dp(14), dp(16), dp(4));
                sessionList.addView(h);
            }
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

    void sessionMenu(final TerminalSession s) {
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(s.mSessionName)
                .setItems(new String[]{I18n.t("side.close_session")}, (d, w) -> {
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

    void newSessionFromDefault() {
        String d = prefs.defaultShell();
        if (d.equals(Prefs.ASK)) pickShell();
        else if ((kindDistro(d) != null && !distroReady(kindDistro(d))) || (d.equals(Prefs.API) && !apiReady())) {
            newSession(Prefs.CMD);
        }
        else newSession(d);
    }

    private boolean apiReady() {
        return ApiProviders.current(this) != null;
    }

    void openApiSession() {
        newSession(Prefs.API);
    }

    private void showApiInfo() {
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(I18n.t("pick.api_missing"))
                .setMessage(I18n.t("api.not_set_up"))
                .setPositiveButton(I18n.t("common.ok"), null)
                .show();
    }

    private boolean distroReady(Distro d) {
        return distroReady(ictx(), d);
    }

    private boolean distroReady(Context ic, Distro d) {
        return AlpineManager.installed(ic, d) && AlpineManager.prootAvailable(ic);
    }


    /** Session kinds for Linux are the distro id ("debian") or "root:" + id for a root-named session. */
    private static Distro kindDistro(String kind) {
        return Distro.byId(kind.startsWith("root:") ? kind.substring(5) : kind);
    }

    private void pickRootShell() {
        final List<Distro> ready = new ArrayList<>();
        for (Distro d : Distro.values()) if (distroReady(d)) ready.add(d);
        if (ready.isEmpty()) {
            new AlertDialog.Builder(this, DIALOG_THEME).setMessage(I18n.t("alp.not_installed_cmd"))
                    .setPositiveButton(I18n.t("common.ok"), null).show();
            return;
        }
        String[] names = new String[ready.size()];
        for (int i = 0; i < names.length; i++) names[i] = ready.get(i).label;
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(I18n.t("pick.root_title"))
                .setItems(names, (d, w) -> newSession("root:" + ready.get(w).id))
                .show();
    }

    private void showDistros() {
        final Distro[] all = Distro.values();
        String[] rows = new String[all.length];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = all[i].label + (distroReady(all[i]) ? "" : "  (" + I18n.t("setup.state.not_installed") + ")");
        }
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(I18n.t("side.distros"))
                .setItems(rows, (d, w) -> showDistro(all[w]))
                .show();
    }

    private void pickShell() {
        final List<String> labels = new ArrayList<>();
        final List<String> kinds = new ArrayList<>();
        labels.add(I18n.t("pick.cmd"));
        kinds.add(Prefs.CMD);
        labels.add(I18n.t("pick.ps"));
        kinds.add(Prefs.PS);
        labels.add(I18n.t("pick.android"));
        kinds.add(Prefs.LINUX);
        for (Distro dd : Distro.values()) {
            labels.add(distroReady(dd) ? dd.label : I18n.t("pick.distro_missing", dd.label));
            kinds.add(dd.id);
        }
        labels.add(I18n.t("pick.root"));
        kinds.add("rootmenu");
        labels.add(apiReady() ? I18n.t("pick.api", ApiProviders.current(this).label()) : I18n.t("pick.api_missing"));
        kinds.add(Prefs.API);
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(I18n.t("pick.title"))
                .setItems(labels.toArray(new String[0]), (d, w) -> {
                    if (kinds.get(w).equals("rootmenu")) pickRootShell();
                    else newSession(kinds.get(w));
                })
                .show();
    }

    private String[] linuxEnv() {
        Map<String, String> env = new HashMap<>(System.getenv());
        env.put("HOME", WinFs.home(ictx()).getAbsolutePath());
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
        if (kindDistro(kind) != null && !distroReady(kindDistro(kind))) {
            showDistro(kindDistro(kind));
            return;
        }
        if (kind.equals(Prefs.API) && !apiReady()) {
            showApiInfo();
            return;
        }
        final int inst = Inst.active(this);
        final Context ic = ictx();
        if (kindDistro(kind) != null && !Inst.mayStart(this, inst)) {
            toast(I18n.t("inst.limit_block", Inst.maxRunning(this)));
            return;
        }
        counter++;
        TerminalSession s;
        String label;
        if (kind.equals(Prefs.API)) {
            ApiProviders.Provider pv = ApiProviders.current(this);
            label = (pv.id().equals(ApiProviders.SHIZUKU_ID) ? "Shizuku " : "API ") + counter;
            s = new TerminalSession(new WinShell(ic, WinShell.Mode.API), 2000, sessionClient);
        } else if (kindDistro(kind) != null) {
            Distro dd = kindDistro(kind);
            boolean asRoot = kind.startsWith("root:");
            label = dd.label.split(" ")[0] + (asRoot ? " root " : " ") + counter;
            s = new TerminalSession(new ProotShell(ic, dd, asRoot), 2000, sessionClient);
        } else if (kind.equals(Prefs.LINUX)) {
            label = "Linux " + counter;
            s = new TerminalSession("/system/bin/sh", WinFs.home(ic).getAbsolutePath(), new String[]{"sh"},
                    linuxEnv(), 2000, sessionClient);
        } else {
            WinShell.Mode m = kind.equals(Prefs.PS) ? WinShell.Mode.POWERSHELL : WinShell.Mode.CMD;
            label = (m == WinShell.Mode.CMD ? "CMD " : "PS ") + counter;
            s = new TerminalSession(new WinShell(ic, m), 2000, sessionClient);
        }
        s.mSessionName = label + instTag(inst);
        SESSIONS.add(s);
        if (inst != 0) SESSION_INST.put(s, inst);
        DLog.i("session", "new " + label + " in instance " + inst);
        switchTo(s);
    }

    void switchTo(TerminalSession s) {
        current = s;
        int in = instOf(s);
        LAST_OF.put(in, s);
        Inst.setActive(this, in);
        boolean win = isWindow(s);
        windowRow.setVisibility(win ? View.VISIBLE : View.GONE);
        terminal.setTextSize(win ? (int) (prefs.windowFont() * getResources().getDisplayMetrics().density) : fontPx());
        terminal.attachSession(s);
        terminal.onScreenUpdated();
        terminal.requestFocus();
        refreshSessionList();
        if (tabs != null) tabs.refresh();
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
            int fin = instOf(finished);
            SESSIONS.remove(finished);
            SESSION_INST.remove(finished);
            if (LAST_OF.get(fin) == finished) LAST_OF.remove(fin);
            if (SESSIONS.isEmpty()) {
                finish();
            } else if (finished == current) {
                TerminalSession next = null;
                for (TerminalSession t : SESSIONS) if (instOf(t) == fin) next = t; // stay in the same instance when possible
                switchTo(next != null ? next : SESSIONS.get(Math.max(0, Math.min(idx, SESSIONS.size() - 1))));
            } else {
                refreshSessionList();
                if (tabs != null) tabs.refresh();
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

    private void showDistro(Distro d) {
        if (distroReady(d)) {
            newSession(d.id);
            return;
        }
        String msg = AlpineManager.prootAvailable(this)
                ? I18n.t("distro.not_installed", d.label, d.approxMb + " MB")
                : I18n.t("distro.no_proot", AlpineManager.cpuName());
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(d.label)
                .setMessage(msg)
                .setPositiveButton(I18n.t("common.ok"), null)
                .show();
    }

    private void showTrash() {
        final List<Trash.Item> items = Trash.list(ictx());
        AlertDialog.Builder b = new AlertDialog.Builder(this, DIALOG_THEME).setTitle(I18n.t("trash.title"));
        if (items.isEmpty()) {
            b.setMessage(I18n.t("trash.empty_msg"));
        } else {
            String[] rows = new String[items.size()];
            for (int i = 0; i < rows.length; i++) {
                Trash.Item it = items.get(i);
                rows[i] = it.name + "\n" + it.originalPath;
            }
            b.setItems(rows, (d, w) -> trashItemMenu(items.get(w)));
            b.setNeutralButton(I18n.t("trash.empty_button"), (d, w) -> new AlertDialog.Builder(MainActivity.this, DIALOG_THEME)
                    .setTitle(I18n.t("trash.empty_confirm_title"))
                    .setMessage(I18n.t("trash.empty_confirm"))
                    .setPositiveButton(I18n.t("trash.empty_button"), (d2, w2) -> {
                        int n = Trash.empty(ictx());
                        DLog.i("trash", "emptied " + n);
                        toast(I18n.t("trash.emptied", n));
                    })
                    .setNegativeButton(I18n.t("common.cancel"), null)
                    .show());
        }
        b.setPositiveButton(I18n.t("common.close"), null);
        b.show();
    }

    private void trashItemMenu(final Trash.Item it) {
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(it.name)
                .setMessage(it.originalPath)
                .setPositiveButton(I18n.t("trash.restore"), (d, w) -> {
                    try {
                        String to = Trash.restore(it);
                        DLog.i("trash", "restored " + to);
                        toast(I18n.t("trash.restored", to));
                    } catch (Exception e) {
                        DLog.e("trash", "restore failed", e);
                        toast(I18n.t("trash.restore_failed", e.getMessage()));
                    }
                })
                .setNegativeButton(I18n.t("trash.delete_forever"), (d, w) -> {
                    Trash.deleteForever(it);
                    toast(I18n.t("trash.deleted"));
                })
                .setNeutralButton(I18n.t("common.cancel"), null)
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
        fl.setText(I18n.t("set.font"));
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
        sl.setText(I18n.t("set.default_shell"));
        sl.setTextColor(0xFFEEEEEE);
        sl.setPadding(0, dp(14), 0, 0);
        box.addView(sl);
        final List<String> kindList = new ArrayList<>(java.util.Arrays.asList(Prefs.ASK, Prefs.CMD, Prefs.PS, Prefs.LINUX));
        List<String> nameList = new ArrayList<>(java.util.Arrays.asList(I18n.t("set.ask"), I18n.t("pick.cmd"),
                I18n.t("pick.ps"), I18n.t("pick.android")));
        for (Distro dd : Distro.values()) {
            kindList.add(dd.id);
            nameList.add(dd.label);
        }
        kindList.add(Prefs.API);
        nameList.add(I18n.t("pick.api", "API"));
        final String[] kinds = kindList.toArray(new String[0]);
        String[] names = nameList.toArray(new String[0]);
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
        edge.setText(I18n.t("set.edge"));
        edge.setTextColor(0xFFEEEEEE);
        edge.setChecked(prefs.edgeSwipe());
        edge.setPadding(0, dp(14), 0, dp(6));
        edge.setOnCheckedChangeListener((v, on) -> {
            prefs.setEdgeSwipe(on);
            applyEdgeSwipe();
        });
        box.addView(edge);

        Switch winAuto = new Switch(this);
        winAuto.setText(I18n.t("set.window_auto"));
        winAuto.setTextColor(0xFFEEEEEE);
        winAuto.setChecked(prefs.windowAuto());
        winAuto.setPadding(0, dp(6), 0, dp(6));
        winAuto.setOnCheckedChangeListener((v, on) -> prefs.setWindowAuto(on));
        box.addView(winAuto);

        TextView ml = new TextView(this);
        ml.setText(I18n.t("set.main_distro"));
        ml.setTextColor(0xFFEEEEEE);
        ml.setPadding(0, dp(14), 0, 0);
        box.addView(ml);
        final Distro[] dl = Distro.values();
        String[] dn = new String[dl.length];
        int dsel = 0;
        for (int i = 0; i < dl.length; i++) {
            dn[i] = dl[i].label;
            if (dl[i].id.equals(prefs.mainDistro())) dsel = i;
        }
        Spinner dsp = new Spinner(this);
        dsp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, dn));
        dsp.setSelection(dsel);
        dsp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                prefs.setMainDistro(dl[pos].id);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        box.addView(dsp);

        TextView ll = new TextView(this);
        ll.setText(I18n.t("set.language") + "  (" + I18n.t("set.language_hint") + ")");
        ll.setTextColor(0xFFEEEEEE);
        ll.setPadding(0, dp(14), 0, 0);
        box.addView(ll);
        final List<I18n.Lang> langs = I18n.installed();
        String[] lnames = new String[langs.size()];
        int lsel = 0;
        for (int i = 0; i < lnames.length; i++) {
            lnames[i] = langs.get(i).name + " (" + langs.get(i).code + ")";
            if (langs.get(i).code.equals(I18n.currentCode())) lsel = i;
        }
        Spinner lsp = new Spinner(this);
        lsp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, lnames));
        lsp.setSelection(lsel);
        final int initial = lsel;
        lsp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (pos == initial) return;
                I18n.set(langs.get(pos).code);
                onLanguageChanged();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        box.addView(lsp);

        addCheck(box, I18n.t("set.keepalive"), prefs.keepAlive(), new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean on) {
                prefs.setKeepAlive(on);
                if (on) KeepAliveService.start(MainActivity.this);
                else KeepAliveService.stop(MainActivity.this);
            }
        });
        addCheck(box, I18n.t("set.thermal"), prefs.thermalEnabled(), new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean on) {
                prefs.setThermalEnabled(on);
                if (on && prefs.keepAlive()) ThermalGuard.start(MainActivity.this);
                if (!on) ThermalGuard.stop();
            }
        });
        addPreset(box, I18n.t("set.temp"), new int[]{40, 42, 43, 44, 45, 46, 48, 50}, prefs.tempLimit(),
                new IntSetter() {
                    @Override
                    public void set(int v) {
                        prefs.setTempLimit(v);
                    }
                });
        addPreset(box, I18n.t("set.mem"), new int[]{5, 10, 15, 20, 25, 30}, prefs.memMinPct(), new IntSetter() {
            @Override
            public void set(int v) {
                prefs.setMemMinPct(v);
            }
        });
        addPreset(box, I18n.t("set.bat"), new int[]{5, 10, 15, 20, 30}, prefs.batMinPct(), new IntSetter() {
            @Override
            public void set(int v) {
                prefs.setBatMinPct(v);
            }
        });
        Button bg = new Button(this);
        bg.setAllCaps(false);
        bg.setText(I18n.t("set.allow_bg"));
        bg.setOnClickListener(v -> openBatterySettings());
        box.addView(bg);
        Button rs = new Button(this);
        rs.setAllCaps(false);
        rs.setText(I18n.t("set.resume"));
        rs.setOnClickListener(v -> {
            ThermalGuard.resumeNow();
            toast(I18n.t("thermal.resumed"));
        });
        box.addView(rs);

        Button perm = new Button(this);
        perm.setAllCaps(false);
        perm.setText(hasAllFiles() ? I18n.t("set.allfiles_ok") : I18n.t("set.allfiles_grant"));
        perm.setOnClickListener(v -> requestAllFiles());
        box.addView(perm);

        Button log = new Button(this);
        log.setAllCaps(false);
        log.setText(I18n.t("set.log"));
        log.setOnClickListener(v -> showLog());
        box.addView(log);

        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(I18n.t("set.title"))
                .setView(sv)
                .setPositiveButton(I18n.t("common.close"), null)
                .show();
    }

    private void showLog() {
        final String text = DLog.tail(40000);
        TextView tv = new TextView(this);
        tv.setText(text.isEmpty() ? I18n.t("log.empty") : text);
        tv.setTextSize(10);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(0xFFDDDDDD);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(12), dp(8), dp(12), dp(8));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(I18n.t("log.title"))
                .setView(sv)
                .setPositiveButton(I18n.t("common.close"), null)
                .setNeutralButton(I18n.t("log.copy"), (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("DroidMux log", DLog.tail(200000)));
                    toast(I18n.t("log.copied"));
                })
                .setNegativeButton(I18n.t("log.clear"), (d, w) -> {
                    DLog.clear();
                    toast(I18n.t("log.cleared"));
                })
                .show();
    }

    // ------------------------------------------------------------------ background running

    private interface IntSetter {
        void set(int v);
    }

    private void addCheck(LinearLayout box, String text, boolean checked,
                          CompoundButton.OnCheckedChangeListener l) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setTextColor(0xFFEEEEEE);
        c.setChecked(checked);
        c.setPadding(0, dp(10), 0, 0);
        c.setOnCheckedChangeListener(l);
        box.addView(c);
    }

    private void addPreset(LinearLayout box, String label, final int[] values, int current, final IntSetter setter) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(0xFFEEEEEE);
        t.setPadding(0, dp(12), 0, 0);
        box.addView(t);
        String[] names = new String[values.length];
        int sel = 0;
        for (int i = 0; i < values.length; i++) {
            names[i] = String.valueOf(values[i]);
            if (values[i] == current) sel = i;
        }
        Spinner sp = new Spinner(this);
        sp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        sp.setSelection(sel);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                setter.set(values[pos]);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        box.addView(sp);
    }

    /** Asks Android to exempt DroidMux from battery optimization (needed so servers are not killed). */
    void openBatterySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e2) {
                DLog.e("keepalive", "cannot open battery settings", e2);
                toast(e2.toString());
            }
        }
    }

    // ------------------------------------------------------------------ language and file picker

    /** Called (on the UI thread) after the language changed: rebuild the texts in the sidebar. */
    void onLanguageChanged() {
        drawer.removeView(sidebar);
        sidebar = buildSidebar();
        drawer.addView(sidebar, new DrawerLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START));
        refreshSessionList();
    }

    void openPicker() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            DLog.e("picker", "cannot open picker", e);
            AppBridge.deliverPick(null);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK) return;
        String text = null;
        if (resultCode == RESULT_OK && data != null && data.getData() != null) {
            try (InputStream in = getContentResolver().openInputStream(data.getData())) {
                if (in != null) {
                    ByteArrayOutputStream o = new ByteArrayOutputStream();
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) > 0 && o.size() <= 512 * 1024) o.write(b, 0, n);
                    if (o.size() <= 512 * 1024) text = new String(o.toByteArray(), StandardCharsets.UTF_8);
                }
            } catch (IOException | RuntimeException e) {
                DLog.e("picker", "read failed", e);
            }
        }
        AppBridge.deliverPick(text);
    }
}
