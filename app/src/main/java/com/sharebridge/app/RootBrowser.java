/*
 * ShareBridge - Android local-network file transfer
 * Copyright (C) 2026 liufan-eats-code
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package com.sharebridge.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Directory listing through {@code su} for the Root file browser.
 *
 * The listing runs one shell loop over the directory's globs (including
 * dotfiles) and prints one tab-separated line per entry:
 *
 * <pre>linkFlag \t statType \t size \t mtimeEpochSec \t absolutePath</pre>
 *
 * The path is last so spaces, tabs and non-ASCII names survive parsing
 * (only a literal newline in a name would break a line). {@code stat -L}
 * follows links so a link to a directory reports as a directory with the
 * target's size/mtime, while {@code test -L} in the loop records that the
 * entry itself is a link; broken links fall back to plain {@code stat}.
 * Type text differs between GNU stat and Android toybox stat, so parsing
 * only looks for the substrings "directory" / "link" / "regular".
 *
 * If {@code stat} is unavailable the listing falls back to {@code ls -1Ap}
 * (names only, "/" suffix for directories, no size/mtime).
 *
 * Security: only paths the local user navigated to in the browser are ever
 * passed in, and the directory is always {@link RootShell#quote}d. Entry
 * names coming back are display/selection data only; when a selected path
 * is later staged for sending it goes through quote() again.
 */
public final class RootBrowser {

    public static final int MAX_ENTRIES = 2000;
    private static final int OUTPUT_CAP = 4 * 1024 * 1024;

    public static final class Entry {
        public final String name;
        public final String path;
        public final boolean isDir;
        public final boolean isLink;
        /** Bytes; for links this is the target's size when it exists. */
        public final long size;
        /** Modification time, epoch millis; 0 when unknown. */
        public final long mtime;

        public Entry(String name, String path, boolean isDir, boolean isLink,
                     long size, long mtime) {
            this.name = name;
            this.path = path;
            this.isDir = isDir;
            this.isLink = isLink;
            this.size = size;
            this.mtime = mtime;
        }
    }

    public static final class Result {
        public final List<Entry> entries;
        /** True when the directory had more than {@link #MAX_ENTRIES} entries. */
        public final boolean truncated;

        Result(List<Entry> entries, boolean truncated) {
            this.entries = entries;
            this.truncated = truncated;
        }
    }

    private RootBrowser() {}

    /**
     * Lists {@code dirPath} via Root. Call from a background thread: the
     * first call may pop the su authorization dialog.
     */
    public static Result list(String dirPath) throws Exception {
        if (dirPath == null || !dirPath.startsWith("/")) {
            throw new Exception("路径必须是绝对路径");
        }
        RootShell.State st = RootShell.probe(false);
        if (st != RootShell.State.GRANTED) {
            throw new Exception(st == RootShell.State.NO_SU
                    ? "未检测到 su，无法用 Root 浏览"
                    : "Root 未授权，请点「请求授权」并在弹窗中允许");
        }
        RootPrivShell shell = new RootPrivShell();
        try {
            return list(dirPath, shell);
        } finally {
            shell.close();
        }
    }

    /**
     * Lists {@code dirPath} through any privileged shell (Root or ADB).
     * The visible scope is whatever that identity can read; unreadable
     * directories simply fail to list.
     */
    public static Result list(String dirPath, PrivShell shell) throws Exception {
        if (dirPath == null || !dirPath.startsWith("/")) {
            throw new Exception("路径必须是绝对路径");
        }
        String dir = normalize(dirPath);
        PrivShell.Result r = shell.exec(statCommand(dir), 60, OUTPUT_CAP);
        if (r.exit == 127) {
            // No stat on this ROM: names-only fallback.
            PrivShell.Result ls = shell.exec(lsCommand(dir), 60, OUTPUT_CAP);
            if (!ls.ok()) throw new Exception("无法列出目录：" + ls.describe());
            Result parsed = parseLsOutput(ls.stdout, dir);
            return new Result(parsed.entries, parsed.truncated || ls.outputTruncated);
        }
        if (r.exit == 3) throw new Exception("目录不存在或不是目录：" + dir);
        if (!r.ok() && (r.stdout == null || r.stdout.trim().isEmpty())) {
            throw new Exception("无法列出目录：" + r.describe());
        }
        Result parsed = parseStatOutput(r.stdout, dir);
        return new Result(parsed.entries, parsed.truncated || r.outputTruncated);
    }

