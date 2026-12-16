package com.sharebridge.app;

import java.io.File;
import java.nio.file.Files;

/**
 * Host tests for AppLog: line format, secret redaction, rotation,
 * merged read-back and export naming. No network, no Android runtime
 * (logcat calls are guarded inside AppLog).
 */
public final class AppLogTest {
    private static int checks;
    private static int failures;

    private static void check(boolean cond, String name) {
        checks++;
        if (!cond) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    public static void main(String[] args) throws Exception {
        // ---- format
        String line = AppLog.format(AppLog.INFO, "share", "开始分享", 0L);
        check(line.contains(" INFO share 开始分享"), "format level/tag/msg: " + line);
        check(line.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} .*"),
                "format timestamp: " + line);
        check(AppLog.format(AppLog.ERROR, null, "x", 0L).contains(" ERROR app x"),
                "format null tag defaults app");
        check("DEBUG".equals(AppLog.levelName(AppLog.DEBUG)), "level DEBUG");
        check("WARN".equals(AppLog.levelName(AppLog.WARN)), "level WARN");
        check("ERROR".equals(AppLog.levelName(AppLog.ERROR)), "level ERROR");
        check("INFO".equals(AppLog.levelName(99)), "level unknown -> INFO");

        // ---- redaction: secrets never reach the log
        check(!AppLog.redact("token=abcdef0123456789").contains("abcdef"),
                "redact token=");
        check(!AppLog.redact("TOKEN abcdef0123456789").contains("abcdef"),
                "redact TOKEN value");
        check(!AppLog.redact("passphrase: hunter2pass").contains("hunter2"),
                "redact passphrase");
        check(!AppLog.redact("热点密码  Ab3dEf9h").contains("Ab3dEf9h"),
                "redact hotspot password");
        check(!AppLog.redact("配对码：123456").contains("123456"),
                "redact pairing code");
        check(!AppLog.redact("sha 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
                .contains("0123456789abcdef"), "redact long hex");
        check(AppLog.redact("手动配对码错误（第 3 次）").contains("错误（第 3 次）"),
                "prose about wrong code stays readable");
        check(AppLog.redact("接收完成 · 3 个文件 · 10 MB").contains("3 个文件"),
                "normal message untouched");
        check("".equals(AppLog.redact(null)), "redact null");

        // ---- export file name
        String name = AppLog.exportFileName(0L);
        check(name.startsWith("sharebridge-log-") && name.endsWith(".txt"),
                "export name shape: " + name);
        check(name.matches("sharebridge-log-\\d{8}-\\d{6}\\.txt"),
                "export name timestamp: " + name);

        // ---- file append / rotation / merged read / clear
        File dir = Files.createTempDirectory("applog-test").toFile();
        AppLog.init(dir);
        AppLog.setMaxBytesForTest(400);
        for (int i = 0; i < 30; i++) {
            AppLog.i("test", "line-" + i + " padding-padding-padding");
        }
        File cur = new File(dir, AppLog.FILE_NAME);
        File bak = new File(dir, AppLog.BACKUP_NAME);
        check(cur.isFile(), "current log exists");
        check(bak.isFile(), "rotated backup exists");
        check(cur.length() <= 400 + 128, "current capped near limit: " + cur.length());
        check(AppLog.totalBytes() == cur.length() + bak.length(), "totalBytes sums both");
        String all = AppLog.readRecent(Integer.MAX_VALUE);
        check(all.contains("line-29"), "newest line present");
        check(all.indexOf("line-") >= 0
                        && all.lastIndexOf("line-29") > all.indexOf("line-"),
                "merged order oldest first");
        String tail = AppLog.readRecent(120);
        check(tail.length() <= 121 && tail.contains("line-29"),
                "readRecent trims to tail on line boundary");
        check(!all.contains("padding-padding-padding\npadding"),
                "lines not glued");

        // Secret formatted into a message is redacted on disk too.
        AppLog.i("test", "token=supersecretvalue");
        check(!AppLog.readRecent(Integer.MAX_VALUE).contains("supersecretvalue"),
                "secret redacted on disk");

        AppLog.clear();
        String after = AppLog.readRecent(Integer.MAX_VALUE);
        check(after.contains("日志已清空") && !after.contains("line-29"),
                "clear wipes history, records the clear");
        AppLog.resetForTest();

        System.out.println("AppLogTest: " + checks + " checks, "
                + failures + " failures");
        if (failures > 0) System.exit(1);
    }
}
