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

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Rolling file log in the app-private directory, for diagnosing transfer,
 * pairing, privilege and Direct-hotspot problems after the fact.
 *
 * <p>One current file capped at {@link #MAX_BYTES} plus one rotated backup
 * ({@code sharebridge.log.1}); appends are thread-safe and flushed per line
 * so a crash does not lose the tail. Every line is
 * {@code yyyy-MM-dd HH:mm:ss.SSS LEVEL tag message} and is mirrored to
 * logcat. Messages pass through {@link #redact(String)} first: pairing
 * codes, session tokens and hotspot passwords must never reach the log,
 * even if a future call site formats one in by mistake.
 */
public final class AppLog {
    private AppLog() {}

    public static final int DEBUG = 0;
    public static final int INFO = 1;
    public static final int WARN = 2;
    public static final int ERROR = 3;

    static final String FILE_NAME = "sharebridge.log";
    static final String BACKUP_NAME = "sharebridge.log.1";
    static final long MAX_BYTES = 512L * 1024L;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static final Object LOCK = new Object();
    private static File dir;
    private static long maxBytes = MAX_BYTES;
    private static boolean crashHandlerInstalled;

    // ------------------------------------------------------------ lifecycle

    /** Initializes the log directory and records the startup banner. */
    public static void init(Context ctx) {
        File d = new File(ctx.getFilesDir(), "logs");
        init(d);
        String version = "?";
        try {
            PackageInfo pi = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0);
            version = pi.versionName + " (" + pi.versionCode + ")";
        } catch (Exception ignored) { }
        i("app", "ShareBridge " + version + " 启动 · Android "
                + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT
                + ") · " + Build.MANUFACTURER + " " + Build.MODEL);
        installCrashHandler();
    }

    /** Directory-based init (host tests use a temp dir). */
    static void init(File logDir) {
        synchronized (LOCK) {
            dir = logDir;
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
    }

    /** Test hook: shrink the rotation cap. */
    static void setMaxBytesForTest(long bytes) {
        synchronized (LOCK) { maxBytes = bytes; }
    }

    static void resetForTest() {
        synchronized (LOCK) {
            dir = null;
            maxBytes = MAX_BYTES;
        }
    }

    private static void installCrashHandler() {
        synchronized (LOCK) {
            if (crashHandlerInstalled) return;
            crashHandlerInstalled = true;
        }
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(
                new Thread.UncaughtExceptionHandler() {
                    @Override public void uncaughtException(Thread t, Throwable e) {
                        try {
                            e("crash", "未捕获异常（线程 " + t.getName() + "）\n"
                                    + stackTrace(e));
                        } catch (Throwable ignored) { }
                        if (previous != null) previous.uncaughtException(t, e);
                    }
                });
    }

    // -------------------------------------------------------------- logging

    public static void d(String tag, String msg) { log(DEBUG, tag, msg); }
    public static void i(String tag, String msg) { log(INFO, tag, msg); }
    public static void w(String tag, String msg) { log(WARN, tag, msg); }
    public static void e(String tag, String msg) { log(ERROR, tag, msg); }

    public static void log(int level, String tag, String msg) {
        String safe = redact(msg == null ? "" : msg);
        String line = format(level, tag, safe, System.currentTimeMillis());
        toLogcat(level, tag, safe);
        synchronized (LOCK) {
            if (dir == null) return;
            try {
                appendLocked(line);
            } catch (Throwable ignored) {
                // Logging must never break the feature being logged.
            }
        }
    }

    private static void appendLocked(String line) throws IOException {
        File cur = new File(dir, FILE_NAME);
        byte[] bytes = (line + "\n").getBytes(UTF8);
        if (cur.isFile() && cur.length() > 0
                && cur.length() + bytes.length > maxBytes) {
            rotateLocked(cur);
        }
        FileOutputStream out = new FileOutputStream(cur, true);
        try {
            out.write(bytes);
            out.flush();
        } finally {
            out.close();
        }
    }

    private static void rotateLocked(File cur) {
        File backup = new File(dir, BACKUP_NAME);
        //noinspection ResultOfMethodCallIgnored
        backup.delete();
        if (!cur.renameTo(backup)) {
            // Rename failed (odd filesystem): truncate instead of growing
            // without bound.
            try {
                FileOutputStream out = new FileOutputStream(cur, false);
                out.close();
            } catch (IOException ignored) { }
        }
    }

    // ------------------------------------------------------------ read/export

    /** Current + backup log size in bytes (0 before init). */
    public static long totalBytes() {
        synchronized (LOCK) {
            if (dir == null) return 0;
            return lengthOf(new File(dir, FILE_NAME))
                    + lengthOf(new File(dir, BACKUP_NAME));
        }
    }

    private static long lengthOf(File f) {
        return f.isFile() ? f.length() : 0;
    }

    /**
     * Merged log text, oldest first (rotated backup, then current),
     * trimmed to the last {@code maxChars} characters on a line boundary.
     */
    public static String readRecent(int maxChars) {
        synchronized (LOCK) {
            if (dir == null) return "";
            StringBuilder sb = new StringBuilder();
            appendFile(sb, new File(dir, BACKUP_NAME));
            appendFile(sb, new File(dir, FILE_NAME));
            String text = sb.toString();
            if (text.length() > maxChars) {
                int cut = text.length() - maxChars;
                int nl = text.indexOf('\n', cut);
                text = nl >= 0 ? text.substring(nl + 1) : text.substring(cut);
            }
            return text;
        }
    }

    private static void appendFile(StringBuilder sb, File f) {
        if (!f.isFile()) return;
        try {
            FileInputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[8192];
                java.io.ByteArrayOutputStream all =
                        new java.io.ByteArrayOutputStream();
                int n;
                while ((n = in.read(buf)) > 0) all.write(buf, 0, n);
                sb.append(new String(all.toByteArray(), UTF8));
            } finally {
                in.close();
            }
        } catch (IOException ignored) { }
    }

    /** Header block prepended to exported/shared logs. */
    public static String exportHeader(Context ctx) {
        String version = "?";
        try {
            PackageInfo pi = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0);
            version = pi.versionName + " (" + pi.versionCode + ")";
        } catch (Exception ignored) { }
        return "ShareBridge 日志导出\n"
                + "导出时间: " + timestamp(System.currentTimeMillis()) + "\n"
                + "App 版本: " + version + "\n"
                + "Android: " + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + ")\n"
                + "设备: " + Build.MANUFACTURER + " " + Build.MODEL + "\n"
                + "日志大小: " + totalBytes() + " 字节\n"
                + "----------------------------------------\n";
    }

    /** Suggested export file name, e.g. sharebridge-log-20261216-183000.txt. */
    public static String exportFileName(long nowMs) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        return "sharebridge-log-" + f.format(new Date(nowMs)) + ".txt";
    }

    /** Deletes current and rotated logs, then records the clear. */
    public static void clear() {
        synchronized (LOCK) {
            if (dir == null) return;
            //noinspection ResultOfMethodCallIgnored
            new File(dir, FILE_NAME).delete();
            //noinspection ResultOfMethodCallIgnored
            new File(dir, BACKUP_NAME).delete();
        }
        i("app", "日志已清空");
    }

    // ---------------------------------------------------------- pure helpers

    static String levelName(int level) {
        switch (level) {
            case DEBUG: return "DEBUG";
            case WARN: return "WARN";
            case ERROR: return "ERROR";
            default: return "INFO";
        }
    }

    static String timestamp(long ms) {
        SimpleDateFormat f =
                new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
        return f.format(new Date(ms));
    }

    /** One log line; embedded newlines are kept (stack traces). */
    static String format(int level, String tag, String msg, long ms) {
        return timestamp(ms) + " " + levelName(level) + " "
                + (tag == null || tag.isEmpty() ? "app" : tag) + " " + msg;
    }

    // Label + separator + an ASCII secret value. Requiring the separator
    // and an ASCII value keeps prose like 「配对码错误次数过多」 intact.
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)(token|passphrase|password|pairing[- ]?code|manual[- ]?code"
                    + "|配对码|热点密码|密码)(\\s*[:=：]\\s*|\\s+)"
                    + "[A-Za-z0-9._\\-+/=]{4,}");
    private static final Pattern LONG_HEX = Pattern.compile(
            "\\b[0-9a-fA-F]{32,}\\b");

    /**
     * Strips secrets from a message before it is written. Call sites must
     * still never format codes/tokens/passwords in; this is the backstop.
     */
    static String redact(String msg) {
        if (msg == null) return "";
        String out = SECRET_KV.matcher(msg).replaceAll("$1$2[已隐藏]");
        out = LONG_HEX.matcher(out).replaceAll("[已隐藏]");
        return out;
    }

    static String stackTrace(Throwable e) {
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        return sw.toString().trim();
    }

    private static void toLogcat(int level, String tag, String msg) {
        try {
            String t = "ShareBridge/" + (tag == null ? "app" : tag);
            switch (level) {
                case DEBUG: Log.d(t, msg); break;
                case WARN: Log.w(t, msg); break;
                case ERROR: Log.e(t, msg); break;
                default: Log.i(t, msg); break;
            }
        } catch (Throwable ignored) {
            // Host tests run against the android.jar stub.
        }
    }

    /** Writes text as UTF-8 (export/share share this). */
    static void writeUtf8(File f, String text) throws IOException {
        File parent = f.getParentFile();
        if (parent != null) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(f, false), UTF8);
        try {
            w.write(text);
            w.flush();
        } finally {
            w.close();
        }
    }
}
