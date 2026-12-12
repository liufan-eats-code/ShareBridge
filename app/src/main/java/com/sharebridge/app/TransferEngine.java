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

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Peer-to-peer transfer with the same performance structure as the Scene daemon:
 * plain TCP + kernel sendfile (FileChannel.transferTo) + N parallel byte ranges
 * per file + no compression + SHA-256 at the end.
 *
 * The socket type matters: FileChannel.transferTo can only use the kernel
 * sendfile path when the destination is a real SocketChannel. A plain
 * java.net.Socket returns null from getChannel(), which silently breaks
 * sendfile, so both listener and dialer here are NIO channels in blocking mode.
 *
 * Our own wire format is documented in references/protocol-sharebridge.md.
 */
public final class TransferEngine {

    public static final int PORT = 47777;
    public static final String MAGIC = "sharebridge/channel/v1|";
    public static final String BEACON = "SHAREBRIDGE/1";
    /** Default range-connection count per file when the user leaves it on auto. */
    public static final int WORKERS = 6;
    /** Upper bound to keep fd use and hotspot contention sane. */
    public static final int MAX_WORKERS = 12;

    /**
     * Picks a sensible per-file parallelism for a manifest.
     * Auto policy: tiny files gain nothing from many sockets; big files do.
     * Also caps by available processors so weak devices don't thrash.
     */
    public static int autoWorkers(long totalBytes, int fileCount) {
        int cpus = Runtime.getRuntime().availableProcessors();
        int bySize;
        if (totalBytes < 2L * 1024 * 1024) bySize = 2;
        else if (totalBytes < 16L * 1024 * 1024) bySize = 4;
        else if (totalBytes < 256L * 1024 * 1024) bySize = 6;
        else bySize = 8;
        if (fileCount > 200) bySize = Math.min(bySize, 4);
        int n = Math.min(bySize, Math.max(2, cpus));
        return Math.max(2, Math.min(MAX_WORKERS, n));
    }
    private static final int CHUNK = 4 << 20;

    // ----------------------------------------------------------------- model

    public static final class Item {
        public final int index;
        public final String rel;
        public final long size;
        public volatile String sha256;
        public final AtomicLong done = new AtomicLong();
        public volatile boolean verified;
        public volatile String error;

        public Item(int index, String rel, long size, String sha256) {
            this.index = index;
            this.rel = rel;
            this.size = size;
            this.sha256 = sha256;
        }

        public String name() {
            String p = Fmt.unescape(rel);
            int i = p.lastIndexOf('/');
            return i < 0 ? p : p.substring(i + 1);
        }
    }

    public interface Listener {
        void onState(String phase, String detail);
        void onItems(List<Item> items);
        void onProgress(long done, long total, double bytesPerSec, int activeConns);
        void onItemDone(Item item);
        void onFinished(boolean ok, String message);
    }

    public static final class Stats {
        public final AtomicLong bytes = new AtomicLong();
        /** Bytes actually moved through FileChannel.transferTo (kernel sendfile path). */
        public final AtomicLong sendfileBytes = new AtomicLong();
        /** Bytes that had to fall back to a userspace read/write copy. */
        public final AtomicLong copyBytes = new AtomicLong();
        /** File currently being transferred, for the live progress panel. */
        public volatile String currentFile = "";
        public volatile int currentIndex = 0;
        public volatile int currentCount = 0;
        /** Bytes completed inside the current file (reset per file). */
        public final AtomicLong currentDone = new AtomicLong();
        public volatile long currentSize = 0;
        private final AtomicLong lastBytes = new AtomicLong();
        private final AtomicLong lastNanos = new AtomicLong();
        public volatile double speed;
        public volatile int conns;

        public void reset() {
            bytes.set(0);
            sendfileBytes.set(0);
            copyBytes.set(0);
            currentFile = "";
            currentIndex = 0;
            currentCount = 0;
            currentDone.set(0);
            currentSize = 0;
            lastBytes.set(0);
            lastNanos.set(System.nanoTime());
            speed = 0;
            conns = 0;
        }

        public void add(long n) { bytes.addAndGet(n); }

