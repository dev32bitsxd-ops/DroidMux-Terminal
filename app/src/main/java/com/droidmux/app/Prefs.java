package com.droidmux.app;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static final String ASK = "ask";
    static final String CMD = "cmd";
    static final String PS = "ps";
    static final String LINUX = "linux";
    static final String ALPINE = "alpine";
    static final String API = "api";
    static final String UBUNTU = "ubuntu";

    private final SharedPreferences sp;
    private final int inst;

    Prefs(Context c) {
        sp = c.getSharedPreferences("droidmux", Context.MODE_PRIVATE);
        inst = Inst.idOf(c);
    }

    /** Settings that belong to one instance carry its number (instance 0 keeps the old keys). */
    private String k(String base) {
        return inst == 0 ? base : base + "@" + inst;
    }

    int fontSize() {
        return sp.getInt("font_size", 14);
    }

    void setFontSize(int v) {
        sp.edit().putInt("font_size", Math.max(8, Math.min(32, v))).apply();
    }

    String defaultShell() {
        return sp.getString("default_shell", ASK);
    }

    void setDefaultShell(String v) {
        sp.edit().putString("default_shell", v).apply();
    }

    boolean edgeSwipe() {
        return sp.getBoolean("edge_swipe", true);
    }

    void setEdgeSwipe(boolean v) {
        sp.edit().putBoolean("edge_swipe", v).apply();
    }

    boolean permAsked() {
        return sp.getBoolean("perm_asked", false);
    }

    void setPermAsked(boolean v) {
        sp.edit().putBoolean("perm_asked", v).apply();
    }

    /** Distro that runs plain commands (python, git ...): "alpine" or "ubuntu". */
    String mainDistro() {
        return sp.getString(k("main_distro"), "alpine");
    }

    void setMainDistro(String v) {
        sp.edit().putString(k("main_distro"), v).apply();
    }

    /** The account new sessions of a distro use (default droidmux). */
    String account(String distroId) {
        return sp.getString(k("account_" + distroId), Accounts.DEFAULT);
    }

    void setAccount(String distroId, String name) {
        sp.edit().putString(k("account_" + distroId), name).apply();
    }

    /** Open full-screen programs (browsh, htop ...) in their own Window session automatically. */
    boolean windowAuto() {
        return sp.getBoolean("window_auto", true);
    }

    void setWindowAuto(boolean v) {
        sp.edit().putBoolean("window_auto", v).apply();
    }

    String windowAutoList() {
        return sp.getString("window_auto_list", "browsh,htop,btop,mc,w3m,lynx");
    }

    void setWindowAutoList(String v) {
        sp.edit().putString("window_auto_list", v).apply();
    }

    /** Font size (sp) used in Window sessions. */
    int windowFont() {
        return sp.getInt("window_font", fontSize());
    }

    void setWindowFont(int v) {
        sp.edit().putInt("window_font", Math.max(6, Math.min(32, v))).apply();
    }

    boolean keepAlive() {
        return sp.getBoolean("keep_alive", false);
    }

    void setKeepAlive(boolean v) {
        sp.edit().putBoolean("keep_alive", v).apply();
    }

    boolean thermalEnabled() {
        return sp.getBoolean("thermal_enabled", true);
    }

    void setThermalEnabled(boolean v) {
        sp.edit().putBoolean("thermal_enabled", v).apply();
    }

    /** Battery temperature (deg C) that triggers a pause. Never above 50. */
    int tempLimit() {
        return Math.max(35, Math.min(50, sp.getInt("temp_limit", 45)));
    }

    void setTempLimit(int v) {
        sp.edit().putInt("temp_limit", Math.max(35, Math.min(50, v))).apply();
    }

    int memMinPct() {
        return sp.getInt("mem_min", 15);
    }

    void setMemMinPct(int v) {
        sp.edit().putInt("mem_min", v).apply();
    }

    int batMinPct() {
        return sp.getInt("bat_min", 10);
    }

    void setBatMinPct(int v) {
        sp.edit().putInt("bat_min", v).apply();
    }

    boolean welcomed() {
        return sp.getBoolean("welcomed", false);
    }

    void setWelcomed(boolean v) {
        sp.edit().putBoolean("welcomed", v).apply();
    }

    /** Selected API provider: "shizuku", a package name, or "" for none. */
    String apiProvider() {
        return sp.getString("api_provider", "");
    }

    void setApiProvider(String v) {
        sp.edit().putString("api_provider", v).apply();
    }

    /** Set when proot only starts with seccomp disabled on this phone (found by the proot self-test). */
    boolean prootNoSeccomp() {
        return sp.getBoolean("proot_no_seccomp", false);
    }

    void setProotNoSeccomp(boolean v) {
        sp.edit().putBoolean("proot_no_seccomp", v).apply();
    }
}
