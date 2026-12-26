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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A Windows-style shell (Command Prompt or basic PowerShell) written in Java. It edits the command line itself,
 * runs the commands it knows (dir, cd, copy, del ...) and hands everything else to the real Android shell on a
 * real pseudo terminal, so programs such as nano or python behave normally.
 */
final class WinShell implements VirtualShell {
    enum Mode {CMD, POWERSHELL, API}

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
    private final ApiProviders.Provider provider;
    private volatile String apiCwd = "/";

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
    private volatile BlockingQueue<String> inputQ;
    private volatile String promptOverride;
    private static final String CANCEL = new String("\0cancel");
    private PtyProcess child;
    private volatile int lastChildByte = '\n';
    private final StringBuilder out = new StringBuilder();

    WinShell(Context ctx, Mode mode) {
        this.ctx = ctx.getApplicationContext();
        this.mode = mode;
        this.cwd = WinFs.cRoot();
        this.provider = mode == Mode.API ? ApiProviders.current(this.ctx) : null;
    }

    // ------------------------------------------------------------------ VirtualShell

    @Override
    public void onStart(VirtualHost h, int columns, int rowCount) {
        host = h;
        cols = columns;
        rows = rowCount;
        DLog.i("shell", "start " + mode + " " + columns + "x" + rowCount);
        StringBuilder b = new StringBuilder();
        if (mode == Mode.API) {
            b.append("\033[2J\033[H\033[31m");
            b.append(I18n.t("sh.banner.api1", provider == null ? "-" : provider.label())).append("\r\n");
            b.append(I18n.t("sh.banner.api2")).append("\r\n");
            b.append(I18n.t("sh.banner.api3")).append("\r\n\033[0m\r\n");
            DLog.i("api-audit", "API shell opened, provider=" + (provider == null ? "none" : provider.id()));
            send(b.toString());
            redraw();
            return;
        }
        Prefs pr = new Prefs(ctx);
        if (!pr.welcomed()) {
            pr.setWelcomed(true);
            if (mode == Mode.POWERSHELL) b.append("\033]11;#012456\007\033]10;#EEEDF0\007");
            b.append("\033[2J\033[H\033[1;32m").append(I18n.t("welcome.title")).append("\033[0m\r\n");
            b.append(I18n.t("welcome.about")).append("\r\n");
            b.append(I18n.t("welcome.version", BuildConfig.VERSION_NAME)).append("\r\n");
            b.append(I18n.t("welcome.support")).append("\r\n");
            b.append(I18n.t("welcome.tips", I18n.t("tip.1"))).append("\r\n");
            if (!WinFs.cRoot().canRead() || WinFs.cRoot().list() == null) {
                b.append("\r\n").append(I18n.t("sh.banner.noperm1")).append("\r\n");
                b.append(I18n.t("sh.banner.noperm2")).append("\r\n");
            }
            b.append("\r\n");
            send(b.toString());
            if (AlpineManager.prootAvailable(ctx) && !AlpineManager.installed(ctx, Distro.ALPINE)) {
                startAutoSetup();
            } else {
                redraw();
            }
            return;
        }
        if (mode == Mode.POWERSHELL) {
            // PowerShell blue, like the real thing.
            b.append("\033]11;#012456\007\033]10;#EEEDF0\007");
            b.append("\033[2J\033[H");
            b.append(I18n.t("sh.banner.ps1")).append("\r\n");
            b.append(I18n.t("sh.banner.ps2")).append("\r\n");
        } else {
            b.append(I18n.t("sh.banner.cmd1", BuildConfig.VERSION_NAME)).append("\r\n");
            b.append(I18n.t("sh.banner.cmd2")).append("\r\n");
        }
        b.append(I18n.t("sh.banner.drives")).append("\r\n");
        if (!WinFs.cRoot().canRead() || WinFs.cRoot().list() == null) {
            b.append("\r\n").append(I18n.t("sh.banner.noperm1")).append("\r\n");
            b.append(I18n.t("sh.banner.noperm2")).append("\r\n");
        }
        b.append(I18n.t("sh.tip", I18n.t("tip." + (1 + new java.util.Random().nextInt(8))))).append("\r\n");
        b.append("\r\n");
        send(b.toString());
        redraw();
    }

