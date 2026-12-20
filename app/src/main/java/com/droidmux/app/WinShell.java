package com.droidmux.app;

import android.content.Context;
import android.os.Build;

import com.termux.terminal.PtyProcess;
import com.termux.terminal.VirtualShell;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Windows-style shell (Command Prompt or basic PowerShell) written in Java. It edits the command line itself,
 * runs the commands it knows (dir, cd, copy, del ...) and hands everything else to the real Android shell on a
 * real pseudo terminal, so programs such as nano or python behave normally.
 */
final class WinShell implements VirtualShell {
    enum Mode {CMD, POWERSHELL}

    private static final String[] CMD_NAMES = {"dir", "cd", "chdir", "cls", "echo", "type", "mkdir", "md", "rmdir",
            "rd", "del", "erase", "copy", "move", "ren", "rename", "ver", "whoami", "hostname", "date", "time", "help",
            "exit", "set", "where", "tasklist", "trash", "restore", "ping"};
    private static final String[] PS_NAMES = {"Get-ChildItem", "Set-Location", "Get-Location", "Get-Content",
            "Copy-Item", "Move-Item", "Remove-Item", "New-Item", "Rename-Item", "Clear-Host", "Write-Host",
            "Get-Process", "Get-Date", "exit", "help", "trash", "restore"};

    private final Context ctx;
    private final Mode mode;
    private VirtualHost host;
    private volatile int cols = 80;
    private volatile int rows = 24;
    private volatile File cwd;

    // line editor (main thread)
    private final StringBuilder line = new StringBuilder();
    private int cursor;
    private int curRow;
    private final List<String> history = new ArrayList<>();
    private int histPos;
    private String histDraft = "";
    private int escState;
    private final StringBuilder escParams = new StringBuilder();
    private final ByteArrayOutputStream utf = new ByteArrayOutputStream();
    private int utfNeed;
    private boolean lastWasCR;

    // command execution
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Object lock = new Object();
    private volatile boolean busy;
    private volatile boolean cancel;
    private volatile boolean exiting;
    private boolean extRunning;
    private PtyProcess child;
    private volatile int lastChildByte = '\n';
    private final StringBuilder out = new StringBuilder();

    WinShell(Context ctx, Mode mode) {
        this.ctx = ctx.getApplicationContext();
        this.mode = mode;
        this.cwd = WinFs.cRoot();
    }

    // ------------------------------------------------------------------ VirtualShell

    @Override
    public void onStart(VirtualHost h, int columns, int rowCount) {
        host = h;
        cols = columns;
        rows = rowCount;
        DLog.i("shell", "start " + mode + " " + columns + "x" + rowCount);
        StringBuilder b = new StringBuilder();
        if (mode == Mode.POWERSHELL) {
            // PowerShell blue, like the real thing.
            b.append("\033]11;#012456\007\033]10;#EEEDF0\007");
            b.append("\033[2J\033[H");
            b.append("DroidMux PowerShell (dasar)\r\n");
            b.append("Hanya sebagian cmdlet. Variabel, pipe, dan skrip .ps1 belum ada.\r\n");
        } else {
            b.append("DroidMux Terminal [Versi ").append(BuildConfig.VERSION_NAME).append("]\r\n");
            b.append("Gaya Command Prompt di atas shell Android.\r\n");
        }
        b.append("C:\\ = penyimpanan HP, D:\\ = folder rumah DroidMux. Ketik help untuk bantuan.\r\n");
        if (!WinFs.cRoot().canRead() || WinFs.cRoot().list() == null) {
            b.append("\r\nPERHATIAN: izin akses semua file belum diberikan, C:\\ tidak bisa dibaca.\r\n");
            b.append("Buka sidebar > Pengaturan > Beri akses semua file.\r\n");
        }
        b.append("\r\n");
        send(b.toString());
        redraw();
    }

    @Override
    public void onResize(int columns, int rowCount) {
        cols = columns;
        rows = rowCount;
        PtyProcess c = child;
        if (c != null) c.resize(columns, rowCount);
    }

    @Override
    public void onKill() {
        DLog.i("shell", "kill " + mode);
        PtyProcess c = child;
        if (c != null) c.kill();
        worker.shutdownNow();
        if (host != null) host.exit(0);
    }

    @Override
    public void onInput(byte[] data, int offset, int count) {
        PtyProcess c = child;
        if (c != null) {
            c.write(data, offset, count);
            return;
        }
        if (busy) {
            for (int i = 0; i < count; i++) {
                if (data[offset + i] == 3) {
                    cancel = true;
                    break;
                }
            }
            return;
        }
        for (int i = 0; i < count; i++) {
            feed(data[offset + i] & 0xFF);
            if (busy) return; // a command was started; ignore the rest of this chunk
        }
    }

    // ------------------------------------------------------------------ line editor

