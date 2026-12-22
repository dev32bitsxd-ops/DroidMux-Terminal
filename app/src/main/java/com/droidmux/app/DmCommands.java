package com.droidmux.app;

import android.content.Context;
import android.system.Os;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** The DroidMux built-in commands: droidmux-*, and the winget wrapper around apk. */
final class DmCommands {
    /** What a command needs from the shell that runs it. */
    interface Console {
        void print(String s);

        /** Raw output without adding a newline (streamed program output). */
        void raw(String s);

        void progress(String s);

        /** Prompts and waits for a line; null when cancelled with Ctrl-C. */
        String ask(String prompt);

        boolean cancelled();

        File cwd();

        /** Runs a complete guest command in a distro on a real terminal; returns its exit status. */
        int runLinux(Distro d, List<String> guestArgv);
    }

    private DmCommands() {
    }

    static boolean handles(String name) {
        switch (name.toLowerCase(Locale.ROOT)) {
            case "droidmux":
            case "droidmux-setup-components":
            case "droidmux-setup-lang":
            case "droidmux-change-lang":
            case "droidmux-setup-api":
            case "droidmux-undo":
            case "droidmux-keepalive":
            case "droidmux-thermal":
            case "winget":
                return true;
            default:
                return false;
        }
    }

    static final String[] NAMES = {"droidmux", "droidmux-setup-components", "droidmux-setup-lang",
            "droidmux-change-lang", "droidmux-setup-api", "droidmux-undo", "droidmux-keepalive", "droidmux-thermal", "winget"};

