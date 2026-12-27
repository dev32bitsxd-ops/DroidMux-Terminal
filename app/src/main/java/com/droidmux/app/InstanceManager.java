package com.droidmux.app;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * droidmux-instance: DMIS, the multi-instance system. See {@link Inst} for how instances are kept apart.
 * Nothing here is exported to other apps and nothing needs Shizuku or ADB.
 */
final class InstanceManager {
    private InstanceManager() {
    }

    private static boolean yes(String s) {
        if (s == null) return false;
        String t = s.trim().toLowerCase(Locale.ROOT);
        return t.equals("y") || t.equals("yes");
    }

    static String stateOf(Context ctx, int id, Map<Integer, List<Integer>> procs) {
        List<Integer> p = procs.get(id);
        if (p != null && !p.isEmpty()) return I18n.t("inst.state_running", p.size());
        String last = Inst.lastExit(id);
        return I18n.t("inst.state_stopped") + (last.isEmpty() ? "" : " (" + last + ")");
    }

    static List<String> distrosOf(Context ctx, int id) {
        Context ic = Inst.of(ctx, id);
        List<String> out = new ArrayList<>();
        for (Distro d : Distro.values()) if (AlpineManager.installed(ic, d)) out.add(d.id);
        return out;
    }

    private static Inst.Info pick(Context ctx, DmCommands.Console con, List<String> args, int at, String verb) {
        if (args.size() <= at) {
            con.print(I18n.t("inst.usage_n", verb));
            return null;
        }
        Inst.Info i = Inst.parse(ctx, args.get(at));
        if (i == null) con.print(I18n.t("inst.unknown", args.get(at)));
        return i;
    }

    /** droidmux-intanceinfo [number|name] [--verify] */
    static void infoCommand(Context ctx, DmCommands.Console con, List<String> argsIn) {
        List<String> args = new ArrayList<>(argsIn);
        boolean verify = args.remove("--verify");
        if (args.remove("--help") || args.remove("-h")) {
            con.print(I18n.t("inst.i_help"));
            return;
        }
        Inst.Info i;
        if (args.isEmpty()) {
            i = Inst.find(ctx, Inst.idOf(ctx));
            if (i == null) {
                con.print(I18n.t("inst.unknown", String.valueOf(Inst.idOf(ctx))));
                return;
            }
        } else {
            i = Inst.parse(ctx, join(args));
            if (i == null) {
                con.print(I18n.t("inst.unknown", join(args)));
                return;
            }
        }
        List<String> names = AppBridge.sessionNames(i.id);
        StringBuilder sb = new StringBuilder();
        for (String n : names) sb.append(sb.length() > 0 ? ", " : "").append(n);
        con.print(I18n.t("inst.i_title"));
        con.print("Name     : " + i.name);
        con.print("Number   : " + i.id);
        con.print("Sessions : " + (sb.length() == 0 ? "-" : sb.toString()));
        con.print("Location : files/Apps/" + i.id);
        con.print("NIT      : " + Inst.nit(ctx, i.id));
        if (verify) con.print(I18n.t("inst.i_verify", Inst.checkNit(ctx, i.id)));
    }

    static void command(Context ctx, DmCommands.Console con, List<String> argsIn) {
        List<String> args = new ArrayList<>(argsIn);
        String sub = args.isEmpty() ? "help" : args.remove(0).toLowerCase(Locale.ROOT);
        try {
            switch (sub) {
                case "help":
                case "-h":
                case "--help":
                    con.print(I18n.t("inst.help"));
                    break;
                case "list":
                    list(ctx, con);
                    break;
                case "status":
                    status(ctx, con);
                    break;
                case "info":
                    info(ctx, con, args);
                    break;
                case "create":
                    create(ctx, con, args);
                    break;
                case "use":
                    use(ctx, con, args);
                    break;
                case "rename":
                    rename(ctx, con, args);
                    break;
                case "start":
                    start(ctx, con, args);
                    break;
                case "stop":
                    stop(ctx, con, args, false);
                    break;
                case "restart":
                    stop(ctx, con, args, true);
                    break;
                case "kill":
                    kill(ctx, con, args);
                    break;
                case "clone":
                    clone(ctx, con, args);
                    break;
                case "delete":
                    delete(ctx, con, args);
                    break;
                case "undelete":
                    undelete(ctx, con, args);
                    break;
                case "purge":
                    purge(ctx, con);
                    break;
                case "limit":
                    limit(ctx, con, args);
                    break;
                case "audit":
                    audit(con);
                    break;
                default:
                    con.print(I18n.t("inst.help"));
            }
        } catch (IOException e) {
            con.print(I18n.t("err.generic", String.valueOf(e.getMessage())));
        }
    }