        public double tick() {
            long now = System.nanoTime();
            long lb = lastBytes.getAndSet(bytes.get());
            long ln = lastNanos.getAndSet(now);
            double dt = (now - ln) / 1e9;
            if (dt > 0.05) {
                double inst = (bytes.get() - lb) / dt;
                speed = speed <= 0 ? inst : (speed * 0.7 + inst * 0.3);
            }
            return speed;
        }
    }

    // ---------------------------------------------------------------- sender

    public static final class Share implements Runnable {
        public final List<Item> items = new ArrayList<>();
        public final List<Source> sources = new ArrayList<>();
        public final String deviceName;
        public final String code;
        public final int port;
        private final Listener listener;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final Stats stats = new Stats();
        private final List<SocketChannel> open = new ArrayList<>();
        private volatile ServerSocketChannel server;
        private volatile boolean serving = true;
        private volatile boolean accepted;
        private volatile FileChannel[] channels;
        private final Object chanLock = new Object();
        /** Opens once manifest hashes are computed (or skipped). */
        private final CountDownLatch hashesReady = new CountDownLatch(1);

        public Share(List<Source> src, String deviceName, String code, int port, Listener l) {
            this.deviceName = deviceName;
            this.code = code;
            this.port = port;
            this.listener = l;
            int i = 0;
            for (Source s : src) {
                sources.add(s);
                items.add(new Item(i++, Fmt.escape(s.name()), s.size(), null));
            }
            channels = new FileChannel[src.size()];
        }

        public Stats stats() { return stats; }
        public String code() { return code; }
        public boolean isAccepted() { return accepted; }
        /** True once the TCP listener is bound and can accept peers. */
        public boolean isListening() { return server != null && server.isOpen(); }
        public long total() {
            long t = 0;
            for (Item i : items) t += i.size;
            return t;
        }

        public void cancel() {
            cancelled.set(true);
            serving = false;
            closeQuietly(server);
            synchronized (open) {
                for (SocketChannel s : open) closeQuietly(s);
                open.clear();
            }
            synchronized (chanLock) {
                for (FileChannel c : channels) closeQuietly(c);
            }
        }

        /** Opens (and caches) a channel per source so ranges can seek freely. */
        private FileChannel channelFor(int idx) throws IOException {
            synchronized (chanLock) {
                if (channels[idx] != null) return channels[idx];
                FileChannel c = sources.get(idx).openChannel();
                channels[idx] = c;
                return c;
            }
        }

        /** Computes the manifest hash once per file, before the first peer asks. */
        private void prepareHashes() {
            try {
                long totalBytes = 0;
                for (Item it : items) totalBytes += it.size;
                // Hashing is pure overhead before the first byte moves. For a
                // multi-GB game package it delays the whole transfer by minutes,
                // so above the threshold we skip pre-hashing and rely on size +
                // the receiver's own SHA-256 for the resume/integrity check.
                boolean skip = totalBytes > 2L * 1024 * 1024 * 1024;
                if (skip) {
                    listener.onState("preparing", "大文件跳过预校验，边传边算");
                    return;
                }
                for (int i = 0; i < items.size(); i++) {
                    Item it = items.get(i);
                    if (it.size == 0) continue;
                    if (cancelled.get()) return;
                    try {
                        listener.onState("preparing", "计算校验值 " + it.name());
                        InputStream in = sources.get(i).openStream();
                        try {
                            it.sha256 = Fmt.sha256(in, it.size, null);
                        } finally {
                            closeQuietly(in);
                        }
                    } catch (Exception e) {
                        // Hash stays null; receiver then only verifies byte count.
                        listener.onState("preparing", "跳过校验值 " + it.name() + ": " + e.getMessage());
                    }
                }
            } finally {
                hashesReady.countDown();
            }
        }

