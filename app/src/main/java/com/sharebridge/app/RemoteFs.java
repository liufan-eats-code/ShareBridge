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
import java.util.List;
import java.util.Set;

/**
 * Pure logic for post-connection remote file access ("远程文件"): which
 * paths a peer may read/write at each privilege level, lexical path
 * normalization, upload-name cleaning and the wire encoding of directory
 * entries. No Android or socket code here, so every rule is host-testable.
 *
 * Scope model (the local user picked the level before connecting; once the
 * peer is approved there is no per-item confirmation):
 * <ul>
 *   <li>level 0 (normal): read shared storage only
 *       ({@code /storage/emulated/0}, {@code /sdcard} alias), write only
 *       under {@code Download/ShareBridge}.</li>
 *   <li>level 1 (ADB/shell): shell-readable scope, but never app-internal
 *       data ({@code /data/user/0}, {@code /data/data}, user_de).</li>
 *   <li>level 2 (Root): whole device.</li>
 * </ul>
 * Pseudo filesystems (/proc, /sys, /dev) are never writable at any level,
 * and only Root may read them.
 */
public final class RemoteFs {

    private RemoteFs() {}

    public static final String SHARED_ROOT = "/storage/emulated/0";
    public static final String NORMAL_WRITE_ROOT = SHARED_ROOT + "/Download/ShareBridge";

    /** One directory entry exchanged over the wire. */
    public static final class Entry {
        public final String name;
        public final String path;
        public final boolean isDir;
        public final boolean isLink;
        public final long size;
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

    /** Starting directory a remote browser opens at for a level. */
    public static String homePath(int level) {
        return level <= 0 ? SHARED_ROOT : "/";
    }

    /** Human scope line shown in the remote browser header. */
    public static String scopeLabel(int level) {
        if (level >= 2) return "Root 档 · 全机可读";
        if (level == 1) return "ADB 档 · shell 可读范围（不含应用内部数据）";
        return "普通档 · 共享存储可读，写入限 Download/ShareBridge";
    }

