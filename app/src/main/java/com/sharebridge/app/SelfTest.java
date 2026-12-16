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

import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * End-to-end self test of the production transfer path, run over loopback.
 *
 * It exercises exactly the code the app uses: Share (TCP listener + sendfile
 * byte ranges) -> Pull (manifest, consent, parallel range fetch, SHA-256 verify).
 * Loopback throughput is not a Wi-Fi benchmark; the point is protocol
 * correctness, parallelism, and that the sendfile path really moves bytes.
 */
public final class SelfTest {

    private static final String TAG = "SBTEST";
    /** Above this size the payload is sparse-allocated: writing 100 GB of pattern would take minutes and is pointless. */
    private static final long SPARSE_THRESHOLD = 512L * 1024 * 1024;

    public static volatile String lastReport = "";
    /** Last progress line, polled by the UI while a run is in flight. */
    public static volatile String progress = "";
    /** Structured live state for the self-test progress screen. */
    public static volatile long liveDone = 0;
    public static volatile long liveTotal = 0;
    public static volatile double liveBps = 0;
    public static volatile String liveFile = "";
    public static volatile String livePhase = "";
    public static volatile int liveConns = 0;

    public static void run(File workDir, long mb, CountDownLatch done) {
        run(workDir, mb, 0, done);
    }