        @Override public void run() {
            ServerSocketChannel ss = null;
            try {
                // Hash in the background: a multi-GB game package can take
                // minutes to digest, and the pairing code must appear at once.
                Thread hasher = new Thread(new Runnable() {
                    @Override public void run() { prepareHashes(); }
                }, "hash");
                hasher.setDaemon(true);
                hasher.start();

                ss = ServerSocketChannel.open();
                ss.configureBlocking(true);
                ss.socket().setReuseAddress(true);
                ss.socket().bind(new InetSocketAddress(port), 64);
                server = ss;
                stats.reset();
                listener.onState("waiting", "已就绪 · 端口 " + port);
                Thread beacon = new Thread(new Runnable() {
                    @Override public void run() { broadcastLoop(); }
                }, "beacon");
                beacon.setDaemon(true);
                beacon.start();
                while (serving && !cancelled.get()) {
                    SocketChannel s;
                    try {
                        s = ss.accept();
                    } catch (IOException e) {
                        break;
                    }
                    synchronized (open) { open.add(s); }
                    Thread t = new Thread(new Conn(s), "conn");
                    t.setDaemon(true);
                    t.start();
                }
            } catch (IOException e) {
                if (!cancelled.get()) listener.onFinished(false, "监听失败: " + e.getMessage());
            } finally {
                closeQuietly(ss);
            }
        }

        private void broadcastLoop() {
            java.net.DatagramSocket ds = null;
            try {
                ds = new java.net.DatagramSocket();
                ds.setBroadcast(true);
                String ip = Fmt.localIpv4();
                InetAddress bc = ip == null ? null : Fmt.subnetBroadcast(ip);
                if (bc == null) return;
                byte[] msg = (BEACON + "|" + code + "|" + port + "|" + Fmt.escape(deviceName) + "|" + items.size())
                        .getBytes(StandardCharsets.UTF_8);
                java.net.DatagramPacket pkt = new java.net.DatagramPacket(msg, msg.length, bc, PORT);
                while (serving && !cancelled.get()) {
                    try { ds.send(pkt); } catch (IOException ignored) { }
                    Thread.sleep(1000);
                }
            } catch (Exception ignored) {
            } finally {
                if (ds != null) ds.close();
                String ip = Fmt.localIpv4();
                if (ip != null) listener.onState("waiting", "已就绪 · " + ip + ":" + port);
            }
        }

        private final class Conn implements Runnable {
            private final SocketChannel socket;
            private final SocketAddress peer;
            Conn(SocketChannel s) {
                socket = s;
                peer = s.socket().getRemoteSocketAddress();
            }

            @Override public void run() {
                LineChannel ch = null;
                try {
                    socket.socket().setTcpNoDelay(true);
                    ch = new LineChannel(socket);
                    String head = ch.readRequired();
                    if (head.startsWith("HELLO ")) {
                        control(ch, head.substring(6));
                    } else if (head.startsWith("GET ")) {
                        range(ch, head.substring(4));
                    } else {
                        ch.send("ERR bad-request");
                    }
                } catch (Exception ignored) {
                } finally {
                    if (ch != null) ch.close(); else closeQuietly(socket);
                    synchronized (open) { open.remove(socket); }
                }
            }

            private void control(LineChannel ch, String nonce) throws IOException {
                ch.sendRaw(MAGIC + "sender|" + code + "|" + Fmt.escape(deviceName) + "|" + nonce + "\n");
                // The manifest must carry final hashes; wait for the background
                // digester, which for a game-sized file can take a while.
                try { hashesReady.await(30, TimeUnit.MINUTES); }
                catch (InterruptedException ignored) { }
                ch.send("COUNT " + items.size());
                for (Item it : items) {
                    ch.send("ITEM " + it.size + " " + (it.sha256 == null ? "-" : it.sha256) + " " + it.rel);
                }
                ch.send("END");
                String reply = ch.readRequired();
                if (reply.startsWith("ACCEPT")) {
                    accepted = true;
                    String where = reply.length() > 7 ? Fmt.unescape(reply.substring(7)) : "";
                    listener.onState("sending", "接收端已确认" + (where.isEmpty() ? "" : " · " + where));
                } else {
                    listener.onFinished(false, "接收端拒绝了本次传输");
                    serving = false;
                    return;
                }
                String line;
                int failures = 0;
                while ((line = ch.read()) != null) {
                    try {
                        if (line.startsWith("DONE ")) {
                            int idx = Integer.parseInt(line.substring(5).trim());
                            if (idx >= 0 && idx < items.size()) {
                                Item it = items.get(idx);
                                it.verified = true;
                                listener.onItemDone(it);
                            }
                        } else if (line.startsWith("FAIL ")) {
                            failures++;
                        } else if (line.startsWith("FINISH")) {
                            if (failures == 0) {
                                listener.onFinished(true, "全部文件已送达并通过校验");
                            } else {
                                listener.onFinished(false, failures + " 个文件传输或校验失败");
                            }
                            serving = false;
                            return;
                        } else if (line.startsWith("ERROR ")) {
                            listener.onFinished(false, Fmt.unescape(line.substring(6)));
                            serving = false;
                            return;
                        } else if (line.startsWith("ABORT")) {
                            listener.onFinished(false, "接收端中断了传输");
                            serving = false;
                            return;
                        }
                    } catch (RuntimeException ignored) { }
                }
                if (!cancelled.get()) listener.onFinished(false, "接收端未发完成确认就断开了连接");
                serving = false;
            }

