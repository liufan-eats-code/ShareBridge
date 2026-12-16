package com.sharebridge.app;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

/** Host tests for remote-file scope rules and wire codec. No network. */
public final class RemoteFsTest {
    private static int passed;

    private static void check(boolean cond, String name) {
        if (!cond) throw new AssertionError("FAIL: " + name);
        passed++;
    }

    private static void eq(Object a, Object b, String name) {
        check(a == null ? b == null : a.equals(b), name + " (" + a + " != " + b + ")");
    }

    public static void main(String[] args) {
        // normalize
        eq(RemoteFs.normalize("/"), "/", "root");
        eq(RemoteFs.normalize("/sdcard"), RemoteFs.SHARED_ROOT, "sdcard alias");
        eq(RemoteFs.normalize("/sdcard/Download"), RemoteFs.SHARED_ROOT + "/Download",
                "sdcard child");
        eq(RemoteFs.normalize("/a//b/./c"), "/a/b/c", "collapse");
        eq(RemoteFs.normalize("/a/b/../c"), "/a/c", "dotdot");
        eq(RemoteFs.normalize("/../../etc"), "/etc", "dotdot at root");
        eq(RemoteFs.normalize("/storage/emulated/0/../../data"),
                "/storage/data", "traversal lexical");
        check(RemoteFs.normalize("relative/path") == null, "relative rejected");
        check(RemoteFs.normalize("") == null, "empty rejected");
        check(RemoteFs.normalize(null) == null, "null rejected");
        check(RemoteFs.normalize("/a\nb") == null, "newline rejected");
        check(RemoteFs.normalize("/a\0b") == null, "nul rejected");

        // read scope
        check(RemoteFs.canRead(0, "/sdcard/Download/x.txt"), "normal read shared");
        check(RemoteFs.canRead(0, RemoteFs.SHARED_ROOT), "normal read root");
        check(!RemoteFs.canRead(0, "/data/user/0/com.x"), "normal no internal");
        check(!RemoteFs.canRead(0, "/"), "normal no fs root");
        check(!RemoteFs.canRead(0, "/storage/emulated/0/../1/secret"),
                "normal traversal out");
        check(RemoteFs.canRead(1, "/sdcard/Android/data/com.x"), "adb external data");
        check(RemoteFs.canRead(1, "/data/local/tmp"), "adb tmp");
        check(!RemoteFs.canRead(1, "/data/user/0/com.x/files"), "adb no internal");
        check(!RemoteFs.canRead(1, "/data/data/com.x"), "adb no data/data");
        check(!RemoteFs.canRead(1, "/data/user_de/0/com.x"), "adb no user_de");
        check(!RemoteFs.canRead(1, "/proc/self/maps"), "adb no proc");
        check(RemoteFs.canRead(2, "/data/user/0/com.x/files"), "root internal");
        check(RemoteFs.canRead(2, "/proc/self/maps"), "root proc");
        check(RemoteFs.canRead(2, "/"), "root fs root");

        // write scope
        check(RemoteFs.canWrite(0, RemoteFs.NORMAL_WRITE_ROOT), "normal write root");
        check(RemoteFs.canWrite(0, RemoteFs.NORMAL_WRITE_ROOT + "/sub"),
                "normal write sub");
        check(!RemoteFs.canWrite(0, "/sdcard/Download"), "normal write outside");
        check(!RemoteFs.canWrite(0, "/sdcard/DCIM"), "normal write dcim denied");
        check(RemoteFs.canWrite(1, "/sdcard/Download"), "adb write download");
        check(!RemoteFs.canWrite(1, "/data/user/0/com.x"), "adb write internal denied");
        check(!RemoteFs.canWrite(1, "/sys/kernel"), "adb write sys denied");
        check(RemoteFs.canWrite(2, "/data/user/0/com.x/files"), "root write internal");
        check(!RemoteFs.canWrite(2, "/proc/sysrq-trigger"), "root write proc denied");
        check(!RemoteFs.canWrite(2, "/dev/null"), "root write dev denied");

        // cleanName
        eq(RemoteFs.cleanName("photo.jpg"), "photo.jpg", "clean plain");
        eq(RemoteFs.cleanName("../../etc/passwd"), "passwd", "clean traversal");
        eq(RemoteFs.cleanName("a/b\\c.txt"), "c.txt", "clean separators");
        check(RemoteFs.cleanName("..") == null, "clean dotdot null");
        check(RemoteFs.cleanName("") == null, "clean empty null");
        check(RemoteFs.cleanName(null) == null, "clean null null");
        eq(RemoteFs.cleanName("我的 文件 (1).pdf"), "我的 文件 (1).pdf", "clean unicode");

        // dedup
        eq(RemoteFs.dedupName("a.txt", new HashSet<String>()), "a.txt", "dedup free");
        eq(RemoteFs.dedupName("a.txt",
                new HashSet<>(Arrays.asList("a.txt"))), "a (2).txt", "dedup 2");
        eq(RemoteFs.dedupName("a.txt",
                new HashSet<>(Arrays.asList("a.txt", "a (2).txt"))),
                "a (3).txt", "dedup 3");
        eq(RemoteFs.dedupName("README",
                new HashSet<>(Arrays.asList("README"))), "README (2)", "dedup no ext");

        // join / parent / breadcrumbs
        eq(RemoteFs.join("/sdcard/Download", "x.txt"),
                RemoteFs.SHARED_ROOT + "/Download/x.txt", "join alias");
        eq(RemoteFs.join("/", "x.txt"), "/x.txt", "join root");
        check(RemoteFs.join("/a", "..") == null, "join bad name");
        eq(RemoteFs.parentOf("/a/b/c"), "/a/b", "parent");
        eq(RemoteFs.parentOf("/a"), "/", "parent root");
        check(RemoteFs.parentOf("/") == null, "parent of root null");
        List<String> crumbs = RemoteFs.breadcrumbs("/storage/emulated/0/Download");
        eq(crumbs.size(), 5, "crumbs size");
        eq(crumbs.get(4), "/storage/emulated/0/Download", "crumbs last");

        // home / labels
        eq(RemoteFs.homePath(0), RemoteFs.SHARED_ROOT, "home normal");
        eq(RemoteFs.homePath(2), "/", "home root");
        check(RemoteFs.scopeLabel(2).contains("Root"), "label root");

        // wire codec round trip incl spaces/unicode/percent
        RemoteFs.Entry e = new RemoteFs.Entry("我的 文件 100%.jpg",
                "/sdcard/DCIM/我的 文件 100%.jpg", false, false, 12345, 1700000000000L);
        RemoteFs.Entry back = RemoteFs.decodeEntry(RemoteFs.encodeEntry(e));
        check(back != null, "codec non-null");
        eq(back.name, e.name, "codec name");
        eq(back.path, e.path, "codec path");
        eq(back.size, e.size, "codec size");
        eq(back.mtime, e.mtime, "codec mtime");
        check(!back.isDir && !back.isLink, "codec type file");
        RemoteFs.Entry d = RemoteFs.decodeEntry(RemoteFs.encodeEntry(
                new RemoteFs.Entry("DCIM", "/sdcard/DCIM", true, true, 0, 0)));
        check(d != null && d.isDir, "codec dir");
        check(RemoteFs.decodeEntry("ENTRY x 1 2 a /a") == null, "codec bad type");
        check(RemoteFs.decodeEntry("ENTRY f -1 2 a /a") == null, "codec bad size");
        check(RemoteFs.decodeEntry("garbage") == null, "codec garbage");
        check(RemoteFs.decodeEntry(null) == null, "codec null");

        System.out.println("RemoteFsTest: " + passed + " passed");
    }
}