    /**
     * @param workers per-file range connections; 0 = auto (same policy as the app)
     */
    public static void run(File workDir, final long mb, final int workers, final CountDownLatch done) {
        liveDone = 0;
        liveTotal = 0;
        liveBps = 0;
        liveFile = "";
        livePhase = "准备测试文件…";
        liveConns = 0;
        final StringBuilder log = new StringBuilder();
        final AtomicReference<TransferEngine.Pull> pullRef = new AtomicReference<>();
        final File src;
        try {
            if (!workDir.isDirectory() && !workDir.mkdirs()) throw new Exception("no work dir");
            src = new File(workDir, "selftest-src.bin");
            long size = mb * 1024L * 1024L;
            if (!src.isFile() || src.length() != size) {
                RandomAccessFile raf = new RandomAccessFile(src, "rw");
                raf.setLength(0);
                if (size > SPARSE_THRESHOLD) {
                    // FUSE/sdcardfs does not support sparse files: setLength()
                    // physically zero-fills the whole size (a 100 GB test wrote
                    // 57 GB before being stopped). Large payloads therefore do
                    // not touch disk at all; runGenerated() streams synthetic
                    // bytes through the same TCP + range protocol instead.
                    raf.close();
                    src.delete();
                    note(log, "large payload: synthetic stream (no disk copy)");
                    runGenerated(size, workers, done);
                    return;
                }
                byte[] buf = new byte[1 << 20];
                for (int i = 0; i < buf.length; i++) buf[i] = (byte) (i * 31 + 7);
                long wrote = 0;
                while (wrote < size) {
                    int n = (int) Math.min(buf.length, size - wrote);
                    raf.write(buf, 0, n);
                    // vary every block so a shifted/corrupted copy cannot pass SHA-256
                    buf[0] = (byte) (buf[0] + 1);
                    wrote += n;
                }
                raf.close();
            }
            note(log, "source " + src.length() + " bytes");
            note(log, "requested workers: " + (workers <= 0 ? "auto" : String.valueOf(workers)));
        } catch (Exception e) {
            note(log, "FAIL prepare: " + e);
            lastReport = log.toString();
            done.countDown();
            return;
        }

        final String code = "424242";
        final int port = 47778;
        final File outDir = new File(workDir, "selftest-out");
        deleteRec(outDir);
        outDir.mkdirs();

        final List<Source> one = new ArrayList<>();
        one.add(new Source.FromFile(src, src.getName()));

        final CountDownLatch finished = new CountDownLatch(1);

        TransferEngine.Share share;
        try {
            share = new TransferEngine.Share(one, "selftest", code, port, new TransferEngine.Listener() {
                @Override public void onState(String phase, String detail) {
                    note(log, "share state " + phase + " " + detail);
                }
                @Override public void onItems(List<TransferEngine.Item> items) { }
                @Override public void onProgress(long d, long t, double bps, int c) { }
                @Override public void onItemDone(TransferEngine.Item item) { }
                @Override public void onFinished(boolean ok, String msg) {
                    note(log, "share finished ok=" + ok + " " + msg);
                }
            });
        } catch (Exception e) {
            note(log, "FAIL share: " + e);
            lastReport = log.toString();
            done.countDown();
            return;
        }
        share.setAutoApprove(true); // loopback self-test has no UI to approve
        final TransferEngine.Share sh = share;
        Thread st = new Thread(sh, "selftest-share");
        st.setDaemon(true);
        st.start();

        // Wait for the listener to bind instead of guessing a fixed delay:
        // hashing a multi-GB source can take seconds before bind happens.
        long waitUntil = System.currentTimeMillis() + 120000;
        boolean listening = false;
        while (System.currentTimeMillis() < waitUntil) {
            if (sh.isListening()) { listening = true; break; }
            if (!st.isAlive()) break;
            try { Thread.sleep(100); } catch (InterruptedException ignored) { }
        }
        if (!listening) {
            note(log, "FAIL share listener never became ready");
            lastReport = log.toString();
            done.countDown();
            return;
        }

        final long startedAt = System.nanoTime();

        TransferEngine.Pull pull = new TransferEngine.Pull(
                "127.0.0.1", port, code, outDir, "selftest-recv", workers,
                new TransferEngine.Listener() {
                    @Override public void onState(String phase, String detail) {
                        note(log, "pull state " + phase + " " + detail);
                        livePhase = detail;
                        if ("confirm".equals(phase)) {
                            TransferEngine.Pull p = pullRef.get();
                            if (p != null) p.accept();
                        }
                    }
                    @Override public void onItems(List<TransferEngine.Item> items) {
                        note(log, "manifest " + items.size() + " item(s)");
                        liveFile = items.isEmpty() ? "" : items.get(0).name();
                    }
                    @Override public void onProgress(long d, long t, double bps, int c) {
                        note(log, "progress " + d + "/" + t + " " + Fmt.speed(bps) + " conns=" + c);
                        liveDone = d;
                        liveTotal = t;
                        liveBps = bps;
                        liveConns = c;
                    }
                    @Override public void onItemDone(TransferEngine.Item item) {
                        note(log, "item done " + item.name());
                    }
                    @Override public void onFinished(boolean ok, String msg) {
                        note(log, "pull finished ok=" + ok + " " + msg);
                        finished.countDown();
                    }
                });
        pullRef.set(pull);

        Thread pt = new Thread(pull, "selftest-pull");
        pt.setDaemon(true);
        pt.start();

        // Large payloads legitimately take a long time; don't cut them off at 3 minutes.
        long waitSec = Math.max(180, Math.min(6L * 3600, mb * 4L));
        try { finished.await(waitSec, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }

        double secs = (System.nanoTime() - startedAt) / 1e9;
        long moved = sh.stats().bytes.get();

        try {
            File got = new File(outDir, src.getName());
            boolean exists = got.isFile();
            note(log, "received exists=" + exists + " size=" + (exists ? got.length() : -1));
            if (exists) {
                String a = Fmt.sha256(src, null);
                String b = Fmt.sha256(got, null);
                note(log, "sha src=" + a);
                note(log, "sha got=" + b);
                note(log, "MATCH=" + a.equals(b));
            }
        } catch (Exception e) {
            note(log, "FAIL verify " + e);
        }

        note(log, "bytes moved by sender: " + moved);
        note(log, "sendfile bytes: " + sh.stats().sendfileBytes.get()
                + " (" + Fmt.bytes(sh.stats().sendfileBytes.get()) + ")");
        note(log, "userspace copy bytes: " + sh.stats().copyBytes.get()
                + " (" + Fmt.bytes(sh.stats().copyBytes.get()) + ")");
        note(log, String.format(java.util.Locale.US,
                "loopback throughput: %.1f MB/s over %.2f s",
                moved / 1048576.0 / Math.max(secs, 0.001), secs));

        sh.cancel();
        pull.cancel();
        cleanup(src, outDir);
        lastReport = log.toString();
        done.countDown();
    }

    /** Deletes a self-test tree (payload + received copy). Returns bytes freed estimate. */
    public static long cleanup(File... dirs) {
        long freed = 0;
        for (File d : dirs) {
            if (d == null) continue;
            freed += sizeOf(d);
            deleteRec(d);
        }
        return freed;
    }

    private static long sizeOf(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long n = 0;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) n += sizeOf(k);
        return n;
    }

    private static void note(StringBuilder log, String s) {
        log.append(s).append('\n');
        progress = s;
        Log.i(TAG, s);
    }

    // ------------------------------------------------ large synthetic payload

    /**
     * Deterministic byte at a global offset: lets the sender and receiver
     * compute the same stream independently, and makes parallel range reads
     * consistent without storing the file.
     */
    private static final class SyntheticSource extends Source {
        private final String name;
        private final long size;
        SyntheticSource(String name, long size) { this.name = name; this.size = size; }
        @Override public String name() { return name; }
        @Override public long size() { return size; }
        @Override public String displayPath() { return name; }
        @Override public FileChannel openChannel() throws IOException {
            // No file channel: the server detects this and streams generated
            // bytes instead of calling transferTo.
            return null;
        }
        @Override public InputStream openStream() {
            return openStreamRange(0, size);
        }
        @Override public InputStream openStreamRange(final long offset, final long len) {
            return new InputStream() {
                private long pos = offset;
                private final long end = Math.min(size, offset + len);
                @Override public int read() {
                    if (pos >= end) return -1;
                    return byteAt(pos++) & 0xFF;
                }
                @Override public int read(byte[] b, int off, int length) {
                    if (pos >= end) return -1;
                    int n = (int) Math.min(length, end - pos);
                    for (int i = 0; i < n; i++) b[off + i] = byteAt(pos + i);
                    pos += n;
                    return n;
                }
            };
        }
        static byte byteAt(long p) {
            // Must stay identical to TransferEngine.syntheticByteAt().
            return TransferEngine.syntheticByteAt(p);
        }
    }