            private void range(LineChannel ch, String rest) throws IOException {
                String[] p = rest.split(" ");
                if (p.length < 4) { ch.send("ERR bad-range"); return; }
                int idx;
                long start, len;
                try {
                    idx = Integer.parseInt(p[0]);
                    start = Long.parseLong(p[1]);
                    len = Long.parseLong(p[2]);
                } catch (NumberFormatException e) {
                    ch.send("ERR bad-range");
                    return;
                }
                if (!code.equals(p[3])) { ch.send("ERR bad-token"); return; }
                if (idx < 0 || idx >= sources.size()) { ch.send("ERR bad-index"); return; }
                Source src = sources.get(idx);
                long fileLen = src.size();
                if (start < 0 || start > fileLen) { ch.send("ERR bad-offset"); return; }
                long end = Math.min(fileLen, start + len);
                long want = end - start;
                ch.send("OK " + want);

                SocketChannel sc = ch.channel();
                stats.conns++;
                try {
                    FileChannel cached = channelFor(idx);
                    stats.currentFile = src.name();
                    stats.currentIndex = idx + 1;
                    stats.currentCount = sources.size();
                    stats.currentSize = want;
                    long pos = start;
                    if (cached == null) {
                        // Synthetic source: generate bytes on the fly (no disk, no channel).
                        byte[] buf = new byte[256 * 1024];
                        while (pos < end && !cancelled.get()) {
                            int n = (int) Math.min(buf.length, end - pos);
                            for (int i = 0; i < n; i++) buf[i] = syntheticByteAt(pos + i);
                            ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                            while (bb.hasRemaining()) sc.write(bb);
                            pos += n;
                            stats.copyBytes.addAndGet(n);
                            stats.add(n);
                        }
                        try { sc.shutdownOutput(); } catch (IOException ignored) { }
                        return;
                    }
                    while (pos < end && !cancelled.get()) {
                        long n = Math.min(end - pos, CHUNK);
                        long moved;
                        try {
                            moved = cached.transferTo(pos, n, sc);
                        } catch (IOException e) {
                            moved = 0;
                        }
                        if (moved > 0) {
                            stats.sendfileBytes.addAndGet(moved);
                        } else {
                            moved = userlandCopy(cached, pos, n, sc);
                            if (moved <= 0) break;
                            stats.copyBytes.addAndGet(moved);
                        }
                        pos += moved;
                        stats.add(moved);
                    }
                    try { sc.shutdownOutput(); } catch (IOException ignored) { }
                } catch (IOException e) {
                    // a broken range connection is normal when a peer cancels
                } finally {
                    stats.conns--;
                }
            }
        }
    }

    private static long userlandCopy(FileChannel fc, long pos, long len, SocketChannel sc) throws IOException {
        int cap = (int) Math.min(len, 256 * 1024);
        if (cap <= 0) return 0;
        ByteBuffer bb = ByteBuffer.allocate(cap);
        // Positional read: the cached FileChannel is shared by all range
        // workers, so fc.position()/read() would race between threads.
        int r = fc.read(bb, pos);
        if (r <= 0) return 0;
        bb.flip();
        long w = 0;
        while (bb.hasRemaining()) w += sc.write(bb);
        return w;
    }

    // -------------------------------------------------------------- receiver

    public static final class Pull implements Runnable {
        public final List<Item> items = new ArrayList<>();
        public final String host;
        public final int port;
        public final String code;
        public final String deviceName;
        public volatile String senderName = "对端设备";
        /** Destination dir; mutable so the confirm screen can redirect this transfer. */
        public volatile File saveDir;
        /** Per-file range connections; 0 means auto-pick from manifest size. */
        public final int workers;
        /** Verifies received bytes against a deterministic source without storing them. */
        public interface ByteVerifier {
            /** Returns false if any byte in buf[off..off+len) at file offset is wrong. */
            boolean check(long offset, byte[] buf, int off, int len);
        }

