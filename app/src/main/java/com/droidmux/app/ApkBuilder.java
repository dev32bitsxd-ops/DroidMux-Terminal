package com.droidmux.app;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * droidmux-apk: builds simple Android apps on the phone without Gradle, with the classic command line tools
 * (aapt, javac, dx, zipalign, apksigner) from an apt-based distro. Everything happens inside the distro and in
 * C:\DroidMux; nothing is exposed to other apps.
 */
final class ApkBuilder {
    private ApkBuilder() {
    }

    private static final String SCRIPT = "apk-build.sh";
    private static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList("abstract", "assert", "boolean", "break",
            "byte", "case", "catch", "char", "class", "const", "continue", "default", "do", "double", "else", "enum",
            "extends", "final", "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "native", "new", "package", "private", "protected", "public", "return", "short",
            "static", "strictfp", "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try",
            "void", "volatile", "while", "true", "false", "null"));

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
        try {
            switch (sub) {
                case "setup":
                    setup(ctx, con, chosen);
                    break;
                case "new":
                    create(ctx, con, args);
                    break;
                case "build":
                    build(ctx, con, chosen, args);
                    break;
                case "clean":
                    clean(ctx, con, args);
                    break;
                case "list":
                    list(ctx, con);
                    break;
                default:
                    con.print(I18n.t("apk.help"));
            }
        } catch (IOException e) {
            DLog.e("apk-audit", "failed: " + e.getMessage(), e);
            con.print(I18n.t("err.generic", String.valueOf(e.getMessage())));
        }
    }

    private static File appsDir(Context ctx) {
        return new File(WinFs.userDir(ctx), "apps");
    }

    private static File apkDir(Context ctx) {
        return new File(WinFs.userDir(ctx), "apk");
    }

    private static String shared(File f) {
        String p = f.getAbsolutePath();
        String root = "/storage/emulated/0";
        if (p.equals(root)) return "/sdcard";
        if (p.startsWith(root + "/")) return "/sdcard" + p.substring(root.length());
        return null;
    }

    private static void copyAsset(Context ctx, File dest) throws IOException {
        File dir = dest.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException(I18n.t("flash.no_dir", dir.getPath()));
        try (InputStream in = ctx.getAssets().open(SCRIPT); FileOutputStream out = new FileOutputStream(dest)) {
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        }
    }

    private static void writeText(File f, String text) throws IOException {
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException(I18n.t("flash.no_dir", dir.getPath()));
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** The script goes next to the projects so the distro can reach it as /sdcard/DroidMux/apk-tools/apk-build.sh. */
    private static String installScript(Context ctx) throws IOException {
        File script = new File(new File(WinFs.userDir(ctx), "apk-tools"), SCRIPT);
        copyAsset(ctx, script);
        return shared(script);
    }

    // ------------------------------------------------------------------ distro choice

    private static boolean isApt(Distro d) {
        return d.pm == Distro.Pm.APT;
    }

    /** The apt-based distro to use for setup: the chosen one, else the main one, else Debian, Ubuntu, Kali. */
    private static Distro setupDistro(Context ctx, DmCommands.Console con, Distro chosen) {
        List<Distro> order = new ArrayList<>();
        if (chosen != null) {
            order.add(chosen);
        } else {
            Distro m = AlpineManager.mainDistro(ctx);
            if (m != null) order.add(m);
            order.addAll(Arrays.asList(Distro.DEBIAN, Distro.UBUNTU, Distro.KALI));
        }
        for (Distro d : order) {
            if (isApt(d) && AlpineManager.installed(ctx, d) && AlpineManager.prootAvailable(ctx)) return d;
        }
        con.print(I18n.t("apk.no_distro"));
        return null;
    }

    /** The distro that already has the build tools, or null. */
    private static Distro toolsDistro(Context ctx, Distro chosen) {
        List<Distro> order = new ArrayList<>();
        if (chosen != null) {
            order.add(chosen);
        } else {
            Distro m = AlpineManager.mainDistro(ctx);
            if (m != null) order.add(m);
            for (Distro d : Distro.values()) if (!order.contains(d)) order.add(d);
        }
        for (Distro d : order) {
            if (AlpineManager.installed(ctx, d) && AlpineManager.hasCommand(ctx, d, "aapt")
                    && AlpineManager.hasCommand(ctx, d, "dx") && AlpineManager.hasCommand(ctx, d, "apksigner")) return d;
        }
        return null;
    }

    // ------------------------------------------------------------------ setup

    private static void setup(Context ctx, DmCommands.Console con, Distro chosen) throws IOException {
        Distro d = setupDistro(ctx, con, chosen);
        if (d == null) return;
        if (toolsDistro(ctx, d) == d) {
            con.print(I18n.t("apk.already", d.label));
        }
        long need = (long) ((350 * 1.5 + 200) * 1024 * 1024);
        long free = AlpineManager.rootfs(ctx, d).getUsableSpace();
        con.print(I18n.t("apk.setup_plan", d.label, 350));
        if (free < need) {
            con.print(I18n.t("apk.no_space", Flasher.size(need), Flasher.size(free)));
            return;
        }
        String a = con.ask(I18n.t("apk.ask_setup"));
        if (a == null || (!a.trim().isEmpty() && !a.trim().toLowerCase(Locale.ROOT).startsWith("y"))) {
            con.print(I18n.t("compiler.cancelled"));
            return;
        }
        String script = installScript(ctx);
        DLog.i("apk-audit", "setup in " + d.id);
        int rc = con.runLinux(d, Arrays.asList("/bin/sh", script, "setup"));
        DLog.i("apk-audit", "setup exit " + rc);
        if (rc != 0) {
            con.print(I18n.t("apk.setup_failed"));
            return;
        }
        con.print(I18n.t("apk.setup_done"));
    }

    // ------------------------------------------------------------------ new project

    private static String pkgFor(String name) {
        String seg = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        if (seg.isEmpty() || KEYWORDS.contains(seg)) seg = "app" + seg;
        return "com.droidmux.apps." + seg;
    }

    private static boolean validPackage(String p) {
        if (!p.matches("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+")) return false;
        for (String seg : p.split("\\.")) if (KEYWORDS.contains(seg)) return false;
        return true;
    }

    private static void create(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        String name = null;
        String pkg = null;
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i).equals("--package") && i + 1 < args.size()) pkg = args.get(++i);
            else if (name == null) name = args.get(i);
            else {
                con.print(I18n.t("apk.usage_new"));
                return;
            }
        }
        if (name == null) {
            con.print(I18n.t("apk.usage_new"));
            return;
        }
        if (!name.matches("[A-Za-z][A-Za-z0-9_-]{0,30}")) {
            con.print(I18n.t("apk.bad_name"));
            return;
        }
        if (pkg == null) pkg = pkgFor(name);
        if (!validPackage(pkg)) {
            con.print(I18n.t("apk.bad_pkg"));
            return;
        }
        File proj = new File(appsDir(ctx), name);
        if (proj.exists()) {
            con.print(I18n.t("apk.exists", "C:\\DroidMux\\apps\\" + name));
            return;
        }
        writeText(new File(proj, "AndroidManifest.xml"),
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                        + "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"\n"
                        + "    package=\"" + pkg + "\"\n"
                        + "    android:versionCode=\"1\"\n"
                        + "    android:versionName=\"1.0\">\n"
                        + "    <uses-sdk android:minSdkVersion=\"24\" android:targetSdkVersion=\"30\" />\n"
                        + "    <application android:label=\"@string/app_name\" android:allowBackup=\"false\">\n"
                        + "        <activity android:name=\".MainActivity\">\n"
                        + "            <intent-filter>\n"
                        + "                <action android:name=\"android.intent.action.MAIN\" />\n"
                        + "                <category android:name=\"android.intent.category.LAUNCHER\" />\n"
                        + "            </intent-filter>\n"
                        + "        </activity>\n"
                        + "    </application>\n"
                        + "</manifest>\n");
        writeText(new File(proj, "res/values/strings.xml"),
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n    <string name=\"app_name\">" + name + "</string>\n</resources>\n");
        writeText(new File(proj, "src/" + pkg.replace('.', '/') + "/MainActivity.java"),
                "package " + pkg + ";\n\n"
                        + "import android.app.Activity;\n"
                        + "import android.os.Bundle;\n"
                        + "import android.view.Gravity;\n"
                        + "import android.view.View;\n"
                        + "import android.widget.Button;\n"
                        + "import android.widget.LinearLayout;\n"
                        + "import android.widget.TextView;\n\n"
                        + "public class MainActivity extends Activity {\n"
                        + "    private int count;\n\n"
                        + "    @Override\n"
                        + "    protected void onCreate(Bundle savedInstanceState) {\n"
                        + "        super.onCreate(savedInstanceState);\n"
                        + "        LinearLayout box = new LinearLayout(this);\n"
                        + "        box.setOrientation(LinearLayout.VERTICAL);\n"
                        + "        box.setGravity(Gravity.CENTER);\n"
                        + "        box.setPadding(48, 48, 48, 48);\n"
                        + "        final TextView text = new TextView(this);\n"
                        + "        text.setTextSize(22);\n"
                        + "        text.setText(\"Hello from " + name + "!\");\n"
                        + "        Button button = new Button(this);\n"
                        + "        button.setText(\"Tap me\");\n"
                        + "        button.setOnClickListener(new View.OnClickListener() {\n"
                        + "            @Override\n"
                        + "            public void onClick(View v) {\n"
                        + "                count++;\n"
                        + "                text.setText(\"Tapped \" + count + \" times\");\n"
                        + "            }\n"
                        + "        });\n"
                        + "        box.addView(text);\n"
                        + "        box.addView(button);\n"
                        + "        setContentView(box);\n"
                        + "    }\n"
                        + "}\n");
        DLog.i("apk-audit", "new project " + name + " package " + pkg);
        con.print(I18n.t("apk.created", "C:\\DroidMux\\apps\\" + name, pkg, name));
    }

    // ------------------------------------------------------------------ build, clean, list

    private static File findProject(Context ctx, DmCommands.Console con, String arg) throws IOException {
        File f;
        if (arg == null) {
            f = con.cwd();
        } else {
            f = WinFs.resolve(ctx, con.cwd(), arg);
            if (!new File(f, "AndroidManifest.xml").isFile() && arg.matches("[A-Za-z][A-Za-z0-9_-]*")) {
                File g = new File(appsDir(ctx), arg);
                if (new File(g, "AndroidManifest.xml").isFile()) f = g;
            }
        }
        return new File(f, "AndroidManifest.xml").isFile() ? f : null;
    }

    private static void build(Context ctx, DmCommands.Console con, Distro chosen, List<String> args) throws IOException {
        if (args.size() > 1) {
            con.print(I18n.t("apk.usage_build"));
            return;
        }
        File proj = findProject(ctx, con, args.isEmpty() ? null : args.get(0));
        if (proj == null) {
            con.print(I18n.t("apk.not_project"));
            return;
        }
        Distro d = toolsDistro(ctx, chosen);
        if (d == null) {
            con.print(I18n.t("apk.need_tools"));
            return;
        }
        String gProj = shared(proj);
        if (gProj == null) {
            con.print(I18n.t("compiler.src_path"));
            return;
        }
        String name = proj.getName();
        if (!name.matches("[A-Za-z0-9._-]+")) {
            con.print(I18n.t("apk.bad_name"));
            return;
        }
        File out = apkDir(ctx);
        if (!out.isDirectory() && !out.mkdirs()) throw new IOException(I18n.t("flash.no_dir", out.getPath()));
        String script = installScript(ctx);
        con.print(I18n.t("apk.building", name, d.label));
        DLog.i("apk-audit", "build " + name + " in " + d.id);
        int rc = con.runLinux(d, Arrays.asList("/bin/sh", script, "build", gProj, shared(out), name));
        DLog.i("apk-audit", "build exit " + rc);
        if (rc != 0) {
            con.print(I18n.t("apk.build_failed", rc));
            return;
        }
        File apk = new File(out, name + ".apk");
        con.print(I18n.t("apk.built", "C:\\DroidMux\\apk\\" + name + ".apk", Flasher.size(apk.length())));
        con.print(I18n.t("apk.install_hint"));
    }

    private static void clean(Context ctx, DmCommands.Console con, List<String> args) throws IOException {
        if (args.size() != 1) {
            con.print(I18n.t("apk.usage_clean"));
            return;
        }
        File proj = findProject(ctx, con, args.get(0));
        if (proj == null) {
            con.print(I18n.t("apk.not_project"));
            return;
        }
        File b = new File(proj, "build");
        if (b.isDirectory()) WinFs.deleteTree(b);
        con.print(I18n.t("apk.cleaned", proj.getName()));
    }

    private static void list(Context ctx, DmCommands.Console con) {
        con.print(I18n.t("apk.list_projects"));
        File[] ps = appsDir(ctx).listFiles();
        int n = 0;
        if (ps != null) {
            Arrays.sort(ps);
            for (File p : ps) {
                if (p.isDirectory() && new File(p, "AndroidManifest.xml").isFile()) {
                    con.print("  " + p.getName());
                    n++;
                }
            }
        }
        if (n == 0) con.print(I18n.t("apk.list_none"));
        con.print(I18n.t("apk.list_apks"));
        File[] as = apkDir(ctx).listFiles();
        n = 0;
        if (as != null) {
            Arrays.sort(as);
            for (File a : as) {
                if (a.isFile() && a.getName().endsWith(".apk")) {
                    con.print("  " + a.getName() + "  (" + Flasher.size(a.length()) + ")");
                    n++;
                }
            }
        }
        if (n == 0) con.print(I18n.t("apk.list_none"));
    }
}
