package com.droidmux.app;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * droidmux-compiler: installs and removes compilers and language runtimes in a Linux distro (with the distro's own
 * package manager) and builds single source files with them. Everything lives inside the distro; nothing here
 * changes Android, and nothing is exposed to other apps.
 */
final class CompilerManager {
    private CompilerManager() {
    }

    private static final class Tool {
        final String id;
        final String check;
        final String versionCmd;
        final String desc;
        final int mb;
        private final String apk, apt, arch, rmApk, rmApt, rmArch;

        Tool(String id, String check, String versionCmd, String desc, int mb,
             String apk, String apt, String arch, String rmApk, String rmApt, String rmArch) {
            this.id = id;
            this.check = check;
            this.versionCmd = versionCmd;
            this.desc = desc;
            this.mb = mb;
            this.apk = apk;
            this.apt = apt;
            this.arch = arch;
            this.rmApk = rmApk == null ? apk : rmApk;
            this.rmApt = rmApt == null ? apt : rmApt;
            this.rmArch = rmArch == null ? arch : rmArch;
        }

        List<String> install(Distro d) {
            return Arrays.asList((d.pm == Distro.Pm.APK ? apk : d.pm == Distro.Pm.APT ? apt : arch).split(" "));
        }

        List<String> remove(Distro d) {
            return Arrays.asList((d.pm == Distro.Pm.APK ? rmApk : d.pm == Distro.Pm.APT ? rmApt : rmArch).split(" "));
        }
    }

    private static final Tool[] TOOLS = {
            new Tool("gcc", "gcc", "gcc --version", "C, C++ and make", 200,
                    "gcc g++ make musl-dev", "gcc g++ make libc6-dev", "gcc make", null, null, null),
            new Tool("clang", "clang", "clang --version", "C and C++ (LLVM)", 450,
                    "clang musl-dev g++", "clang libc6-dev", "clang", "clang", null, null),
            new Tool("go", "go", "go version", "Go", 500, "go", "golang-go", "go", null, null, null),
            new Tool("rust", "rustc", "rustc --version", "Rust (rustc and cargo)", 700,
                    "rust cargo gcc musl-dev", "rustc cargo gcc libc6-dev", "rust gcc", "rust cargo", "rustc cargo", "rust"),
            new Tool("java", "javac", "javac -version", "Java (JDK)", 300,
                    "openjdk17", "default-jdk-headless", "jdk-openjdk", null, null, null),
            new Tool("node", "node", "node --version", "Node.js and npm", 60, "nodejs npm", "nodejs npm", "nodejs npm", null, null, null),
            new Tool("python", "python3", "python3 --version", "Python 3 and pip", 50,
                    "python3 py3-pip", "python3 python3-pip python-is-python3", "python python-pip", null, null, null),
    };

    private static Tool tool(String id) {
        for (Tool t : TOOLS) if (t.id.equalsIgnoreCase(id)) return t;
        return null;
    }