    static void run(Context ctx, Console con, String name, List<String> args) {
        try {
            switch (name.toLowerCase(Locale.ROOT)) {
                case "droidmux":
                    con.print(I18n.t("dm.list"));
                    break;
                case "droidmux-setup-lang":
                    setupLang(ctx, con, args);
                    break;
                case "droidmux-change-lang":
                    changeLang(con, args);
                    break;
                case "droidmux-setup-components":
                    setupComponents(ctx, con);
                    break;
                case "droidmux-setup-api":
                    setupApi(ctx, con, args);
                    break;
                case "droidmux-undo":
                    undo(ctx, con, args);
                    break;
                case "droidmux-keepalive":
                    keepAlive(ctx, con, args);
                    break;
                case "droidmux-thermal":
                    thermal(ctx, con, args);
                    break;
                case "winget":
                    winget(ctx, con, args);
                    break;
                default:
            }
        } catch (IOException e) {
            con.print(I18n.t("err.generic", e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ languages

    private static void setupLang(Context ctx, Console con, List<String> args) throws IOException {
        for (String a : args) {
            if (a.equals("--template")) {
                File f = new File(WinFs.home(ctx), "droidmux-lang-template.json");
                try (FileOutputStream o = new FileOutputStream(f)) {
                    o.write(I18n.templateJson().getBytes(StandardCharsets.UTF_8));
                }
                con.print(I18n.t("lang.template_written", WinFs.display(ctx, f)));
                return;
            }
            if (a.startsWith("--")) {
                con.print(I18n.t("dm.unknown_option", a));
                return;
            }
        }
        String path = args.isEmpty() ? null : args.get(0);
        if (path == null) {
            path = con.ask(I18n.t("lang.ask_path"));
            if (path == null || path.trim().isEmpty()) {
                con.print(I18n.t("common.cancelled"));
                return;
            }
            path = path.trim();
        }
        String text;
        if (path.equalsIgnoreCase("browse")) {
            text = AppBridge.pickText();
            if (text == null) {
                con.print(I18n.t("common.cancelled"));
                return;
            }
        } else {
            File f = WinFs.resolve(ctx, con.cwd(), path);
            try {
                text = I18n.readText(f);
            } catch (IOException e) {
                con.print(I18n.t("lang.read_failed", e.getMessage()));
                return;
            }
        }
        int[] counts = new int[2];
        I18n.Lang l;
        try {
            l = I18n.install(text, counts);
        } catch (IOException e) {
            con.print(I18n.t("lang.invalid", e.getMessage()));
            return;
        }
        DLog.i("lang", "installed " + l.code + " (" + l.name + ")");
        con.print(I18n.t("lang.installed", l.code, l.name));
        if (counts[0] > 0 || counts[1] > 0) con.print(I18n.t("lang.extra", counts[0], counts[1]));
        String a = con.ask(I18n.t("lang.ask_activate"));
        if (a == null) return;
        a = a.trim().toLowerCase(Locale.ROOT);
        if (a.isEmpty() || a.equals("y") || a.equals("yes")) {
            if (I18n.set(l.code)) {
                AppBridge.languageChanged();
                con.print(I18n.t("lang.activated", l.name));
            }
        }
    }

    private static void changeLang(Console con, List<String> args) throws IOException {
        if (args.size() >= 2 && args.get(0).equals("--remove")) {
            String code = args.get(1);
            try {
                if (I18n.remove(code)) {
                    AppBridge.languageChanged();
                    con.print(I18n.t("lang.removed", code));
                } else {
                    con.print(I18n.t("lang.not_found", code));
                }
            } catch (IOException e) {
                con.print(I18n.t("lang.cannot_remove", e.getMessage()));
            }
            return;
        }
        List<I18n.Lang> all = I18n.installed();
        String choice = args.isEmpty() ? null : args.get(0);
        if (choice == null) {
            con.print(I18n.t("lang.list_header"));
            for (int i = 0; i < all.size(); i++) {
                I18n.Lang l = all.get(i);
                con.print("  " + (i + 1) + ") " + l.code + "  " + l.name
                        + (l.code.equals(I18n.currentCode()) ? "  " + I18n.t("lang.current") : ""));
            }
            choice = con.ask(I18n.t("lang.ask_select"));
            if (choice == null || choice.trim().isEmpty()) {
                con.print(I18n.t("common.cancelled"));
                return;
            }
            choice = choice.trim();
        }
        String code = null;
        if (choice.matches("[0-9]+")) {
            int n = Integer.parseInt(choice);
            if (n >= 1 && n <= all.size()) code = all.get(n - 1).code;
        } else {
            for (I18n.Lang l : all) if (l.code.equalsIgnoreCase(choice)) code = l.code;
        }
        if (code == null || !I18n.set(code)) {
            con.print(I18n.t("lang.not_found", choice));
            return;
        }
        AppBridge.languageChanged();
        for (I18n.Lang l : I18n.installed()) {
            if (l.code.equals(code)) con.print(I18n.t("lang.activated", l.name));
        }
    }

    // ------------------------------------------------------------------ components

    private static final class Item {
        final String label;
        final long mb;
        final String[] alpine;
        final String[] ubuntu;

        Item(String label, long mb, String[] alpine, String[] ubuntu) {
            this.label = label;
            this.mb = mb;
            this.alpine = alpine;
            this.ubuntu = ubuntu;
        }

        String[] pkgs(Distro d) {
            return d == Distro.ALPINE ? alpine : ubuntu;
        }
    }

    private static AlpineManager.Out outOf(final Console con) {
        return new AlpineManager.Out() {
            @Override
            public void line(String s) {
                con.print(s);
            }

            @Override
            public void progress(String s) {
                con.progress(s);
            }

            @Override
            public boolean cancelled() {
                return con.cancelled();
            }
        };
    }

    private static void setupComponents(Context ctx, final Console con) {
        boolean perm = WinFs.cRoot().list() != null;
        boolean proot = AlpineManager.prootAvailable(ctx);
        Distro main = AlpineManager.mainDistro(ctx);
        con.print(I18n.t("setup.title"));
        con.print("");
        con.print(I18n.t("setup.row.perm", perm ? I18n.t("setup.ok") : I18n.t("setup.missing")));
        con.print(I18n.t("setup.row.proot", proot ? I18n.t("setup.ok") : I18n.t("setup.missing"),
                proot ? "arm64" : AlpineManager.cpuName()));
        if (!perm) con.print(I18n.t("setup.perm_hint"));
        con.print("");
        if (!proot) {
            con.print(I18n.t("setup.no_proot", AlpineManager.cpuName()));
            return;
        }
        final Item[] items = {
                new Item("git", 20, new String[]{"git"}, new String[]{"git"}),
                new Item(I18n.t("setup.comp.python"), 50, new String[]{"python3", "py3-pip"},
                        new String[]{"python3", "python3-pip", "python-is-python3"}),
                new Item("nano", 2, new String[]{"nano"}, new String[]{"nano"}),
                new Item("curl", 5, new String[]{"curl"}, new String[]{"curl"}),
        };
        // 1 = Alpine, 2 = Ubuntu, 3.. = packages
        String[] distroLabel = {I18n.t("setup.comp.alpine"), I18n.t("setup.comp.ubuntu")};
        Distro[] distros = {Distro.ALPINE, Distro.UBUNTU};
        long[] distroMb = {4, 30};
        for (int i = 0; i < 2; i++) {
            boolean has = AlpineManager.installed(ctx, distros[i]);
            con.print(I18n.t("setup.item", i + 1, distroLabel[i], has
                    ? (distros[i] == main ? I18n.t("setup.state.main") : I18n.t("setup.state.installed"))
                    : I18n.t("setup.state.not_installed")));
        }
        for (int i = 0; i < items.length; i++) {
            boolean has = main != null && AlpineManager.pkgInstalled(ctx, main, items[i].pkgs(main)[0]);
            con.print(I18n.t("setup.item", i + 3, items[i].label,
                    has ? I18n.t("setup.state.installed") : I18n.t("setup.state.not_installed")));
        }
        con.print("");
        String sel = con.ask(I18n.t("setup.ask"));
        if (sel == null || sel.trim().isEmpty()) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        boolean[] want = new boolean[items.length + 2];
        sel = sel.trim().toLowerCase(Locale.ROOT);
        if (sel.equals("all")) {
            Arrays.fill(want, true);
            want[1] = false; // "all" does not pull in Ubuntu; ask for it explicitly
        } else {
            for (String tok : sel.split("[\\s,]+")) {
                if (tok.matches("[0-9]+")) {
                    int n = Integer.parseInt(tok);
                    if (n >= 1 && n <= want.length) want[n - 1] = true;
                }
            }
        }
        List<Distro> toInstall = new ArrayList<>();
        long mb = 0;
        for (int i = 0; i < 2; i++) {
            if (want[i] && !AlpineManager.installed(ctx, distros[i])) {
                toInstall.add(distros[i]);
                mb += distroMb[i];
            }
        }
        boolean wantPkgs = false;
        for (int i = 2; i < want.length; i++) wantPkgs |= want[i];
        // Where the packages go: the main distro, else a distro being installed now, else Alpine.
        Distro target = main;
        if (wantPkgs && target == null) {
            if (!toInstall.isEmpty()) {
                target = toInstall.get(0);
            } else {
                target = Distro.ALPINE;
                toInstall.add(Distro.ALPINE);
                mb += distroMb[0];
                con.print(I18n.t("setup.needs_alpine"));
            }
        }
        List<String> pkgs = new ArrayList<>();
        if (wantPkgs) {
            for (int i = 2; i < want.length; i++) {
                if (!want[i]) continue;
                Item it = items[i - 2];
                boolean has = AlpineManager.installed(ctx, target) && AlpineManager.pkgInstalled(ctx, target, it.pkgs(target)[0]);
                if (!has) {
                    pkgs.addAll(Arrays.asList(it.pkgs(target)));
                    mb += it.mb;
                }
            }
        }
        if (toInstall.isEmpty() && pkgs.isEmpty()) {
            con.print(I18n.t("setup.nothing"));
            return;
        }
        if (!pkgs.isEmpty()) con.print(I18n.t("setup.pkg_target", target.label));
        String ok = con.ask(I18n.t("setup.size_warn", "~" + mb + " MB"));
        if (ok == null || !(ok.trim().equalsIgnoreCase("y") || ok.trim().equalsIgnoreCase("yes"))) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        for (Distro d : toInstall) {
            if (!AlpineManager.install(ctx, d, outOf(con))) return;
        }
        if (toInstall.contains(Distro.UBUNTU) && main != Distro.UBUNTU) {
            String mk = con.ask(I18n.t("setup.make_main", Distro.UBUNTU.label));
            if (mk != null && (mk.trim().equalsIgnoreCase("y") || mk.trim().equalsIgnoreCase("yes"))) {
                new Prefs(ctx).setMainDistro(Distro.UBUNTU.id);
                con.print(I18n.t("setup.main_set", Distro.UBUNTU.label));
                if (wantPkgs && toInstall.get(0) == Distro.ALPINE && target == Distro.ALPINE) {
                    // packages were planned for Alpine; keep that plan
                    target = Distro.ALPINE;
                }
            }
        }
        if (!pkgs.isEmpty()) {
            if (!pkgRun(ctx, con, target, "add", pkgs)) return;
        }
        con.print(I18n.t("setup.done"));
    }

    /** Installs ("add") or removes ("del") packages with the distro's own package manager. */
    private static boolean pkgRun(Context ctx, Console con, Distro d, String verb, List<String> pkgs) {
        List<String> g = new ArrayList<>();
        if (d == Distro.ALPINE) {
            g.add("/sbin/apk");
            g.add(verb);
            if (verb.equals("add")) g.add("--no-cache");
            g.addAll(pkgs);
        } else {
            g.add("/bin/sh");
            g.add("-c");
            String all = join(pkgs);
            g.add(verb.equals("add")
                    ? "apt-get update && apt-get install -y --no-install-recommends ca-certificates " + all
                    : "apt-get remove -y " + all);
        }
        con.print(I18n.t("setup.installing_pkgs", join(pkgs)));
        int code = con.runLinux(d, g);
        DLog.i("alpine", d.id + " " + verb + " " + pkgs + " -> " + code);
        if (code != 0) {
            con.print(I18n.t("setup.pkgs_failed", code));
            return false;
        }
        if (verb.equals("add")) linkPython(ctx, con, d);
        return true;
    }

    private static String join(List<String> l) {
        StringBuilder b = new StringBuilder();
        for (String s : l) {
            if (b.length() > 0) b.append(' ');
            b.append(s);
        }
        return b.toString();
    }

    /** Alpine only ships python3; make "python" work too (Ubuntu gets it from python-is-python3). */
    private static void linkPython(Context ctx, Console con, Distro d) {
        if (d != Distro.ALPINE) return;
        if (!AlpineManager.pkgInstalled(ctx, d, "python3")) return;
        if (AlpineManager.hasCommand(ctx, d, "python")) return;
        File link = new File(AlpineManager.rootfs(ctx, d), "usr/local/bin/python");
        try {
            new File(link.getParent()).mkdirs();
            Os.symlink("/usr/bin/python3", link.getAbsolutePath());
            con.print(I18n.t("winget.python_hint"));
        } catch (Exception e) {
            DLog.e("alpine", "python symlink failed", e);
        }
    }

    // ------------------------------------------------------------------ API providers

    private static void setupApi(Context ctx, Console con, List<String> args) {
        Prefs pr = new Prefs(ctx);
        if (args.contains("--forget")) {
            pr.setApiProvider("");
            DLog.i("api-audit", "provider removed");
            con.print(I18n.t("api.forgotten"));
            return;
        }
        if (args.contains("--status")) {
            ApiProviders.Provider cur = ApiProviders.current(ctx);
            con.print(cur == null ? I18n.t("api.current_none") : I18n.t("api.status", cur.label(), cur.status(ctx)));
            return;
        }
        ApiProviders.Provider chosen = null;
        if (args.isEmpty()) {
            List<ApiProviders.Provider> all = ApiProviders.scan(ctx);
            con.print(I18n.t("api.scan_header"));
            for (int i = 0; i < all.size(); i++) {
                ApiProviders.Provider p = all.get(i);
                String name = p instanceof ApiProviders.ContractAdapter
                        ? ((ApiProviders.ContractAdapter) p).labelFor(ctx) : p.label();
                con.print(I18n.t("api.row", i + 1, name, p.status(ctx)));
            }
            con.print("");
            String sel = con.ask(I18n.t("api.ask_select"));
            if (sel == null || sel.trim().isEmpty()) {
                con.print(I18n.t("common.cancelled"));
                return;
            }
            sel = sel.trim();
            int n = sel.matches("[0-9]{1,3}") ? Integer.parseInt(sel) : 0;
            if (n < 1 || n > all.size()) {
                con.print(I18n.t("api.invalid", sel));
                return;
            }
            chosen = all.get(n - 1);
        } else {
            String pkg = args.get(0);
            if (!pkg.matches("[A-Za-z0-9._]+")) {
                con.print(I18n.t("api.invalid", pkg));
                return;
            }
            if (pkg.equals(ApiProviders.SHIZUKU_PKG) || pkg.equalsIgnoreCase(ApiProviders.SHIZUKU_ID)) {
                chosen = new ApiProviders.ShizukuAdapter();
            } else {
                ApiProviders.ContractAdapter ca = new ApiProviders.ContractAdapter(pkg);
                if (!ca.ready(ctx)) {
                    con.print(I18n.t("api.not_found", pkg));
                    return;
                }
                chosen = ca;
            }
        }
        if (chosen instanceof ApiProviders.ContractAdapter) {
            String name = ((ApiProviders.ContractAdapter) chosen).labelFor(ctx);
            if (!((ApiProviders.ContractAdapter) chosen).ready(ctx)) {
                con.print(I18n.t("api.exec_failed", chosen.status(ctx)));
                return;
            }
            String ok = con.ask(I18n.t("api.trust", name));
            if (ok == null || !(ok.trim().equalsIgnoreCase("y") || ok.trim().equalsIgnoreCase("yes"))) {
                con.print(I18n.t("common.cancelled"));
                return;
            }
        } else {
            if (!chosen.ready(ctx)) {
                String st = chosen.status(ctx);
                if (st.equals(I18n.t("api.state.not_installed")) || st.equals(I18n.t("api.state.not_running"))) {
                    con.print(I18n.t("api.exec_failed", st));
                    con.print(I18n.t("api.shizuku_hint"));
                    return;
                }
                con.print(I18n.t("api.permission_wait"));
                if (!chosen.ensurePermission(ctx, 60000)) {
                    con.print(I18n.t("api.permission_denied"));
                    return;
                }
            }
        }
        pr.setApiProvider(chosen.id());
        DLog.i("api-audit", "provider set: " + chosen.id());
        con.print(I18n.t("api.set", chosen.label()));
        String open = con.ask(I18n.t("api.open_ask"));
        if (open != null) {
            String o = open.trim().toLowerCase(Locale.ROOT);
            if (o.isEmpty() || o.equals("y") || o.equals("yes")) AppBridge.openApiSession();
        }
    }

    private static void undo(final Context ctx, final Console con, List<String> args) {
        List<ApiUndo.Entry> l = ApiUndo.list(ctx);
        if (!args.isEmpty() && args.get(0).equals("list")) {
            if (l.isEmpty()) {
                con.print(I18n.t("undo.empty"));
                return;
            }
            con.print(I18n.t("undo.header"));
            for (int i = l.size() - 1; i >= 0; i--) {
                con.print(I18n.t("undo.row", l.size() - i, WinFs.fmtDate(l.get(i).time) + " "
                        + WinFs.fmtTime(l.get(i).time), l.get(i).desc));
            }
            return;
        }
        if (l.isEmpty()) {
            con.print(I18n.t("undo.empty"));
            return;
        }
        int index = l.size() - 1;
        if (!args.isEmpty()) {
            String a = args.get(0);
            int n = a.matches("[0-9]{1,3}") ? Integer.parseInt(a) : 0;
            if (n < 1 || n > l.size()) {
                con.print(I18n.t("undo.bad_number", a));
                return;
            }
            index = l.size() - n;
        }
        ApiProviders.Provider pv = ApiProviders.current(ctx);
        if (pv == null) {
            con.print(I18n.t("api.no_provider"));
            return;
        }
        if (!pv.ready(ctx)) {
            con.print(I18n.t("api.not_ready", pv.status(ctx)));
            return;
        }
        ApiUndo.Entry e = l.get(index);
        con.print(I18n.t("undo.will", e.desc));
        con.print(I18n.t("undo.run", e.cmd));
        String ok = con.ask(I18n.t("undo.ask"));
        if (ok == null || !(ok.trim().equalsIgnoreCase("y") || ok.trim().equalsIgnoreCase("yes"))) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        DLog.i("api-audit", "undo: " + e.desc + " => " + e.cmd);
        int code = pv.exec(ctx, e.cmd, new ApiProviders.Sink() {
            @Override
            public void text(String s) {
                con.raw(s);
            }
        }, new ApiProviders.Cancel() {
            @Override
            public boolean cancelled() {
                return con.cancelled();
            }
        });
        DLog.i("api-audit", "undo exit " + code);
        if (code == 0) {
            ApiUndo.remove(ctx, index);
            con.print(I18n.t("undo.done", e.desc));
        } else {
            con.print(I18n.t("undo.failed", code));
        }
    }

    // ------------------------------------------------------------------ keep-alive and thermal guard

    private static void keepAlive(Context ctx, Console con, List<String> args) {
        Prefs pr = new Prefs(ctx);
        String a = args.isEmpty() ? "status" : args.get(0).toLowerCase(Locale.ROOT);
        switch (a) {
            case "on":
                pr.setKeepAlive(true);
                KeepAliveService.start(ctx);
                con.print(I18n.t("keepalive.on"));
                break;
            case "off":
                pr.setKeepAlive(false);
                KeepAliveService.stop(ctx);
                con.print(I18n.t("keepalive.off"));
                break;
            case "status":
                con.print(I18n.t("keepalive.status", pr.keepAlive() ? "on" : "off"));
                break;
            case "allow":
                con.print(I18n.t("keepalive.allow"));
                AppBridge.openBatterySettings();
                break;
            default:
                con.print(I18n.t("keepalive.usage"));
        }
    }

    private static void thermal(Context ctx, Console con, List<String> args) {
        Prefs pr = new Prefs(ctx);
        String a = args.isEmpty() ? "status" : args.get(0).toLowerCase(Locale.ROOT);
        switch (a) {
            case "status":
                con.print(ThermalGuard.status(ctx));
                if (!ThermalGuard.running()) con.print(I18n.t("thermal.needs_service"));
                break;
            case "on":
                pr.setThermalEnabled(true);
                if (pr.keepAlive()) ThermalGuard.start(ctx);
                con.print(I18n.t("thermal.on"));
                if (!pr.keepAlive()) con.print(I18n.t("thermal.needs_service"));
                break;
            case "off":
                pr.setThermalEnabled(false);
                ThermalGuard.stop();
                con.print(I18n.t("thermal.off"));
                break;
            case "resume":
                ThermalGuard.resumeNow();
                con.print(I18n.t("thermal.resumed"));
                break;
            default:
                con.print(I18n.t("thermal.usage"));
        }
    }

    // ------------------------------------------------------------------ winget

    private static List<String> map(Distro d, String name) {
        String n = name.toLowerCase(Locale.ROOT);
        boolean u = d == Distro.UBUNTU;
        switch (n) {
            case "python":
            case "python3":
                return u ? Arrays.asList("python3", "python3-pip", "python-is-python3") : Arrays.asList("python3", "py3-pip");
            case "pip":
            case "pip3":
                return Arrays.asList(u ? "python3-pip" : "py3-pip");
            case "node":
            case "nodejs":
                return Arrays.asList("nodejs", "npm");
            case "gcc":
            case "build-essential":
                return u ? Arrays.asList("build-essential") : Arrays.asList("gcc", "g++", "make", "musl-dev");
            case "openssh":
            case "ssh":
                return Arrays.asList("openssh-client");
            case "golang":
            case "go":
                return Arrays.asList(u ? "golang-go" : "go");
            case "java":
            case "jdk":
                return Arrays.asList(u ? "default-jdk-headless" : "openjdk17");
            default:
                return Arrays.asList(n);
        }
    }

    private static void winget(Context ctx, Console con, List<String> args) {
        if (args.isEmpty()) {
            con.print(I18n.t("winget.usage"));
            return;
        }
        String verb = args.get(0).toLowerCase(Locale.ROOT);
        List<String> names = new ArrayList<>(args.subList(1, args.size()));
        for (String n : names) {
            if (!n.matches("[A-Za-z0-9._+-]+")) {
                con.print(I18n.t("winget.bad_name", n));
                return;
            }
        }
        boolean known = verb.equals("install") || verb.equals("uninstall") || verb.equals("search")
                || verb.equals("list") || verb.equals("upgrade");
        if (!known || ((verb.equals("install") || verb.equals("uninstall") || verb.equals("search")) && names.isEmpty())) {
            con.print(I18n.t("winget.usage"));
            return;
        }
        Distro d = AlpineManager.mainDistro(ctx);
        if (d == null || !AlpineManager.prootAvailable(ctx)) {
            con.print(I18n.t("alp.not_installed_cmd"));
            return;
        }
        con.print(I18n.t("winget.using", d.label));
        switch (verb) {
            case "install":
            case "uninstall": {
                List<String> pkgs = new ArrayList<>();
                for (String n : names) {
                    List<String> m = map(d, n);
                    if (!(m.size() == 1 && m.get(0).equals(n.toLowerCase(Locale.ROOT)))) {
                        con.print(I18n.t("winget.mapped", n, join(m)));
                    }
                    for (String x : m) if (!pkgs.contains(x)) pkgs.add(x);
                }
                pkgRun(ctx, con, d, verb.equals("install") ? "add" : "del", pkgs);
                break;
            }
            case "search":
                con.runLinux(d, d == Distro.ALPINE
                        ? Arrays.asList("/sbin/apk", "search", "-v", "--no-cache", names.get(0))
                        : Arrays.asList("/usr/bin/apt-cache", "search", names.get(0)));
                break;
            case "list":
                con.runLinux(d, d == Distro.ALPINE
                        ? Arrays.asList("/sbin/apk", "info", "-v")
                        : Arrays.asList("/usr/bin/dpkg-query", "-W", "-f=${Package} ${Version}\n"));
                break;
            default:
                con.runLinux(d, d == Distro.ALPINE
                        ? Arrays.asList("/sbin/apk", "upgrade", "--no-cache")
                        : Arrays.asList("/bin/sh", "-c", "apt-get update && apt-get -y upgrade"));
        }
    }
}