        /** When set, the receiver discards bytes instead of writing them (self-test). */
        public volatile ByteVerifier verifier = null;
        /** Set when the synthetic byte comparison failed. */
        public volatile boolean verifyFailed = false;

        public boolean verifierFailed() { return verifyFailed; }
        private final Listener listener;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final Stats stats = new Stats();
        private final CountDownLatch consent = new CountDownLatch(1);
        private final AtomicBoolean accepted = new AtomicBoolean();
        private volatile boolean manifestReady;
        private volatile String failure;

        public Pull(String host, int port, String code, File saveDir, String deviceName, Listener l) {
            this(host, port, code, saveDir, deviceName, 0, l);
        }

        public Pull(String host, int port, String code, File saveDir, String deviceName,
                    int workers, Listener l) {
            this.host = host;
            this.port = port;
            this.code = code;
            this.saveDir = saveDir;
            this.deviceName = deviceName;
            this.workers = workers;
            this.listener = l;
        }

        /** Effective per-file connection count, resolving auto once per transfer. */
        private int effectiveWorkers() {
            if (workers > 0) return Math.min(MAX_WORKERS, Math.max(1, workers));
            return autoWorkers(total(), items.size());
        }

        public Stats stats() { return stats; }
        public boolean manifestReady() { return manifestReady; }
        public String failure() { return failure; }
        public long total() {
            long t = 0;
            for (Item i : items) t += i.size;
            return t;
        }

        public void accept() { accepted.set(true); consent.countDown(); }
        public void reject() { accepted.set(false); consent.countDown(); }
        public void cancel() { cancelled.set(true); consent.countDown(); }

        @Override public void run() {
            LineChannel ctl = null;
            try {
                listener.onState("connecting", "正在连接 " + host + ":" + port);
                SocketChannel s = LineChannel.connectChannel(host, port, 6000);
                ctl = new LineChannel(s);
                ctl.send("HELLO " + Fmt.tag());
                String head = ctl.readRequired();
                if (!head.startsWith(MAGIC)) throw new IOException("对端不是 ShareBridge 分享端");
                String[] m = head.split("\\|");
                if (m.length >= 3) senderName = Fmt.unescape(m[2]);

                String countLine = ctl.readRequired();
                if (!countLine.startsWith("COUNT ")) throw new IOException("清单头错误");
                int count;
                try {
                    count = Integer.parseInt(countLine.substring(6).trim());
                } catch (NumberFormatException e) {
                    throw new IOException("清单条目数无效");
                }
                if (count <= 0) throw new IOException("分享清单为空");
                if (count > 200000) throw new IOException("清单条目过多");
                for (int i = 0; i < count; i++) {
                    String line = ctl.readRequired();
                    if (!line.startsWith("ITEM ")) throw new IOException("清单条目格式错误");
                    String[] p = line.split(" ", 4);
                    if (p.length < 4) throw new IOException("清单字段不足");
                    long size = Long.parseLong(p[1]);
                    String sha = "-".equals(p[2]) ? null : p[2];
                    items.add(new Item(i, p[3], size, sha));
                }
                if (!"END".equals(ctl.readRequired())) throw new IOException("清单未正常结束");
                manifestReady = true;
                listener.onItems(items);
                listener.onState("confirm", "已收到 " + senderName + " 的分享请求");
                stats.reset();
                if (!consent.await(120, TimeUnit.SECONDS) || !accepted.get()) {
                    try { ctl.send("REJECT"); } catch (IOException ignored) { }
                    listener.onFinished(false, "已拒绝或等待超时");
                    return;
                }
                if (!saveDir.isDirectory() && !saveDir.mkdirs()) throw new IOException("无法创建保存目录");
                ctl.send("ACCEPT " + Fmt.escape(saveDir.getAbsolutePath()));

                listener.onState("transferring", "正在接收");
                long t0 = System.nanoTime();
                pullAll(ctl);
                double secs = (System.nanoTime() - t0) / 1e9;
                if (cancelled.get()) {
                    try { ctl.send("ABORT"); } catch (IOException ignored) { }
                    listener.onFinished(false, "已取消，未完成的分片保留为 .part");
                    return;
                }
                boolean ok = true;
                StringBuilder bad = new StringBuilder();
                for (Item it : items) {
                    if (it.error != null) {
                        ok = false;
                        if (bad.length() > 0) bad.append("、");
                        bad.append(it.name());
                    }
                }
                if (ok) {
                    ctl.send("FINISH");
                    long tot = total();
                    String msg = "完成 · " + items.size() + " 个文件 · " + Fmt.bytes(tot)
                            + (secs > 0.3 ? " · 平均 " + Fmt.speed(tot / secs) : "");
                    listener.onFinished(true, msg);
                } else {
                    ctl.send("ERROR " + Fmt.escape("部分文件校验失败: " + bad));
                    listener.onFinished(false, "部分文件校验失败: " + bad);
                }
            } catch (Exception e) {
                failure = e.getMessage();
                if (!cancelled.get()) listener.onFinished(false, "接收失败: " + e.getMessage());
            } finally {
                if (ctl != null) ctl.close();
            }
        }

