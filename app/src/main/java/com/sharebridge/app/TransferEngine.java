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
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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
 * Our own wire format (protocol v2) is documented in docs/protocol.md.
 * v2 security model: the UDP beacon carries no pairing code; the sender must
 * explicitly approve the connecting device before the manifest is sent, and
 * range GETs need the per-session 128-bit token from the approved peer IP.
 * Transport is still plaintext TCP (see README limits).
 */
public final class TransferEngine {

    public static final int PORT = 47777;
    public static final String MAGIC = "sharebridge/channel/v2|";
    public static final String BEACON = "SHAREBRIDGE/2";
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

    // ---- receive/write tuning (越传越慢 fix) ----
    // Root cause on device: parallel workers random-wrote an unallocated
    // sparse .part file and force()d after every range. Early bytes land in
    // page cache at link speed; once dirty pages hit the writeback
    // threshold the kernel throttles writers and speed falls off a cliff,
    // with each worker's force() triggering its own writeback storm.
    // Fix: preallocate the .part file, drop mid-transfer force() (one
    // force before SHA verification; .part + SHA-256 is the crash guard),
    // bigger socket windows (LineChannel) and direct buffers, and dynamic
    // chunk scheduling so a slow worker cannot strand a huge static range.

    /** Per-worker direct IO buffer; direct memory avoids a heap copy per read. */
    public static int ioBufferBytes() { return 2 << 20; }

    /** Dynamic chunk size for range scheduling, 4-32 MB. */
    public static long chunkBytes(long fileSize, int workers) {
        if (fileSize <= 0) return 4L << 20;
        long target = fileSize / Math.max(1, workers) / 8;
        return Math.max(4L << 20, Math.min(32L << 20, target));
    }

    /** Preallocation only pays off above a few MB. */
    public static boolean shouldPreallocate(long fileSize) {
        return fileSize >= (4L << 20);
    }

