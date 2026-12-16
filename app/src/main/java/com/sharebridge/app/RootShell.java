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
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * Minimal {@code su} wrapper for the opt-in Root mode.
 *
 * Security model: Root is only ever used for paths the local user typed or
 * picked on this device. Nothing a LAN peer sends (manifest, relative paths,
 * device name) is ever interpolated into a shell command here; callers pass
 * only local paths, and every path must go through {@link #quote(String)}.
 */
public final class RootShell {

    public enum State { UNKNOWN, NO_SU, DENIED, GRANTED }

    public static final class Result {
        public final int exit;
        public final String stdout;
        public final String stderr;
        public final boolean timedOut;
        /** True when captured stdout hit the output cap and was cut. */
        public final boolean outputTruncated;

        Result(int exit, String stdout, String stderr, boolean timedOut) {
            this(exit, stdout, stderr, timedOut, false);
        }

        Result(int exit, String stdout, String stderr, boolean timedOut,
               boolean outputTruncated) {
            this.exit = exit;
            this.stdout = stdout;
            this.stderr = stderr;
            this.timedOut = timedOut;
            this.outputTruncated = outputTruncated;
        }

        public boolean ok() { return !timedOut && exit == 0; }

        /** Short human-readable failure detail. */
        public String describe() {
            if (timedOut) return "Root 命令超时";
            String e = stderr == null ? "" : stderr.trim();
            if (e.length() > 200) e = e.substring(0, 200);
            return "exit=" + exit + (e.isEmpty() ? "" : " · " + e);
        }
    }

    private static volatile State cached = State.UNKNOWN;

    private RootShell() {}

    public static State cachedState() { return cached; }

    public static boolean isGranted() { return cached == State.GRANTED; }

    /** Forgets the cached probe result (e.g. after the user changes su policy). */
    public static void clearCache() { cached = State.UNKNOWN; }

    /**
     * Probes {@code su -c id}. This may pop the su manager's authorization
     * dialog, so call it from a background thread, only on explicit user
     * action. Result is cached; pass {@code force} to re-probe.
     */
    public static synchronized State probe(boolean force) {
        if (!force && cached != State.UNKNOWN) return cached;
        Result r;
        try {
            r = execRaw("id", 30, DEFAULT_CAP);
        } catch (NoSuException e) {
            cached = State.NO_SU;
            AppLog.w("root", "Root 探测：未检测到 su");
            return cached;
        }
        if (r.ok() && r.stdout != null && r.stdout.contains("uid=0")) {
            cached = State.GRANTED;
        } else {
            cached = State.DENIED;
        }
        AppLog.i("root", "Root 授权探测：" + cached);
        return cached;
    }

    public static State probe() { return probe(false); }

    /** Runs {@code su -c <cmd>} with a generous default timeout (file copies). */
    public static Result exec(String cmd) {
        return exec(cmd, 600);
    }

    public static Result exec(String cmd, int timeoutSec) {
        return exec(cmd, timeoutSec, DEFAULT_CAP);
    }

    /** Like {@link #exec(String, int)} with a larger stdout capture cap. */
    public static Result exec(String cmd, int timeoutSec, int maxOutputBytes) {
        try {
            return execRaw(cmd, timeoutSec, Math.max(1024, maxOutputBytes));
        } catch (NoSuException e) {
            cached = State.NO_SU;
            return new Result(-1, "", "未找到 su", false);
        }
    }

    private static final int DEFAULT_CAP = 256 * 1024;

    private static final class NoSuException extends Exception {}

    private static Result execRaw(String cmd, int timeoutSec, int cap) throws NoSuException {
        Process p;
        try {
            p = new ProcessBuilder("su", "-c", cmd).start();
        } catch (Exception e) {
            throw new NoSuException();
        }
        final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread tOut = drain(p.getInputStream(), outBuf, cap);
        Thread tErr = drain(p.getErrorStream(), errBuf, DEFAULT_CAP);
        boolean timedOut = false;
        int exit = -1;
        try {
            if (p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                exit = p.exitValue();
            } else {
                timedOut = true;
                p.destroy();
                if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroy();
            timedOut = true;
        }
        try { tOut.join(2000); } catch (InterruptedException ignored) { }
        try { tErr.join(2000); } catch (InterruptedException ignored) { }
        boolean truncated;
        synchronized (outBuf) { truncated = outBuf.size() >= cap; }
        return new Result(exit, decode(outBuf), decode(errBuf), timedOut, truncated);
    }

    private static String decode(ByteArrayOutputStream buf) {
        try {
            return buf.toString("UTF-8");
        } catch (Exception e) {
            return buf.toString();
        }
    }

    private static Thread drain(final InputStream in, final ByteArrayOutputStream buf,
                                final int cap) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        synchronized (buf) {
                            // Cap captured output: a runaway command must not OOM us.
                            if (buf.size() < cap) {
                                buf.write(b, 0, Math.min(n, cap - buf.size()));
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }, "su-drain");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Single-quote shell escaping: {@code a'b} becomes {@code 'a'\''b'}. */
    public static String quote(String s) {
        if (s == null) return "''";
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