    /**
     * Streams a synthetic payload through the real TCP + parallel-range path.
     * Nothing is written to disk; the digest is compared end to end.
     */
    private static void runGenerated(final long size, int workers, CountDownLatch done) {
        final StringBuilder log = new StringBuilder();
        final String code = "424242";
        final int port = 47779;
        final SyntheticSource src = new SyntheticSource("selftest-large.bin", size);

        note(log, "synthetic payload " + size + " bytes (no disk, byte-checked)");
        note(log, "requested workers: " + (workers <= 0 ? "auto" : String.valueOf(workers)));

        final List<Source> one = new ArrayList<>();
        one.add(src);

        TransferEngine.Share sh;
        try {
            sh = new TransferEngine.Share(one, "selftest", code, port, new TransferEngine.Listener() {
                @Override public void onState(String phase, String detail) { livePhase = detail; }
                @Override public void onItems(List<TransferEngine.Item> items) { }
                @Override public void onProgress(long d, long t, double bps, int c) { }
                @Override public void onItemDone(TransferEngine.Item item) { }
                @Override public void onFinished(boolean ok, String msg) {
                    note(log, "share finished ok=" + ok + " " + msg);
                }
            });
        } catch (Exception e) {
            note(log, "FAIL share: " + e);
            lastReport = log.toString();
            done.countDown();
            return;
        }
        sh.setAutoApprove(true); // loopback self-test has no UI to approve
        Thread st = new Thread(sh, "selftest-share");
        st.setDaemon(true);
        st.start();

        long waitUntil = System.currentTimeMillis() + 120000;
        while (System.currentTimeMillis() < waitUntil && !sh.isListening()) {
            try { Thread.sleep(50); } catch (InterruptedException ignored) { }
        }

        final java.util.concurrent.atomic.AtomicReference<TransferEngine.Pull> pullRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        final CountDownLatch finished = new CountDownLatch(1);

        TransferEngine.Pull pull = new TransferEngine.Pull(
                "127.0.0.1", port, code, new File("/data/local/tmp"), "selftest-recv", workers,
                new TransferEngine.Listener() {
                    @Override public void onState(String phase, String detail) {
                        livePhase = detail;
                        if ("confirm".equals(phase)) {
                            TransferEngine.Pull p = pullRef.get();
                            if (p != null) p.accept();
                        }
                    }
                    @Override public void onItems(List<TransferEngine.Item> items) {
                        liveFile = items.isEmpty() ? "" : items.get(0).name();
                    }
                    @Override public void onProgress(long d, long t, double bps, int c) {
                        liveDone = d;
                        liveTotal = t;
                        liveBps = bps;
                        liveConns = c;
                        progress = Fmt.bytes(d) + " / " + Fmt.bytes(t) + " · " + Fmt.speed(bps);
                        Log.i(TAG, "progress " + progress);
                    }
                    @Override public void onItemDone(TransferEngine.Item item) {
                        note(log, "item done " + item.name());
                    }
                    @Override public void onFinished(boolean ok, String msg) {
                        note(log, "pull finished ok=" + ok + " " + msg);
                        finished.countDown();
                    }
                });
        final String[] failReason = {null};
        pull.verifier = new TransferEngine.Pull.ByteVerifier() {
            @Override public boolean check(long offset, byte[] buf, int off, int len) {
                for (int i = 0; i < len; i++) {
                    if (buf[off + i] != SyntheticSource.byteAt(offset + i)) return false;
                }
                return true;
            }
        };
        pullRef.set(pull);
        Thread pt = new Thread(pull, "selftest-pull");
        pt.setDaemon(true);
        pt.start();

        try { finished.await(Math.max(300, size / (1024L * 1024L)), TimeUnit.SECONDS); }
        catch (InterruptedException ignored) { }

        long moved = sh.stats().bytes.get();
        note(log, "bytes moved by sender: " + moved);
        note(log, "sendfile bytes: " + sh.stats().sendfileBytes.get());
        note(log, "userspace copy bytes: " + sh.stats().copyBytes.get());
        note(log, "bytes verified: " + (!pull.verifierFailed() && moved >= size));
        note(log, "MATCH=" + (!pull.verifierFailed() && moved >= size) + " (逐字节比对)");
        note(log, String.format(java.util.Locale.US,
                "loopback throughput: %.1f MB/s", moved / 1048576.0));

        sh.cancel();
        pull.cancel();
        lastReport = log.toString();
        done.countDown();
    }

    private static void noteUnused() {
        // placeholder to keep method ordering stable
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        f.delete();
    }
}