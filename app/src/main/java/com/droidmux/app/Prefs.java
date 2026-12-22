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

    Prefs(Context c) {
        sp = c.getSharedPreferences("droidmux", Context.MODE_PRIVATE);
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
        return sp.getString("main_distro", "alpine");
    }

    void setMainDistro(String v) {
        sp.edit().putString("main_distro", v).apply();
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