    private void feed(int b) {
        if (escState == 1) {
            if (b == '[') {
                escState = 2;
                escParams.setLength(0);
                return;
            }
            if (b == 'O') {
                escState = 3;
                return;
            }
            escState = 0; // lone ESC: clear the line, then handle this byte normally
            line.setLength(0);
            cursor = 0;
            redraw();
        } else if (escState == 2) {
            if (b >= 0x40 && b <= 0x7E) {
                escState = 0;
                csi((char) b, escParams.toString());
            } else {
                escParams.append((char) b);
            }
            return;
        } else if (escState == 3) {
            escState = 0;
            csi((char) b, "");
            return;
        }

        if (utfNeed > 0) {
            if ((b & 0xC0) == 0x80) {
                utf.write(b);
                if (--utfNeed == 0) {
                    insert(new String(utf.toByteArray(), StandardCharsets.UTF_8));
                    utf.reset();
                }
                return;
            }
            utfNeed = 0;
            utf.reset();
        }

        if (b == 0x1B) {
            escState = 1;
        } else if (b == '\r') {
            lastWasCR = true;
            submit();
        } else if (b == '\n') {
            if (lastWasCR) lastWasCR = false;
            else submit();
        } else {
            lastWasCR = false;
            switch (b) {
                case 0x7F:
                case 0x08:
                    if (cursor > 0) {
                        line.deleteCharAt(cursor - 1);
                        cursor--;
                        redraw();
                    }
                    break;
                case 0x03:
                    send("^C\r\n");
                    line.setLength(0);
                    cursor = 0;
                    curRow = 0;
                    redraw();
                    break;
                case 0x01:
                    cursor = 0;
                    redraw();
                    break;
                case 0x05:
                    cursor = line.length();
                    redraw();
                    break;
                case 0x0B:
                    line.setLength(cursor);
                    redraw();
                    break;
                case 0x15:
                    line.delete(0, cursor);
                    cursor = 0;
                    redraw();
                    break;
                case 0x0C:
                    send("\033[2J\033[3J\033[H");
                    curRow = 0;
                    redraw();
                    break;
                case 0x09:
                    complete();
                    break;
                default:
                    if (b >= 0x20 && b < 0x7F) {
                        insert(String.valueOf((char) b));
                    } else if (b >= 0xC0) {
                        utf.reset();
                        utf.write(b);
                        utfNeed = b >= 0xF0 ? 3 : b >= 0xE0 ? 2 : 1;
                    }
            }
        }
    }

    private void csi(char fin, String params) {
        switch (fin) {
            case 'A':
                historyMove(-1);
                break;
            case 'B':
                historyMove(1);
                break;
            case 'C':
                if (cursor < line.length()) {
                    cursor++;
                    redraw();
                }
                break;
            case 'D':
                if (cursor > 0) {
                    cursor--;
                    redraw();
                }
                break;
            case 'H':
                cursor = 0;
                redraw();
                break;
            case 'F':
                cursor = line.length();
                redraw();
                break;
            case '~':
                if (params.equals("1") || params.equals("7")) cursor = 0;
                else if (params.equals("4") || params.equals("8")) cursor = line.length();
                else if (params.equals("3") && cursor < line.length()) line.deleteCharAt(cursor);
                else return;
                redraw();
                break;
            default:
        }
    }

    private void insert(String s) {
        boolean atEnd = cursor == line.length();
        line.insert(cursor, s);
        cursor += s.length();
        if (atEnd && prompt().length() + line.length() < cols - 1) send(s);
        else redraw();
    }

    private void historyMove(int dir) {
        if (history.isEmpty()) return;
        if (histPos == history.size()) histDraft = line.toString();
        int np = histPos + dir;
        if (np < 0 || np > history.size()) return;
        histPos = np;
        line.setLength(0);
        line.append(histPos == history.size() ? histDraft : history.get(histPos));
        cursor = line.length();
        redraw();
    }

    private String prompt() {
        String p = WinFs.display(ctx, cwd);
        return mode == Mode.POWERSHELL ? "PS " + p + "> " : p + ">";
    }

    /** Redraws prompt and line (handles lines that wrap over several rows). */
    private void redraw() {
        int c = Math.max(cols, 2);
        String pr = prompt();
        int plen = pr.length();
        StringBuilder b = new StringBuilder();
        if (curRow > 0) b.append("\033[").append(curRow).append('A');
        b.append('\r').append(pr).append(line).append("\033[J");
        int end = plen + line.length();
        if (end > 0 && end % c == 0) b.append(" \r");
        int target = plen + cursor;
        int up = end / c - target / c;
        if (up > 0) b.append("\033[").append(up).append('A');
        b.append("\033[").append(target % c + 1).append('G');
        curRow = target / c;
        send(b.toString());
    }

