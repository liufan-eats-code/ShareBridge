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

import com.sharebridge.app.AdbCertGen;
import com.sharebridge.app.PrivShell;
import com.sharebridge.app.PrivilegeMode;
import com.sharebridge.app.ShellPool;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyPair;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Host tests for zero-staging privileged reads: dd frame protocol,
 * enumeration parsing, privilege capability matrix, the resident shell
 * pool against a real local {@code sh} (exec markers + range reads), and
 * the ADB identity certificate generation. No network, no Android APIs.
 */
public final class PrivShellTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void check(boolean cond, String name) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    public static void main(String[] args) throws Exception {
        testQuote();
        testExecFraming();
        testRangeCommand();
        testFrameStream();
        testEnumParse();
        testEnumCommand();
        testCapabilityMatrix();
        testCertGen();
        testShellPool();
        System.out.println("PrivShellTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    private static void testQuote() {
        check("'a'\\''b'".equals(PrivShell.quote("a'b")), "quote single quote");
        check("'plain'".equals(PrivShell.quote("plain")), "quote plain");
        check("''".equals(PrivShell.quote(null)), "quote null");
        check("'/data/user/0/com.example'".equals(
                PrivShell.quote("/data/user/0/com.example")), "quote path");
    }

    private static void testExecFraming() {
        String marker = "SBEND0123456789abcdef";
        String wrapped = PrivShell.wrapExec("echo hi", marker);
        check(wrapped.contains("echo hi") && wrapped.contains(marker),
                "wrapExec contains cmd+marker");
        PrivShell.ExecOutput out = PrivShell.parseExecOutput(
                "hello\nworld\n" + marker + " 0\n", marker);
        check(out != null && out.exit == 0 && "hello\nworld\n".equals(out.stdout),
                "parseExecOutput ok");
        out = PrivShell.parseExecOutput("err text" + marker + " 3\n", marker);
        check(out != null && out.exit == 3 && "err text".equals(out.stdout),
                "parseExecOutput glued marker");
        check(PrivShell.parseExecOutput("partial " + marker + " ", marker) == null,
                "parseExecOutput incomplete line");
        check(PrivShell.parseExecOutput("no marker here\n", marker) == null,
                "parseExecOutput missing marker");
    }

    private static void testRangeCommand() {
        String cmd = PrivShell.rangeCommand("/data/a b.bin", 70000, 1000, "SBENDx");
        check(cmd.contains("'/data/a b.bin'"), "rangeCommand quotes path");
        check(cmd.contains("bs=65536 skip=1 count=1"), "rangeCommand dd args 70000/1000");
        check(cmd.contains("SB1"), "rangeCommand frame header");
        check(cmd.contains("SBENDx"), "rangeCommand end marker");
        check(PrivShell.ddByteCount(100000, 70000, 1000) == 34464,
                "ddByteCount clamps to file size");
        check(PrivShell.ddByteCount(1000000, 0, 1000) == 65536,
                "ddByteCount one block");
        check(PrivShell.ddByteCount(-1, 0, 1000) == 0, "ddByteCount missing file");
        check(PrivShell.ddByteCount(500, 1000, 100) == 500, "ddByteCount past EOF emits file, prefix drops it");
    }

