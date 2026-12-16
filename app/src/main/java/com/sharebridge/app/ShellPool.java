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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Pool of resident privileged {@code sh} channels shared by the Root and
 * built-in ADB shells - the only difference between them is how a channel
 * is created (su process vs ADB shell stream). Residency matters: spawning su per file/range would make
 * many-small-file transfers crawl, and staging copies would eat storage.
 *
 * Each member serves one request at a time: either a text command framed
 * by an end marker carrying the exit code, or a binary dd range framed by
 * {@link PrivShell#rangeCommand}. A member that errors, times out or is
 * abandoned mid-stream is destroyed and lazily replaced.
 */
public abstract class ShellPool implements PrivShell {

    static final int MAX_MEMBERS = 8;
    private static final int DEFAULT_CAP = 256 * 1024;
    private static final long ACQUIRE_TIMEOUT_MS = 180_000;
    private static final long RANGE_IDLE_TIMEOUT_MS = 120_000;
    /** Tail drain limit for reusing a member after a range read. */
    private static final long DRAIN_LIMIT = 1024 * 1024;

    /** One resident shell channel: byte streams plus teardown. */
    public interface Channel {
        InputStream input();
        OutputStream output();
        void destroy();
    }

    /** Creates one resident shell channel (su sh process / ADB shell stream). */
    protected abstract Channel createChannel() throws IOException;

    /** Channel backed by a local process (Root su). */
    protected static Channel processChannel(final Process proc) {
        return new Channel() {
            @Override public InputStream input() { return proc.getInputStream(); }
            @Override public OutputStream output() { return proc.getOutputStream(); }
            @Override public void destroy() {
                try { proc.getOutputStream().close(); } catch (Exception ignored) { }
                try { proc.destroy(); } catch (Exception ignored) { }
            }
        };
    }

    /** Short name for errors, e.g. "Root" / "ADB". */
    protected abstract String poolName();

    private final List<Member> members = new ArrayList<>();
    private volatile String cachedIdentity;

    // ------------------------------------------------------------- member

    private final class Member {
        final Channel channel;
        final OutputStream stdin;
        final Buffer buffer = new Buffer();
        boolean busy;
        boolean dead;

        Member(Channel channel) {
            this.channel = channel;
            this.stdin = channel.output();
            Thread reader = new Thread(new Runnable() {
                @Override public void run() {
                    byte[] chunk = new byte[64 * 1024];
                    try {
                        InputStream in = channel.input();
                        int n;
                        while ((n = in.read(chunk)) > 0) {
                            byte[] copy = new byte[n];
                            System.arraycopy(chunk, 0, copy, 0, n);
                            buffer.append(copy);
                        }
                    } catch (Exception ignored) {
                    } finally {
                        buffer.eof();
                    }
                }
            }, "priv-shell-reader");
            reader.setDaemon(true);
            reader.start();
            // stderr is merged into the framed stream by the init command
            // ("exec 2>&1") for process channels; ADB exec streams are
            // already merged. Nothing separate to drain.
        }

        void writeLine(String line) throws IOException {
            stdin.write(line.getBytes(StandardCharsets.UTF_8));
            stdin.write('\n');
            stdin.flush();
        }

        void destroy() {
            dead = true;
            try { channel.destroy(); } catch (Exception ignored) { }
            buffer.eof();
        }
    }

    /**
     * Chunk queue between a member's reader thread and its consumer, with
     * backpressure so a fast dd cannot buffer a whole file in RAM while
     * the network drains slowly.
     */
    private static final class Buffer {
        private static final long MAX_BUFFERED = 8L * 1024 * 1024;
        private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
        private int headOff;
        private long buffered;
        private boolean eof;

        synchronized void append(byte[] chunk) {
            while (buffered > MAX_BUFFERED && !eof) {
                try { wait(1000); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            chunks.addLast(chunk);
            buffered += chunk.length;
            notifyAll();
        }

        synchronized void eof() {
            eof = true;
            notifyAll();
        }

        /**
         * Reads up to len bytes, waiting until deadlineMs (absolute).
         * Returns -1 on EOF, throws IOException on timeout.
         */
        synchronized int read(byte[] b, int off, int len, long deadlineMs)
                throws IOException {
            while (chunks.isEmpty()) {
                if (eof) return -1;
                long remain = deadlineMs - System.currentTimeMillis();
                if (remain <= 0) throw new IOException("特权 shell 读取超时");
                try { wait(remain); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("读取被中断");
                }
            }
            byte[] head = chunks.peekFirst();
            int avail = head.length - headOff;
            int n = Math.min(len, avail);
            System.arraycopy(head, headOff, b, off, n);
            headOff += n;
            buffered -= n;
            if (headOff >= head.length) {
                chunks.pollFirst();
                headOff = 0;
            }
            notifyAll(); // release backpressure
            return n;
        }
    }

    // --------------------------------------------------------------- pool

    private Member acquire() throws IOException {
        long deadline = System.currentTimeMillis() + ACQUIRE_TIMEOUT_MS;
        synchronized (members) {
            while (true) {
                for (Member m : members) {
                    if (!m.busy && !m.dead) {
                        m.busy = true;
                        return m;
                    }
                }
                // Reap dead members before counting against the cap.
                for (int i = members.size() - 1; i >= 0; i--) {
                    if (members.get(i).dead && !members.get(i).busy) members.remove(i);
                }
                if (members.size() < MAX_MEMBERS) {
                    Member m = new Member(createChannel());
                    m.busy = true;
                    members.add(m);
                    try {
                        // Merge stderr into the framed stream for this session.
                        m.writeLine("exec 2>&1");
                    } catch (IOException e) {
                        m.destroy();
                        members.remove(m);
                        throw new IOException(poolName() + " shell 启动失败: " + e.getMessage());
                    }
                    return m;
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) throw new IOException(poolName() + " shell 池繁忙");
                try { members.wait(remain); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待 shell 被中断");
                }
            }
        }
    }

    private void release(Member m, boolean destroy) {
        synchronized (members) {
            if (destroy) {
                m.destroy();
                members.remove(m);
            }
            m.busy = false;
            members.notifyAll();
        }
    }

    @Override public void close() {
        synchronized (members) {
            for (Member m : members) m.destroy();
            members.clear();
            members.notifyAll();
        }
        cachedIdentity = null;
    }

    // ---------------------------------------------------------------- exec

    @Override public Result exec(String cmd, int timeoutSec) {
        return exec(cmd, timeoutSec, DEFAULT_CAP);
    }

    @Override public Result exec(String cmd, int timeoutSec, int maxOutputBytes) {
        Member m;
        try {
            m = acquire();
        } catch (IOException e) {
            return new Result(-1, e.getMessage(), false, false);
        }
        String marker = PrivShell.newMarker();
        byte[] markerBytes = marker.getBytes(StandardCharsets.UTF_8);
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        try {
            m.writeLine(PrivShell.wrapExec(cmd, marker));
            ByteArrayOutputStream acc = new ByteArrayOutputStream();
            byte[] chunk = new byte[64 * 1024];
            int searchFrom = 0;
            while (true) {
                int n = m.buffer.read(chunk, 0, chunk.length, deadline);
                if (n < 0) {
                    release(m, true);
                    return new Result(-1,
                            new String(acc.toByteArray(), StandardCharsets.UTF_8)
                                    + "\n[" + poolName() + " shell 已退出]",
                            false, false);
                }
                acc.write(chunk, 0, n);
                byte[] all = acc.toByteArray();
                int at = indexOf(all, markerBytes, searchFrom);
                if (at >= 0) {
                    int lineEnd = indexOfByte(all, (byte) '\n', at);
                    if (lineEnd >= 0) {
                        String num = new String(all, at + markerBytes.length,
                                lineEnd - at - markerBytes.length,
                                StandardCharsets.UTF_8).trim();
                        int exit;
                        try {
                            exit = Integer.parseInt(num);
                        } catch (NumberFormatException e) {
                            exit = -1;
                        }
                        boolean truncated = at > maxOutputBytes;
                        String out = new String(all, 0,
                                Math.min(at, maxOutputBytes), StandardCharsets.UTF_8);
                        release(m, false);
                        return new Result(exit, out, false, truncated);
                    }
                    // Marker present but line incomplete: keep reading,
                    // rescan only from the marker onward next time.
                    searchFrom = at;
                } else {
                    searchFrom = Math.max(0, all.length - markerBytes.length);
                }
                if (acc.size() > maxOutputBytes + 8 * 1024 * 1024) {
                    // Runaway output: keep draining to the marker but stop
                    // storing beyond the cap (bounded by the deadline).
                    byte[] kept = new byte[maxOutputBytes];
                    System.arraycopy(all, 0, kept, 0, maxOutputBytes);
                    acc.reset();
                    acc.write(kept, 0, kept.length);
                    searchFrom = Math.max(0, kept.length - markerBytes.length);
                }
            }
        } catch (IOException e) {
            boolean timedOut = System.currentTimeMillis() >= deadline;
            release(m, true);
            return new Result(-1, e.getMessage(), timedOut, false);
        }
    }

    private static int indexOf(byte[] hay, byte[] needle, int from) {
        outer:
        for (int i = Math.max(0, from); i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static int indexOfByte(byte[] hay, byte needle, int from) {
        for (int i = Math.max(0, from); i < hay.length; i++) {
            if (hay[i] == needle) return i;
        }
        return -1;
    }

    // --------------------------------------------------------------- range

    @Override public InputStream openRange(String path, long offset, long len)
            throws IOException {
        // Read-only operation: one retry on a fresh member is safe when the
        // first write fails (e.g. pooled process died while idle).
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            Member m = acquire();
            String marker = PrivShell.newMarker();
            try {
                m.writeLine(PrivShell.rangeCommand(path, offset, len, marker));
                return new RangeStream(m, marker, offset, len);
            } catch (IOException e) {
                last = e;
                release(m, true);
            }
        }
        throw new IOException(poolName() + " 直读启动失败: "
                + (last == null ? "未知错误" : last.getMessage()));
    }

    /** dd payload stream; releasing the member requires draining the tail. */
    private final class RangeStream extends InputStream {
        private final Member member;
        private final String marker;
        private final FrameInputStream frame;
        private boolean released;

        RangeStream(Member member, String marker, long offset, long len) {
            this.member = member;
            this.marker = marker;
            this.frame = new FrameInputStream(new MemberInputStream(member), offset, len);
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (released) return -1;
            int n;
            try {
                n = frame.read(b, off, len);
            } catch (IOException e) {
                finish(true);
                throw e;
            }
            if (n < 0) finish(false);
            return n;
        }

        @Override public void close() {
            finish(false);
        }

        /**
         * Returns the member to the pool when the remaining dd tail is
         * small enough to drain (rounding bytes + end marker); otherwise
         * destroys it - draining gigabytes after a cancel would be worse
         * than respawning one shell.
         */
        private synchronized void finish(boolean failed) {
            if (released) return;
            released = true;
            if (failed) {
                release(member, true);
                return;
            }
            try {
                long remaining = frame.remainingRaw();
                if (remaining > DRAIN_LIMIT) {
                    release(member, true);
                    return;
                }
                long deadline = System.currentTimeMillis() + 30_000;
                byte[] buf = new byte[8192];
                while (remaining > 0) {
                    int n = member.buffer.read(buf, 0,
                            (int) Math.min(buf.length, remaining), deadline);
                    if (n < 0) throw new IOException("shell 已退出");
                    remaining -= n;
                }
                // Expect "<marker> <exit>\n" next; anything else means the
                // stream desynced and this member cannot be trusted.
                StringBuilder line = new StringBuilder();
                while (true) {
                    int n = member.buffer.read(buf, 0, 1, deadline);
                    if (n < 0) throw new IOException("shell 已退出");
                    if (buf[0] == '\n') break;
                    line.append((char) buf[0]);
                    if (line.length() > 64) throw new IOException("帧尾过长");
                }
                if (!line.toString().startsWith(marker + " ")) {
                    throw new IOException("帧尾不匹配");
                }
                release(member, false);
            } catch (Exception e) {
                release(member, true);
            }
        }
    }

    private final class MemberInputStream extends InputStream {
        private final Member member;
        MemberInputStream(Member member) { this.member = member; }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            return member.buffer.read(b, off, len,
                    System.currentTimeMillis() + RANGE_IDLE_TIMEOUT_MS);
        }
    }

    @Override public String identity() {
        String id = cachedIdentity;
        if (id != null) return id;
        Result r = exec("id", 30);
        String out = r.stdout.trim();
        int sp = out.indexOf(' ');
        id = sp > 0 ? out.substring(0, sp) : out;
        if (id.isEmpty()) id = poolName() + "（身份未知）";
        cachedIdentity = id;
        return id;
    }
}