    // ------------------------------------------------------------------ views

    private static void list(Context ctx, DmCommands.Console con) {
        Map<Integer, List<Integer>> procs = Inst.processes(ctx);
        int active = Inst.active(ctx);
        int me = Inst.idOf(ctx);
        con.print(I18n.t("inst.header", Inst.maxRunning(ctx)));
        for (Inst.Info i : Inst.list(ctx)) {
            List<String> d = distrosOf(ctx, i.id);
            con.print(I18n.t("inst.row", i.id == active ? "*" : " ", i.id, i.name, stateOf(ctx, i.id, procs),
                    (d.isEmpty() ? "-" : d.toString()) + (i.id == me ? "   <- " + I18n.t("inst.this") : "")));
        }
        con.print(I18n.t("inst.star"));
    }

    private static void status(Context ctx, DmCommands.Console con) {
        Map<Integer, List<Integer>> procs = Inst.processes(ctx);
        boolean any = false;
        for (Inst.Info i : Inst.list(ctx)) {
            List<Integer> p = procs.get(i.id);
            if (p == null || p.isEmpty()) continue;
            any = true;
            con.print(I18n.t("inst.status_row", i.id, i.name, p.size(), p.toString()));
            for (String s : BootManager.serviceSummary(Inst.of(ctx, i.id))) con.print("    " + s);
        }
        if (!any) con.print(I18n.t("inst.none_running"));
    }