    /** Builds a fake dd wire stream: header + payload bytes + marker. */
    private static byte[] wire(long fileSize, byte[] payload) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("SB1 " + fileSize + "\n").getBytes("UTF-8"));
        out.write(payload);
        out.write("SBENDmarker 0\n".getBytes("UTF-8"));
        return out.toByteArray();
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static void testFrameStream() throws Exception {
        // File 200000 bytes, range offset 70000 len 1000: dd emits from
        // block 1 (65536) one block (65536 bytes), prefix 4464 dropped.
        byte[] payload = new byte[65536];
        new Random(42).nextBytes(payload);
        PrivShell.FrameInputStream frame = new PrivShell.FrameInputStream(
                new ByteArrayInputStream(wire(200000, payload)), 70000, 1000);
        byte[] got = readAll(frame);
        check(got.length == 1000, "frame delivers exactly len");
        check(Arrays.equals(got, Arrays.copyOfRange(payload, 4464, 5464)),
                "frame prefix dropped correctly");
        check(frame.fileSize() == 200000, "frame file size");
        check(frame.remainingRaw() == 65536 - 5464, "frame remaining drain");

        // Short file: dd emits less than a block.
        byte[] small = "0123456789".getBytes("UTF-8");
        frame = new PrivShell.FrameInputStream(
                new ByteArrayInputStream(wire(10, small)), 0, 100);
        got = readAll(frame);
        check(got.length == 10 && "0123456789".equals(new String(got, "UTF-8")),
                "frame short file");
        check(frame.remainingRaw() == 0, "frame short remaining");

        // Missing file: header -1, no payload.
        frame = new PrivShell.FrameInputStream(
                new ByteArrayInputStream(wire(-1, new byte[0])), 0, 100);
        check(readAll(frame).length == 0, "frame missing file empty");
        check(frame.fileSize() == -1, "frame missing size -1");
    }

    private static void testEnumParse() {
        String dir = "/data/user/0/com.example";
        String text =
                "directory\t4096\t1700000000\t" + dir + "/files\n"
                + "regular file\t123\t1700000001\t" + dir + "/files/a b.txt\n"
                + "regular empty file\t0\t1700000002\t" + dir + "/files/中文.dat\n"
                + "directory\t4096\t1700000000\t" + dir + "/empty\n"
                + "directory\t4096\t1700000000\t" + dir + "/.hidden\n"
                + "regular file\t5\t1700000003\t" + dir + "/.hidden/x\n"
                + "symbolic link\t11\t1700000000\t" + dir + "/lib\n"
                + "socket\t0\t1700000000\t" + dir + "/sock\n"
                + "fifo\t0\t1700000000\t" + dir + "/pipe\n"
                + "garbage line from newline in name\n"
                + "regular file\t7\t1700000004\t" + dir + "/tab\tname.bin\n";
        PrivShell.EnumResult r = PrivShell.parseEnumOutput(
                text, dir, "ShareBridgeApp/com.example/internal-data", 0);
        check(r.exists, "enum exists");
        check(r.files.size() == 4, "enum file count " + r.files.size());
        check(r.skipped == 4, "enum skipped link/socket/fifo/garbage " + r.skipped);
        check(r.emptyDirs.size() == 1
                        && r.emptyDirs.get(0).endsWith("/empty"),
                "enum empty dir " + r.emptyDirs);
        PrivShell.EnumEntry first = r.files.get(0);
        check(first.rel.equals(
                        "ShareBridgeApp/com.example/internal-data/files/a b.txt"),
                "enum rel with space");
        check(first.size == 123 && first.mtime == 1700000001000L, "enum size/mtime");
        check(r.files.get(3).path.endsWith("tab\tname.bin"), "enum tab in name");

        PrivShell.EnumResult missing = PrivShell.parseEnumOutput("", dir, "x", 3);
        check(!missing.exists, "enum missing dir exit 3");
        PrivShell.EnumResult empty = PrivShell.parseEnumOutput("", dir, "root-rel", 0);
        check(empty.exists && empty.emptyDirs.size() == 1
                && "root-rel".equals(empty.emptyDirs.get(0)), "enum empty root");
        PrivShell.EnumResult partial = PrivShell.parseEnumOutput(text, dir, "x", 1);
        check(partial.partial && partial.files.size() == 4, "enum partial on find error");
    }

    private static void testEnumCommand() {
        List<String> excludes = Arrays.asList("lib", "cache", "code_cache");
        String cmd = PrivShell.enumCommand("/data/user/0/com.example", excludes);
        check(cmd.contains("find"), "enum cmd find");
        check(cmd.contains("-prune"), "enum cmd prune");
        check(cmd.contains("'/data/user/0/com.example/lib'"), "enum cmd exclude lib");
        check(cmd.contains("stat -c"), "enum cmd stat");
        String glob = PrivShell.enumCommand("/sdcard/a[b]*", excludes);
        check(glob.contains("a\\[b\\]\\*"), "enum cmd glob-escapes dir");
        String plain = PrivShell.enumCommand("/sdcard/x", null);
        check(!plain.contains("-prune"), "enum cmd no excludes no prune");
    }

    private static void testCapabilityMatrix() {
        check(PrivilegeMode.NORMAL.effectiveLevel() == 0, "normal level 0");
        check(PrivilegeMode.ADB.effectiveLevel() == 1, "adb level 1 (shell)");
        check(PrivilegeMode.ROOT.effectiveLevel() == 2, "root level 2");
        check(PrivilegeMode.fromPref("adb") == PrivilegeMode.ADB, "pref adb");
        check(PrivilegeMode.fromPref("root") == PrivilegeMode.ROOT, "pref root");
        check(PrivilegeMode.fromPref(null) == PrivilegeMode.NORMAL, "pref null normal");
        check(PrivilegeMode.fromPref("bogus") == PrivilegeMode.NORMAL, "pref bogus normal");

        check(!PrivilegeMode.canBrowse(0) && PrivilegeMode.canBrowse(1)
                && PrivilegeMode.canBrowse(2), "browse gating");
        check(!PrivilegeMode.canForceStop(0) && PrivilegeMode.canForceStop(1),
                "force-stop gating");
        check(!PrivilegeMode.canSilentInstall(0) && PrivilegeMode.canSilentInstall(1)
                && PrivilegeMode.canSilentInstall(2), "silent install gating");
        check(!PrivilegeMode.canFixOwnership(1) && PrivilegeMode.canFixOwnership(2),
                "chown/restorecon root only");

        for (String dir : new String[]{"obb", "external-data", "media"}) {
            check(!PrivilegeMode.canAccessBundleDir(0, dir), "normal no " + dir);
            check(PrivilegeMode.canAccessBundleDir(1, dir), "adb yes " + dir);
            check(PrivilegeMode.canAccessBundleDir(2, dir), "root yes " + dir);
        }
        for (String dir : new String[]{"internal-data", "user-de"}) {
            check(!PrivilegeMode.canAccessBundleDir(0, dir), "normal no " + dir);
            check(!PrivilegeMode.canAccessBundleDir(1, dir), "adb no " + dir);
            check(PrivilegeMode.canAccessBundleDir(2, dir), "root yes " + dir);
        }
        check(!PrivilegeMode.canAccessBundleDir(2, "bogus"), "unknown dir denied");
        check(PrivilegeMode.ROOT.canRootReceiveDir()
                && !PrivilegeMode.ADB.canRootReceiveDir()
                && !PrivilegeMode.NORMAL.canRootReceiveDir(),
                "root receive dir root-mode only");
    }

    private static void testCertGen() throws Exception {
        KeyPair pair = AdbCertGen.generateKeyPair();
        byte[] der = AdbCertGen.selfSignedDer(pair.getPublic(), pair.getPrivate());
        Certificate cert = AdbCertGen.parse(der);
        cert.verify(pair.getPublic());
        check(cert instanceof X509Certificate, "cert parses as X509");
        String subject = ((X509Certificate) cert).getSubjectX500Principal().getName();
        check(subject.contains("CN=ShareBridge"), "cert subject " + subject);
        check(Arrays.equals(cert.getPublicKey().getEncoded(),
                pair.getPublic().getEncoded()), "cert carries public key");
    }

    /** ShellPool against a real local sh: exec framing + dd range reads. */
    private static void testShellPool() throws Exception {
        ShellPool pool = new ShellPool() {
            @Override protected Channel createChannel() throws IOException {
                return processChannel(new ProcessBuilder("sh").start());
            }
            @Override protected String poolName() { return "test"; }
        };
        try {
            PrivShell.Result r = pool.exec("echo hello; echo err >&2", 10);
            check(r.ok() && r.stdout.contains("hello") && r.stdout.contains("err"),
                    "pool exec merged output: " + r.stdout);
            r = pool.exec("exit 7", 10);
            check(r.exit == 7, "pool exec exit code");
            r = pool.exec("printf 'no-newline'", 10);
            check(r.ok() && "no-newline".equals(r.stdout), "pool exec no newline");

            // Range reads at several offsets, byte-exact.
            File tmp = File.createTempFile("sb-range", ".bin");
            tmp.deleteOnExit();
            byte[] data = new byte[300000];
            new Random(7).nextBytes(data);
            FileOutputStream fos = new FileOutputStream(tmp);
            fos.write(data);
            fos.close();
            long[][] ranges = {{0, 1000}, {70000, 5000}, {65536, 65536},
                    {299000, 1000}, {0, 300000}, {131072, 1}};
            for (long[] range : ranges) {
                InputStream in = pool.openRange(tmp.getAbsolutePath(), range[0], range[1]);
                byte[] got = readAll(in);
                in.close();
                check(Arrays.equals(got, Arrays.copyOfRange(
                                data, (int) range[0], (int) (range[0] + range[1]))),
                        "pool range " + range[0] + "+" + range[1]);
            }
            // Pool still healthy after range reads (members reused).
            r = pool.exec("echo alive", 10);
            check(r.ok() && r.stdout.contains("alive"), "pool reuse after ranges");

            // Enumeration through the pool on a real tree.
            File root = new File(System.getProperty("java.io.tmpdir"),
                    "sb-enum-" + System.nanoTime());
            new File(root, "sub").mkdirs();
            new File(root, "empty").mkdirs();
            write(new File(root, "sub/a.txt"), "abc");
            write(new File(root, "b.bin"), "de");
            write(new File(root, "cache-skip.txt"), "x");
            PrivShell.EnumResult er = pool.enumerate(
                    root.getAbsolutePath(), "relroot",
                    new ArrayList<>(Arrays.asList("cache-skip.txt")));
            check(er.exists && er.files.size() == 2,
                    "pool enumerate files " + er.files.size());
            check(er.emptyDirs.size() == 1 && er.emptyDirs.get(0).equals("relroot/empty"),
                    "pool enumerate empty dir " + er.emptyDirs);
            PrivShell.EnumEntry st = pool.statOne(
                    new File(root, "b.bin").getAbsolutePath(), "b.bin");
            check(st != null && !st.isDir && st.size == 2, "pool statOne");
            check(pool.statOne(root.getAbsolutePath() + "/nope", "x") == null,
                    "pool statOne missing");
        } finally {
            pool.close();
        }
    }

    private static void write(File f, String text) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        out.write(text.getBytes("UTF-8"));
        out.close();
    }
}
