package com.droidmux.app;

import java.util.ArrayList;
import java.util.List;

/**
 * Safety net of the API Shell. It looks at the command line before it is sent to the provider and
 * (1) flags dangerous commands so the user must confirm, (2) works out the command that reverts a change
 * so droidmux-undo can use it, (3) turns rm on shared storage into a move to the DroidMux Trash.
 * It is a best-effort net, not a sandbox: the provider itself keeps its full power.
 */
final class ApiGuard {
    static final class Plan {
        String run;
        String reason;
        boolean needTyped;
        String undoCmd;
        String undoDesc;
        String note;
        String refused;
    }

    interface Capture {
        /** Runs a read-only command with the provider and returns its output. */
        String get(String cmd);
    }

    private ApiGuard() {
    }

    static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static List<String> tokens(String s) {
        List<String> t = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        boolean has = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
                else cur.append(ch);
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
                has = true;
            } else if (Character.isWhitespace(ch)) {
                if (cur.length() > 0 || has) t.add(cur.toString());
                cur.setLength(0);
                has = false;
            } else {
                cur.append(ch);
            }
        }
        if (cur.length() > 0 || has) t.add(cur.toString());
        return t;
    }

    private static List<String> segments(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
                cur.append(ch);
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
                cur.append(ch);
            } else if (ch == ';' || ch == '|' || ch == '&' || ch == '\n') {
                if (cur.toString().trim().length() > 0) out.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        if (cur.toString().trim().length() > 0) out.add(cur.toString().trim());
        return out;
    }

    private static String abs(String cwd, String p) {
        String path = p.startsWith("/") ? p : (cwd.equals("/") ? "" : cwd) + "/" + p;
        List<String> parts = new ArrayList<>();
        for (String x : path.split("/")) {
            if (x.isEmpty() || x.equals(".")) continue;
            if (x.equals("..")) {
                if (!parts.isEmpty()) parts.remove(parts.size() - 1);
            } else {
                parts.add(x);
            }
        }
        StringBuilder b = new StringBuilder();
        for (String x : parts) b.append('/').append(x);
        return b.length() == 0 ? "/" : b.toString();
    }

    private static boolean onShared(String p) {
        return p.startsWith("/sdcard/") || p.startsWith("/storage/emulated/0/");
    }

    private static boolean protectedPath(String p) {
        switch (p) {
            case "/":
            case "/sdcard":
            case "/storage":
            case "/storage/emulated":
            case "/storage/emulated/0":
            case "/data":
            case "/system":
            case "/vendor":
            case "/product":
            case "/etc":
            case "/proc":
            case "/dev":
            case "/mnt":
                return true;
            default:
                return p.startsWith("/system/") || p.startsWith("/vendor/") || p.equals("/data/data")
                        || p.equals("/data/app") || p.equals("/data/user");
        }
    }

    /** Value of "--user N" (or "--user=N") in the tokens, or null. */
    private static String userOpt(List<String> t) {
        for (int i = 0; i < t.size(); i++) {
            if (t.get(i).equals("--user") && i + 1 < t.size()) return t.get(i + 1);
            if (t.get(i).startsWith("--user=")) return t.get(i).substring(7);
        }
        return null;
    }

    private static String lastPlain(List<String> t) {
        for (int i = t.size() - 1; i >= 1; i--) {
            String s = t.get(i);
            if (!s.startsWith("-") && !(i > 0 && t.get(i - 1).equals("--user"))) return s;
        }
        return null;
    }

    static Plan plan(String line, String cwd, Capture cap) {
        Plan p = new Plan();
        p.run = line;
        List<String> segs = segments(line);
        boolean compound = segs.size() > 1 || line.contains("$(") || line.contains("`");
        if (compound) {
            for (String s : segs) {
                Plan one = analyse(s, cwd, null);
                if (one.refused != null) {
                    p.refused = one.refused;
                    return p;
                }
                if (one.reason != null && p.reason == null) p.reason = one.reason;
            }
            if (p.reason != null) {
                p.needTyped = true;
                p.note = I18n.t("guard.compound");
            }
            return p;
        }
        return analyse(line.trim(), cwd, cap);
    }

    private static Plan analyse(String seg, String cwd, Capture cap) {
        Plan p = new Plan();
        p.run = seg;
        List<String> t = tokens(seg);
        if (t.isEmpty()) return p;
        String c = t.get(0);
        if (c.equals("cmd") && t.size() > 2 && t.get(1).equals("package")) {
            List<String> n = new ArrayList<>();
            n.add("pm");
            n.addAll(t.subList(2, t.size()));
            t = n;
            c = "pm";
        }
        return analyseTokens(p, t, c, cwd, cap);
    }

    private static Plan analyseTokens(Plan p, List<String> t, String c, String cwd, Capture cap) {
        String sub = t.size() > 1 ? t.get(1) : "";
        String user = userOpt(t);
        String userArg = user == null ? "" : " --user " + user;
        switch (c) {
            case "pm": {
                String pkg = lastPlain(t);
                if (pkg == null || pkg.equals(sub)) return p;
                switch (sub) {
                    case "disable":
                    case "disable-user":
                    case "disable-until-used":
                        p.reason = I18n.t("guard.r.disable");
                        p.undoCmd = "pm enable" + userArg + " " + q(pkg);
                        p.undoDesc = "enable " + pkg;
                        break;
                    case "suspend":
                        p.reason = I18n.t("guard.r.suspend");
                        p.undoCmd = "pm unsuspend" + userArg + " " + q(pkg);
                        p.undoDesc = "unsuspend " + pkg;
                        break;
                    case "hide":
                        p.reason = I18n.t("guard.r.hide");
                        p.undoCmd = "pm unhide" + userArg + " " + q(pkg);
                        p.undoDesc = "unhide " + pkg;
                        break;
                    case "uninstall":
                        p.reason = I18n.t("guard.r.uninstall");
                        if (t.contains("-k") || user != null) {
                            p.undoCmd = "cmd package install-existing" + userArg + " " + q(pkg);
                            p.undoDesc = "reinstall " + pkg;
                        } else {
                            p.needTyped = true;
                        }
                        break;
                    case "clear":
                        p.reason = I18n.t("guard.r.clear");
                        p.needTyped = true;
                        break;
                    case "grant":
                    case "revoke": {
                        if (t.size() < 4) return p;
                        String perm = t.get(t.size() - 1);
                        String pk = t.get(t.size() - 2);
                        p.reason = I18n.t("guard.r.permission");
                        p.undoCmd = "pm " + (sub.equals("grant") ? "revoke" : "grant") + userArg + " " + q(pk) + " " + q(perm);
                        p.undoDesc = (sub.equals("grant") ? "revoke " : "grant ") + perm + " " + pk;
                        break;
                    }
                    default:
                }
                return p;
            }
            case "settings": {
                if (t.size() >= 4 && (sub.equals("put") || (sub.equals("delete") && t.size() >= 4))) {
                    String ns = t.get(2);
                    String key = t.get(3);
                    p.reason = I18n.t("guard.r.setting");
                    String old = cap == null ? null : cap.get("settings get " + q(ns) + " " + q(key));
                    if (old != null) {
                        old = old.trim();
                        if (old.isEmpty() || old.equals("null")) {
                            p.undoCmd = "settings delete " + q(ns) + " " + q(key);
                        } else {
                            p.undoCmd = "settings put " + q(ns) + " " + q(key) + " " + q(old);
                        }
                        p.undoDesc = "settings " + ns + " " + key + " back to " + (old.isEmpty() ? "null" : old);
                    }
                }
                return p;
            }
            case "wm": {
                if ((sub.equals("size") || sub.equals("density")) && t.size() >= 3 && !t.get(2).equals("reset")) {
                    p.reason = I18n.t("guard.r.display");
                    p.undoCmd = "wm " + sub + " reset";
                    p.undoDesc = "wm " + sub + " reset";
                    p.note = I18n.t("guard.display_hint", sub);
                }
                return p;
            }
            case "setprop": {
                if (t.size() >= 3) {
                    p.reason = I18n.t("guard.r.prop");
                    String old = cap == null ? null : cap.get("getprop " + q(t.get(1)));
                    if (old != null) {
                        p.undoCmd = "setprop " + q(t.get(1)) + " " + q(old.trim());
                        p.undoDesc = "setprop " + t.get(1) + " back";
                    }
                }
                return p;
            }
            case "svc": {
                if (t.size() >= 3 && (t.get(2).equals("enable") || t.get(2).equals("disable"))) {
                    p.reason = I18n.t("guard.r.service");
                    p.undoCmd = "svc " + sub + " " + (t.get(2).equals("enable") ? "disable" : "enable");
                    p.undoDesc = p.undoCmd;
                }
                return p;
            }
            case "reboot":
            case "poweroff":
            case "shutdown":
                p.reason = I18n.t("guard.r.power");
                return p;
            case "dd":
            case "mkfs":
            case "mke2fs":
            case "format":
                p.reason = I18n.t("guard.r.destroy");
                p.needTyped = true;
                return p;
            case "chmod":
            case "chown":
                if (t.contains("-R") || t.contains("-r")) {
                    p.reason = I18n.t("guard.r.recursive");
                }
                return p;
            case "rm":
                return planRm(p, t, cwd);
            default:
                return p;
        }
    }

    private static Plan planRm(Plan p, List<String> t, String cwd) {
        List<String> targets = new ArrayList<>();
        for (int i = 1; i < t.size(); i++) if (!t.get(i).startsWith("-")) targets.add(abs(cwd, t.get(i)));
        if (targets.isEmpty()) return p;
        boolean allShared = true;
        for (String x : targets) {
            if (protectedPath(x)) {
                p.refused = I18n.t("guard.refused", x);
                return p;
            }
            if (!onShared(x) || x.contains("/DroidMux/.Trash")) allShared = false;
        }
        p.reason = I18n.t("guard.r.delete");
        if (!allShared) {
            p.needTyped = true;
            return p;
        }
        String trash = "/storage/emulated/0/DroidMux/.Trash";
        long now = System.currentTimeMillis();
        StringBuilder run = new StringBuilder();
        StringBuilder undo = new StringBuilder();
        for (int i = 0; i < targets.size(); i++) {
            String x = targets.get(i);
            String id = now + "-s" + i;
            String dir = trash + "/" + id;
            String name = x.substring(x.lastIndexOf('/') + 1);
            if (i > 0) {
                run.append(" && ");
                undo.append(" && ");
            }
            run.append("mkdir -p ").append(q(dir)).append(" && mv -- ").append(q(x)).append(' ')
                    .append(q(dir + "/payload")).append(" && printf '%s\\n%s\\n%s\\n' ").append(q(name)).append(' ')
                    .append(q(x)).append(' ').append(q(String.valueOf(now))).append(" > ").append(q(dir + "/meta.txt"));
            undo.append("[ ! -e ").append(q(x)).append(" ] && mv -- ").append(q(dir + "/payload")).append(' ')
                    .append(q(x)).append(" && rm -rf ").append(q(dir));
        }
        p.run = run.toString();
        p.undoCmd = undo.toString();
        p.undoDesc = "restore " + (targets.size() == 1 ? targets.get(0) : targets.size() + " items");
        p.note = I18n.t("guard.trash_note");
        return p;
    }

}
