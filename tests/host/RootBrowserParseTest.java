/*
 * ShareBridge host test: RootBrowser output parsing (no network, no su).
 * Feeds synthetic stat-loop / ls output covering spaces and Chinese names,
 * directories, files, links (to dir / file / broken), hidden entries,
 * sizes, mtimes, sorting and truncation. Not part of the APK.
 */
import com.sharebridge.app.RootBrowser;

public final class RootBrowserParseTest {

    private static int passed = 0;

    public static void main(String[] args) {
        testStatParse();
        testStatTruncationAndMalformed();
        testLsParse();
        testParentOf();
        System.out.println("ROOT BROWSER PARSE TESTS PASSED (" + passed + ")");
    }

    private static void testStatParse() {
        // linkFlag \t type \t size \t mtimeSec \t path — as the shell loop prints.
        String out =
                "0\tregular file\t5\t1700000000\t/data/x/a b.txt\n"
                + "0\tdirectory\t4096\t1700000100\t/data/x/中文 目录\n"
                + "1\tdirectory\t4096\t1700000200\t/data/x/linkdir\n"
                + "1\tregular file\t5\t1700000000\t/data/x/linkfile\n"
                + "1\tsymbolic link\t12\t1700000300\t/data/x/broken\n"
                + "0\tregular empty file\t0\t1700000400\t/data/x/.hiddenFile\n"
                + "0\tdirectory\t4096\t1700000500\t/data/x/.hiddenDir\n"
                + "0\tregular file\t7\t1700000600\t/data/x/tab\tname.txt\n"
                + "0\tFIFO\t0\t1700000700\t/data/x/pipe\n";
        RootBrowser.Result r = RootBrowser.parseStatOutput(out, "/data/x");
        check(r.entries.size() == 9, "entries=" + r.entries.size());
        check(!r.truncated, "not truncated");

        // Directories first (case-insensitive), then files.
        check(r.entries.get(0).isDir && r.entries.get(1).isDir
                && r.entries.get(2).isDir, "dirs first");
        check(!r.entries.get(3).isDir, "files after dirs");

        RootBrowser.Entry zh = find(r, "中文 目录");
        check(zh.isDir && !zh.isLink, "chinese dir flags");
        check(zh.path.equals("/data/x/中文 目录"), "chinese path kept: " + zh.path);
        check(zh.mtime == 1700000100000L, "mtime millis=" + zh.mtime);

        RootBrowser.Entry ab = find(r, "a b.txt");
        check(!ab.isDir && ab.size == 5, "space name + size");

        RootBrowser.Entry ld = find(r, "linkdir");
        check(ld.isDir && ld.isLink, "link to dir is enterable dir + link");

        RootBrowser.Entry lf = find(r, "linkfile");
        check(!lf.isDir && lf.isLink && lf.size == 5, "link to file");

        RootBrowser.Entry broken = find(r, "broken");
        check(!broken.isDir && broken.isLink, "broken link listed, not dir");

        check(find(r, ".hiddenFile") != null, "hidden file present");
        check(find(r, ".hiddenDir").isDir, "hidden dir present");
        check(find(r, "tab\tname.txt").size == 7, "tab in name survives (path last)");
        check(!find(r, "pipe").isDir, "fifo is not a dir");
    }

    private static void testStatTruncationAndMalformed() {
        String out = "0\tdirectory\t1\t1\t/d/one\n"
                + "garbage line without tabs\n"
                + "0\tregular file\tnotanumber\t\t/d/two\n"
                + "TRUNCATED\n";
        RootBrowser.Result r = RootBrowser.parseStatOutput(out, "/d");
        check(r.entries.size() == 2, "malformed skipped, entries=" + r.entries.size());
        check(r.truncated, "TRUNCATED marker honored");
        check(find(r, "two").size == 0 && find(r, "two").mtime == 0,
                "bad numbers become 0");

        StringBuilder many = new StringBuilder();
        for (int i = 0; i < RootBrowser.MAX_ENTRIES + 50; i++) {
            many.append("0\tregular file\t1\t1\t/d/f").append(i).append('\n');
        }
        RootBrowser.Result big = RootBrowser.parseStatOutput(many.toString(), "/d");
        check(big.entries.size() == RootBrowser.MAX_ENTRIES, "capped at MAX_ENTRIES");
        check(big.truncated, "cap marks truncated");

        check(RootBrowser.parseStatOutput("", "/d").entries.isEmpty(), "empty output");
        check(RootBrowser.parseStatOutput(null, "/d").entries.isEmpty(), "null output");
    }

    private static void testLsParse() {
        String out = ".hiddenDir/\n.hiddenFile\n中文 目录/\na b.txt\nlinkdir\n";
        RootBrowser.Result r = RootBrowser.parseLsOutput(out, "/data/x");
        check(r.entries.size() == 5, "ls entries=" + r.entries.size());
        check(find(r, "中文 目录").isDir, "ls dir suffix");
        check(find(r, "中文 目录").path.equals("/data/x/中文 目录"), "ls path join");
        check(!find(r, "a b.txt").isDir, "ls file");
        check(find(r, ".hiddenFile") != null, "ls hidden kept");
        check(find(r, "a b.txt").size == 0 && find(r, "a b.txt").mtime == 0,
                "ls has no size/mtime");

        RootBrowser.Result root = RootBrowser.parseLsOutput("sdcard/\n", "/");
        check(root.entries.get(0).path.equals("/sdcard"), "root join has no double slash");
    }

    private static void testParentOf() {
        check(RootBrowser.parentOf("/") == null, "root has no parent");
        check("/".equals(RootBrowser.parentOf("/sdcard")), "parent of /sdcard");
        check("/data".equals(RootBrowser.parentOf("/data/data")), "parent of /data/data");
        check("/data".equals(RootBrowser.parentOf("/data/data/")), "trailing slash");
    }

    private static RootBrowser.Entry find(RootBrowser.Result r, String name) {
        for (RootBrowser.Entry e : r.entries) {
            if (e.name.equals(name)) return e;
        }
        throw new AssertionError("entry not found: " + name);
    }

    private static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError("FAILED: " + what);
        passed++;
        System.out.println("ok - " + what);
    }
}