    private static String names() {
        StringBuilder b = new StringBuilder();
        for (Tool t : TOOLS) {
            if (b.length() > 0) b.append(", ");
            b.append(t.id);
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ entry point

    static void command(Context ctx, DmCommands.Console con, List<String> argsIn) {
        List<String> args = new ArrayList<>(argsIn);
        Distro chosen = null;
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i).equals("--distro") && i + 1 < args.size()) {
                chosen = Distro.byId(args.get(i + 1));
                if (chosen == null) {
                    con.print(I18n.t("profile.bad_distro", args.get(i + 1)));
                    return;
                }
                args.remove(i + 1);
                args.remove(i);
                break;
            }
        }
        String sub = args.isEmpty() ? "help" : args.remove(0).toLowerCase(Locale.ROOT);
        switch (sub) {
            case "list":
                list(ctx, con, target(ctx, con, chosen));
                break;
            case "install":
                install(ctx, con, target(ctx, con, chosen), args);
                break;
            case "remove":
            case "uninstall":
                remove(ctx, con, target(ctx, con, chosen), args);
                break;
            case "build":
                build(ctx, con, chosen, args);
                break;
            default:
                con.print(I18n.t("compiler.help", names()));
        }
    }

    private static Distro target(Context ctx, DmCommands.Console con, Distro chosen) {
        Distro d = chosen != null ? chosen : AlpineManager.mainDistro(ctx);
        if (d == null || !AlpineManager.installed(ctx, d) || !AlpineManager.prootAvailable(ctx)) {
            con.print(I18n.t("alp.not_installed_cmd"));
            return null;
        }
        return d;
    }

    // ------------------------------------------------------------------ list

    private static void list(Context ctx, DmCommands.Console con, Distro d) {
        if (d == null) return;
        StringBuilder script = new StringBuilder();
        List<Tool> have = new ArrayList<>();
        for (Tool t : TOOLS) {
            if (AlpineManager.hasCommand(ctx, d, t.check)) {
                have.add(t);
                script.append("echo \"").append(t.id).append("|$(").append(t.versionCmd).append(" 2>&1 | head -n 1)\"\n");
            }
        }
        Map<String, String> ver = new HashMap<>();
        if (!have.isEmpty()) {
            AlpineManager.Result r = AlpineManager.runCapture(ctx, d,
                    Arrays.asList("/bin/sh", "-c", script.toString()), 90, new Prefs(ctx).prootNoSeccomp());
            for (String line : r.output.split("\n")) {
                int i = line.indexOf('|');
                if (i > 0) ver.put(line.substring(0, i).trim(), line.substring(i + 1).trim());
            }
        }
        con.print(I18n.t("compiler.header", d.label));
        for (Tool t : TOOLS) {
            boolean in = have.contains(t);
            String v = in ? (ver.containsKey(t.id) && !ver.get(t.id).isEmpty() ? ver.get(t.id) : I18n.t("compiler.state_yes"))
                    : I18n.t("compiler.state_no");
            con.print(I18n.t("compiler.row", t.id, t.desc, v));
        }
        con.print(I18n.t("compiler.list_hint"));
    }

    // ------------------------------------------------------------------ install and remove

    private static List<Tool> pick(DmCommands.Console con, List<String> names) {
        List<Tool> out = new ArrayList<>();
        for (String n : names) {
            Tool t = tool(n);
            if (t == null) {
                con.print(I18n.t("compiler.unknown", n, names()));
                return null;
            }
            if (!out.contains(t)) out.add(t);
        }
        return out;
    }

    private static String join(List<String> l) {
        StringBuilder b = new StringBuilder();
        for (String s : l) {
            if (b.length() > 0) b.append(' ');
            b.append(s);
        }
        return b.toString();
    }

    private static void install(Context ctx, DmCommands.Console con, Distro d, List<String> names) {
        if (d == null) return;
        if (names.isEmpty()) {
            con.print(I18n.t("compiler.usage_install", names()));
            return;
        }
        List<Tool> want = pick(con, names);
        if (want == null) return;
        List<Tool> todo = new ArrayList<>();
        for (Tool t : want) {
            if (AlpineManager.hasCommand(ctx, d, t.check)) con.print(I18n.t("compiler.already", t.id));
            else todo.add(t);
        }
        if (todo.isEmpty()) return;

        List<String> pkgs = new ArrayList<>();
        int mb = 0;
        StringBuilder label = new StringBuilder();
        for (Tool t : todo) {
            mb += t.mb;
            if (label.length() > 0) label.append(", ");
            label.append(t.id);
            for (String p : t.install(d)) if (!pkgs.contains(p)) pkgs.add(p);
        }
        long need = (long) ((mb * 1.5 + 200) * 1024 * 1024);
        long free = AlpineManager.rootfs(ctx, d).getUsableSpace();
        con.print(I18n.t("compiler.plan", d.label, label.toString(), join(pkgs), mb));
        if (free < need) {
            con.print(I18n.t("compiler.no_space", Flasher.size(need), Flasher.size(free)));
            return;
        }
        String a = con.ask(I18n.t("compiler.ask_install"));
        if (a == null || (!a.trim().isEmpty() && !a.trim().toLowerCase(Locale.ROOT).startsWith("y"))) {
            con.print(I18n.t("compiler.cancelled"));
            return;
        }
        DLog.i("compiler-audit", "install " + d.id + " " + pkgs);
        if (!DmCommands.pkgRun(ctx, con, d, "add", pkgs)) {
            DLog.i("compiler-audit", "install failed");
            con.print(I18n.t("compiler.install_failed"));
            return;
        }
        DLog.i("compiler-audit", "install finished");
        con.print(I18n.t("compiler.installed", label.toString()));
    }

    private static void remove(Context ctx, DmCommands.Console con, Distro d, List<String> names) {
        if (d == null) return;
        if (names.isEmpty()) {
            con.print(I18n.t("compiler.usage_remove", names()));
            return;
        }
        List<Tool> want = pick(con, names);
        if (want == null) return;
        List<Tool> todo = new ArrayList<>();
        for (Tool t : want) {
            if (!AlpineManager.hasCommand(ctx, d, t.check)) con.print(I18n.t("compiler.not_installed", t.id));
            else todo.add(t);
        }
        if (todo.isEmpty()) return;
        List<String> pkgs = new ArrayList<>();
        StringBuilder label = new StringBuilder();
        for (Tool t : todo) {
            if (label.length() > 0) label.append(", ");
            label.append(t.id);
            for (String p : t.remove(d)) if (!pkgs.contains(p)) pkgs.add(p);
        }
        // Show exactly what the package manager would remove (it may include packages that depend on these).
        con.print(I18n.t("compiler.sim_title", label.toString()));
        String all = join(pkgs);
        List<String> sim = new ArrayList<>();
        if (d.pm == Distro.Pm.APK) {
            sim.addAll(Arrays.asList("/sbin/apk", "del", "--simulate"));
            sim.addAll(pkgs);
        } else if (d.pm == Distro.Pm.APT) {
            sim.addAll(Arrays.asList("/bin/sh", "-c", "apt-get remove -s " + all));
        } else {
            sim.addAll(Arrays.asList("/bin/sh", "-c", "pacman -Rns -p " + all));
        }
        con.runLinux(d, sim);
        String a = con.ask(I18n.t("compiler.ask_remove"));
        if (a == null || !a.trim().toLowerCase(Locale.ROOT).startsWith("y")) {
            con.print(I18n.t("compiler.cancelled"));
            return;
        }
        DLog.i("compiler-audit", "remove " + d.id + " " + pkgs);
        if (!DmCommands.pkgRun(ctx, con, d, "del", pkgs)) {
            DLog.i("compiler-audit", "remove failed");
            return;
        }
        DLog.i("compiler-audit", "remove finished");
        con.print(I18n.t("compiler.removed", label.toString()));
    }

    // ------------------------------------------------------------------ build

    private static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(Locale.ROOT);
    }

    private static String base(String name) {
        int i = name.lastIndexOf('.');
        return i <= 0 ? name : name.substring(0, i);
    }

    /** First distro that has one of these commands, plus the command found. */
    private static Distro find(Context ctx, Distro chosen, String[] cmds, String[] found) {
        for (String c : cmds) {
            Distro d;
            if (chosen != null) d = AlpineManager.hasCommand(ctx, chosen, c) ? chosen : null;
            else d = AlpineManager.forCommand(ctx, c);
            if (d != null) {
                found[0] = c;
                return d;
            }
        }
        return null;
    }

    private static void build(Context ctx, DmCommands.Console con, Distro chosen, List<String> args) {
        boolean run = false;
        String out = null;
        String file = null;
        List<String> progArgs = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("--")) {
                progArgs.addAll(args.subList(i + 1, args.size()));
                break;
            } else if (a.equals("--run")) {
                run = true;
            } else if (a.equals("-o") && i + 1 < args.size()) {
                out = args.get(++i);
            } else if (file == null) {
                file = a;
            } else {
                con.print(I18n.t("compiler.usage_build"));
                return;
            }
        }
        if (file == null) {
            con.print(I18n.t("compiler.usage_build"));
            return;
        }
        File src;
        try {
            src = WinFs.resolve(ctx, con.cwd(), file);
        } catch (IOException e) {
            con.print(I18n.t("err.generic", String.valueOf(e.getMessage())));
            return;
        }
        if (!src.isFile()) {
            con.print(I18n.t("flash.not_found", src.getPath()));
            return;
        }
        String name = src.getName();
        String e = ext(name);
        String outName = out != null ? out : base(name);
        if (!outName.matches("[A-Za-z0-9._-]+")) {
            con.print(I18n.t("compiler.bad_out"));
            return;
        }

        String[] found = new String[1];
        String need;
        String[] cands;
        switch (e) {
            case "c":
                cands = new String[]{"gcc", "clang"};
                need = "gcc";
                break;
            case "cpp":
            case "cc":
            case "cxx":
                cands = new String[]{"g++", "clang++"};
                need = "gcc";
                break;
            case "go":
                cands = new String[]{"go"};
                need = "go";
                break;
            case "rs":
                cands = new String[]{"rustc"};
                need = "rust";
                break;
            case "java":
                cands = new String[]{"javac"};
                need = "java";
                break;
            case "py":
                cands = new String[]{"python3"};
                need = "python";
                break;
            case "js":
                cands = new String[]{"node"};
                need = "node";
                break;
            default:
                con.print(I18n.t("compiler.bad_ext", e, "c cpp cc go rs java py js"));
                return;
        }
        Distro d = find(ctx, chosen, cands, found);
        if (d == null) {
            con.print(I18n.t("compiler.need", need, need));
            return;
        }
        String guestSrc = AlpineManager.guestPath(ctx, d, src);
        if (!guestSrc.startsWith("/sdcard/")) {
            con.print(I18n.t("compiler.src_path"));
            return;
        }
        String dir = guestSrc.substring(0, guestSrc.lastIndexOf('/'));
        String tool = found[0];
        String bin = "\"${HOME:-/root}/bin/" + outName + "\"";
        String args2 = "";
        for (String pa : progArgs) args2 += " " + q(pa);

        String compile;
        String exec;
        switch (e) {
            case "c":
                compile = tool + " -O2 -o " + bin + " " + q(name);
                exec = bin;
                break;
            case "cpp":
            case "cc":
            case "cxx":
                compile = tool + " -O2 -o " + bin + " " + q(name);
                exec = bin;
                break;
            case "go":
                compile = "go build -o " + bin + " " + q(name);
                exec = bin;
                break;
            case "rs":
                compile = "rustc -O -o " + bin + " " + q(name);
                exec = bin;
                break;
            case "java":
                compile = "javac -d " + bin + " " + q(name);
                exec = "java -cp " + bin + " " + base(name);
                break;
            case "py":
                compile = "python3 -m py_compile " + q(name);
                exec = "python3 " + q(name);
                break;
            default:
                compile = "node --check " + q(name);
                exec = "node " + q(name);
        }
        boolean native_ = e.equals("c") || e.equals("cpp") || e.equals("cc") || e.equals("cxx") || e.equals("go") || e.equals("rs");
        StringBuilder sh = new StringBuilder();
        sh.append("mkdir -p \"${HOME:-/root}/bin\" /sdcard/DroidMux/bin && cd ").append(q(dir)).append(" && ");
        sh.append(compile).append(" || exit $?\n");
        if (native_) sh.append("cp -f ").append(bin).append(" /sdcard/DroidMux/bin/ 2>/dev/null\n");
        con.print(I18n.t("compiler.build_start", name, tool));
        DLog.i("compiler-audit", "build " + d.id + " " + name + " with " + tool);
        int code = con.runLinux(d, Arrays.asList("/bin/sh", "-c", sh.toString()));
        if (code != 0) {
            con.print(I18n.t("compiler.build_failed", code));
            return;
        }
        if (native_ || e.equals("java")) con.print(I18n.t("compiler.built", outName));
        else con.print(I18n.t("compiler.checked", name));
        if (run) {
            con.print(I18n.t("compiler.running"));
            int rc = con.runLinux(d, Arrays.asList("/bin/sh", "-c", "cd " + q(dir) + " && " + exec + args2));
            con.print(I18n.t("compiler.exited", rc));
        } else if (native_ || e.equals("java")) {
            con.print(I18n.t("compiler.run_hint", outName));
        }
    }
}
