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

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A privileged shell (Root via su, or shell via built-in wireless ADB) used to read
 * files the app process cannot, <em>without staging copies on disk</em>:
 * directory enumeration is metadata-only and file bytes stream straight
 * from {@code dd} into the transfer socket.
 *
 * Security model unchanged from Root mode: only paths the local user picked
 * (or fixed templates built from a validated package name) ever reach a
 * command, and every path goes through {@link #quote(String)}.
 *
 * The command builders and output parsers are pure Java so they can be
 * host-tested; process management lives in {@link ShellPool}.
 */
public interface PrivShell {

    /** Runs a shell command, capturing merged stdout+stderr. */
    Result exec(String cmd, int timeoutSec);

    /** Like {@link #exec(String, int)} with a larger stdout capture cap. */
    Result exec(String cmd, int timeoutSec, int maxOutputBytes);

    /**
     * Streams {@code len} bytes of {@code path} starting at {@code offset}
     * directly from the privileged shell (dd with a frame header). Closing
     * the stream releases the underlying shell process back to the pool.
     */
    InputStream openRange(String path, long offset, long len) throws IOException;

    /** Human identity, e.g. "uid=0(root)" / "uid=2000(shell)"; may probe. */
    String identity();

    /** Destroys pooled shell processes. The shell stays usable afterwards. */
    void close();

    final class Result {
        public final int exit;
        public final String stdout;
        public final boolean timedOut;
        public final boolean outputTruncated;

        public Result(int exit, String stdout, boolean timedOut, boolean outputTruncated) {
            this.exit = exit;
            this.stdout = stdout == null ? "" : stdout;
            this.timedOut = timedOut;
            this.outputTruncated = outputTruncated;
        }

        public boolean ok() { return !timedOut && exit == 0; }

        public String describe() {
            if (timedOut) return "特权命令超时";
            String e = stdout.trim();
            if (e.length() > 200) e = e.substring(0, 200);
            return "exit=" + exit + (e.isEmpty() ? "" : " · " + e);
        }
    }

    // ------------------------------------------------------------- quoting

    /** Single-quote shell escaping: {@code a'b} becomes {@code 'a'\''b'}. */
    static String quote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    // ------------------------------------------------------- exec framing

    /**
     * Wraps a command so its exit code comes back in-band on the pooled
     * shell's merged stream: {@code ( cmd ); printf 'MARKER %s\n' "$?"}.
     * The marker is random per call, so command output cannot forge it.
     */
    static String wrapExec(String cmd, String marker) {
        return "( " + cmd + "\n); printf '" + marker + " %s\\n' \"$?\"";
    }

    static String newMarker() {
        return "SBEND" + Fmt.randomHex(8);
    }

    /** Parsed exec output: stdout text (marker line removed) + exit code. */
    final class ExecOutput {
        public final String stdout;
        public final int exit;
        ExecOutput(String stdout, int exit) { this.stdout = stdout; this.exit = exit; }
    }

    /**
     * Splits raw pooled-shell output at the marker. Returns null when the
     * marker line is not complete yet (caller keeps reading).
     */
    static ExecOutput parseExecOutput(String raw, String marker) {
        if (raw == null) return null;
        int at = raw.lastIndexOf(marker + " ");
        if (at < 0) return null;
        int lineEnd = raw.indexOf('\n', at);
        if (lineEnd < 0) return null;
        String num = raw.substring(at + marker.length() + 1, lineEnd).trim();
        int exit;
        try {
            exit = Integer.parseInt(num);
        } catch (NumberFormatException e) {
            return null;
        }
        return new ExecOutput(raw.substring(0, at), exit);
    }

    // ------------------------------------------------------ range framing

    /** dd block size: large enough that shell overhead is noise. */
    int RANGE_BS = 65536;

    /**
     * Range-read command: a one-line frame header with the file's current
     * size, then raw dd bytes, then an end marker with dd's exit code.
     * The reader knows the exact dd byte count from the header size, so
     * binary payload can never be mistaken for framing.
     */
    static String rangeCommand(String path, long offset, long len, String marker) {
        long skip = offset / RANGE_BS;
        long prefix = offset % RANGE_BS;
        long count = (prefix + len + RANGE_BS - 1) / RANGE_BS;
        if (count < 1) count = 1;
        return "f=" + quote(path) + "; "
                + "s=$(stat -c %s \"$f\" 2>/dev/null) || s=-1; "
                + "printf 'SB1 %s\\n' \"$s\"; "
                + "dd if=\"$f\" bs=" + RANGE_BS + " skip=" + skip
                + " count=" + count + " 2>/dev/null; "
                + "printf '" + marker + " %s\\n' \"$?\"";
    }

    /** dd bytes the shell will emit for this range given the header size. */
    static long ddByteCount(long fileSize, long offset, long len) {
        if (fileSize < 0) return 0;
        long skip = offset / RANGE_BS;
        long prefix = offset % RANGE_BS;
        long count = (prefix + len + RANGE_BS - 1) / RANGE_BS;
        if (count < 1) count = 1;
        long from = skip * (long) RANGE_BS;
        long available = Math.max(0, fileSize - from);
        return Math.min(count * (long) RANGE_BS, available);
    }

    /**
     * Frame reader over a raw pooled-shell stream: parses the SB1 header,
     * drops the alignment prefix, limits to the requested length, and
     * tracks raw bytes consumed so the pool can drain/verify the tail
     * (remaining dd rounding bytes + end marker) before reuse.
     */
    final class FrameInputStream extends InputStream {
        private final InputStream raw;
        private final long prefix;
        private final long len;
        private long fileSize = -2; // -2 = header not parsed yet
        private long ddTotal = -1;
        private long rawConsumed = 0; // dd bytes consumed (excl. header)
        private long delivered = 0;
        private boolean headerDone;
        private boolean eof;
        private final byte[] one = new byte[1];

        public FrameInputStream(InputStream raw, long offset, long len) {
            this.raw = raw;
            this.prefix = offset % RANGE_BS;
            this.len = len;
            this.offset = offset;
        }

        private final long offset;

        /** Parses the header on first use; returns the shell-side file size. */
        public long fileSize() throws IOException {
            ensureHeader();
            return fileSize;
        }

        /** Total dd bytes on the wire for this range (after header parse). */
        public long ddTotal() throws IOException {
            ensureHeader();
            return ddTotal;
        }

        /** dd bytes consumed so far, including the dropped prefix. */
        public long rawConsumed() { return rawConsumed; }

        /** dd bytes still to drain before the shell is reusable. */
        public long remainingRaw() throws IOException {
            ensureHeader();
            return Math.max(0, ddTotal - rawConsumed);
        }

        private void ensureHeader() throws IOException {
            if (headerDone) return;
            headerDone = true;
            StringBuilder line = new StringBuilder();
            int c;
            while ((c = raw.read()) >= 0) {
                if (c == '\n') break;
                line.append((char) c);
                if (line.length() > 64) throw new IOException("range 帧头过长");
            }
            String s = line.toString().trim();
            if (!s.startsWith("SB1 ")) {
                throw new IOException("range 帧头无效: " + s);
            }
            try {
                fileSize = Long.parseLong(s.substring(4).trim());
            } catch (NumberFormatException e) {
                throw new IOException("range 帧头数值无效: " + s);
            }
            ddTotal = ddByteCount(fileSize, offset, len);
            // Drop the alignment prefix (dd starts at a block boundary).
            long drop = Math.min(prefix, ddTotal);
            byte[] buf = new byte[8192];
            while (drop > 0) {
                int n = raw.read(buf, 0, (int) Math.min(buf.length, drop));
                if (n < 0) { eof = true; break; }
                rawConsumed += n;
                drop -= n;
            }
        }

        @Override public int read() throws IOException {
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override public int read(byte[] b, int off, int length) throws IOException {
            if (length == 0) return 0;
            ensureHeader();
            if (eof || delivered >= len) return -1;
            long want = Math.min(length, len - delivered);
            // Never read past the dd payload into the end marker.
            want = Math.min(want, ddTotal - rawConsumed);
            if (want <= 0) return -1;
            int n = raw.read(b, off, (int) want);
            if (n < 0) { eof = true; return -1; }
            rawConsumed += n;
            delivered += n;
            return n;
        }

        @Override public void close() throws IOException {
            raw.close();
        }
    }

    // --------------------------------------------------------- enumeration

    /** One enumerated entry (file or directory) under a root directory. */
    final class EnumEntry {
        public final String path;   // absolute on-device path
        public final String rel;    // relRoot + "/" + relative path
        public final long size;
        public final long mtime;    // epoch millis, 0 unknown
        public final boolean isDir;

        EnumEntry(String path, String rel, long size, long mtime, boolean isDir) {
            this.path = path;
            this.rel = rel;
            this.size = size;
            this.mtime = mtime;
            this.isDir = isDir;
        }
    }

    final class EnumResult {
        public boolean exists;
        public final List<EnumEntry> files = new ArrayList<>();
        /** Rel paths of directories with no entries at all. */
        public final List<String> emptyDirs = new ArrayList<>();
        public int skipped;
        public boolean truncated;
        /** find reported errors (e.g. unreadable subdirs): listing is partial. */
        public boolean partial;
    }

    int MAX_ENUM_FILES = 200000;
    int MAX_ENUM_DEPTH = 64;

    /** Escapes find -path glob metacharacters in a literal directory path. */
    static String globEscape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '*' || c == '?' || c == '[' || c == ']' || c == '\\') b.append('\\');
            b.append(c);
        }
        return b.toString();
    }

    /**
     * Batch enumeration: one find+stat pass, tab-separated
     * {@code type \t size \t mtimeSec \t path} lines (path last, so spaces
     * and tabs in names survive; newline names break a line and are counted
     * as skipped by the parser). Top-level {@code excludes} are pruned.
     * Exit 3 = directory does not exist.
     */
    static String enumCommand(String dir, List<String> excludes) {
        StringBuilder cmd = new StringBuilder();
        cmd.append("d=").append(quote(dir)).append("; ");
        cmd.append("[ -d \"$d\" ] || exit 3; ");
        cmd.append("find \"$d\" -mindepth 1 ");
        if (excludes != null && !excludes.isEmpty()) {
            cmd.append("\\( ");
            for (int i = 0; i < excludes.size(); i++) {
                if (i > 0) cmd.append("-o ");
                // Fixed literal names chosen by our code, never peer input;
                // the directory part is glob-escaped so -path stays literal.
                cmd.append("-path ").append(quote(globEscape(dir) + "/" + excludes.get(i)))
                        .append(' ');
            }
            cmd.append("\\) -prune -o ");
        }
        // Actual tab characters inside the stat format (GNU + toybox print
        // the format verbatim apart from % directives).
        cmd.append("-exec stat -c '%F\t%s\t%Y\t%n' {} + 2>/dev/null");
        return cmd.toString();
    }

    /**
     * Parses enumeration output. Symlinks and special files are counted as
     * skipped (never followed, never silently sent as something else).
     */
    static EnumResult parseEnumOutput(String text, String dir, String relRoot, int exit) {
        EnumResult r = new EnumResult();
        r.exists = exit != 3;
        if (!r.exists) return r;
        if (exit != 0) r.partial = true;
        String root = dir;
        while (root.length() > 1 && root.endsWith("/")) root = root.substring(0, root.length() - 1);
        String prefix = "/".equals(root) ? "/" : root + "/";

        List<EnumEntry> dirs = new ArrayList<>();
        Set<String> parentsWithChildren = new HashSet<>();
        if (text != null) {
            for (String line : text.split("\n")) {
                if (line.isEmpty()) continue;
                String[] p = line.split("\t", 4);
                if (p.length < 4) { r.skipped++; continue; }
                String type = p[0].toLowerCase(Locale.US);
                long size = parseLong(p[1]);
                long mtimeSec = parseLong(p[2]);
                String path = p[3];
                if (!path.startsWith(prefix)) { r.skipped++; continue; }
                String relIn = path.substring(prefix.length());
                if (relIn.isEmpty()) { r.skipped++; continue; }
                int depth = 1;
                for (int i = 0; i < relIn.length(); i++) {
                    if (relIn.charAt(i) == '/') depth++;
                }
                // Parent chain counts as non-empty even if this entry is skipped.
                String parent = parentPath(path);
                while (parent != null && parent.length() >= root.length()) {
                    parentsWithChildren.add(parent);
                    if (parent.equals(root)) break;
                    parent = parentPath(parent);
                }
                if (depth > MAX_ENUM_DEPTH) { r.skipped++; continue; }
                String rel = relRoot == null || relRoot.isEmpty()
                        ? relIn : relRoot + "/" + relIn;
                long mtime = mtimeSec > 0 ? mtimeSec * 1000L : 0;
                if (type.contains("directory")) {
                    dirs.add(new EnumEntry(path, rel, 0, mtime, true));
                } else if (type.contains("regular")) {
                    if (r.files.size() >= MAX_ENUM_FILES) {
                        r.truncated = true;
                        r.skipped++;
                        continue;
                    }
                    r.files.add(new EnumEntry(path, rel, Math.max(0, size), mtime, false));
                } else {
                    // symbolic link / socket / fifo / device: not transferable
                    r.skipped++;
                }
            }
        }
        for (EnumEntry d : dirs) {
            if (!parentsWithChildren.contains(d.path)) r.emptyDirs.add(d.rel);
        }
        if (r.files.isEmpty() && dirs.isEmpty() && r.skipped == 0) {
            // The root directory itself is empty.
            if (relRoot != null && !relRoot.isEmpty()) r.emptyDirs.add(relRoot);
        }
        return r;
    }

    static String parentPath(String path) {
        int i = path.lastIndexOf('/');
        if (i < 0) return null;
        if (i == 0) return "/";
        return path.substring(0, i);
    }

    static long parseLong(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0; }
    }

    /** Enumerates a directory through this shell (metadata only, no copies). */
    default EnumResult enumerate(String dir, String relRoot, List<String> excludes) {
        Result r = exec(enumCommand(dir, excludes), 600, 64 * 1024 * 1024);
        if (r.timedOut) {
            EnumResult out = new EnumResult();
            out.exists = true;
            out.partial = true;
            out.skipped++;
            return out;
        }
        EnumResult out = parseEnumOutput(r.stdout, dir, relRoot, r.exit);
        if (r.outputTruncated) out.truncated = true;
        return out;
    }

    /** Stats one path; returns null when it does not exist / is unreadable. */
    default EnumEntry statOne(String path, String rel) {
        Result r = exec("stat -c '%F\t%s\t%Y' " + quote(path) + " 2>/dev/null", 30);
        if (!r.ok()) return null;
        String[] p = r.stdout.trim().split("\t", 3);
        if (p.length < 3) return null;
        String type = p[0].toLowerCase(Locale.US);
        boolean isDir = type.contains("directory");
        if (!isDir && !type.contains("regular")) return null;
        long mtimeSec = parseLong(p[2]);
        return new EnumEntry(path, rel, Math.max(0, parseLong(p[1])),
                mtimeSec > 0 ? mtimeSec * 1000L : 0, isDir);
    }
}