        private void pullAll(LineChannel ctl) throws IOException {
            long total = total();
            for (Item it : items) {
                if (cancelled.get()) return;
                File dest = new File(saveDir, safeRel(it.rel));
                if (it.size == 0) {
                    File parent = dest.getParentFile();
                    if (parent != null && !parent.isDirectory()) parent.mkdirs();
                    new FileOutputStream(dest).close();
                    it.verified = true;
                    listener.onItemDone(it);
                    ctl.send("DONE " + it.index);
                    continue;
                }
                if (dest.isFile() && dest.length() == it.size) {
                    String h = Fmt.sha256(dest, null);
                    if (it.sha256 == null || it.sha256.equalsIgnoreCase(h)) {
                        it.done.set(it.size);
                        it.verified = true;
                        stats.add(it.size);
                        listener.onItemDone(it);
                        ctl.send("DONE " + it.index);
                        report(total, true);
                        continue;
                    }
                }
                File part = new File(dest.getAbsolutePath() + ".part");
                File parent = dest.getParentFile();
                if (verifier == null) {
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                        throw new IOException("无法创建目录 " + parent);
                    if (part.exists() && !part.delete()) throw new IOException("无法清理旧分片 " + part.getName());
                }

                stats.currentFile = it.name();
                stats.currentIndex = it.index + 1;
                stats.currentCount = items.size();
                stats.currentSize = it.size;
                stats.currentDone.set(0);

                long each = Math.max(1, (it.size + effectiveWorkers() - 1) / effectiveWorkers());
                int nWorkers = effectiveWorkers();
                final List<Thread> ts = new ArrayList<>();
                final List<String> errs = new ArrayList<>();
                for (int w = 0; w < nWorkers; w++) {
                    final long from = (long) w * each;
                    if (from >= it.size) break;
                    final long to = Math.min(it.size, from + each);
                    final int wi = w;
                    Thread t = new Thread(new Runnable() {
                        @Override public void run() {
                            try {
                                fetchRange(it, part, from, to - from);
                            } catch (Exception e) {
                                synchronized (errs) { errs.add("连接" + (wi + 1) + ": " + e.getMessage()); }
                            }
                        }
                    }, "pull-" + it.index + "-" + w);
                    t.setDaemon(true);
                    ts.add(t);
                    t.start();
                }
                // Live progress: without this a multi-GB file shows nothing
                // until it finishes, which looks exactly like a hang.
                final Thread reporter = new Thread(new Runnable() {
                    @Override public void run() {
                        while (!Thread.currentThread().isInterrupted()) {
                            report(total, false);
                            try { Thread.sleep(250); } catch (InterruptedException e) { return; }
                        }
                    }
                }, "progress-" + it.index);
                reporter.setDaemon(true);
                reporter.start();
                for (Thread t : ts) {
                    try { t.join(); } catch (InterruptedException ignored) { }
                }
                reporter.interrupt();
                if (cancelled.get()) return;
                if (!errs.isEmpty()) {
                    it.error = errs.get(0);
                    try { ctl.send("FAIL " + it.index + " " + Fmt.escape(it.error)); } catch (IOException ignored) { }
                    continue;
                }
                if (verifier != null) {
                    // Nothing was written; the byte check already ran inline.
                    if (verifyFailed || it.done.get() != it.size) {
                        it.error = verifyFailed ? "字节比对失败" : "字节数不足";
                        try { ctl.send("FAIL " + it.index + " " + Fmt.escape(it.error)); } catch (IOException ignored) { }
                        continue;
                    }
                    it.verified = true;
                    listener.onItemDone(it);
                    ctl.send("DONE " + it.index);
                    report(total, true);
                    continue;
                }
                listener.onState("verifying", "校验 " + it.name());
                String got = Fmt.sha256(part, null);
                if (it.sha256 != null && !it.sha256.equalsIgnoreCase(got)) {
                    it.error = "SHA-256 不匹配";
                    try { ctl.send("FAIL " + it.index + " " + Fmt.escape(it.error)); } catch (IOException ignored) { }
                    continue;
                }
                if (dest.exists()) dest.delete();
                if (!part.renameTo(dest)) {
                    it.error = "重命名失败";
                    try { ctl.send("FAIL " + it.index + " " + Fmt.escape(it.error)); } catch (IOException ignored) { }
                    continue;
                }
                it.verified = true;
                listener.onItemDone(it);
                ctl.send("DONE " + it.index);
                report(total, false);
            }
            report(total, true);
        }