    /**
     * Preallocates {@code size} bytes for {@code f} so parallel random
     * writes do not pay block-allocation + fragmentation costs mid-transfer.
     * Uses posix_fallocate via reflection (Android), falls back to extending
     * the file length. Never throws: failure just means sparse writes.
     * Returns true when real allocation succeeded.
     */
    public static boolean preallocate(File f, long size) {
        if (size <= 0) return false;
        // The size comes from the peer's RPUT/manifest line, so it is
        // untrusted: allocating it up front would let a lying peer fill the
        // disk before a single byte arrives. Only ever reserve space that is
        // really free (and leave a margin so the rest of the system keeps
        // working while the file lands).
        File parent = f.getParentFile();
        long usable = parent == null ? 0 : parent.getUsableSpace();
        if (usable > 0 && size > usable - (usable / 16)) return false;
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "rw");
            try {
                Class<?> os = Class.forName("android.system.Os");
                java.lang.reflect.Method m = os.getMethod("posix_fallocate",
                        java.io.FileDescriptor.class, long.class, long.class);
                m.invoke(null, raf.getFD(), 0L, size);
                return true;
            } catch (Throwable ignored) {
                // Host JVM / old Android / filesystem without fallocate.
            }
            if (raf.length() < size) raf.setLength(size);
            return false;
        } catch (Exception ignored) {
            return false;
        } finally {
            closeQuietly(raf);
        }
    }

    /** One durability flush for a finished .part file, before SHA check. */
    static void forceOnce(File f) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "rw");
            raf.getChannel().force(false);
        } catch (Exception ignored) {
        } finally {
            closeQuietly(raf);
        }
    }

    // ----------------------------------------------------------------- model

    public static final class Item {
        public final int index;
        public final String rel;
        public final long size;
        /** Source last-modified millis, 0 when unknown. */
        public final long mtime;
        public volatile String sha256;
        public final AtomicLong done = new AtomicLong();
        public volatile boolean verified;
        public volatile String error;

        public Item(int index, String rel, long size, String sha256) {
            this(index, rel, size, sha256, 0);
        }

        public Item(int index, String rel, long size, String sha256, long mtime) {
            this.index = index;
            this.rel = rel;
            this.size = size;
            this.sha256 = sha256;
            this.mtime = mtime;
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

    /** One app bundle announced in a Scene manifest (APP line). */
    public static final class SceneApp {
        public final String pkg;
        public final String label;
        public final String versionName;
        public final long versionCode;
        /** Comma-separated bundle data dirs carried, or "" for APK only. */
        public final String dirsCsv;
        public SceneApp(String pkg, String label, String versionName,
                        long versionCode, String dirsCsv) {
            this.pkg = pkg; this.label = label; this.versionName = versionName;
            this.versionCode = versionCode; this.dirsCsv = dirsCsv;
        }
        public boolean hasDataDirs() { return dirsCsv != null && !dirsCsv.isEmpty(); }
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
        /** 128-bit per-session token handed only to the approved peer. */
        private final String token = Fmt.randomHex(16);
        /** Non-secret session id for the UDP beacon (replaces the pairing code). */
        private final String sessionId = Fmt.randomHex(8);
        /** Empty directories to recreate on the receiver (unescaped rel paths). */
        public final List<String> dirs = new ArrayList<>();
        private volatile boolean autoApprove = false;
        // --- Scene test mode (对标 Scene FastShare; see SceneTest) ---
        private volatile boolean sceneMode;
        private volatile boolean peerScene;
        private volatile LineChannel sceneCtl;
        private volatile boolean sceneManifestSent;
        private volatile boolean sceneFirstGet;
        private final AtomicLong sceneSkippedBytes = new AtomicLong();
        private final AtomicLong sceneResumedBytes = new AtomicLong();
        private final SceneTest.SpeedCurve sceneCurve = new SceneTest.SpeedCurve();
        private volatile long sceneStartNanos;
        private volatile long sceneEndNanos;
        private final AtomicLong sceneLastSample = new AtomicLong();
        // --- post-connection remote file access (远程文件) ---
        private volatile RemoteFiles.Provider remoteProvider;
        private volatile boolean peerSupportsRemote;
        private volatile RemoteFiles.Peer peerRemote;
        private volatile String peerName = "对端设备";
        /** Transfer finished but the approved session stays up for remote access. */
        private volatile boolean sessionKept;
        /** Control link of a kept session, so cancel() can send ABORT. */
        private volatile LineChannel keptCtl;
        // Approval state, guarded by approvalLock.
        private final Object approvalLock = new Object();
        private CountDownLatch pendingLatch;
        private boolean pendingDecision;
        private boolean peerApproved;
        private String approvedIp;
        private int wrongCodeCount;
        private boolean codeLocked;

        public Share(List<Source> src, String deviceName, String code, int port, Listener l) {
            this.deviceName = deviceName;
            this.code = code;
            this.port = port;
            this.listener = l;
            int i = 0;
            Set<String> usedRel = new HashSet<>();
            for (Source s : src) {
                sources.add(s);
                String rel = dedupRel(s.relPath(), usedRel);
                items.add(new Item(i++, Fmt.escape(rel), s.size(), null, s.lastModified()));
            }
            channels = new FileChannel[src.size()];
        }

        /** Renames {@code a/b.txt} to {@code a/b (2).txt} on collision. */
        private static String dedupRel(String rel, Set<String> used) {
            String clean = rel == null || rel.isEmpty() ? "unnamed" : rel;
            if (used.add(clean)) return clean;
            int slash = clean.lastIndexOf('/');
            String dir = slash < 0 ? "" : clean.substring(0, slash + 1);
            String base = slash < 0 ? clean : clean.substring(slash + 1);
            int dot = base.lastIndexOf('.');
            String stem = dot > 0 ? base.substring(0, dot) : base;
            String ext = dot > 0 ? base.substring(dot) : "";
            for (int n = 2; ; n++) {
                String cand = dir + stem + " (" + n + ")" + ext;
                if (used.add(cand)) return cand;
            }
        }

        /** Empty directories (unescaped rel paths) sent ahead of the manifest. */
        public void setDirs(List<String> emptyDirs) {
            dirs.clear();
            if (emptyDirs != null) {
                Set<String> seen = new HashSet<>();
                for (String d : emptyDirs) {
                    if (d != null && !d.isEmpty() && seen.add(d)) dirs.add(d);
                }
            }
        }

        /** Self-test / host-test only: approve the first peer without UI. */
        public void setAutoApprove(boolean v) { autoApprove = v; }

        /**
         * Scene test mode: hashes are computed in parallel and pushed to
         * the receiver as HASH lines instead of blocking the manifest,
         * GET connections may be kept alive for consecutive chunks, and
         * SKIP/RESUMED reports feed the test report. Normal shares are
         * byte-for-byte unchanged.
         */
        public void setSceneMode(boolean v) { sceneMode = v; }
        public boolean sceneMode() { return sceneMode; }
        public long sceneSkippedBytes() { return sceneSkippedBytes.get(); }
        public long sceneResumedBytes() { return sceneResumedBytes.get(); }
        public SceneTest.SpeedCurve sceneCurve() { return sceneCurve; }
        public double sceneElapsedSeconds() {
            if (sceneStartNanos == 0) return 0;
            long end = sceneEndNanos != 0 ? sceneEndNanos : System.nanoTime();
            return (end - sceneStartNanos) / 1e9;
        }

        /** Cached APP announcements; the manifest stage is the only moment
         *  the bundle sources are guaranteed readable (the content grants
         *  may be gone once the session ends). */
        private volatile List<SceneApp> sceneAppsCache;

        /** App bundles in this share, parsed from their meta.json sources. */
        public List<SceneApp> sceneApps() {
            List<SceneApp> cached = sceneAppsCache;
            if (cached != null) return cached;
            List<SceneApp> out = new ArrayList<>();
            for (Source src : sources) {
                if (AppBundle.bundlePackageOfRel(src.relPath()) == null) continue;
                try {
                    java.io.InputStream in = src.openStream();
                    java.io.ByteArrayOutputStream bos =
                            new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                    in.close();
                    AppBundle.Meta meta = AppBundle.Meta.parse(
                            new String(bos.toByteArray(), StandardCharsets.UTF_8));
                    StringBuilder dirs = new StringBuilder();
                    for (java.util.Map.Entry<String, Boolean> e
                            : meta.dirs.entrySet()) {
                        if (!Boolean.TRUE.equals(e.getValue())) continue;
                        if (dirs.length() > 0) dirs.append(',');
                        dirs.append(e.getKey());
                    }
                    out.add(new SceneApp(meta.pkg, meta.label, meta.versionName,
                            meta.versionCode, dirs.toString()));
                } catch (Exception ignored) { }
            }
            sceneAppsCache = out;
            return out;
        }

        private void sceneSample() {
            long now = System.nanoTime();
            long last = sceneLastSample.get();
            if (now - last < 250_000_000L) return;
            if (sceneLastSample.compareAndSet(last, now)) {
                sceneCurve.sample(now, stats.bytes.get());
            }
        }

        /** Pushes one HASH line once the manifest is out (scene only). */
        private void pushHash(int idx, String sha) {
            LineChannel ch = sceneCtl;
            if (!sceneMode || !peerScene || ch == null || !sceneManifestSent
                    || sha == null) return;
            try {
                synchronized (ch) { ch.send("HASH " + idx + " " + sha); }
            } catch (Exception ignored) { }
        }

        /** Enables serving remote-file commands to the approved peer. */
        public void setRemoteProvider(RemoteFiles.Provider p) { remoteProvider = p; }

        /** The peer's remote host, once it advertises one after ACCEPT. */
        public RemoteFiles.Peer peerRemote() { return peerRemote; }

        /** True while the approved session is kept alive for remote access. */
        public boolean sessionKept() { return sessionKept; }

        /** Ends the kept session (also stops the listener). */
        public void endSession() { cancel(); }

        /** UI callback for the pending "peer-request" state. */
        public void approvePeer() { decidePeer(true); }
        public void rejectPeer() { decidePeer(false); }

        private void decidePeer(boolean ok) {
            CountDownLatch latch;
            synchronized (approvalLock) {
                if (pendingLatch == null) return;
                pendingDecision = ok;
                latch = pendingLatch;
            }
            latch.countDown();
        }

        public Stats stats() { return stats; }
        public String code() { return code; }
        public String sessionId() { return sessionId; }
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
            decidePeer(false);
            // A kept session has already reported FINISH, so the peer is no
            // longer reading for transfer lines - it only waits for ABORT.
            // Without this the other side kept showing "连接保持中" while
            // every remote command hit a closed port.
            LineChannel kept = keptCtl;
            keptCtl = null;
            if (kept != null) {
                try { kept.send("ABORT"); } catch (Exception ignored) { }
                // Close too: a peer that vanished must not leave this thread
                // blocked in read() forever.
                closeQuietly(kept);
            }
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
            if (sceneMode) {
                // Scene: never block the manifest on hashing. Hash in
                // parallel with hotspot setup / approval / transfer and
                // push each result as a HASH line; the receiver digests
                // while receiving and only compares at the end.
                hashesReady.countDown();
                for (int i = 0; i < items.size(); i++) {
                    Item it = items.get(i);
                    if (cancelled.get()) return;
                    if (it.size == 0) {
                        try {
                            it.sha256 = Fmt.sha256(new java.io.ByteArrayInputStream(
                                    new byte[0]), 0, null);
                        } catch (Exception ignored) { }
                        pushHash(i, it.sha256);
                        continue;
                    }
                    try {
                        InputStream in = sources.get(i).openStream();
                        try {
                            it.sha256 = Fmt.sha256(in, it.size, null);
                        } finally {
                            closeQuietly(in);
                        }
                        pushHash(i, it.sha256);
                    } catch (Exception e) {
                        AppLog.w("scene", "哈希计算失败 " + it.name()
                                + ": " + e.getMessage());
                    }
                }
                return;
            }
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
                AppLog.i("share", "开始分享 · " + items.size() + " 个文件 · "
                        + Fmt.bytes(total()) + " · 端口 " + port);
                listener.onState("waiting", "已就绪 · 端口 " + port);
                Thread beacon = new Thread(new Runnable() {
                    @Override public void run() { broadcastLoop(); }
                }, "beacon");
                beacon.setDaemon(true);
                beacon.start();
                Thread probe = new Thread(new Runnable() {
                    @Override public void run() { probeLoop(); }
                }, "beacon-probe");
                probe.setDaemon(true);
                probe.start();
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
                    if (sceneMode) t.setPriority(Thread.MAX_PRIORITY - 1);
                    t.start();
                }
            } catch (IOException e) {
                AppLog.e("share", "监听失败: " + e.getMessage());
                if (!cancelled.get()) listener.onFinished(false, "监听失败: " + e.getMessage());
            } finally {
                closeQuietly(ss);
            }
        }

        /** Public beacon payload; carries no pairing code or token. */
        private byte[] beaconBytes() {
            // Trailing sender-IP list (optional 6th field, older parsers
            // ignore it): the packet source address can be a VPN/cellular
            // address the receiver cannot reach, so advertise every usable
            // interface address and let the receiver pick a reachable one.
            StringBuilder ips = new StringBuilder();
            for (Fmt.IfaceAddr ia : Fmt.interfaceIpv4s()) {
                if (ips.length() > 0) ips.append(',');
                ips.append(ia.ip);
            }
            return (BEACON + "|" + sessionId + "|" + port + "|"
                    + Fmt.escape(deviceName) + "|" + items.size() + "|" + ips)
                    .getBytes(StandardCharsets.UTF_8);
        }

        /**
         * Answers unicast discovery probes with the beacon payload.
         * Broadcast is unreliable on some P2P/hotspot subnets (group
         * owner may not forward it), so a receiver that knows the
         * gateway/group-owner IP probes it directly. The reply is the
         * same public beacon; approval/token rules are unchanged.
         */
        private void probeLoop() {
            java.net.DatagramSocket ds = null;
            try {
                ds = new java.net.DatagramSocket(null);
                ds.setReuseAddress(true);
                ds.bind(new InetSocketAddress(PORT));
                ds.setSoTimeout(1000);
                byte[] buf = new byte[256];
                while (serving && !cancelled.get()) {
                    java.net.DatagramPacket pkt =
                            new java.net.DatagramPacket(buf, buf.length);
                    try {
                        ds.receive(pkt);
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }
                    if (!DirectConfig.isProbe(pkt.getData(), pkt.getLength())) {
                        continue;
                    }
                    byte[] msg = beaconBytes();
                    try {
                        ds.send(new java.net.DatagramPacket(msg, msg.length,
                                pkt.getAddress(), pkt.getPort()));
                    } catch (IOException ignored) { }
                }
            } catch (Exception e) {
                // Probe answering is best-effort; broadcast still runs.
                // Logged: a bind failure here (port already held) silently
                // killed Direct discovery before.
                if (serving && !cancelled.get())
                    AppLog.w("share", "探针应答 socket 失败: " + e.getMessage());
            } finally {
                if (ds != null) ds.close();
            }
        }

        private void broadcastLoop() {
            java.net.DatagramSocket ds = null;
            boolean loggedFailure = false;
            try {
                while (serving && !cancelled.get() && !sessionKept) {
                    try {
                        if (ds == null) {
                            ds = new java.net.DatagramSocket();
                            ds.setBroadcast(true);
                        }
                        // No pairing code in the beacon: anyone on the LAN
                        // can hear it. Recompute payload/targets every round:
                        // in Direct mode the hotspot interface (and its
                        // subnet) appears after the share starts.
                        byte[] msg = beaconBytes();
                        int sent = 0;
                        for (InetAddress bc : Fmt.allBroadcasts()) {
                            try {
                                ds.send(new java.net.DatagramPacket(msg, msg.length, bc, PORT));
                                sent++;
                            } catch (IOException ignored) { }
                        }
                        if (sent == 0 && !loggedFailure) {
                            loggedFailure = true;
                            AppLog.w("share", "广播发送全部失败，接收端可能搜不到本机"
                                    + "（可改用扫码/手动 IP 连接）");
                        }
                    } catch (Exception e) {
                        // Never die silently: recreate the socket and retry.
                        if (!loggedFailure) {
                            loggedFailure = true;
                            AppLog.w("share", "广播 socket 异常，正在重试: " + e.getMessage());
                        }
                        if (ds != null) { ds.close(); ds = null; }
                    }
                    Thread.sleep(1000);
                }
            } catch (InterruptedException ignored) {
            } finally {
                if (ds != null) ds.close();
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
                    socket.socket().setSoTimeout(30000);
                    ch = new LineChannel(socket);
                    String head = ch.readRequired();
                    if (head.startsWith("HELLO ")) {
                        control(ch, head.substring(6));
                    } else if (head.startsWith("R")) {
                        String okIp;
                        boolean approved;
                        synchronized (approvalLock) {
                            approved = peerApproved;
                            okIp = approvedIp;
                        }
                        if (!approved) {
                            ch.send("ERR not-approved "
                                    + Fmt.escape("未批准的设备不能远程访问"));
                        } else if (!RemoteFiles.handle(ch, head, token, okIp,
                                peerIp(), peerName, remoteProvider)) {
                            ch.send("ERR bad-request");
                        }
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

            private String peerIp() {
                try {
                    SocketAddress a = socket.socket().getRemoteSocketAddress();
                    if (a instanceof InetSocketAddress) {
                        InetAddress ia = ((InetSocketAddress) a).getAddress();
                        if (ia != null) {
                            String ip = ia.getHostAddress();
                            // Dual-stack listener may report IPv4 peers in
                            // mapped form; normalize so the approved-IP
                            // check compares like with like.
                            if (ip != null && ip.startsWith("::ffff:")
                                    && ip.indexOf('.') > 0) ip = ip.substring(7);
                            return ip;
                        }
                    }
                } catch (Exception ignored) { }
                return "";
            }

            /**
             * HELLO <tag> <escapedDevice> <manualCode|->
             * The manifest (and token) are only sent after the sender user
             * approves this device, or auto-approve is on (self-test).
             */
            private void control(LineChannel ch, String rest) throws IOException {
                String[] hp = rest.split(" ");
                String nonce = hp.length > 0 ? hp[0] : "";
                String peerName = hp.length > 1 ? Fmt.unescape(hp[1]) : "对端设备";
                Share.this.peerName = peerName;
                String manual = hp.length > 2 ? hp[2] : "-";
                // Optional capability flag: newer receivers advertise R1 so
                // we may add a REMOTE line to the manifest preamble. Older
                // receivers never send it and see the exact old byte stream.
                peerSupportsRemote = hp.length > 3 && "R1".equals(hp[3]);
                peerScene = hp.length > 4 && "S1".equals(hp[4]);
                String ip = peerIp();

                synchronized (approvalLock) {
                    if (codeLocked) { ch.send("ERR locked"); return; }
                    if (peerApproved || pendingLatch != null) { ch.send("ERR busy"); return; }
                }
                if (manual != null && !manual.isEmpty() && !"-".equals(manual)
                        && code != null && !code.isEmpty() && !code.equals(manual)) {
                    int wrong;
                    synchronized (approvalLock) {
                        wrongCodeCount++;
                        if (wrongCodeCount >= 5) codeLocked = true;
                        wrong = wrongCodeCount;
                    }
                    AppLog.w("pair", "手动配对码错误（第 " + wrong + " 次）· "
                            + peerName + "（" + ip + "）"
                            + (wrong >= 5 ? " · 本次分享已锁定" : ""));
                    ch.send("ERR bad-code");
                    return;
                }

                if (autoApprove) {
                    synchronized (approvalLock) {
                        peerApproved = true;
                        approvedIp = ip;
                    }
                } else {
                    CountDownLatch latch = new CountDownLatch(1);
                    synchronized (approvalLock) {
                        if (peerApproved || pendingLatch != null) { ch.send("ERR busy"); return; }
                        pendingLatch = latch;
                        pendingDecision = false;
                    }
                    AppLog.i("pair", "收到连接请求 · " + peerName + "（" + ip + "）");
                    listener.onState("peer-request", peerName + "|" + ip);
                    boolean decided;
                    try {
                        decided = latch.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        decided = false;
                    }
                    boolean ok;
                    synchronized (approvalLock) {
                        ok = decided && pendingDecision && !cancelled.get();
                        pendingLatch = null;
                        if (ok) {
                            peerApproved = true;
                            approvedIp = ip;
                        }
                    }
                    if (!ok) {
                        AppLog.w("pair", "已拒绝连接请求 · " + peerName
                                + (decided ? "" : "（等待批准超时）"));
                        ch.send("ERR rejected");
                        listener.onState("waiting", "已拒绝 " + peerName + " 的连接请求");
                        return;
                    }
                }

                AppLog.i("pair", "已批准连接 · " + peerName + "（" + ip + "）");
                sceneCtl = ch;
                ch.sendRaw(MAGIC + "sender|" + Fmt.escape(deviceName) + "|" + nonce + "\n");
                if (!sceneMode) {
                    // The manifest must carry final hashes; wait for the
                    // background digester, which for a game-sized file can
                    // take a while. No socket read happens here, so
                    // SoTimeout cannot fire. Scene mode hashes in parallel
                    // and pushes HASH lines instead (see prepareHashes).
                    try { hashesReady.await(30, TimeUnit.MINUTES); }
                    catch (InterruptedException ignored) { }
                }
                ch.send("TOKEN " + token);
                if (sceneMode && peerScene) {
                    ch.send("SCENE 1 workers=" + SceneTest.WORKERS
                            + " chunk=" + SceneTest.CHUNK_BYTES);
                    // Announce app bundles up front so the receiver can
                    // decide per-app diff/skip at manifest time.
                    for (SceneApp app : sceneApps()) {
                        ch.send("APP " + app.pkg + " " + app.versionCode + " "
                                + Fmt.escape(app.label) + " "
                                + Fmt.escape(app.versionName) + " "
                                + (app.dirsCsv.isEmpty() ? "-" : app.dirsCsv));
                    }
                }
                if (peerSupportsRemote) {
                    RemoteFiles.Provider rp = remoteProvider;
                    boolean en = rp != null && rp.enabled();
                    int lvl = rp == null ? 0 : rp.level();
                    ch.send("REMOTE " + (en ? 1 : 0) + " " + lvl + " "
                            + Fmt.escape(RemoteFs.scopeLabel(lvl)));
                }
                ch.send("DIRS " + dirs.size());
                for (String d : dirs) ch.send("DIR " + Fmt.escape(d));
                ch.send("COUNT " + items.size());
                for (Item it : items) {
                    ch.send("ITEM " + it.size + " " + (it.sha256 == null ? "-" : it.sha256)
                            + " " + it.mtime + " " + it.rel);
                }
                ch.send("END");
                sceneManifestSent = true;
                if (sceneMode && peerScene) {
                    // Flush hashes the parallel digester already finished;
                    // later ones are pushed by pushHash as they land.
                    for (int i = 0; i < items.size(); i++) {
                        pushHash(i, items.get(i).sha256);
                    }
                }
                // Receiver consent wait is capped at 120s on its side.
                socket.socket().setSoTimeout(150000);
                String reply = ch.readRequired();
                if (reply.startsWith("ACCEPT")) {
                    accepted = true;
                    sceneStartNanos = System.nanoTime();
                    sceneCurve.sample(sceneStartNanos, 0);
                    AppLog.i("share", "接收端已确认，开始发送");
                    String where = reply.length() > 7 ? Fmt.unescape(reply.substring(7)) : "";
                    if (sceneMode) {
                        listener.onState("verifying",
                                SceneTest.Stage.VERIFYING.label);
                    } else {
                        listener.onState("sending", "接收端已确认" + (where.isEmpty() ? "" : " · " + where));
                    }
                } else {
                    AppLog.w("share", "接收端拒绝了本次传输");
                    listener.onFinished(false, "接收端拒绝了本次传输");
                    serving = false;
                    return;
                }
                // DONE lines can be hours apart on huge files; no read timeout now.
                socket.socket().setSoTimeout(0);
                String line;
                int failures = 0;
                while ((line = ch.read()) != null) {
                    try {
                        if (line.startsWith("REMOTE ")) {
                            // Receiver's own remote host: REMOTE <port> <token>
                            // <enabled> <level> <escapedLabel>
                            String[] rp = line.split(" ");
                            if (rp.length >= 6) {
                                try {
                                    int rport = Integer.parseInt(rp[1]);
                                    boolean en = "1".equals(rp[3]);
                                    int lvl = Integer.parseInt(rp[4]);
                                    peerRemote = new RemoteFiles.Peer(peerIp(), rport,
                                            rp[2], lvl, Fmt.unescape(rp[5]), en, peerName);
                                    AppLog.i("remote", "对方远程文件"
                                            + (en ? "已开放 · " + RemoteFs.scopeLabel(lvl)
                                                  : "未开放（对方关闭了允许远程访问）"));
                                    listener.onState("remote-ready",
                                            en ? RemoteFs.scopeLabel(lvl) : "disabled");
                                } catch (NumberFormatException ignored) { }
                            }
                        } else if (line.startsWith("SKIP ")) {
                            // Peer-supplied numbers: never let a malformed
                            // line take the control loop down.
                            String[] sp = line.split(" ");
                            int idx = -1;
                            long n = 0;
                            try {
                                if (sp.length > 1) idx = Integer.parseInt(sp[1]);
                                if (sp.length > 2) n = Long.parseLong(sp[2]);
                            } catch (NumberFormatException ignored) { }
                            if (n > 0) sceneSkippedBytes.addAndGet(n);
                            if (idx >= 0 && idx < items.size()) {
                                Item it = items.get(idx);
                                it.done.set(it.size);
                                it.verified = true;
                                listener.onItemDone(it);
                            }
                            AppLog.i("scene", "对方跳过相同文件 · " + Fmt.bytes(n));
                        } else if (line.startsWith("RESUMED ")) {
                            String[] sp = line.split(" ");
                            long n = 0;
                            try {
                                if (sp.length > 2) n = Long.parseLong(sp[2]);
                            } catch (NumberFormatException ignored) { }
                            if (n > 0) sceneResumedBytes.addAndGet(n);
                            AppLog.i("scene", "对方续传复用 · " + Fmt.bytes(n));
                        } else if (line.startsWith("DONE ")) {
                            int idx;
                            try { idx = Integer.parseInt(line.substring(5).trim()); }
                            catch (NumberFormatException e) { idx = -1; }
                            if (idx >= 0 && idx < items.size()) {
                                Item it = items.get(idx);
                                // SKIP already announced this file and set
                                // verified; the receiver follows every SKIP
                                // with DONE, which must not notify twice.
                                if (!it.verified) listener.onItemDone(it);
                                it.verified = true;
                            }
                        } else if (line.startsWith("FAIL ")) {
                            failures++;
                        } else if (line.startsWith("FINISH")) {
                            sceneEndNanos = System.nanoTime();
                            sceneCurve.sample(sceneEndNanos, stats.bytes.get());
                            // Decide session retention BEFORE notifying the UI.
                            // onFinished runs on the main thread and reads
                            // sessionKept through remoteSessionAlive(); setting
                            // it afterwards let the UI conclude the session had
                            // ended and tear it down (null share, stop hotspot,
                            // restart discovery) while this thread kept the
                            // control link open.
                            // Both sides must be open: keeping the session when
                            // the peer closed remote access would leave us
                            // waiting on a link the receiver already finished
                            // (it ends unless ITS peerRemote is enabled too).
                            if (peerSupportsRemote && remoteProvider != null
                                    && remoteProvider.enabled()
                                    && peerRemote != null && peerRemote.enabled) {
                                keptCtl = ch;
                                sessionKept = true;
                                AppLog.i("remote", "会话保持连接，可互相远程浏览文件");
                            }
                            if (failures == 0) {
                                AppLog.i("share", "发送完成 · " + items.size()
                                        + " 个文件 · " + Fmt.bytes(total())
                                        + " · 平均 " + Fmt.speed(stats.speed));
                                listener.onFinished(true, items.isEmpty()
                                        ? "仅连接会话已建立（未选择文件）"
                                        : "全部文件已送达并通过校验");
                            } else {
                                AppLog.e("share", "发送完成但 " + failures
                                        + " 个文件传输或校验失败");
                                listener.onFinished(false, failures + " 个文件传输或校验失败");
                            }
                            // Keep the approved session up for remote file
                            // access when both sides support it; the UI ends
                            // it explicitly. Beacon stops (sessionKept).
                            if (sessionKept) {
                                // Keep reading: peer may still send ABORT.
                                continue;
                            }
                            serving = false;
                            return;
                        } else if (line.startsWith("ERROR ")) {
                            AppLog.e("share", "接收端报告失败: "
                                    + Fmt.unescape(line.substring(6)));
                            if (sessionKept) {
                                sessionKept = false;
                                keptCtl = null;
                                listener.onState("remote-ended", "对方已断开连接");
                            } else {
                                listener.onFinished(false, Fmt.unescape(line.substring(6)));
                            }
                            serving = false;
                            return;
                        } else if (line.startsWith("ABORT")) {
                            AppLog.w("share", "接收端中断了传输");
                            if (sessionKept) {
                                sessionKept = false;
                                keptCtl = null;
                                listener.onState("remote-ended", "对方已断开连接");
                            } else {
                                listener.onFinished(false, "接收端中断了传输");
                            }
                            serving = false;
                            return;
                        }
                    } catch (RuntimeException ignored) { }
                }
                if (sessionKept) {
                    sessionKept = false;
                    AppLog.i("remote", "对方已断开，远程会话结束");
                    listener.onState("remote-ended", "对方已断开连接");
                } else if (!cancelled.get()) {
                    listener.onFinished(false, "接收端未发完成确认就断开了连接");
                }
                serving = false;
            }

            /**
             * Serves one GET range. Scene receivers append a K flag and
             * reuse this connection for consecutive chunks (worker long
             * connection, no per-chunk handshake / TCP slow-start); the
             * loop then reads the next GET line on the same socket.
             * Peers without K (every normal-mode receiver) get the exact
             * old behaviour: bytes, shutdownOutput, close.
             */
            private void range(LineChannel ch, String rest) throws IOException {
                String current = rest;
                stats.conns++;
                try {
                    while (current != null) {
                        boolean keepAlive = serveRange(ch, current);
                        if (!keepAlive || cancelled.get()) return;
                        String next;
                        try {
                            next = ch.read();
                        } catch (IOException e) {
                            return;
                        }
                        if (next == null || !next.startsWith("GET ")) return;
                        current = next.substring(4);
                    }
                } finally {
                    stats.conns--;
                }
            }

            /** Returns true when the peer asked to keep the connection. */
            private boolean serveRange(LineChannel ch, String rest) throws IOException {
                String[] p = rest.split(" ");
                if (p.length < 4) { ch.send("ERR bad-range"); return false; }
                boolean keepAlive = sceneMode && p.length > 4 && "K".equals(p[4]);
                int idx;
                long start, len;
                try {
                    idx = Integer.parseInt(p[0]);
                    start = Long.parseLong(p[1]);
                    len = Long.parseLong(p[2]);
                } catch (NumberFormatException e) {
                    ch.send("ERR bad-range");
                    return false;
                }
                boolean approved;
                String okIp;
                synchronized (approvalLock) {
                    approved = peerApproved;
                    okIp = approvedIp;
                }
                if (!approved) { ch.send("ERR not-approved"); return false; }
                if (okIp == null || !okIp.equals(peerIp())) { ch.send("ERR bad-peer"); return false; }
                if (!MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                        p[3].getBytes(StandardCharsets.UTF_8))) {
                    ch.send("ERR bad-token");
                    return false;
                }
                if (idx < 0 || idx >= sources.size()) { ch.send("ERR bad-index"); return false; }
                Source src = sources.get(idx);
                long fileLen = src.size();
                if (len <= 0 || start < 0 || start > fileLen || start > Long.MAX_VALUE - len) {
                    ch.send("ERR bad-offset");
                    return false;
                }
                long end = Math.min(fileLen, start + len);
                long want = end - start;
                ch.send("OK " + want);
                if (sceneMode && !sceneFirstGet) {
                    sceneFirstGet = true;
                    listener.onState("transferring", SceneTest.Stage.TRANSFERRING.label);
                }

                SocketChannel sc = ch.channel();
                try {
                    FileChannel cached = channelFor(idx);
                    stats.currentFile = src.name();
                    stats.currentIndex = idx + 1;
                    stats.currentCount = sources.size();
                    stats.currentSize = want;
                    long pos = start;
                    if (cached == null) {
                        // Stream source (privileged dd direct-read, in-memory
                        // bytes, synthetic self-test): no sendfile channel,
                        // copy through a large buffer instead. Zero staging
                        // for privileged files - dd feeds the socket directly.
                        InputStream in = src.openStreamRange(start, want);
                        try {
                            byte[] buf = new byte[ioBufferBytes()];
                            while (pos < end && !cancelled.get()) {
                                int n = in.read(buf, 0,
                                        (int) Math.min(buf.length, end - pos));
                                if (n < 0) break;
                                if (n == 0) continue;
                                ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                                while (bb.hasRemaining()) sc.write(bb);
                                pos += n;
                                stats.copyBytes.addAndGet(n);
                                stats.add(n);
                                if (sceneMode) sceneSample();
                            }
                        } finally {
                            closeQuietly(in);
                        }
                        if (!keepAlive) {
                            try { sc.shutdownOutput(); } catch (IOException ignored) { }
                        }
                        return keepAlive && pos >= end;
                    }
                    ByteBuffer copyBuf = null;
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
                            if (copyBuf == null) {
                                copyBuf = ByteBuffer.allocateDirect((int) Math.min(n, ioBufferBytes()));
                            }
                            moved = userlandCopy(cached, pos, n, sc, copyBuf);
                            if (moved <= 0) break;
                            stats.copyBytes.addAndGet(moved);
                        }
                        pos += moved;
                        stats.add(moved);
                        if (sceneMode) sceneSample();
                    }
                    if (!keepAlive) {
                        try { sc.shutdownOutput(); } catch (IOException ignored) { }
                    }
                    return keepAlive && pos >= end;
                } catch (IOException e) {
                    // a broken range connection is normal when a peer cancels
                    return false;
                }
            }
        }
    }

    private static long userlandCopy(FileChannel fc, long pos, long len, SocketChannel sc,
                                     ByteBuffer bb) throws IOException {
        int cap = (int) Math.min(len, bb.capacity());
        if (cap <= 0) return 0;
        bb.clear();
        bb.limit(cap);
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
        /** Empty directories from the manifest (unescaped rel paths). */
        public final List<String> dirs = new ArrayList<>();
        private volatile String token;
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
        private volatile LineChannel ctlChannel;
        // --- post-connection remote file access ---
        private volatile RemoteFiles.Provider remoteProvider;
        private volatile RemoteFiles.Peer peerRemote;
        private volatile RemoteFiles.Host remoteHost;
        private volatile boolean sessionKept;
        /** Set when the local user ends the session, so no "peer left" report. */
        private volatile boolean endedLocally;
        private final java.util.Set<SocketChannel> rangeSockets =
                java.util.Collections.synchronizedSet(new java.util.HashSet<SocketChannel>());
        // --- Scene test mode (see SceneTest) ---
        private volatile boolean sceneMode;
        private volatile boolean peerScene;
        private final AtomicLong sceneSkippedBytes = new AtomicLong();
        private final AtomicLong sceneResumedBytes = new AtomicLong();
        private final SceneTest.SpeedCurve sceneCurve = new SceneTest.SpeedCurve();
        private volatile long sceneStartNanos;
        private volatile long sceneEndNanos;
        private final Object sceneHashLock = new Object();
        private final java.util.Set<Integer> sceneSkip =
                java.util.Collections.synchronizedSet(new HashSet<Integer>());
        /** null = unknown, TRUE = sender honours keep-alive GET, FALSE = fall back. */
        private volatile Boolean sceneKeepAlive;
        private volatile Thread sceneCtlReader;
        private volatile String sceneNote = "";
        /** App bundles announced by the sender (APP lines, scene only). */
        public final List<SceneApp> sceneApps = new ArrayList<>();
        /** Rel-path prefixes skipped wholesale (same-version apps). */
        private final List<String> sceneSkipPrefixes = new ArrayList<>();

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
            if (sceneMode) return SceneTest.WORKERS;
            if (workers > 0) return Math.min(MAX_WORKERS, Math.max(1, workers));
            return autoWorkers(total(), items.size());
        }

        /**
         * Scene test mode: fixed 8 workers on long connections, diff-only
         * skip, .part bitmap resume, streaming SHA-256 while receiving.
         * Normal pulls are unchanged.
         */
        public void setSceneMode(boolean v) { sceneMode = v; }
        public boolean sceneMode() { return sceneMode; }
        public boolean peerScene() { return peerScene; }
        public long sceneSkippedBytes() { return sceneSkippedBytes.get(); }
        public long sceneResumedBytes() { return sceneResumedBytes.get(); }
        public SceneTest.SpeedCurve sceneCurve() { return sceneCurve; }
        public String sceneNote() { return sceneNote; }
        /** Skip every item under these rel prefixes without moving bytes. */
        public void setSceneSkipPrefixes(java.util.Collection<String> prefixes) {
            sceneSkipPrefixes.clear();
            if (prefixes != null) sceneSkipPrefixes.addAll(prefixes);
        }
        /** Bytes that actually crossed the wire (excludes skip/resume). */
        public long sceneMovedBytes() {
            return Math.max(0, stats.bytes.get()
                    - sceneSkippedBytes.get() - sceneResumedBytes.get());
        }
        public double sceneElapsedSeconds() {
            if (sceneStartNanos == 0) return 0;
            long end = sceneEndNanos != 0 ? sceneEndNanos : System.nanoTime();
            return (end - sceneStartNanos) / 1e9;
        }

        public Stats stats() { return stats; }
        public boolean manifestReady() { return manifestReady; }

        /** Enables hosting remote-file access for the sender after ACCEPT. */
        public void setRemoteProvider(RemoteFiles.Provider p) { remoteProvider = p; }

        /** The sender's remote host (from the REMOTE manifest line). */
        public RemoteFiles.Peer peerRemote() { return peerRemote; }

        public boolean sessionKept() { return sessionKept; }

        /**
         * Blocks on a kept session's control link so the peer ending the
         * session (ABORT or a half-closed socket) tears our remote host down
         * too. Without this the receiver kept advertising a host nobody could
         * reach and the UI never said "对方已断开".
         */
        private void awaitRemoteEnd(LineChannel ctl) {
            if (sceneMode && sceneCtlReader != null) {
                // The scene control reader already owns HASH/ABORT lines
                // on this link; it performs the same teardown on ABORT.
                try { sceneCtlReader.join(); }
                catch (InterruptedException ignored) { }
                return;
            }
            try {
                // No read timeout while kept: an idle session is a valid state,
                // and a spurious timeout here would tear down a live host.
                // endSession() closes this channel, which unblocks the read.
                ctl.channel().socket().setSoTimeout(0);
            } catch (Exception ignored) { }
            try {
                String line;
                while ((line = ctl.read()) != null) {
                    if (line.startsWith("ABORT")) break;
                }
            } catch (Exception ignored) {
            }
            if (endedLocally || cancelled.get()) return;
            sessionKept = false;
            RemoteFiles.Host h = remoteHost;
            remoteHost = null;
            if (h != null) h.stop();
            AppLog.i("remote", "对方已断开，远程会话结束");
            try { listener.onState("remote-ended", "对方已断开连接"); }
            catch (RuntimeException ignored) { }
        }

        /** Ends the kept session: closes our remote host and the control link. */
        public void endSession() {
            endedLocally = true;
            sessionKept = false;
            RemoteFiles.Host h = remoteHost;
            remoteHost = null;
            if (h != null) h.stop();
            LineChannel c = ctlChannel;
            if (c != null) {
                try { c.send("ABORT"); } catch (Exception ignored) { }
                c.close();
            }
        }
        public String failure() { return failure; }
        public long total() {
            long t = 0;
            for (Item i : items) t += i.size;
            return t;
        }

        public void accept() {
            AppLog.i("recv", "用户确认接收 · " + items.size() + " 个文件 · "
                    + Fmt.bytes(total()));
            accepted.set(true); consent.countDown();
        }
        public void reject() {
            AppLog.w("recv", "用户拒绝接收");
            accepted.set(false); consent.countDown();
        }
        public void cancel() {
            AppLog.w("recv", "用户取消接收");
            cancelled.set(true); consent.countDown();
            // Close live sockets so a blocked connect/read unblocks at once
            // instead of holding the sender's pending-approval slot (which
            // made immediate retries fail with ERR busy).
            LineChannel c = ctlChannel;
            if (c != null) c.close();
            synchronized (rangeSockets) {
                for (SocketChannel sc : rangeSockets) closeQuietly(sc);
            }
        }

        @Override public void run() {
            LineChannel ctl = null;
            try {
                listener.onState("connecting", "正在连接 " + host + ":" + port);
                SocketChannel s = LineChannel.connectChannel(host, port, 10000);
                // Waiting for sender approval (60s) + manifest hashing can
                // take minutes; the read timeout must cover both.
                s.socket().setSoTimeout(1800000);
                ctl = new LineChannel(s);
                ctlChannel = ctl;
                String manual = (code == null || code.trim().isEmpty()) ? "-" : code.trim();
                ctl.send("HELLO " + Fmt.tag() + " " + Fmt.escape(deviceName) + " " + manual
                        + " R1" + (sceneMode ? " S1" : ""));
                listener.onState("connecting", "已连接，等待发送端批准…");
                String head = ctl.readRequired();
                if (head.startsWith("ERR")) {
                    throw new IOException(errText(head));
                }
                if (!head.startsWith(MAGIC)) throw new IOException("对端不是 ShareBridge 分享端（或协议版本不兼容）");
                String[] m = head.split("\\|");
                if (m.length >= 3) senderName = Fmt.unescape(m[2]);

                String tokenLine = ctl.readRequired();
                if (!tokenLine.startsWith("TOKEN ")) throw new IOException("未收到会话令牌");
                token = tokenLine.substring(6).trim();
                if (!isHex(token, 32)) throw new IOException("会话令牌格式无效");

                String dirsLine = ctl.readRequired();
                while (dirsLine.startsWith("REMOTE ") || dirsLine.startsWith("SCENE ")
                        || dirsLine.startsWith("APP ")) {
                    if (dirsLine.startsWith("APP ")) {
                        String[] ap = dirsLine.split(" ");
                        if (sceneApps.size() < 4096 && ap.length >= 6
                                && AppBundle.isValidPackage(ap[1])) {
                            long vc = 0;
                            try { vc = Long.parseLong(ap[2]); }
                            catch (NumberFormatException ignored) { }
                            sceneApps.add(new SceneApp(ap[1],
                                    Fmt.unescape(ap[3]), Fmt.unescape(ap[4]), vc,
                                    "-".equals(ap[5]) ? "" : ap[5]));
                        }
                    } else if (dirsLine.startsWith("SCENE ")) {
                        peerScene = true;
                        AppLog.i("scene", "对方支持 Scene 模式 · " + dirsLine);
                    } else {
                        // Sender's remote host lives on the share listener itself.
                        String[] rp = dirsLine.split(" ");
                        if (rp.length >= 4) {
                            boolean en = "1".equals(rp[1]);
                            int lvl = 0;
                            try { lvl = Integer.parseInt(rp[2]); }
                            catch (NumberFormatException ignored) { }
                            peerRemote = new RemoteFiles.Peer(host, port, token, lvl,
                                    Fmt.unescape(rp[3]), en, senderName);
                            AppLog.i("remote", "对方远程文件"
                                    + (en ? "已开放 · " + RemoteFs.scopeLabel(lvl)
                                          : "未开放（对方关闭了允许远程访问）"));
                        }
                    }
                    dirsLine = ctl.readRequired();
                }
                if (!dirsLine.startsWith("DIRS ")) throw new IOException("目录清单头错误");
                int dirCount = parseCount(dirsLine.substring(5), "目录数无效");
                if (dirCount < 0 || dirCount > 200000) throw new IOException("目录条目过多");
                Set<String> seenDirs = new HashSet<>();
                for (int i = 0; i < dirCount; i++) {
                    String line = ctl.readRequired();
                    if (!line.startsWith("DIR ")) throw new IOException("目录条目格式错误");
                    String rel = Fmt.unescape(line.substring(4).trim());
                    if (rel.isEmpty()) throw new IOException("目录路径为空");
                    if (!seenDirs.add(rel)) throw new IOException("目录路径重复: " + rel);
                    dirs.add(rel);
                }

                String countLine = ctl.readRequired();
                if (!countLine.startsWith("COUNT ")) throw new IOException("清单头错误");
                int count = parseCount(countLine.substring(6), "清单条目数无效");
                if (count < 0 || count > 200000) throw new IOException("清单条目过多");
                if (count == 0 && dirs.isEmpty()
                        && (peerRemote == null || !peerRemote.enabled)) {
                    // A "connect only" session carries no files by design; the
                    // only value it can have is remote access, so say which of
                    // the two reasons applied instead of "empty manifest".
                    throw new IOException(peerRemote == null
                            ? "对方版本不支持远程文件，且本次没有选择任何文件"
                            : "对方已关闭「允许远程访问」，本次连接没有可传输的内容");
                }
                Set<String> seenRel = new HashSet<>();
                long totalBytes = 0;
                for (int i = 0; i < count; i++) {
                    String line = ctl.readRequired();
                    if (!line.startsWith("ITEM ")) throw new IOException("清单条目格式错误");
                    String[] p = line.split(" ", 5);
                    if (p.length < 5) throw new IOException("清单字段不足");
                    long size;
                    long mtime;
                    try {
                        size = Long.parseLong(p[1]);
                        mtime = Long.parseLong(p[3]);
                    } catch (NumberFormatException e) {
                        throw new IOException("清单数值字段无效");
                    }
                    if (size < 0) throw new IOException("文件大小为负");
                    if (mtime < 0) throw new IOException("文件时间无效");
                    if (size > Long.MAX_VALUE - totalBytes) throw new IOException("清单总大小溢出");
                    totalBytes += size;
                    String sha = "-".equals(p[2]) ? null : p[2];
                    if (sha != null && !isHex(sha, 64)) throw new IOException("校验值格式无效");
                    String rel = Fmt.unescape(p[4]);
                    if (rel.isEmpty()) throw new IOException("文件路径为空");
                    if (!seenRel.add(rel)) throw new IOException("文件路径重复: " + rel);
                    items.add(new Item(i, p[4], size, sha, mtime));
                }
                if (!"END".equals(ctl.readRequired())) throw new IOException("清单未正常结束");
                manifestReady = true;
                listener.onItems(items);
                AppLog.i("recv", "收到分享清单 · " + senderName + " · "
                        + items.size() + " 个文件 · " + Fmt.bytes(totalBytes)
                        + (dirs.isEmpty() ? "" : " · " + dirs.size() + " 个空目录"));
                listener.onState("confirm", "已收到 " + senderName + " 的分享请求");
                stats.reset();
                if (!consent.await(120, TimeUnit.SECONDS) || !accepted.get()) {
                    AppLog.w("recv", "未确认接收（拒绝或等待超时）");
                    try { ctl.send("REJECT"); } catch (IOException ignored) { }
                    listener.onFinished(false, "已拒绝或等待超时");
                    return;
                }
                if (!saveDir.isDirectory() && !saveDir.mkdirs()) throw new IOException("无法创建保存目录");
                if (verifier == null) createManifestDirs();
                ctl.send("ACCEPT " + Fmt.escape(saveDir.getAbsolutePath()));
                // Advertise our own remote host so the sender can browse us
                // back. Old senders ignore unknown control lines.
                RemoteFiles.Provider rp = remoteProvider;
                if (rp != null) {
                    try {
                        if (rp.enabled()) {
                            RemoteFiles.Host h = new RemoteFiles.Host(rp, host, senderName);
                            int rport = h.start();
                            remoteHost = h;
                            ctl.send("REMOTE " + rport + " " + h.token() + " 1 "
                                    + rp.level() + " "
                                    + Fmt.escape(RemoteFs.scopeLabel(rp.level())));
                        } else {
                            ctl.send("REMOTE 0 - 0 " + rp.level() + " "
                                    + Fmt.escape(RemoteFs.scopeLabel(rp.level())));
                        }
                    } catch (Exception e) {
                        AppLog.w("remote", "本机远程服务启动失败: " + e.getMessage());
                    }
                }

                if (sceneMode) {
                    sceneStartNanos = System.nanoTime();
                    sceneCurve.sample(sceneStartNanos, 0);
                    startSceneCtlReader(ctl);
                    if (!peerScene) {
                        sceneNote = "对方未声明 Scene 支持，长连接/哈希推送不可用，"
                                + "已回退每 chunk 建连与清单哈希";
                        AppLog.w("scene", sceneNote);
                    }
                    listener.onState("verifying", SceneTest.Stage.VERIFYING.label);
                    sceneVerifyDiff(ctl);
                }
                listener.onState("transferring",
                        sceneMode ? SceneTest.Stage.TRANSFERRING.label : "正在接收");
                long t0 = System.nanoTime();
                pullAll(ctl);
                sceneEndNanos = System.nanoTime();
                if (sceneMode) sceneCurve.sample(sceneEndNanos, sceneMovedBytes());
                double secs = (System.nanoTime() - t0) / 1e9;
                if (cancelled.get()) {
                    AppLog.w("recv", "接收已取消");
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
                    if (peerRemote != null && peerRemote.enabled
                            && remoteProvider != null && remoteProvider.enabled()) {
                        sessionKept = true;
                        AppLog.i("remote", "会话保持连接，可互相远程浏览文件");
                    }
                    long tot = total();
                    String msg = "完成 · " + items.size() + " 个文件 · " + Fmt.bytes(tot)
                            + (secs > 0.3 ? " · 平均 " + Fmt.speed(tot / secs) : "");
                    AppLog.i("recv", "接收完成 · " + msg);
                    listener.onFinished(true, msg);
                    if (sessionKept) awaitRemoteEnd(ctl);
                } else {
                    AppLog.e("recv", "部分文件校验失败: " + bad);
                    ctl.send("ERROR " + Fmt.escape("部分文件校验失败: " + bad));
                    listener.onFinished(false, "部分文件校验失败: " + bad);
                }
            } catch (Exception e) {
                failure = e.getMessage();
                AppLog.e("recv", "接收失败: " + e.getMessage());
                if (!cancelled.get()) listener.onFinished(false, "接收失败: " + e.getMessage());
            } finally {
                if (ctl != null && !sessionKept) ctl.close();
            }
        }

        private static int parseCount(String text, String err) throws IOException {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException e) {
                throw new IOException(err);
            }
        }

        private static boolean isHex(String v, int len) {
            if (v == null || v.length() != len) return false;
            for (int i = 0; i < len; i++) {
                char c = v.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')))
                    return false;
            }
            return true;
        }

        private static String errText(String head) {
            if (head.contains("bad-code")) return "配对码不正确";
            if (head.contains("locked")) return "配对码错误次数过多，发送端已锁定本次分享";
            if (head.contains("busy")) return "发送端正忙（已有设备在连接）";
            if (head.contains("rejected")) return "发送端拒绝了连接请求";
            return "发送端拒绝连接: " + head;
        }

        /** Creates manifest empty dirs, refusing symlink escapes from saveDir. */
        private void createManifestDirs() throws IOException {
            String base = saveDir.getCanonicalPath();
            for (String rel : dirs) {
                File d = new File(saveDir, safeRel(rel));
                if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory())
                    throw new IOException("无法创建目录 " + rel);
                String canon = d.getCanonicalPath();
                if (!canon.equals(base) && !canon.startsWith(base + File.separator))
                    throw new IOException("目录路径越界: " + rel);
            }
        }

        /**
         * Destination for a manifest rel path. The parent directory is
         * created, then its canonical path must stay inside saveDir, so a
         * pre-planted symlink cannot redirect writes outside.
         */
        private File checkedDest(String rel) throws IOException {
            File dest = new File(saveDir, safeRel(rel));
            File parent = dest.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())
                throw new IOException("无法创建目录 " + parent);
            String base = saveDir.getCanonicalPath();
            String parentCanon = (parent == null ? saveDir : parent).getCanonicalPath();
            if (!parentCanon.equals(base) && !parentCanon.startsWith(base + File.separator))
                throw new IOException("文件路径越界: " + Fmt.unescape(rel));
            return dest;
        }


        // ------------------------------------------------------ scene mode

        /**
         * Scene control-link reader: HASH lines pushed by the sender's
         * parallel digester, plus ABORT for a kept remote session. Runs
         * from ACCEPT until the link closes; normal mode never starts it
         * (its control link is read only by awaitRemoteEnd).
         */
        private void startSceneCtlReader(final LineChannel ctl) {
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        String line;
                        while ((line = ctl.read()) != null) {
                            if (line.startsWith("HASH ")) {
                                String[] hp = line.split(" ");
                                if (hp.length >= 3) {
                                    try {
                                        int idx = Integer.parseInt(hp[1]);
                                        if (idx >= 0 && idx < items.size()
                                                && isHex(hp[2], 64)) {
                                            items.get(idx).sha256 = hp[2];
                                            synchronized (sceneHashLock) {
                                                sceneHashLock.notifyAll();
                                            }
                                        }
                                    } catch (NumberFormatException ignored) { }
                                }
                            } else if (line.startsWith("ABORT")) {
                                break;
                            }
                        }
                    } catch (Exception ignored) { }
                    synchronized (sceneHashLock) { sceneHashLock.notifyAll(); }
                    if (sessionKept && !endedLocally && !cancelled.get()) {
                        sessionKept = false;
                        RemoteFiles.Host h = remoteHost;
                        remoteHost = null;
                        if (h != null) h.stop();
                        AppLog.i("remote", "对方已断开，远程会话结束");
                        try {
                            listener.onState("remote-ended", "对方已断开连接");
                        } catch (RuntimeException ignored) { }
                    }
                }
            }, "scene-ctl");
            t.setDaemon(true);
            sceneCtlReader = t;
            t.start();
        }

        /** Waits (bounded) for the sender's parallel hash of one item. */
        private boolean waitSceneHash(Item it, long timeoutMs) {
            if (it.sha256 != null) return true;
            if (!peerScene) return false;
            long deadline = System.currentTimeMillis() + timeoutMs;
            synchronized (sceneHashLock) {
                while (it.sha256 == null && !cancelled.get()) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) break;
                    try { sceneHashLock.wait(left); }
                    catch (InterruptedException e) { break; }
                }
            }
            return it.sha256 != null;
        }

        /**
         * Verifying stage （正在校验文件差异…): same name + size + SHA-256
         * already in Downloads/ShareBridge is skipped without moving a
         * byte. Local hashes run in parallel; manifest hashes may still
         * be arriving via HASH lines, so candidates wait briefly for them.
         */
        private void sceneVerifyDiff(LineChannel ctl) {
            // Whole-app skips (same version, decided at confirm time):
            // no byte moves, sender is told via SKIP + DONE per item.
            if (!sceneSkipPrefixes.isEmpty()) {
                for (Item it : items) {
                    String rel = Fmt.unescape(it.rel);
                    boolean skip = false;
                    for (String prefix : sceneSkipPrefixes) {
                        if (rel.startsWith(prefix)) { skip = true; break; }
                    }
                    if (!skip) continue;
                    sceneSkip.add(it.index);
                    it.done.set(it.size);
                    it.verified = true;
                    stats.add(it.size);
                    sceneSkippedBytes.addAndGet(it.size);
                    listener.onItemDone(it);
                    try {
                        ctl.send("SKIP " + it.index + " " + it.size);
                        ctl.send("DONE " + it.index);
                    } catch (IOException ignored) { }
                }
                AppLog.i("scene", "整包跳过同版本应用文件 · 前缀 "
                        + sceneSkipPrefixes.size() + " 个");
            }
            final List<Item> candidates = new ArrayList<>();
            for (Item it : items) {
                if (it.size == 0 || sceneSkip.contains(it.index)) continue;
                try {
                    File dest = checkedDest(it.rel);
                    if (dest.isFile() && dest.length() == it.size) {
                        candidates.add(it);
                    }
                } catch (IOException ignored) { }
            }
            if (candidates.isEmpty()) return;
            final java.util.Map<Integer, String> localHash =
                    java.util.Collections.synchronizedMap(
                            new java.util.HashMap<Integer, String>());
            List<Thread> ts = new ArrayList<>();
            final java.util.concurrent.atomic.AtomicInteger next =
                    new java.util.concurrent.atomic.AtomicInteger();
            int n = Math.min(4, candidates.size());
            for (int i = 0; i < n; i++) {
                Thread t = new Thread(new Runnable() {
                    @Override public void run() {
                        int k;
                        while ((k = next.getAndIncrement()) < candidates.size()) {
                            Item it = candidates.get(k);
                            try {
                                File dest = checkedDest(it.rel);
                                localHash.put(it.index, Fmt.sha256(dest, null));
                            } catch (Exception ignored) { }
                        }
                    }
                }, "scene-diff-" + i);
                t.setDaemon(true);
                ts.add(t);
                t.start();
            }
            for (Thread t : ts) {
                try { t.join(); } catch (InterruptedException ignored) { }
            }
            for (Item it : candidates) {
                if (cancelled.get()) return;
                String local = localHash.get(it.index);
                if (local == null) continue;
                waitSceneHash(it, 20_000);
                SceneTest.Diff d = SceneTest.decide(it.size, it.sha256,
                        true, it.size, local, false, 0);
                if (d == SceneTest.Diff.SKIP_IDENTICAL) {
                    try {
                        File dest = checkedDest(it.rel);
                        if (it.mtime > 0) dest.setLastModified(it.mtime);
                    } catch (IOException ignored) { }
                    sceneSkip.add(it.index);
                    it.done.set(it.size);
                    it.verified = true;
                    stats.add(it.size);
                    sceneSkippedBytes.addAndGet(it.size);
                    listener.onItemDone(it);
                    try {
                        ctl.send("SKIP " + it.index + " " + it.size);
                        ctl.send("DONE " + it.index);
                    } catch (IOException ignored) { }
                    AppLog.i("scene", "差异校验跳过相同文件 " + it.name()
                            + " · " + Fmt.bytes(it.size));
                }
            }
        }

        private File sceneSidecar(File part) {
            return new File(part.getAbsolutePath() + ".bitmap");
        }

        private SceneTest.ResumeBitmap loadSceneBitmap(File part, Item it) {
            File side = sceneSidecar(part);
            if (!part.isFile() || !side.isFile()) return null;
            try {
                byte[] raw = new byte[(int) Math.min(1 << 20, side.length())];
                java.io.FileInputStream in = new java.io.FileInputStream(side);
                int got = 0;
                try {
                    int r;
                    while (got < raw.length
                            && (r = in.read(raw, got, raw.length - got)) > 0) {
                        got += r;
                    }
                } finally {
                    in.close();
                }
                SceneTest.ResumeBitmap bm = SceneTest.ResumeBitmap.decode(
                        new String(raw, 0, got, StandardCharsets.UTF_8));
                if (bm == null || !bm.matches(it.size, it.sha256)) return null;
                if (bm.chunkBytes != SceneTest.CHUNK_BYTES) return null;
                return bm;
            } catch (Exception e) {
                return null;
            }
        }

        private void saveSceneBitmap(File part, SceneTest.ResumeBitmap bm) {
            File side = sceneSidecar(part);
            try {
                java.io.FileOutputStream out = new java.io.FileOutputStream(side);
                try {
                    out.write(bm.encode().getBytes(StandardCharsets.UTF_8));
                } finally {
                    out.close();
                }
            } catch (Exception ignored) { }
        }

        /**
         * Streaming SHA-256 over the contiguous completed prefix of the
         * .part file, so verification overlaps the transfer and only the
         * final comparison remains when the last chunk lands.
         */
        private static final class SceneHasher implements Runnable {
            final File part;
            final SceneTest.ResumeBitmap bitmap;
            final AtomicBoolean stop = new AtomicBoolean();
            volatile String digest;
            volatile boolean failed;

            SceneHasher(File part, SceneTest.ResumeBitmap bitmap) {
                this.part = part;
                this.bitmap = bitmap;
            }

            @Override public void run() {
                RandomAccessFile raf = null;
                try {
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    raf = new RandomAccessFile(part, "r");
                    byte[] buf = new byte[256 * 1024];
                    long hashed = 0;
                    while (!stop.get()) {
                        long prefix = bitmap.contiguousPrefixBytes();
                        if (prefix > hashed) {
                            raf.seek(hashed);
                            long want = prefix - hashed;
                            while (want > 0 && !stop.get()) {
                                int r = raf.read(buf, 0,
                                        (int) Math.min(buf.length, want));
                                if (r < 0) { failed = true; return; }
                                md.update(buf, 0, r);
                                hashed += r;
                                want -= r;
                            }
                        }
                        if (bitmap.complete() && hashed >= bitmap.size) {
                            digest = Fmt.hex(md.digest());
                            return;
                        }
                        Thread.sleep(40);
                    }
                } catch (Exception e) {
                    failed = true;
                } finally {
                    closeQuietly(raf);
                }
            }
        }

        /**
         * One scene file: resume from the .part bitmap when usable, pull
         * missing chunks with 8 long-connection workers, digest while
         * receiving, compare size + SHA-256, rename. On cancel/failure
         * the .part + bitmap stay for the next attempt (normal mode
         * deletes .part up front; scene mode never does).
         */
        private void pullSceneFile(final Item it, File dest,
                                   LineChannel ctl, long total) {
            File part = new File(dest.getAbsolutePath() + ".part");
            try {
                File parent = dest.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()
                        && !parent.isDirectory()) {
                    throw new IOException("无法创建目录 " + parent);
                }
                SceneTest.ResumeBitmap bitmap = loadSceneBitmap(part, it);
                long resumed = 0;
                if (bitmap != null) {
                    resumed = bitmap.doneBytes();
                } else {
                    bitmap = new SceneTest.ResumeBitmap(
                            it.size, SceneTest.CHUNK_BYTES, it.sha256);
                    if (part.exists() && !part.delete()) {
                        throw new IOException("无法清理旧分片 " + part.getName());
                    }
                    File side = sceneSidecar(part);
                    if (side.exists()) side.delete();
                }
                if (resumed > 0) {
                    sceneResumedBytes.addAndGet(resumed);
                    stats.add(resumed);
                    it.done.set(resumed);
                    try { ctl.send("RESUMED " + it.index + " " + resumed); }
                    catch (IOException ignored) { }
                    AppLog.i("scene", "续传 " + it.name() + " · 已有 "
                            + Fmt.bytes(resumed) + " / " + Fmt.bytes(it.size));
                }
                stats.currentFile = it.name();
                stats.currentIndex = it.index + 1;
                stats.currentCount = items.size();
                stats.currentSize = it.size;
                stats.currentDone.set(resumed);
                if (shouldPreallocate(it.size) && part.length() < it.size) {
                    boolean alloc = preallocate(part, it.size);
                    AppLog.i("scene", "预分配 " + it.name() + " · "
                            + Fmt.bytes(it.size)
                            + (alloc ? " · fallocate" : " · 扩展长度"));
                } else if (!part.exists()) {
                    new FileOutputStream(part).close();
                }
                saveSceneBitmap(part, bitmap);

                final SceneTest.ResumeBitmap bm = bitmap;
                final SceneHasher hasher = new SceneHasher(part, bm);
                Thread hashThread = new Thread(hasher, "scene-hash-" + it.index);
                hashThread.setDaemon(true);
                hashThread.start();

                final List<Integer> missing = bm.missingChunks();
                final java.util.concurrent.atomic.AtomicInteger nextChunk =
                        new java.util.concurrent.atomic.AtomicInteger();
                final List<String> errs = new ArrayList<>();
                final long fileT0 = System.nanoTime();
                AppLog.i("scene", "开始接收 " + it.name() + " · "
                        + Fmt.bytes(it.size) + " · workers=" + SceneTest.WORKERS
                        + " · 缺失 chunk " + missing.size() + "/" + bm.chunkCount());
                List<Thread> ts = new ArrayList<>();
                for (int w = 0; w < SceneTest.WORKERS; w++) {
                    Thread t = new Thread(new Runnable() {
                        @Override public void run() {
                            SceneWorkerConn conn = new SceneWorkerConn();
                            ByteBuffer io = ByteBuffer.allocateDirect(ioBufferBytes());
                            try {
                                int k;
                                while (!cancelled.get()
                                        && (k = nextChunk.getAndIncrement())
                                                < missing.size()) {
                                    int chunkIdx = missing.get(k);
                                    long from = bm.chunkStart(chunkIdx);
                                    long len = bm.chunkLength(chunkIdx);
                                    try {
                                        conn.fetch(it, part, from, len, io);
                                    } catch (Exception e) {
                                        synchronized (errs) {
                                            errs.add(e.getMessage());
                                        }
                                        return;
                                    }
                                    bm.markDone(chunkIdx);
                                    saveSceneBitmap(part, bm);
                                }
                            } finally {
                                conn.close();
                            }
                        }
                    }, "scene-pull-" + it.index + "-" + w);
                    t.setDaemon(true);
                    t.setPriority(Thread.MAX_PRIORITY - 1);
                    ts.add(t);
                    t.start();
                }
                final Thread reporter = new Thread(new Runnable() {
                    @Override public void run() {
                        while (!Thread.currentThread().isInterrupted()) {
                            report(total, false);
                            sceneCurve.sample(System.nanoTime(),
                                    sceneMovedBytes());
                            try { Thread.sleep(250); }
                            catch (InterruptedException e) { return; }
                        }
                    }
                }, "scene-progress-" + it.index);
                reporter.setDaemon(true);
                reporter.start();
                for (Thread t : ts) {
                    try { t.join(); } catch (InterruptedException ignored) { }
                }
                reporter.interrupt();
                if (cancelled.get() || !errs.isEmpty()) {
                    hasher.stop.set(true);
                    saveSceneBitmap(part, bm);
                    if (!cancelled.get()) {
                        it.error = errs.get(0)
                                + "（.part 位图已保留，重连可续传）";
                        try {
                            ctl.send("FAIL " + it.index + " "
                                    + Fmt.escape(it.error));
                        } catch (IOException ignored) { }
                    }
                    return;
                }
                // One durability flush before the final comparison.
                forceOnce(part);
                listener.onState("verifying",
                        "校验 " + it.name() + "（边传边算，完成后只比对）");
                try { hashThread.join(120_000); }
                catch (InterruptedException ignored) { }
                String got = hasher.digest;
                if (got == null) {
                    hasher.stop.set(true);
                    got = Fmt.sha256(part, null);
                }
                waitSceneHash(it, 120_000);
                if (it.sha256 != null && !it.sha256.equalsIgnoreCase(got)) {
                    it.error = "SHA-256 不匹配";
                    try {
                        ctl.send("FAIL " + it.index + " "
                                + Fmt.escape(it.error));
                    } catch (IOException ignored) { }
                    return;
                }
                if (it.sha256 == null) {
                    sceneNote = "清单哈希未到达，仅按大小校验 " + it.name();
                    AppLog.w("scene", sceneNote);
                }
                if (dest.exists()) dest.delete();
                if (!part.renameTo(dest)) {
                    it.error = "重命名失败";
                    try {
                        ctl.send("FAIL " + it.index + " "
                                + Fmt.escape(it.error));
                    } catch (IOException ignored) { }
                    return;
                }
                File side = sceneSidecar(part);
                if (side.exists()) side.delete();
                if (it.mtime > 0) dest.setLastModified(it.mtime);
                it.verified = true;
                listener.onItemDone(it);
                ctl.send("DONE " + it.index);
                double secs = (System.nanoTime() - fileT0) / 1e9;
                AppLog.i("scene", "接收完成 " + it.name() + " · "
                        + Fmt.bytes(it.size) + " · 用时 "
                        + String.format("%.1f", secs) + "s");
                report(total, false);
            } catch (Exception e) {
                it.error = e.getMessage();
                try {
                    ctl.send("FAIL " + it.index + " " + Fmt.escape(it.error));
                } catch (IOException ignored) { }
            }
        }

        /**
         * One worker's reusable GET connection. Falls back to a fresh
         * connection per chunk when the sender does not honour keep-alive
         * (old peer: it shutdownOutput after the first chunk, so the
         * second GET on the same socket fails and we retry once fresh,
         * then stop asking for K).
         */
        private final class SceneWorkerConn {
            private LineChannel ch;
            private SocketChannel socket;
            private boolean usedOnce;

            void close() {
                if (socket != null) {
                    rangeSockets.remove(socket);
                    stats.conns--;
                }
                if (ch != null) ch.close();
                ch = null;
                socket = null;
                usedOnce = false;
            }

            void fetch(Item it, File part, long offset, long len, ByteBuffer bb)
                    throws IOException {
                try {
                    fetchOnce(it, part, offset, len, bb);
                } catch (IOException e) {
                    if (!usedOnce) throw e;
                    // Stale reused connection (peer closed after chunk 1):
                    // retry this chunk once on a fresh connection and stop
                    // requesting keep-alive for the rest of the session.
                    AppLog.w("scene", "长连接不可用，回退每 chunk 建连: "
                            + e.getMessage());
                    sceneKeepAlive = Boolean.FALSE;
                    if (sceneNote.isEmpty()) {
                        sceneNote = "对方不支持长连接，已回退每 chunk 建连";
                    }
                    close();
                    // Bytes may have partially landed; re-fetching the
                    // whole chunk overwrites them positionally, but the
                    // counters must not double-count. fetchOnce counts
                    // only on success paths below via local tally.
                    fetchOnce(it, part, offset, len, bb);
                }
            }

            private void fetchOnce(Item it, File part, long offset, long len,
                                   ByteBuffer bb) throws IOException {
                boolean reuse = ch != null;
                if (ch == null) {
                    socket = LineChannel.connectChannel(host, port, 8000);
                    rangeSockets.add(socket);
                    socket.socket().setSoTimeout(30000);
                    ch = new LineChannel(socket);
                    stats.conns++;
                }
                // A peer that never advertised SCENE cannot honour K, so
                // asking once per worker only buys a failed round-trip.
                boolean askKeepAlive = peerScene
                        && !Boolean.FALSE.equals(sceneKeepAlive);
                long counted = 0;
                RandomAccessFile raf = null;
                FileChannel fc = null;
                try {
                    ch.send("GET " + it.index + " " + offset + " " + len + " "
                            + (token == null ? "-" : token)
                            + (askKeepAlive ? " K" : ""));
                    String ok = ch.readRequired();
                    if (!ok.startsWith("OK ")) {
                        throw new IOException("服务端拒绝: " + ok);
                    }
                    long expect = Long.parseLong(ok.substring(3).trim());
                    if (expect != len) {
                        throw new IOException("服务端范围不符 " + expect + "/" + len);
                    }
                    raf = new RandomAccessFile(part, "rw");
                    fc = raf.getChannel();
                    long got = 0;
                    long written = 0;
                    while (got < expect && !cancelled.get()) {
                        bb.clear();
                        bb.limit((int) Math.min(bb.capacity(), expect - got));
                        int r = ch.readRaw(bb);
                        if (r < 0) break;
                        if (r == 0) continue;
                        bb.flip();
                        while (bb.hasRemaining()) {
                            written += fc.write(bb, offset + written);
                        }
                        got += r;
                    }
                    if (got != expect) {
                        throw new IOException("字节数不足 " + got + "/" + expect);
                    }
                    counted = got;
                    it.done.addAndGet(counted);
                    stats.add(counted);
                    stats.currentDone.addAndGet(counted);
                    if (reuse) sceneKeepAlive = Boolean.TRUE;
                    usedOnce = true;
                    if (!askKeepAlive) close();
                } catch (IOException e) {
                    boolean wasReuse = reuse;
                    close();
                    if (wasReuse) usedOnce = true; // signal fetch() to retry
                    throw e;
                } finally {
                    closeQuietly(fc);
                    closeQuietly(raf);
                }
            }
        }

        private void pullAll(LineChannel ctl) throws IOException {
            long total = total();
            for (Item it : items) {
                if (cancelled.get()) return;
                if (sceneSkip.contains(it.index)) continue;
                File dest = verifier == null ? checkedDest(it.rel)
                        : new File(saveDir, safeRel(it.rel));
                if (it.size == 0) {
                    if (verifier == null) {
                        new FileOutputStream(dest).close();
                        if (it.mtime > 0) dest.setLastModified(it.mtime);
                    }
                    it.verified = true;
                    listener.onItemDone(it);
                    ctl.send("DONE " + it.index);
                    continue;
                }
                // Only a matching manifest hash may skip an existing file.
                // Same size alone proves nothing (large files skip pre-hash).
                if (verifier == null && it.sha256 != null
                        && dest.isFile() && dest.length() == it.size) {
                    String h = Fmt.sha256(dest, null);
                    if (it.sha256.equalsIgnoreCase(h)) {
                        if (it.mtime > 0) dest.setLastModified(it.mtime);
                        it.done.set(it.size);
                        it.verified = true;
                        stats.add(it.size);
                        listener.onItemDone(it);
                        ctl.send("DONE " + it.index);
                        report(total, true);
                        continue;
                    }
                }
                if (sceneMode && verifier == null) {
                    pullSceneFile(it, dest, ctl, total);
                    continue;
                }
                File part = new File(dest.getAbsolutePath() + ".part");
                File parent = dest.getParentFile();
                if (verifier == null) {
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs())
                        throw new IOException("无法创建目录 " + parent);
                    if (part.exists() && !part.delete()) throw new IOException("无法清理旧分片 " + part.getName());
                    File staleSidecar = new File(part.getAbsolutePath() + ".bitmap");
                    if (staleSidecar.exists()) staleSidecar.delete();
                }

                stats.currentFile = it.name();
                stats.currentIndex = it.index + 1;
                stats.currentCount = items.size();
                stats.currentSize = it.size;
                stats.currentDone.set(0);

                if (verifier == null && shouldPreallocate(it.size)) {
                    boolean alloc = preallocate(part, it.size);
                    AppLog.i("pull", "预分配 " + it.name() + " · " + Fmt.bytes(it.size)
                            + (alloc ? " · fallocate" : " · 扩展长度"));
                }
                final long fileT0 = System.nanoTime();
                final long fileBytes0 = stats.bytes.get();
                AppLog.i("pull", "开始接收 " + it.name() + " · " + Fmt.bytes(it.size)
                        + " · workers=" + effectiveWorkers());
                int nWorkers = effectiveWorkers();
                final long chunk = chunkBytes(it.size, nWorkers);
                final AtomicLong nextOff = new AtomicLong(0);
                final List<Thread> ts = new ArrayList<>();
                final List<String> errs = new ArrayList<>();
                for (int w = 0; w < nWorkers; w++) {
                    final int wi = w;
                    Thread t = new Thread(new Runnable() {
                        @Override public void run() {
                            // One direct buffer per worker, reused by every
                            // chunk. Dynamic scheduling opens a connection per
                            // chunk, so allocating inside fetchRange() would
                            // churn 2 MB per range on a large file.
                            ByteBuffer io = ByteBuffer.allocateDirect(ioBufferBytes());
                            while (!cancelled.get()) {
                                long from = nextOff.getAndAdd(chunk);
                                if (from >= it.size) return;
                                long len = Math.min(chunk, it.size - from);
                                try {
                                    fetchRange(it, part, from, len, io);
                                } catch (Exception e) {
                                    synchronized (errs) { errs.add("连接" + (wi + 1) + ": " + e.getMessage()); }
                                    return;
                                }
                            }
                        }
                    }, "pull-" + it.index + "-" + w);
                    t.setDaemon(true);
                    ts.add(t);
                    t.start();
                }
                // Live progress: without this a multi-GB file shows nothing
                // until it finishes, which looks exactly like a hang. Also
                // log a mid-transfer speed point so a slowdown curve is
                // visible in exported logs.
                final Thread reporter = new Thread(new Runnable() {
                    private boolean midLogged;
                    @Override public void run() {
                        while (!Thread.currentThread().isInterrupted()) {
                            report(total, false);
                            if (!midLogged && it.size >= (64L << 20)
                                    && stats.currentDone.get() >= it.size / 2) {
                                midLogged = true;
                                double secs = (System.nanoTime() - fileT0) / 1e9;
                                if (secs > 0) AppLog.i("pull", "接收中段 " + it.name()
                                        + " · 50% · 平均 " + Fmt.speed(it.size / 2 / secs));
                            }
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
                // Preallocation sized the .part up front, so its length says
                // nothing about completeness; the byte counters do.
                if (it.done.get() != it.size) {
                    it.error = "字节数不足 " + it.done.get() + "/" + it.size;
                    try { ctl.send("FAIL " + it.index + " " + Fmt.escape(it.error)); } catch (IOException ignored) { }
                    continue;
                }
                // Single durability flush now that every range landed;
                // per-range force() caused writeback storms (see tuning note).
                forceOnce(part);
                double fileSecs = (System.nanoTime() - fileT0) / 1e9;
                if (fileSecs > 0 && it.size >= (4L << 20)) {
                    AppLog.i("pull", "接收完成 " + it.name() + " · " + Fmt.bytes(it.size)
                            + " · 平均 " + Fmt.speed(it.size / fileSecs)
                            + " · 用时 " + String.format("%.1f", fileSecs) + "s");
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
                if (it.mtime > 0) dest.setLastModified(it.mtime);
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

        private void fetchRange(Item it, File part, long offset, long len, ByteBuffer bb)
                throws IOException {
            SocketChannel s = LineChannel.connectChannel(host, port, 8000);
            rangeSockets.add(s);
            s.socket().setSoTimeout(30000);
            LineChannel ch = new LineChannel(s);
            RandomAccessFile raf = null;
            FileChannel fc = null;
            stats.conns++;
            try {
                ch.send("GET " + it.index + " " + offset + " " + len + " " + (token == null ? "-" : token));
                String ok = ch.readRequired();
                if (!ok.startsWith("OK ")) throw new IOException("服务端拒绝: " + ok);
                long expect = Long.parseLong(ok.substring(3).trim());
                if (verifier == null) {
                    raf = new RandomAccessFile(part, "rw");
                    fc = raf.getChannel();
                }
                if (bb == null) bb = ByteBuffer.allocateDirect(ioBufferBytes());
                long got = 0;
                long written = 0;
                while (got < expect && !cancelled.get()) {
                    bb.clear();
                    bb.limit((int) Math.min(bb.capacity(), expect - got));
                    int r = ch.readRaw(bb);
                    if (r < 0) break;
                    if (r == 0) continue;
                    bb.flip();
                    if (verifier != null) {
                        // No disk: check the bytes against the generator in place.
                        byte[] copy = new byte[r];
                        bb.duplicate().get(copy);
                        if (!verifier.check(offset + got, copy, 0, r)) {
                            verifyFailed = true;
                            throw new IOException("字节校验失败 @" + (offset + got));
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
                // No per-range force(): one flush after all ranges land
                // (pullAll), otherwise workers trigger writeback storms.
                if (got != expect) throw new IOException("字节数不足 " + got + "/" + expect);
            } finally {
                rangeSockets.remove(s);
                stats.conns--;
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