    private static void info(Context ctx, DmCommands.Console con, List<String> args) {
        Inst.Info i = args.isEmpty() ? Inst.find(ctx, Inst.idOf(ctx)) : pick(ctx, con, args, 0, "info");
        if (i == null) return;
        con.print(I18n.t("inst.calculating"));
        File root = Inst.rootOf(ctx, i.id);
        long size = Inst.size(root);
        List<String> d = distrosOf(ctx, i.id);
        con.print(I18n.t("inst.info", i.id, i.name, "files/Apps/" + i.id,
                Inst.human(size), d.isEmpty() ? "-" : d.toString(), stateOf(ctx, i.id, Inst.processes(ctx)),
                i.created == 0 ? "-" : new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(i.created)),
                i.id == Inst.active(ctx) ? "yes" : "no"));
    }

    // ------------------------------------------------------------------ create, use, rename

    private static void create(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        String name = args.isEmpty() ? null : join(args);
        if (name != null && !Inst.validName(name)) {
            con.print(I18n.t("inst.bad_name"));
            return;
        }
        int id = Inst.create(ctx, name);
        Inst.Info i = Inst.find(ctx, id);
        DLog.i("instance-audit", "create " + id + " " + (i == null ? "" : i.name));
        con.print(I18n.t("inst.created", id, i == null ? "" : i.name, id, id));
    }

    private static void use(Context ctx, DmCommands.Console con, List<String> args) {
        Inst.Info i = pick(ctx, con, args, 0, "use");
        if (i == null) return;
        Inst.setActive(ctx, i.id);
        DLog.i("instance-audit", "use " + i.id);
        con.print(I18n.t("inst.use_ok", i.id, i.name));
        if (!Inst.running(ctx, i.id) && !Inst.mayStart(ctx, i.id)) con.print(I18n.t("inst.limit_warn", Inst.maxRunning(ctx)));
    }

    private static void rename(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        Inst.Info i = pick(ctx, con, args, 0, "rename");
        if (i == null) return;
        String name = args.size() > 1 ? join(args.subList(1, args.size())) : "";
        if (!Inst.validName(name)) {
            con.print(I18n.t("inst.bad_name"));
            return;
        }
        Inst.rename(ctx, i.id, name);
        DLog.i("instance-audit", "rename " + i.id + " -> " + name);
        con.print(I18n.t("inst.renamed", i.id, name));
    }

    private static String join(List<String> l) {
        StringBuilder b = new StringBuilder();
        for (String s : l) {
            if (b.length() > 0) b.append(' ');
            b.append(s);
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ lifecycle

    private static void start(Context ctx, DmCommands.Console con, List<String> args) {
        Inst.Info i = pick(ctx, con, args, 0, "start");
        if (i == null) return;
        if (!Inst.running(ctx, i.id) && !Inst.mayStart(ctx, i.id)) {
            con.print(I18n.t("inst.limit_block", Inst.maxRunning(ctx)));
            return;
        }
        if (distrosOf(ctx, i.id).isEmpty()) {
            con.print(I18n.t("inst.nothing_installed", i.id, i.id));
            return;
        }
        int n = BootManager.bootInstance(Inst.of(ctx, i.id));
        DLog.i("instance-audit", "start " + i.id + " boot entries started in " + n + " distro(s)");
        con.print(I18n.t("inst.started", i.id, i.name, n));
    }

    private static void stop(Context ctx, DmCommands.Console con, List<String> args, boolean restart) {
        boolean force = args.remove("--force");
        Inst.Info i = pick(ctx, con, args, 0, restart ? "restart" : "stop");
        if (i == null) return;
        if (i.id == Inst.idOf(ctx) && !force) {
            con.print(I18n.t("inst.stop_self", i.id));
            return;
        }
        int left = stopInstance(ctx, i.id, false);
        DLog.i("instance-audit", (restart ? "restart " : "stop ") + i.id + " (" + left + " needed SIGKILL)");
        con.print(I18n.t(left == 0 ? "inst.stopped" : "inst.stopped_hard", i.id, i.name, left));
        if (restart) start(ctx, con, Arrays.asList(Integer.toString(i.id)));
    }

    static int stopInstance(Context ctx, int id, boolean hard) {
        Context ic = Inst.of(ctx, id);
        BootManager.stopAll(ic, null);
        BootManager.forgetBoot(ic);
        AppBridge.closeSessions(id);
        try {
            Thread.sleep(600);
        } catch (InterruptedException ignored) {
            // go on
        }
        return Inst.stopProcesses(ctx, id, hard);
    }

    private static void kill(Context ctx, DmCommands.Console con, List<String> args) {
        boolean force = args.remove("--force");
        Inst.Info i = pick(ctx, con, args, 0, "kill");
        if (i == null) return;
        if (i.id == Inst.idOf(ctx) && !force) {
            con.print(I18n.t("inst.stop_self", i.id));
            return;
        }
        con.print(I18n.t("inst.kill_info", i.id, i.name));
        if (!yes(con.ask(I18n.t("inst.kill_ask")))) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        stopInstance(ctx, i.id, true);
        DLog.i("instance-audit", "kill " + i.id);
        con.print(I18n.t("inst.killed", i.id, i.name));
    }

    // ------------------------------------------------------------------ clone, delete

    private static void clone(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        Inst.Info src = pick(ctx, con, args, 0, "clone");
        if (src == null) return;
        String name = args.size() > 1 ? join(args.subList(1, args.size())) : null;
        if (name != null && !Inst.validName(name)) {
            con.print(I18n.t("inst.bad_name"));
            return;
        }
        if (Inst.running(ctx, src.id)) {
            con.print(I18n.t("inst.clone_running", src.id));
            return;
        }
        Context sc = Inst.of(ctx, src.id);
        Distro d = null;
        for (Distro x : Distro.values()) if (d == null && AlpineManager.installed(sc, x)) d = x;
        if (d == null || !AlpineManager.prootAvailable(sc)) {
            con.print(I18n.t("inst.clone_nothing", src.id));
            return;
        }
        con.print(I18n.t("inst.calculating"));
        File srcRoot = Inst.rootOf(ctx, src.id);
        long need = Inst.size(srcRoot);
        long free = Inst.files(ctx).getUsableSpace();
        if (free < need + need / 5 + 200L * 1024 * 1024) {
            con.print(I18n.t("inst.clone_space", Inst.human(need), Inst.human(free)));
            return;
        }
        con.print(I18n.t("inst.clone_info", src.id, src.name, Inst.human(need), Inst.human(free)));
        if (!yes(con.ask(I18n.t("inst.clone_ask")))) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        int id = Inst.create(ctx, name);
        File dst = Inst.rootOf(ctx, id);
        con.print(I18n.t("inst.cloning"));
        List<String> binds = Arrays.asList(srcRoot.getAbsolutePath() + ":/inst-src", dst.getAbsolutePath() + ":/inst-dst");
        AlpineManager.Result r = AlpineManager.runCapture(sc, d, Arrays.asList("/bin/sh", "-c", "cp -a /inst-src/. /inst-dst/"),
                3600, new Prefs(sc).prootNoSeccomp(), binds, true);
        if (r.timedOut || r.code != 0) {
            Inst.discard(ctx, id);
            DLog.i("instance-audit", "clone " + src.id + " failed: " + (r.timedOut ? "timeout" : "exit " + r.code));
            con.print(I18n.t("inst.clone_failed", r.timedOut ? "timeout" : r.output.trim()));
            return;
        }
        Inst.resetNit(ctx, id); // the copy is a different instance
        Inst.Info n = Inst.find(ctx, id);
        DLog.i("instance-audit", "clone " + src.id + " -> " + id);
        con.print(I18n.t("inst.cloned", src.id, id, n == null ? "" : n.name, id));
    }

    private static void delete(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        Inst.Info i = pick(ctx, con, args, 0, "delete");
        if (i == null) return;
        if (i.id == 0) {
            con.print(I18n.t("inst.no_delete_0"));
            return;
        }
        if (i.id == Inst.idOf(ctx)) {
            con.print(I18n.t("inst.delete_self"));
            return;
        }
        if (Inst.running(ctx, i.id)) {
            con.print(I18n.t("inst.delete_running", i.id));
            return;
        }
        con.print(I18n.t("inst.calculating"));
        con.print(I18n.t("inst.delete_info", i.id, i.name, Inst.human(Inst.size(Inst.rootOf(ctx, i.id)))));
        String typed = con.ask(I18n.t("inst.delete_type", i.name));
        if (typed == null || !typed.trim().equalsIgnoreCase(i.name)) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        Inst.remove(ctx, i.id);
        DLog.i("instance-audit", "delete " + i.id + " " + i.name);
        con.print(I18n.t("inst.deleted", i.id, i.name));
    }

    private static void undelete(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        List<Inst.Gone> g = Inst.gone(ctx);
        if (g.isEmpty()) {
            con.print(I18n.t("inst.no_deleted"));
            return;
        }
        if (args.isEmpty()) {
            for (Inst.Gone x : g) {
                con.print(I18n.t("inst.gone_row", x.id, x.name, new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(x.when))));
            }
            con.print(I18n.t("inst.undelete_hint"));
            return;
        }
        Inst.Gone pick = null;
        for (Inst.Gone x : g) {
            if (Integer.toString(x.id).equals(args.get(0)) || x.name.equalsIgnoreCase(args.get(0))) pick = x; // the newest wins
        }
        if (pick == null) {
            con.print(I18n.t("inst.unknown", args.get(0)));
            return;
        }
        int id = Inst.restore(ctx, pick);
        DLog.i("instance-audit", "undelete " + pick.id + " as " + id);
        con.print(I18n.t("inst.undeleted", pick.name, id));
    }

    private static void purge(Context ctx, DmCommands.Console con) throws IOException {
        List<Inst.Gone> g = Inst.gone(ctx);
        if (g.isEmpty()) {
            con.print(I18n.t("inst.no_deleted"));
            return;
        }
        con.print(I18n.t("inst.purge_info", g.size()));
        String typed = con.ask(I18n.t("inst.purge_type"));
        if (typed == null || !typed.trim().equalsIgnoreCase("purge")) {
            con.print(I18n.t("common.cancelled"));
            return;
        }
        Inst.purge(ctx);
        DLog.i("instance-audit", "purge " + g.size());
        con.print(I18n.t("inst.purged"));
    }

    private static void limit(Context ctx, DmCommands.Console con, List<String> args) {
        if (!args.isEmpty()) {
            try {
                Inst.setMaxRunning(ctx, Integer.parseInt(args.get(0)));
                DLog.i("instance-audit", "limit " + Inst.maxRunning(ctx));
            } catch (NumberFormatException e) {
                con.print(I18n.t("inst.usage_limit"));
                return;
            }
        }
        con.print(I18n.t("inst.limit", Inst.maxRunning(ctx), Inst.MAX_INSTANCES));
    }

    private static void audit(DmCommands.Console con) {
        String[] lines = DLog.tail(256 * 1024).split("\n");
        List<String> hit = new ArrayList<>();
        for (String l : lines) if (l.contains("/instance-audit:")) hit.add(l);
        if (hit.isEmpty()) {
            con.print(I18n.t("inst.audit_none"));
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int k = Math.max(0, hit.size() - 30); k < hit.size(); k++) sb.append(hit.get(k)).append('\n');
        con.print(sb.toString().trim());
    }
}