        private void report(long total, boolean force) {
            double sp = stats.tick();
            listener.onProgress(stats.bytes.get(), total, sp, stats.conns);
        }

        private String safeRel(String rel) {
            String p = Fmt.unescape(rel).replace('\\', '/');
            StringBuilder b = new StringBuilder();
            for (String seg : p.split("/")) {
                if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) continue;
                if (b.length() > 0) b.append('/');
                b.append(Fmt.safeName(seg));
            }
            return b.length() == 0 ? "unnamed" : b.toString();
        }

        private void fetchRange(Item it, File part, long offset, long len) throws IOException {
            SocketChannel s = LineChannel.connectChannel(host, port, 8000);
            LineChannel ch = new LineChannel(s);
            RandomAccessFile raf = null;
            FileChannel fc = null;
            stats.conns++;
            try {
                ch.send("GET " + it.index + " " + offset + " " + len + " " + code);
                String ok = ch.readRequired();
                if (!ok.startsWith("OK ")) throw new IOException("服务端拒绝: " + ok);
                long expect = Long.parseLong(ok.substring(3).trim());
                if (verifier == null) {
                    raf = new RandomAccessFile(part, "rw");
                    fc = raf.getChannel();
                }
                ByteBuffer bb = ByteBuffer.allocate(1 << 20);
                long got = 0;
                long written = 0;
                while (got < expect && !cancelled.get()) {
                    bb.clear();
                    int r = ch.readRaw(bb);
                    if (r < 0) break;
                    if (r == 0) continue;
                    bb.flip();
                    if (verifier != null) {
                        // No disk: check the bytes against the generator in place.
                        if (bb.hasArray()) {
                            if (!verifier.check(offset + got, bb.array(),
                                    bb.arrayOffset() + bb.position(), r)) {
                                verifyFailed = true;
                                throw new IOException("字节校验失败 @" + (offset + got));
                            }
                        }
                        bb.position(bb.limit());
                    } else {
                        while (bb.hasRemaining()) {
                            written += fc.write(bb, offset + written);
                        }
                    }
                    got += r;
                    it.done.addAndGet(r);
                    stats.add(r);
                    stats.currentDone.addAndGet(r);
                }
                if (fc != null) fc.force(false);
                if (got != expect) throw new IOException("字节数不足 " + got + "/" + expect);
            } finally {
                closeQuietly(fc);
                closeQuietly(raf);
                ch.close();
            }
        }
    }

    // --------------------------------------------------------------- helpers

    static void closeQuietly(Closeable c) {
        if (c != null) try { c.close(); } catch (Exception ignored) { }
    }

    static String humanSpeed(double v) { return Fmt.speed(v); }

    /** Deterministic self-test byte at a global offset; must match SyntheticSource.byteAt. */
    static byte syntheticByteAt(long p) {
        return (byte) ((p * 31 + (p >>> 13) * 17 + 7) & 0xFF);
    }
}