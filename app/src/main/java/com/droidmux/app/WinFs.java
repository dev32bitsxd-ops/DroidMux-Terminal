package com.droidmux.app;

import android.content.Context;
import android.os.Environment;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Windows-style path handling: C:\ = shared storage (the only drive). */
final class WinFs {
    
    private static final SimpleDateFormat DATE = new SimpleDateFormat("dd/MM/yyyy", Locale.US);
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm", Locale.US);
    private static final Pattern WIN_PATH = Pattern.compile("(?<![A-Za-z0-9])([A-Za-z]):[\\\\/]([^\\s\"'|<>&;]*)");

    private WinFs() {
    }

    static File cRoot() {
        return Environment.getExternalStorageDirectory();
    }

    static File home(Context c) {
        File h = new File(c.getFilesDir(), "home");
        h.mkdirs();
        return h;
    }

    /** C:\DroidMux, the folder shared with Linux (/sdcard/DroidMux); falls back to the private home. */
    static File userDir(Context c) {
        File u = new File(cRoot(), "DroidMux");
        if (!u.isDirectory() && !u.mkdirs()) return home(c);
        return u;
    }

    static File driveRoot(Context c, char d) {
        return Character.toUpperCase(d) == 'C' ? cRoot() : null;
    }

    private static boolean under(File f, File root) {
        String p = f.getAbsolutePath();
        String r = root.getAbsolutePath();
        return p.equals(r) || p.startsWith(r + "/");
    }

    /** 'C' or 0 for paths outside the drive. */
    static char driveOf(Context c, File f) {
        return under(f, cRoot()) ? 'C' : 0;
    }

    static String display(Context c, File f) {
        char d = driveOf(c, f);
        if (d == 0) return f.getAbsolutePath();
        String root = driveRoot(c, d).getAbsolutePath();
        String rest = f.getAbsolutePath().substring(root.length());
        return d + ":" + (rest.isEmpty() ? "\\" : rest.replace('/', '\\'));
    }

    static File resolve(Context c, File cwd, String arg) throws IOException {
        String a = arg.trim();
        if (a.isEmpty()) return cwd;
        File home = userDir(c);
        if (a.equals("~")) return home;
        if (a.startsWith("~/") || a.startsWith("~\\")) return canon(new File(home, a.substring(2).replace('\\', '/')));
        File base;
        String rest;
        if (a.length() >= 2 && Character.isLetter(a.charAt(0)) && a.charAt(1) == ':') {
            char d = Character.toUpperCase(a.charAt(0));
            File root = driveRoot(c, d);
            if (root == null) throw new IOException(I18n.t("err.drive"));
            rest = a.substring(2);
            if (rest.startsWith("\\") || rest.startsWith("/") || rest.isEmpty()) base = root;
            else base = driveOf(c, cwd) == d ? cwd : root;
        } else if (a.startsWith("\\")) {
            char d = driveOf(c, cwd);
            base = d == 0 ? new File("/") : driveRoot(c, d);
            rest = a;
        } else if (a.startsWith("/")) {
            return canon(new File(a.replace('\\', '/')));
        } else {
            base = cwd;
            rest = a;
        }
        return canon(new File(base, rest.replace('\\', '/')));
    }

    private static File canon(File f) {
        try {
            return f.getCanonicalFile();
        } catch (IOException e) {
            return f.getAbsoluteFile();
        }
    }

    static boolean hasWildcard(String s) {
        return s.indexOf('*') >= 0 || s.indexOf('?') >= 0;
    }

    /** Expands an argument that may contain * or ? in its last path component. */
    static List<File> expand(Context c, File cwd, String arg) throws IOException {
        if (!hasWildcard(arg)) return Collections.singletonList(resolve(c, cwd, arg));
        String norm = arg.replace('\\', '/');
        int slash = norm.lastIndexOf('/');
        String dirPart = slash >= 0 ? arg.substring(0, slash + 1) : "";
        String pattern = slash >= 0 ? norm.substring(slash + 1) : norm;
        File dir = dirPart.isEmpty() ? cwd : resolve(c, cwd, dirPart);
        StringBuilder re = new StringBuilder();
        for (char ch : pattern.toCharArray()) {
            if (ch == '*') re.append(".*");
            else if (ch == '?') re.append('.');
            else re.append(Pattern.quote(String.valueOf(ch)));
        }
        Pattern p = Pattern.compile(re.toString(), Pattern.CASE_INSENSITIVE);
        List<File> out = new ArrayList<>();
        File[] all = dir.listFiles();
        if (all != null) {
            for (File f : all) if (p.matcher(f.getName()).matches()) out.add(f);
        }
        sortByName(out);
        return out;
    }

    static void sortByName(List<File> files) {
        Collections.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
    }

    static File[] listSorted(File dir) {
        File[] f = dir.listFiles();
        if (f == null) return new File[0];
        List<File> l = new ArrayList<>(Arrays.asList(f));
        sortByName(l);
        return l.toArray(new File[0]);
    }

    /** Never allow deleting a drive root, the root of the file system or the trash itself. */
    static boolean isProtected(Context c, File f) {
        String p = f.getAbsolutePath();
        if (p.equals("/") || p.equals("/storage") || p.equals("/storage/emulated")) return true;
        if (p.equals(cRoot().getAbsolutePath()) || p.equals(home(c).getAbsolutePath())) return true;
        if (under(f, Trash.sharedRoot()) || under(f, Trash.privateRoot(c))) return true;
        File parent = f.getParentFile();
        return parent == null || !parent.canWrite();
    }

    static String convertPaths(Context c, String line) {
        Matcher m = WIN_PATH.matcher(line);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            File root = driveRoot(c, m.group(1).charAt(0));
            String rep = root == null ? m.group() : root.getAbsolutePath() + "/" + m.group(2).replace('\\', '/');
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Like convertPaths, but for commands run in a distro: C:\\ becomes /sdcard. */
    static String convertPathsAlpine(String line) {
        Matcher m = WIN_PATH.matcher(line);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            char d = Character.toLowerCase(m.group(1).charAt(0));
            String rep = m.group();
            if (d == 'c') rep = "/sdcard/" + m.group(2).replace('\\', '/');
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static String fmtDate(long t) {
        return DATE.format(new Date(t));
    }

    static String fmtTime(long t) {
        return TIME.format(new Date(t));
    }

    static String fmtNum(long n) {
        return String.format(Locale.US, "%,d", n);
    }

    static void copyTree(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) throw new IOException(I18n.t("err.mkdir_failed", dst));
            File[] kids = src.listFiles();
            if (kids != null) for (File k : kids) copyTree(k, new File(dst, k.getName()));
        } else {
            try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
    }

    /** Deletes a file or folder tree. Symbolic links are removed, never followed (distro rootfs has absolute ones). */
    static boolean deleteTree(File f) {
        boolean link = false;
        try {
            link = OsConstants.S_ISLNK(Os.lstat(f.getPath()).st_mode);
        } catch (Exception ignored) {
            // not a link, or not readable: handled below
        }
        File[] kids = !link && f.isDirectory() ? f.listFiles() : null;
        boolean ok = true;
        if (kids != null) for (File k : kids) ok &= deleteTree(k);
        return f.delete() && ok;
    }
}