    /** Strips trailing slashes (except root) so parent/child joins stay clean. */
    static String normalize(String dir) {
        String d = dir.trim();
        while (d.length() > 1 && d.endsWith("/")) d = d.substring(0, d.length() - 1);
        return d;
    }

    /** Parent of an absolute path, or null for "/". */
    public static String parentOf(String dir) {
        String d = normalize(dir);
        if ("/".equals(d)) return null;
        int i = d.lastIndexOf('/');
        return i <= 0 ? "/" : d.substring(0, i);
    }

    static String statCommand(String dir) {
        // Actual tab characters inside the stat format: both GNU and toybox
        // stat print the format verbatim apart from % directives.
        String fmt = "'%F\t%s\t%Y'";
        return "d=" + RootShell.quote(dir) + "; "
                + "command -v stat >/dev/null 2>&1 || exit 127; "
                + "[ -d \"$d\" ] || exit 3; "
                + "n=0; "
                + "for f in \"$d\"/* \"$d\"/.[!.]* \"$d\"/..?*; do "
                + "[ -e \"$f\" ] || [ -L \"$f\" ] || continue; "
                + "n=$((n+1)); "
                + "if [ $n -gt " + MAX_ENTRIES + " ]; then printf 'TRUNCATED\\n'; break; fi; "
                + "l=0; [ -L \"$f\" ] && l=1; "
                + "st=$(stat -L -c " + fmt + " \"$f\" 2>/dev/null) "
                + "|| st=$(stat -c " + fmt + " \"$f\" 2>/dev/null) "
                + "|| st='unknown\t0\t0'; "
                + "printf '%s\\t%s\\t%s\\n' \"$l\" \"$st\" \"$f\"; "
                + "done";
    }

    static String lsCommand(String dir) {
        return "d=" + RootShell.quote(dir) + "; "
                + "[ -d \"$d\" ] || exit 3; "
                + "ls -1Ap \"$d\" | head -n " + (MAX_ENTRIES + 1);
    }

    /** Parses the stat-loop output described in the class doc. Host-testable. */
    public static Result parseStatOutput(String text, String parentDir) {
        List<Entry> out = new ArrayList<>();
        boolean truncated = false;
        if (text == null) return new Result(out, false);
        for (String line : text.split("\n")) {
            if (line.isEmpty()) continue;
            if ("TRUNCATED".equals(line)) { truncated = true; continue; }
            // linkFlag \t type \t size \t mtime \t path (path may hold tabs)
            String[] p = line.split("\t", 5);
            if (p.length < 5) continue;
            boolean isLink = "1".equals(p[0].trim());
            String type = p[1].toLowerCase(Locale.US);
            boolean isDir = type.contains("directory");
            if (!isDir && type.contains("link")) isDir = false;
            long size = parseLong(p[2]);
            long mtimeSec = parseLong(p[3]);
            String path = p[4];
            if (path.isEmpty()) continue;
            out.add(new Entry(baseName(path), path, isDir, isLink,
                    Math.max(0, size), mtimeSec > 0 ? mtimeSec * 1000L : 0));
            if (out.size() >= MAX_ENTRIES) { truncated = true; break; }
        }
        sort(out);
        return new Result(out, truncated);
    }

    /** Parses {@code ls -1Ap} output (names, "/" suffix = directory). */
    public static Result parseLsOutput(String text, String parentDir) {
        List<Entry> out = new ArrayList<>();
        boolean truncated = false;
        if (text == null) return new Result(out, false);
        String parent = normalize(parentDir);
        for (String line : text.split("\n")) {
            if (line.isEmpty() || ".".equals(line) || "..".equals(line)) continue;
            boolean isDir = line.endsWith("/");
            String name = isDir ? line.substring(0, line.length() - 1) : line;
            if (name.isEmpty()) continue;
            String path = "/".equals(parent) ? "/" + name : parent + "/" + name;
            out.add(new Entry(name, path, isDir, false, 0, 0));
            if (out.size() >= MAX_ENTRIES) { truncated = true; break; }
        }
        sort(out);
        return new Result(out, truncated);
    }

    private static void sort(List<Entry> entries) {
        Collections.sort(entries, new Comparator<Entry>() {
            @Override public int compare(Entry a, Entry b) {
                if (a.isDir != b.isDir) return a.isDir ? -1 : 1;
                int c = a.name.compareToIgnoreCase(b.name);
                return c != 0 ? c : a.name.compareTo(b.name);
            }
        });
    }

    private static String baseName(String path) {
        int i = path.lastIndexOf('/');
        return i >= 0 && i < path.length() - 1 ? path.substring(i + 1) : path;
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