    /** First launch: install Alpine in the background of the first session, with progress. */
    private void startAutoSetup() {
        busy = true;
        cancel = false;
        try {
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        p(I18n.t("welcome.setup"));
                        boolean ok = AlpineManager.install(ctx, Distro.ALPINE, new AlpineManager.Out() {
                            @Override
                            public void line(String s) {
                                p(s);
                            }

                            @Override
                            public void progress(String s) {
                                flush();
                                send("\r\033[2K" + s);
                            }

                            @Override
                            public boolean cancelled() {
                                return cancel;
                            }
                        });
                        p(I18n.t(ok ? "welcome.ready" : "welcome.failed"));
                    } catch (Throwable t) {
                        DLog.e("welcome", "auto setup failed", t);
                        p(I18n.t("err.generic", t.getMessage() == null ? t.toString() : t.getMessage()));
                    } finally {
                        flush();
                        finishCommand();
                    }
                }
            });
        } catch (RuntimeException e) {
            busy = false;
            redraw();
        }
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
        if (busy && inputQ == null) {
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
            if (busy && inputQ == null) return; // a command was started; ignore the rest of this chunk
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
                case 0x03: {
                    send("^C\r\n");
                    line.setLength(0);
                    cursor = 0;
                    curRow = 0;
                    BlockingQueue<String> q = inputQ;
                    if (q != null) {
                        cancel = true;
                        promptOverride = null;
                        q.offer(CANCEL);
                        break;
                    }
                    redraw();
                    break;
                }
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
        String po = promptOverride;
        if (po != null) return po;
        if (mode == Mode.API) return (provider != null && provider.id().equals(ApiProviders.SHIZUKU_ID) ? "shizuku" : "api")
                + ":" + apiCwd + " $ ";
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
        boolean red = mode == Mode.API && promptOverride == null;
        b.append('\r').append(red ? "\033[31m" + pr + "\033[0m" : pr).append(line).append("\033[J");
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
        BlockingQueue<String> q = inputQ;
        if (q != null) {
            promptOverride = null;
            q.offer(cmd);
            return;
        }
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
                        else if (mode == Mode.API) runApi(run);
                        else runCmd(run);
                    } catch (Throwable t) {
                        DLog.e("cmd", "failed: " + run, t);
                        p(I18n.t("err.generic", t.getMessage() == null ? t.toString() : t.getMessage()));
                    } finally {
                        flush();
                        finishCommand();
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
        if (mode == Mode.API) return;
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
            for (String n : DmCommands.NAMES) {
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
            if (root == null) p(I18n.t("err.drive"));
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
                p(I18n.t("sh.banner.cmd1", BuildConfig.VERSION_NAME));
                break;
            case "whoami":
                p(System.getProperty("user.name", "user"));
                break;
            case "hostname":
                p(Build.MODEL);
                break;
            case "date":
                p(I18n.t("date.now", WinFs.fmtDate(System.currentTimeMillis())));
                break;
            case "time":
                p(I18n.t("time.now", WinFs.fmtTime(System.currentTimeMillis())));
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
                if (args.isEmpty()) p(I18n.t("where.usage"));
                else runAndroid("command -v " + shq(args.get(0)));
                break;
            case "tasklist":
                runAndroid("ps -A");
                break;
            case "ping":
                if (args.isEmpty() || line.contains(" -c")) runAndroid(line);
                else runAndroid("ping -c 4 " + line.substring(4).trim());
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
                if (DmCommands.handles(t.get(0))) dm(t.get(0), args);
                else runExternal(line);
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
            p(I18n.t("err.path"));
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
                p(I18n.t("err.file_not_found"));
                return;
            }
            if (d.isDirectory()) {
                dirOne(d, bare, sub, new long[3]);
                return;
            }
        }
        long files = 0, bytes = 0;
        if (!bare) {
            p(I18n.t("dir.of", WinFs.display(ctx, targets.isEmpty() ? cwd : targets.get(0).getParentFile())));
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
            p(String.format(Locale.US, "%16s %s %,15d %s", files, I18n.t("dir.files_label"), bytes, I18n.t("dir.bytes")));
        }
        if (targets.isEmpty()) p(I18n.t("err.file_not_found"));
    }

    private void dirOne(File d, boolean bare, boolean recurse, long[] total) {
        if (!bare) {
            p(I18n.t("dir.of", WinFs.display(ctx, d)));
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
            p(String.format(Locale.US, "%16s %s %,15d %s", files, I18n.t("dir.files_label"), bytes, I18n.t("dir.bytes")));
            p(String.format(Locale.US, "%16s %s", dirs, I18n.t("dir.dirs_label")));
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
                p(I18n.t("err.not_a_file", arg));
                continue;
            }
            if (f.length() > 1024 * 1024) {
                p(I18n.t("err.too_big"));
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
        if (d.exists()) p(I18n.t("err.exists", arg));
        else if (!d.mkdirs()) p(I18n.t("err.mkdir_failed", arg));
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
                p(I18n.t("err.invalid_dir", a));
                continue;
            }
            if (!recurse) {
                String[] kids = d.list();
                if (kids != null && kids.length > 0) {
                    p(I18n.t("err.not_empty", a));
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
            if (n == 0) p(I18n.t("err.no_match", a));
        }
    }

    private void trash(File f) {
        if (WinFs.isProtected(ctx, f)) {
            p(I18n.t("err.denied", WinFs.display(ctx, f)));
            return;
        }
        try {
            String id = Trash.moveToTrash(ctx, f);
            DLog.i("trash", "moved " + f + " -> " + id);
            p(I18n.t("trash.moved", f.getName(), id));
        } catch (IOException e) {
            p(I18n.t("trash.failed", e.getMessage()));
        }
    }

    private void cmdCopyMove(List<String> a, boolean move) throws IOException {
        if (a.size() < 2) {
            p(I18n.t(move ? "move.usage" : "copy.usage"));
            return;
        }
        File dst = WinFs.resolve(ctx, cwd, a.get(1));
        List<File> srcs = WinFs.expand(ctx, cwd, a.get(0));
        int n = 0;
        for (File src : srcs) {
            if (!src.exists()) continue;
            File target = dst.isDirectory() ? new File(dst, src.getName()) : dst;
            if (target.exists() && target.isFile()) {
                p(I18n.t("err.exists_skip", target.getName()));
                continue;
            }
            if (move) {
                if (WinFs.isProtected(ctx, src)) {
                    p(I18n.t("err.denied", src.getName()));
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
        p(String.format(Locale.US, "%16s", I18n.t(move ? "move.done" : "copy.done", n)));
    }

    private void cmdRename(List<String> a) throws IOException {
        if (a.size() < 2) {
            p(I18n.t("ren.usage"));
            return;
        }
        File src = WinFs.resolve(ctx, cwd, a.get(0));
        if (!src.exists()) {
            p(I18n.t("err.not_a_file", a.get(0)));
            return;
        }
        File dst = new File(src.getParentFile(), a.get(1));
        if (dst.exists()) p(I18n.t("err.name_used", a.get(1)));
        else if (!src.renameTo(dst)) p(I18n.t("err.rename_failed"));
    }

    private void cmdTrash(List<String> args) {
        if (hasSwitch(args, 'e')) {
            p(I18n.t("trash.emptied", Trash.empty(ctx)));
            return;
        }
        List<Trash.Item> items = Trash.list(ctx);
        if (items.isEmpty()) {
            p(I18n.t("trash.list_empty"));
            return;
        }
        for (Trash.Item it : items) {
            p(it.id + "  " + WinFs.fmtDate(it.time) + " " + WinFs.fmtTime(it.time) + "  " + it.originalPath);
        }
        p("");
        p(I18n.t("trash.hint"));
    }

    private void cmdRestore(List<String> args) {
        if (args.isEmpty()) {
            p(I18n.t("restore.usage"));
            return;
        }
        Trash.Item it = Trash.find(ctx, args.get(0));
        if (it == null) {
            p(I18n.t("restore.not_found", args.get(0)));
            return;
        }
        try {
            p(I18n.t("restore.done", Trash.restore(it)));
        } catch (IOException e) {
            p(I18n.t("restore.failed", e.getMessage()));
        }
    }

    private void helpCmd() {
        p(I18n.t("help.cmd"));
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
            if (root == null) p(I18n.t("err.drive"));
            else cwd = root;
            return;
        }
        List<String> t = tokenize(line, true);
        String name = t.get(0).toLowerCase(Locale.ROOT);
        String canon = PS_ALIAS.get(name);
        if (canon == null) {
            if (DmCommands.handles(t.get(0))) dm(t.get(0), new ArrayList<>(t.subList(1, t.size())));
            else runExternal(line);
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
                else p(I18n.t("err.ps_path", pos.get(0)));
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
                            p(I18n.t("err.ps_path", a));
                        } else if (f.isDirectory() && !recurse && f.list() != null && f.list().length > 0) {
                            p(I18n.t("err.ps_notempty", f.getName()));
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
                runAndroid("ps -A");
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
            p(I18n.t("err.ps_exists", target.getName()));
        } else if (dir) {
            if (!target.mkdirs()) p(I18n.t("err.create_dir_failed"));
        } else {
            File par = target.getParentFile();
            if (par != null) par.mkdirs();
            if (!target.createNewFile()) p(I18n.t("err.create_file_failed"));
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
                p(I18n.t("err.ps_path", d.getName()));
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
        p(I18n.t("ps.directory", WinFs.display(ctx, d)));
        p("");
        p("Mode           LastWriteTime    Length Name");
        p("----           -------------    ------ ----");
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
        p(I18n.t("help.ps"));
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

    private static String firstWord(String raw) {
        String t = raw.trim();
        int i = 0;
        while (i < t.length() && !Character.isWhitespace(t.charAt(i))) i++;
        return t.substring(0, i);
    }

    /** Runs in Alpine when it is installed and has the command, otherwise in the Android shell. */
    private void runExternal(String raw) {
        Distro d = AlpineManager.prootAvailable(ctx) ? AlpineManager.forCommand(ctx, firstWord(raw)) : null;
        if (d != null && DmCommands.opensInWindow(ctx, firstWord(raw))) {
            p(I18n.t("window.opening", firstWord(raw)));
            AppBridge.openWindow(ctx, d, AlpineManager.guestPath(ctx, d, cwd), WinFs.convertPathsAlpine(raw));
        } else if (d != null) {
            runInLinux(d, raw);
        } else {
            runAndroid(raw);
        }
    }

    private void runInLinux(Distro d, String raw) {
        String cmdline = WinFs.convertPathsAlpine(raw);
        DLog.i("exec", d.id + ": " + cmdline + "  (cwd " + cwd + ")");
        runLinuxArgv(d, Arrays.asList("/bin/sh", "-c", cmdline));
    }

    private int runLinuxArgv(Distro d, List<String> guest) {
        List<String> argv = AlpineManager.command(ctx, d, AlpineManager.guestPath(ctx, d, cwd), guest);
        String[] env = AlpineManager.envArray(AlpineManager.hostEnv(ctx, new Prefs(ctx).prootNoSeccomp()));
        return runChild(argv.get(0), ctx.getFilesDir().getAbsolutePath(), argv, env);
    }

    private void runAndroid(String raw) {
        String cmdline = WinFs.convertPaths(ctx, raw);
        DLog.i("exec", "android: " + cmdline + "  (cwd " + cwd + ")");
        runChild("/system/bin/sh", cwd.getAbsolutePath(), Arrays.asList("sh", "-c", cmdline), childEnv());
    }

    /** Runs a program on a real pseudo terminal and waits for it (worker thread). Returns the exit status or -1. */
    private int runChild(String cmd, String workDir, List<String> argv, String[] env) {
        flush();
        lastChildByte = '\n';
        final CountDownLatch done = new CountDownLatch(1);
        final int[] status = {-1};
        PtyProcess proc = null;
        try {
            proc = PtyProcess.start(cmd, workDir, argv.toArray(new String[0]), env, rows, cols,
                    new PtyProcess.Listener() {
                        @Override
                        public void onOutput(byte[] data, int length) {
                            lastChildByte = data[length - 1] & 0xFF;
                            host.output(data, length);
                        }

                        @Override
                        public void onExit(int st) {
                            status[0] = st;
                            done.countDown();
                        }
                    });
            child = proc;
            done.await();
        } catch (IOException | RuntimeException e) {
            DLog.e("exec", "start failed", e);
            p(I18n.t("err.start_failed", e.getMessage()));
        } catch (InterruptedException e) {
            if (proc != null) proc.kill();
        } finally {
            child = null;
        }
        DLog.i("exec", "exit " + status[0]);
        return status[0];
    }

    // ------------------------------------------------------------------ DroidMux commands

    private String ask(String prompt) {
        flush();
        if (lastChildByte != '\n') {
            send("\r\n");
            lastChildByte = '\n';
        }
        BlockingQueue<String> q = new LinkedBlockingQueue<>();
        promptOverride = prompt;
        inputQ = q;
        line.setLength(0);
        cursor = 0;
        curRow = 0;
        redraw();
        try {
            String s = q.take();
            return s == CANCEL ? null : s;
        } catch (InterruptedException e) {
            return null;
        } finally {
            inputQ = null;
            promptOverride = null;
        }
    }

    // ------------------------------------------------------------------ API Shell

    private void raw(String s) {
        if (s.isEmpty()) return;
        String t = s.replace("\r\n", "\n").replace("\n", "\r\n");
        lastChildByte = t.charAt(t.length() - 1) & 0xFF;
        send(t);
    }

    private String captureApi(String cmd) {
        final StringBuilder sb = new StringBuilder();
        int code = provider.exec(ctx, cmd, new ApiProviders.Sink() {
            @Override
            public void text(String s) {
                sb.append(s);
            }
        }, new ApiProviders.Cancel() {
            @Override
            public boolean cancelled() {
                return cancel;
            }
        });
        return code == 0 ? sb.toString() : null;
    }

    private int apiExec(String cmd) {
        flush();
        lastChildByte = '\n';
        return provider.exec(ctx, "cd " + ApiGuard.q(apiCwd) + " 2>/dev/null; " + cmd, new ApiProviders.Sink() {
            @Override
            public void text(String s) {
                raw(s);
            }
        }, new ApiProviders.Cancel() {
            @Override
            public boolean cancelled() {
                return cancel;
            }
        });
    }

    private void runApi(String line) {
        List<String> t = tokenize(line, true);
        if (t.isEmpty()) return;
        String c = t.get(0).toLowerCase(Locale.ROOT);
        switch (c) {
            case "exit":
                flush();
                exiting = true;
                host.exit(0);
                return;
            case "clear":
            case "cls":
                flush();
                send("\033[2J\033[3J\033[H");
                return;
            case "help":
                p(I18n.t("help.api"));
                return;
            default:
        }
        if (DmCommands.handles(t.get(0))) {
            dm(t.get(0), new ArrayList<>(t.subList(1, t.size())));
            return;
        }
        if (provider == null) {
            p(I18n.t("api.no_provider"));
            return;
        }
        if (!provider.ready(ctx)) {
            p(I18n.t("api.not_ready", provider.status(ctx)));
            return;
        }
        if (c.equals("cd")) {
            String target = t.size() > 1 ? t.get(1) : "/";
            String out = captureApi("cd " + ApiGuard.q(apiCwd) + " && cd " + ApiGuard.q(target) + " && pwd");
            if (out == null || out.trim().isEmpty()) p(I18n.t("err.path"));
            else apiCwd = out.trim().split("\n")[0].trim();
            return;
        }
        ApiGuard.Plan plan = ApiGuard.plan(line, apiCwd, new ApiGuard.Capture() {
            @Override
            public String get(String cmd) {
                return captureApi(cmd);
            }
        });
        DLog.i("api-audit", "cmd: " + line + (plan.reason != null ? "  [dangerous: " + plan.reason + "]" : ""));
        if (plan.refused != null) {
            p(plan.refused);
            DLog.i("api-audit", "refused: " + plan.refused);
            return;
        }
        if (plan.reason != null) {
            p("\033[31m" + I18n.t("guard.title", plan.reason) + "\033[0m");
            p(line);
            if (plan.note != null) p(plan.note);
            p(plan.undoCmd != null ? I18n.t("guard.undo_yes", plan.undoDesc) : I18n.t("guard.undo_no"));
            String a = ask(I18n.t(plan.needTyped ? "guard.ask_yes" : "guard.ask"));
            boolean ok = a != null && (plan.needTyped ? a.trim().equalsIgnoreCase("yes")
                    : (a.trim().equalsIgnoreCase("y") || a.trim().equalsIgnoreCase("yes")));
            if (!ok) {
                p(I18n.t("guard.skipped"));
                DLog.i("api-audit", "not confirmed");
                return;
            }
            DLog.i("api-audit", "confirmed");
        }
        int code = apiExec(plan.run);
        DLog.i("api-audit", "exit " + code);
        if (code == 0 && plan.undoCmd != null) {
            ApiUndo.push(ctx, plan.undoDesc, plan.undoCmd);
            if (lastChildByte != '\n') raw("\n");
            p(I18n.t("undo.recorded", plan.undoDesc));
        }
    }

    private void dm(String name, List<String> args) {
        DmCommands.run(ctx, new DmCommands.Console() {
            @Override
            public void print(String s) {
                p(s);
            }

            @Override
            public void raw(String s) {
                WinShell.this.raw(s);
            }

            @Override
            public void progress(String s) {
                flush();
                send("\r\033[2K" + s);
            }

            @Override
            public String ask(String prompt) {
                return WinShell.this.ask(prompt);
            }

            @Override
            public boolean cancelled() {
                return cancel;
            }

            @Override
            public File cwd() {
                return cwd;
            }

            @Override
            public int runLinux(Distro d, List<String> guestArgv) {
                return runLinuxArgv(d, guestArgv);
            }
        }, name, args);
    }
}