    /**
     * Lexically normalizes an absolute path: collapses "." / ".." / duplicate
     * slashes and maps the /sdcard alias onto the canonical shared root.
     * Returns null for anything that is not a clean absolute path (relative
     * paths, NUL/newline/control characters, empty). ".." at the root stays
     * at the root instead of escaping.
     */
    public static String normalize(String path) {
        if (path == null) return null;
        String p = path.trim();
        if (p.isEmpty() || p.charAt(0) != '/') return null;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c < 0x20 || c == 0x7f) return null;
        }
        if (p.equals("/sdcard")) p = SHARED_ROOT;
        else if (p.startsWith("/sdcard/")) p = SHARED_ROOT + p.substring("/sdcard".length());
        List<String> segs = new ArrayList<>();
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || seg.equals(".")) continue;
            if (seg.equals("..")) {
                if (!segs.isEmpty()) segs.remove(segs.size() - 1);
                continue;
            }
            segs.add(seg);
        }
        if (segs.isEmpty()) return "/";
        StringBuilder b = new StringBuilder();
        for (String s : segs) b.append('/').append(s);
        return b.toString();
    }

    /** True when {@code path} equals {@code root} or lives underneath it. */
    public static boolean isWithin(String root, String path) {
        if (root == null || path == null) return false;
        if ("/".equals(root)) return path.startsWith("/");
        return path.equals(root) || path.startsWith(root + "/");
    }

    private static boolean isPseudo(String p) {
        return isWithin("/proc", p) || isWithin("/sys", p) || isWithin("/dev", p);
    }

    /** App-internal data a shell identity must never reach. */
    private static boolean isInternalData(String p) {
        return isWithin("/data/user/0", p) || isWithin("/data/data", p)
                || isWithin("/data/user_de", p) || isWithin("/data/misc", p)
                || isWithin("/data/system", p);
    }

    /** May a peer at this level read/list {@code rawPath}? */
    public static boolean canRead(int level, String rawPath) {
        String p = normalize(rawPath);
        if (p == null) return false;
        if (level <= 0) return isWithin(SHARED_ROOT, p);
        if (isPseudo(p)) return level >= 2;
        if (level == 1 && isInternalData(p)) return false;
        return true;
    }

    /** May a peer at this level write into directory {@code rawDir}? */
    public static boolean canWrite(int level, String rawDir) {
        String p = normalize(rawDir);
        if (p == null) return false;
        if (isPseudo(p)) return false;
        if (level <= 0) return isWithin(NORMAL_WRITE_ROOT, p);
        if (level == 1 && isInternalData(p)) return false;
        return true;
    }

    /**
     * Cleans a peer-supplied upload file name down to a single safe segment:
     * no separators, no dot-names, no control characters. Null when nothing
     * usable remains.
     */
    public static String cleanName(String raw) {
        if (raw == null) return null;
        String n = raw.replace('\\', '/');
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        n = n.trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) return null;
        StringBuilder b = new StringBuilder(n.length());
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '/' || c == '\0') continue;
            b.append(c);
        }
        String out = b.toString().trim();
        if (out.isEmpty() || out.equals(".") || out.equals("..")) return null;
        // Keep well under the 255-byte filename limit (UTF-8 worst case).
        while (out.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 200
                && out.length() > 1) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    /** {@code name (2).ext} style de-duplication against existing names. */
    public static String dedupName(String name, Set<String> existing) {
        if (existing == null || !existing.contains(name)) return name;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; ; i++) {
            String cand = stem + " (" + i + ")" + ext;
            if (!existing.contains(cand)) return cand;
        }
    }

    /** Joins a directory and a child name into a normalized absolute path. */
    public static String join(String dir, String name) {
        String d = normalize(dir);
        String n = cleanName(name);
        if (d == null || n == null) return null;
        return "/".equals(d) ? "/" + n : d + "/" + n;
    }

    /** Parent directory of a normalized path, or null at the scope root. */
    public static String parentOf(String path) {
        String p = normalize(path);
        if (p == null || "/".equals(p)) return null;
        int i = p.lastIndexOf('/');
        return i <= 0 ? "/" : p.substring(0, i);
    }

    /** Breadcrumb segments for a path: ["/", "/storage", "/storage/emulated", ...]. */
    public static List<String> breadcrumbs(String path) {
        List<String> out = new ArrayList<>();
        String p = normalize(path);
        if (p == null) return out;
        out.add("/");
        if ("/".equals(p)) return out;
        StringBuilder cur = new StringBuilder();
        for (String seg : p.substring(1).split("/")) {
            cur.append('/').append(seg);
            out.add(cur.toString());
        }
        return out;
    }

    // ------------------------------------------------------------- wire codec

    /** ENTRY d|f|l <size> <mtime> <escapedName> <escapedPath> */
    public static String encodeEntry(Entry e) {
        char t = e.isDir ? 'd' : (e.isLink ? 'l' : 'f');
        return "ENTRY " + t + " " + Math.max(0, e.size) + " " + Math.max(0, e.mtime)
                + " " + Fmt.escape(e.name) + " " + Fmt.escape(e.path);
    }

    /** Parses one ENTRY line; null when malformed. */
    public static Entry decodeEntry(String line) {
        if (line == null || !line.startsWith("ENTRY ")) return null;
        String[] p = line.split(" ", 6);
        if (p.length < 6) return null;
        long size, mtime;
        try {
            size = Long.parseLong(p[2]);
            mtime = Long.parseLong(p[3]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (size < 0 || mtime < 0) return null;
        boolean isDir = "d".equals(p[1]);
        boolean isLink = "l".equals(p[1]);
        if (!isDir && !isLink && !"f".equals(p[1])) return null;
        String name = Fmt.unescape(p[4]);
        String path = Fmt.unescape(p[5]);
        if (name.isEmpty() || normalize(path) == null) return null;
        return new Entry(name, path, isDir, isLink, size, mtime);
    }
}