    private void submit() {
        String cmd = line.toString();
        line.setLength(0);
        cursor = 0;
        curRow = 0;
        escState = 0;
        send("\r\n");
        String trimmed = cmd.trim();
        if (!trimmed.isEmpty()) {
            if (history.isEmpty() || !history.get(history.size() - 1).equals(trimmed)) history.add(trimmed);
        }
        histPos = history.size();
        histDraft = "";
        if (trimmed.isEmpty()) {
            redraw();
            return;
        }
        busy = true;
        cancel = false;
        final String run = trimmed;
        try {
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        DLog.i("cmd", run);
                        if (mode == Mode.POWERSHELL) runPs(run);
                        else runCmd(run);
                    } catch (Throwable t) {
                        DLog.e("cmd", "failed: " + run, t);
                        p("Kesalahan: " + (t.getMessage() == null ? t.toString() : t.getMessage()));
                    } finally {
                        flush();
                        boolean ext;
                        synchronized (lock) {
                            ext = extRunning;
                        }
                        if (!ext) finishCommand();
                    }
                }
            });
        } catch (RuntimeException e) {
            busy = false;
        }
    }

    private void finishCommand() {
        synchronized (lock) {
            if (!busy) return;
            busy = false;
        }
        if (exiting) return;
        StringBuilder b = new StringBuilder();
        if (lastChildByte != '\n') b.append("\r\n");
        lastChildByte = '\n';
        send(b.toString());
        redraw();
    }

    // ------------------------------------------------------------------ tab completion

    private void complete() {
        String s = line.substring(0, cursor);
        int sp = s.lastIndexOf(' ');
        String word = s.substring(sp + 1);
        boolean first = sp < 0;
        int sep = Math.max(word.lastIndexOf('\\'), word.lastIndexOf('/'));
        String dirPart = sep >= 0 ? word.substring(0, sep + 1) : "";
        String prefix = sep >= 0 ? word.substring(sep + 1) : word;
        List<String> cands = new ArrayList<>();
        try {
            File dir = dirPart.isEmpty() ? cwd : WinFs.resolve(ctx, cwd, dirPart);
            String[] names = dir.list();
            if (names != null) {
                Arrays.sort(names, String.CASE_INSENSITIVE_ORDER);
                for (String n : names) {
                    if (n.regionMatches(true, 0, prefix, 0, prefix.length())) {
                        cands.add(new File(dir, n).isDirectory() ? n + "\\" : n);
                    }
                }
            }
        } catch (IOException ignored) {
            // no candidates
        }
        if (first && dirPart.isEmpty()) {
            for (String n : mode == Mode.CMD ? CMD_NAMES : PS_NAMES) {
                if (n.regionMatches(true, 0, prefix, 0, prefix.length())) cands.add(n);
            }
        }
        if (cands.isEmpty()) return;
        String common = cands.get(0);
        for (String c : cands) {
            int i = 0;
            while (i < common.length() && i < c.length()
                    && Character.toLowerCase(common.charAt(i)) == Character.toLowerCase(c.charAt(i))) i++;
            common = common.substring(0, i);
        }
        if (common.length() > prefix.length()) {
            String add = common.substring(prefix.length());
            line.insert(cursor, add);
            cursor += add.length();
            redraw();
        } else if (cands.size() > 1) {
            StringBuilder b = new StringBuilder("\r\n");
            for (String c : cands) b.append(c).append("  ");
            b.append("\r\n");
            curRow = 0;
            send(b.toString());
            redraw();
        }
    }

    // ------------------------------------------------------------------ output helpers

    private void send(String s) {
        if (host == null || s.isEmpty()) return;
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        host.output(b, b.length);
    }

    /** Buffered line output for commands (worker thread). */
    private void p(String s) {
        out.append(s.replace("\r\n", "\n").replace("\n", "\r\n")).append("\r\n");
        if (out.length() > 3000) flush();
    }

    private void flush() {
        if (out.length() == 0) return;
        String s = out.toString();
        out.setLength(0);
        send(s);
    }

    // ------------------------------------------------------------------ tokenizing

    private static List<String> tokenize(String s, boolean singleQuotes) {
        List<String> t = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean in = false;
        char q = 0;
        boolean has = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (in) {
                if (ch == q) in = false;
                else cur.append(ch);
            } else if (ch == '"' || (singleQuotes && ch == '\'')) {
                in = true;
                q = ch;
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

    private static boolean isSwitch(String a) {
        return a.matches("(?i)/[a-z?](:.*)?");
    }

    // ------------------------------------------------------------------ Command Prompt

    private void runCmd(String line) throws IOException {
        if (line.matches("(?i)[a-z]:")) {
            File root = WinFs.driveRoot(ctx, line.charAt(0));
            if (root == null) p("Sistem tidak dapat menemukan drive yang ditentukan.");
            else cwd = root;
            return;
        }
        Matcher em = Pattern.compile("(?is)^echo\\s+(.*?)\\s*(>>?)\\s*(\\S+)\\s*$").matcher(line);
        if (em.matches()) {
            writeText(WinFs.resolve(ctx, cwd, em.group(3)), em.group(1) + "\n", em.group(2).equals(">>"));
            return;
        }
        List<String> t = tokenize(line, false);
        String c = t.get(0).toLowerCase(Locale.ROOT);
        if (c.length() > 2 && c.startsWith("cd") && ".\\/".indexOf(c.charAt(2)) >= 0) {
            // cd.. and cd\ without a space
            t = new ArrayList<>(Arrays.asList("cd", line.substring(2).trim()));
            c = "cd";
        }
        List<String> args = new ArrayList<>(t.subList(1, t.size()));
        switch (c) {
            case "dir":
                cmdDir(args);
                break;
            case "cd":
            case "chdir":
                cmdCd(args);
                break;
            case "cls":
                flush();
                send("\033[2J\033[3J\033[H");
                break;
            case "echo": {
                String rest = line.length() > 4 ? line.substring(4).trim() : "";
                p(rest);
                break;
            }
            case "type":
                for (String a : nonSwitch(args)) catFile(a);
                break;
            case "mkdir":
            case "md":
                for (String a : nonSwitch(args)) makeDir(a);
                break;
            case "rmdir":
            case "rd":
                cmdRmdir(args);
                break;
            case "del":
            case "erase":
                cmdDel(args);
                break;
            case "copy":
                cmdCopyMove(nonSwitch(args), false);
                break;
            case "move":
                cmdCopyMove(nonSwitch(args), true);
                break;
            case "ren":
            case "rename":
                cmdRename(nonSwitch(args));
                break;
            case "ver":
                p("");
                p("DroidMux Terminal [Versi " + BuildConfig.VERSION_NAME + "]");
                break;
            case "whoami":
                p(System.getProperty("user.name", "user"));
                break;
            case "hostname":
                p(Build.MODEL);
                break;
            case "date":
                p("Tanggal sekarang: " + WinFs.fmtDate(System.currentTimeMillis()));
                break;
            case "time":
                p("Waktu sekarang: " + WinFs.fmtTime(System.currentTimeMillis()));
                break;
            case "set": {
                Map<String, String> env = new HashMap<>(System.getenv());
                List<String> keys = new ArrayList<>(env.keySet());
                Collections.sort(keys, String.CASE_INSENSITIVE_ORDER);
                for (String k : keys) {
                    if (args.isEmpty() || k.toLowerCase(Locale.ROOT).startsWith(args.get(0).toLowerCase(Locale.ROOT))) {
                        p(k + "=" + env.get(k));
                    }
                }
                break;
            }
            case "where":
                if (args.isEmpty()) p("PETUNJUK: where <perintah>");
                else runExternal("command -v " + shq(args.get(0)));
                break;
            case "tasklist":
                runExternal("ps -A");
                break;
            case "ping":
                if (args.isEmpty() || line.contains(" -c")) runExternal(line);
                else runExternal("ping -c 4 " + line.substring(4).trim());
                break;
            case "help":
                helpCmd();
                break;
            case "trash":
                cmdTrash(args);
                break;
            case "restore":
                cmdRestore(args);
                break;
            case "exit":
                flush();
                exiting = true;
                host.exit(0);
                break;
            default:
                runExternal(line);
        }
    }

    private static List<String> nonSwitch(List<String> args) {
        List<String> r = new ArrayList<>();
        for (String a : args) if (!isSwitch(a)) r.add(a);
        return r;
    }

    private static boolean hasSwitch(List<String> args, char s) {
        for (String a : args) {
            if (isSwitch(a) && Character.toLowerCase(a.charAt(1)) == s) return true;
        }
        return false;
    }

    private void cmdCd(List<String> args) throws IOException {
        List<String> a = nonSwitch(args);
        if (a.isEmpty()) {
            p(WinFs.display(ctx, cwd));
            return;
        }
        File d = WinFs.resolve(ctx, cwd, join(a));
        if (!d.isDirectory()) {
            p("Sistem tidak dapat menemukan path yang ditentukan.");
            return;
        }
        cwd = d;
    }

    private static String join(List<String> a) {
        StringBuilder b = new StringBuilder();
        for (String s : a) {
            if (b.length() > 0) b.append(' ');
            b.append(s);
        }
        return b.toString();
    }

    private void cmdDir(List<String> args) throws IOException {
        boolean bare = hasSwitch(args, 'b');
        boolean sub = hasSwitch(args, 's');
        List<String> a = nonSwitch(args);
        List<File> targets = a.isEmpty() ? Collections.singletonList(cwd) : WinFs.expand(ctx, cwd, a.get(0));
        if (a.isEmpty() || !WinFs.hasWildcard(a.get(0))) {
            File d = targets.get(0);
            if (!d.exists()) {
                p("Berkas tidak ditemukan");
                return;
            }
            if (d.isDirectory()) {
                dirOne(d, bare, sub, new long[3]);
                return;
            }
        }
        long files = 0, bytes = 0;
        if (!bare) {
            p(" Isi direktori " + WinFs.display(ctx, targets.isEmpty() ? cwd : targets.get(0).getParentFile()));
            p("");
        }
        for (File f : targets) {
            if (bare) {
                p(f.getName());
            } else {
                dirLine(f);
                if (f.isFile()) {
                    files++;
                    bytes += f.length();
                }
            }
        }
        if (!bare) {
            p(String.format("%16s File %,15d byte", files, bytes));
        }
        if (targets.isEmpty()) p("Berkas tidak ditemukan");
    }

    private void dirOne(File d, boolean bare, boolean recurse, long[] total) {
        if (!bare) {
            p(" Isi direktori " + WinFs.display(ctx, d));
            p("");
            dirLine(d, ".");
            File par = d.getParentFile();
            if (par != null) dirLine(par, "..");
        }
        long files = 0, bytes = 0, dirs = 0;
        File[] list = WinFs.listSorted(d);
        for (File f : list) {
            if (cancel) return;
            if (bare) {
                p(recurse ? WinFs.display(ctx, f) : f.getName());
            } else {
                dirLine(f);
            }
            if (f.isDirectory()) dirs++;
            else {
                files++;
                bytes += f.length();
            }
        }
        total[0] += files;
        total[1] += bytes;
        total[2] += dirs;
        if (!bare) {
            p(String.format("%16s File %,15d byte", files, bytes));
            p(String.format("%16s Dir", dirs));
            p("");
        }
        if (recurse) {
            for (File f : list) {
                if (f.isDirectory() && !cancel) dirOne(f, bare, true, total);
            }
        }
    }

    private void dirLine(File f) {
        dirLine(f, f.getName());
    }

    private void dirLine(File f, String name) {
        long t = f.lastModified();
        String size = f.isDirectory() ? "<DIR>         " : String.format("%14s", WinFs.fmtNum(f.length()));
        p(WinFs.fmtDate(t) + "  " + WinFs.fmtTime(t) + "    " + size + " " + name);
    }

    private void catFile(String arg) throws IOException {
        for (File f : WinFs.expand(ctx, cwd, arg)) {
            if (!f.isFile()) {
                p("Sistem tidak dapat menemukan berkas yang ditentukan: " + arg);
                continue;
            }
            if (f.length() > 1024 * 1024) {
                p("Berkas lebih dari 1 MB, tidak ditampilkan. Pakai: head, tail, atau less.");
                continue;
            }
            byte[] buf = new byte[(int) f.length()];
            try (InputStream in = new FileInputStream(f)) {
                int n = 0, r;
                while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            }
            String s = new String(buf, StandardCharsets.UTF_8);
            if (s.endsWith("\n")) s = s.substring(0, s.length() - 1);
            p(s);
        }
    }

    private void makeDir(String arg) throws IOException {
        File d = WinFs.resolve(ctx, cwd, arg);
        if (d.exists()) p("Subdirektori atau berkas " + arg + " sudah ada.");
        else if (!d.mkdirs()) p("Tidak bisa membuat folder: " + arg);
    }

    private void writeText(File f, String text, boolean append) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f, append)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void cmdRmdir(List<String> args) throws IOException {
        boolean recurse = hasSwitch(args, 's');
        for (String a : nonSwitch(args)) {
            File d = WinFs.resolve(ctx, cwd, a);
            if (!d.isDirectory()) {
                p("Nama direktori tidak valid: " + a);
                continue;
            }
            if (!recurse) {
                String[] kids = d.list();
                if (kids != null && kids.length > 0) {
                    p("Direktori tidak kosong: " + a);
                    continue;
                }
            }
            trash(d);
        }
    }

    private void cmdDel(List<String> args) throws IOException {
        for (String a : nonSwitch(args)) {
            List<File> files = WinFs.expand(ctx, cwd, a);
            int n = 0;
            for (File f : files) {
                if (f.isFile()) {
                    trash(f);
                    n++;
                }
            }
            if (n == 0) p("Tidak ditemukan: " + a);
        }
    }

    private void trash(File f) {
        if (WinFs.isProtected(ctx, f)) {
            p("Akses ditolak (dilindungi): " + WinFs.display(ctx, f));
            return;
        }
        try {
            String id = Trash.moveToTrash(ctx, f);
            DLog.i("trash", "moved " + f + " -> " + id);
            p("Dipindahkan ke Tempat Sampah: " + f.getName() + "  (pulihkan: restore " + id + ")");
        } catch (IOException e) {
            p("Gagal: " + e.getMessage());
        }
    }

    private void cmdCopyMove(List<String> a, boolean move) throws IOException {
        if (a.size() < 2) {
            p("Sintaks perintah tidak benar. Pakai: " + (move ? "move" : "copy") + " <sumber> <tujuan>");
            return;
        }
        File dst = WinFs.resolve(ctx, cwd, a.get(1));
        List<File> srcs = WinFs.expand(ctx, cwd, a.get(0));
        int n = 0;
        for (File src : srcs) {
            if (!src.exists()) continue;
            File target = dst.isDirectory() ? new File(dst, src.getName()) : dst;
            if (target.exists() && target.isFile()) {
                p("Berkas sudah ada, tidak ditimpa: " + target.getName());
                continue;
            }
            if (move) {
                if (WinFs.isProtected(ctx, src)) {
                    p("Akses ditolak (dilindungi): " + src.getName());
                    continue;
                }
                if (!src.renameTo(target)) {
                    WinFs.copyTree(src, target);
                    WinFs.deleteTree(src);
                }
            } else {
                WinFs.copyTree(src, target);
            }
            n++;
        }
        p(String.format("%16d berkas %s.", n, move ? "dipindahkan" : "disalin"));
    }

    private void cmdRename(List<String> a) throws IOException {
        if (a.size() < 2) {
            p("Sintaks perintah tidak benar. Pakai: ren <berkas> <nama baru>");
            return;
        }
        File src = WinFs.resolve(ctx, cwd, a.get(0));
        if (!src.exists()) {
            p("Sistem tidak dapat menemukan berkas yang ditentukan.");
            return;
        }
        File dst = new File(src.getParentFile(), a.get(1));
        if (dst.exists()) p("Nama sudah dipakai: " + a.get(1));
        else if (!src.renameTo(dst)) p("Gagal mengganti nama.");
    }

    private void cmdTrash(List<String> args) {
        if (hasSwitch(args, 'e')) {
            p("Mengosongkan: " + Trash.empty(ctx) + " item dihapus permanen.");
            return;
        }
        List<Trash.Item> items = Trash.list(ctx);
        if (items.isEmpty()) {
            p("Tempat Sampah kosong.");
            return;
        }
        for (Trash.Item it : items) {
            p(it.id + "  " + WinFs.fmtDate(it.time) + " " + WinFs.fmtTime(it.time) + "  " + it.originalPath);
        }
        p("");
        p("Pulihkan: restore <id>     Kosongkan: trash /e");
    }

    private void cmdRestore(List<String> args) {
        if (args.isEmpty()) {
            p("Pakai: restore <id>   (lihat id dengan: trash)");
            return;
        }
        Trash.Item it = Trash.find(ctx, args.get(0));
        if (it == null) {
            p("Id tidak ditemukan: " + args.get(0));
            return;
        }
        try {
            p("Dipulihkan ke: " + Trash.restore(it));
        } catch (IOException e) {
            p("Gagal memulihkan: " + e.getMessage());
        }
    }

    private void helpCmd() {
        p("Perintah bawaan (gaya Command Prompt):");
        p("  DIR [path] [/b] [/s]      CD [path]       CLS         ECHO teks [> file]");
        p("  TYPE file                 MKDIR/MD dir    RMDIR/RD dir [/s]");
        p("  DEL file (boleh * ?)      COPY src dst    MOVE src dst   REN file baru");
        p("  VER  DATE  TIME  WHOAMI  HOSTNAME  SET  WHERE  TASKLIST  EXIT");
        p("  TRASH [/e]                RESTORE id      C:  D:  (pindah drive)");
        p("");
        p("DEL dan RMDIR memindahkan ke Tempat Sampah, bukan menghapus permanen.");
        p("Perintah lain (ls, python, nano, ping, ...) dijalankan oleh shell Android.");
        p("C:\\ = penyimpanan HP (/storage/emulated/0), D:\\ = folder rumah DroidMux.");
    }

    // ------------------------------------------------------------------ PowerShell (basic)

    private static final Map<String, String> PS_ALIAS = new HashMap<>();

    static {
        String[][] a = {
                {"get-childitem", "get-childitem", "gci", "ls", "dir"},
                {"set-location", "set-location", "sl", "cd", "chdir"},
                {"get-location", "get-location", "gl", "pwd"},
                {"get-content", "get-content", "gc", "cat", "type"},
                {"copy-item", "copy-item", "cpi", "cp", "copy"},
                {"move-item", "move-item", "mi", "mv", "move"},
                {"remove-item", "remove-item", "ri", "rm", "del", "erase", "rd", "rmdir"},
                {"new-item", "new-item", "ni", "mkdir", "md"},
                {"rename-item", "rename-item", "rni", "ren", "rename"},
                {"clear-host", "clear-host", "cls", "clear"},
                {"write-host", "write-host", "write-output", "write", "echo"},
                {"get-process", "get-process", "gps", "ps"},
                {"get-date", "get-date"},
                {"exit", "exit"},
                {"help", "help", "get-help"},
                {"trash", "trash"},
                {"restore", "restore"},
        };
        for (String[] row : a) for (int i = 1; i < row.length; i++) PS_ALIAS.put(row[i], row[0]);
    }

    private void runPs(String line) throws IOException {
        if (line.matches("(?i)[a-z]:")) {
            File root = WinFs.driveRoot(ctx, line.charAt(0));
            if (root == null) p("Drive tidak ditemukan.");
            else cwd = root;
            return;
        }
        List<String> t = tokenize(line, true);
        String name = t.get(0).toLowerCase(Locale.ROOT);
        String canon = PS_ALIAS.get(name);
        if (canon == null) {
            runExternal(line);
            return;
        }
        List<String> rest = new ArrayList<>(t.subList(1, t.size()));
        switch (canon) {
            case "get-childitem":
                psList(rest);
                break;
            case "set-location": {
                List<String> pos = psPositional(rest, "path", "literalpath");
                if (pos.isEmpty()) {
                    cwd = WinFs.cRoot();
                    break;
                }
                File d = WinFs.resolve(ctx, cwd, pos.get(0));
                if (d.isDirectory()) cwd = d;
                else p("Tidak dapat menemukan path '" + pos.get(0) + "' karena tidak ada.");
                break;
            }
            case "get-location":
                p("");
                p("Path");
                p("----");
                p(WinFs.display(ctx, cwd));
                p("");
                break;
            case "get-content":
                for (String a : psPositional(rest, "path", "literalpath")) catFile(a);
                break;
            case "copy-item":
            case "move-item": {
                List<String> pos = psPositional(rest, "path", "destination", "literalpath");
                cmdCopyMove(pos, canon.equals("move-item"));
                break;
            }
            case "remove-item": {
                boolean recurse = psFlag(rest, "recurse");
                for (String a : psPositional(rest, "path", "literalpath")) {
                    for (File f : WinFs.expand(ctx, cwd, a)) {
                        if (!f.exists()) {
                            p("Tidak dapat menemukan path '" + a + "' karena tidak ada.");
                        } else if (f.isDirectory() && !recurse && f.list() != null && f.list().length > 0) {
                            p("Folder '" + f.getName() + "' tidak kosong. Tambahkan -Recurse untuk menghapusnya.");
                        } else {
                            trash(f);
                        }
                    }
                }
                break;
            }
            case "new-item":
                psNewItem(rest, name);
                break;
            case "rename-item":
                cmdRename(psPositional(rest, "path", "newname"));
                break;
            case "clear-host":
                flush();
                send("\033[2J\033[3J\033[H");
                break;
            case "write-host":
                p(join(psPositional(rest, "object")));
                break;
            case "get-process":
                runExternal("ps -A");
                break;
            case "get-date":
                p(WinFs.fmtDate(System.currentTimeMillis()) + " " + WinFs.fmtTime(System.currentTimeMillis()));
                break;
            case "help":
                helpPs();
                break;
            case "trash":
                cmdTrash(rest);
                break;
            case "restore":
                cmdRestore(rest);
                break;
            case "exit":
                flush();
                exiting = true;
                host.exit(0);
                break;
            default:
                runExternal(line);
        }
    }

    /** Values of the named parameters (in order) plus positional values; other -Switches are skipped. */
    private static List<String> psPositional(List<String> args, String... valueParams) {
        List<String> value = Arrays.asList(valueParams);
        List<String> pos = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.length() > 1 && a.charAt(0) == '-' && !Character.isDigit(a.charAt(1))) {
                String n = a.substring(1).toLowerCase(Locale.ROOT);
                if (value.contains(n) && i + 1 < args.size()) pos.add(args.get(++i));
            } else {
                pos.add(a);
            }
        }
        return pos;
    }

    private static boolean psFlag(List<String> args, String name) {
        for (String a : args) if (a.equalsIgnoreCase("-" + name)) return true;
        return false;
    }

    private static String psValue(List<String> args, String name) {
        for (int i = 0; i < args.size() - 1; i++) if (args.get(i).equalsIgnoreCase("-" + name)) return args.get(i + 1);
        return null;
    }

    private void psNewItem(List<String> rest, String alias) throws IOException {
        String type = psValue(rest, "itemtype");
        String nm = psValue(rest, "name");
        List<String> pos = psPositional(rest, "path", "itemtype", "name", "value");
        boolean dir = alias.equals("mkdir") || alias.equals("md")
                || (type != null && type.toLowerCase(Locale.ROOT).startsWith("d"));
        File base = pos.isEmpty() ? cwd : WinFs.resolve(ctx, cwd, pos.get(0));
        File target = nm != null ? new File(base, nm) : base;
        if (target.exists()) {
            p("Item dengan nama '" + target.getName() + "' sudah ada.");
        } else if (dir) {
            if (!target.mkdirs()) p("Gagal membuat folder.");
        } else {
            File par = target.getParentFile();
            if (par != null) par.mkdirs();
            if (!target.createNewFile()) p("Gagal membuat berkas.");
            String v = psValue(rest, "value");
            if (v != null) writeText(target, v, false);
        }
    }

    private void psList(List<String> rest) throws IOException {
        boolean nameOnly = psFlag(rest, "name");
        boolean recurse = psFlag(rest, "recurse");
        List<String> pos = psPositional(rest, "path", "literalpath", "filter");
        List<File> targets = pos.isEmpty() ? Collections.singletonList(cwd) : WinFs.expand(ctx, cwd, pos.get(0));
        for (File d : targets) {
            if (!d.exists()) {
                p("Tidak dapat menemukan path '" + d.getName() + "' karena tidak ada.");
            } else if (d.isDirectory()) {
                psListDir(d, nameOnly, recurse);
            } else {
                psHeader(d.getParentFile());
                psRow(d, nameOnly);
                p("");
            }
        }
    }

    private void psHeader(File d) {
        p("");
        p("    Direktori: " + WinFs.display(ctx, d));
        p("");
        p("Mode           TanggalUbah      Ukuran Nama");
        p("----           -----------      ------ ----");
    }

    private void psRow(File f, boolean nameOnly) {
        if (nameOnly) {
            p(f.getName());
            return;
        }
        long t = f.lastModified();
        p(String.format("%-6s  %10s %5s %11s %s", f.isDirectory() ? "d-----" : "-a----", WinFs.fmtDate(t),
                WinFs.fmtTime(t), f.isDirectory() ? "" : String.valueOf(f.length()), f.getName()));
    }

    private void psListDir(File d, boolean nameOnly, boolean recurse) {
        File[] list = WinFs.listSorted(d);
        if (!nameOnly) psHeader(d);
        for (File f : list) {
            if (cancel) return;
            psRow(f, nameOnly);
        }
        if (!nameOnly) p("");
        if (recurse) {
            for (File f : list) if (f.isDirectory() && !cancel) psListDir(f, nameOnly, true);
        }
    }

    private void helpPs() {
        p("Cmdlet yang tersedia (versi dasar):");
        p("  Get-ChildItem (ls, dir, gci) [-Path] [-Recurse] [-Name]");
        p("  Set-Location (cd, sl)   Get-Location (pwd)   Get-Content (cat, type)");
        p("  Copy-Item (cp)   Move-Item (mv)   Remove-Item (rm, del) [-Recurse]");
        p("  New-Item (ni) -ItemType Directory|File -Name x   mkdir   Rename-Item (ren)");
        p("  Clear-Host (cls)   Write-Host (echo)   Get-Process (ps)   Get-Date   exit");
        p("  trash   restore <id>");
        p("Belum ada: variabel, pipe, skrip .ps1. Remove-Item memindahkan ke Tempat Sampah.");
    }

    // ------------------------------------------------------------------ external programs

    private static String shq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private String[] childEnv() {
        Map<String, String> env = new HashMap<>(System.getenv());
        env.put("HOME", WinFs.home(ctx).getAbsolutePath());
        env.put("TERM", "xterm-256color");
        env.put("COLORTERM", "truecolor");
        env.put("LANG", "en_US.UTF-8");
        env.put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
        env.put("EXTERNAL_STORAGE", WinFs.cRoot().getAbsolutePath());
        env.put("PATH", "/system/bin:/system/xbin:/vendor/bin" + (System.getenv("PATH") == null ? ""
                : ":" + System.getenv("PATH")));
        String[] r = new String[env.size()];
        int i = 0;
        for (Map.Entry<String, String> e : env.entrySet()) r[i++] = e.getKey() + "=" + e.getValue();
        return r;
    }

    private void runExternal(String raw) {
        flush();
        String cmdline = WinFs.convertPaths(ctx, raw);
        DLog.i("exec", cmdline + "  (cwd " + cwd + ")");
        lastChildByte = '\n';
        synchronized (lock) {
            extRunning = true;
        }
        try {
            PtyProcess proc = PtyProcess.start("/system/bin/sh", cwd.getAbsolutePath(),
                    new String[]{"sh", "-c", cmdline}, childEnv(), rows, cols, new PtyProcess.Listener() {
                        @Override
                        public void onOutput(byte[] data, int length) {
                            lastChildByte = data[length - 1] & 0xFF;
                            host.output(data, length);
                        }

                        @Override
                        public void onExit(int status) {
                            DLog.i("exec", "exit " + status);
                            synchronized (lock) {
                                extRunning = false;
                                child = null;
                            }
                            finishCommand();
                        }
                    });
            synchronized (lock) {
                if (extRunning) child = proc;
            }
        } catch (IOException | RuntimeException e) {
            DLog.e("exec", "start failed", e);
            synchronized (lock) {
                extRunning = false;
            }
            p("Gagal menjalankan perintah: " + e.getMessage());
        }
    }
}
