/*
 * ShareBridge host tests: run Share/Pull over loopback on a desktop JVM
 * (android.jar on the classpath only for class loading; no Android APIs are
 * exercised). Not part of the APK. See tools/run-host-tests.sh.
 */
import com.sharebridge.app.FolderExpander;
import com.sharebridge.app.Source;
import com.sharebridge.app.TransferEngine;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class HostTest {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        File tmp = Files.createTempDirectory("sb-host-test").toFile();
        try {
            testFolderTransfer(tmp);
            testUnapprovedAndBadCode(tmp);
            testWrongToken(tmp);
            testDedup(tmp);
        } finally {
            deleteRec(tmp);
        }
        System.out.println("ALL HOST TESTS PASSED (" + passed + ")");
    }

    // ------------------------------------------------------------ scenarios

    /** Folder tree: subdir, empty dir, empty file, binary, Chinese name, mtime. */
    private static void testFolderTransfer(File tmp) throws Exception {
        File root = new File(tmp, "src/MyFolder");
        mkdirs(new File(root, "sub/deep"));
        mkdirs(new File(root, "空目录"));
        write(new File(root, "hello.txt"), "hello sharebridge".getBytes(StandardCharsets.UTF_8));
        write(new File(root, "sub/中文文件.bin"), binary(300000));
        write(new File(root, "sub/deep/empty.dat"), new byte[0]);
        long mtime = 1700000000000L;
        new File(root, "hello.txt").setLastModified(mtime);
        new File(root, "sub/中文文件.bin").setLastModified(mtime + 5000);

        FolderExpander.Result exp = FolderExpander.expandFile(root);
        check(exp.sources.size() == 3, "expand sources=" + exp.sources.size());
        check(exp.emptyDirs.contains("MyFolder/空目录"), "empty dir collected: " + exp.emptyDirs);

        File out = new File(tmp, "out-folder");
        mkdirs(out);
        runTransfer(exp.sources, exp.emptyDirs, out, true);

        check(read(new File(out, "MyFolder/hello.txt")).equals("hello sharebridge"), "hello content");
        check(Arrays.equals(Files.readAllBytes(new File(out, "MyFolder/sub/中文文件.bin").toPath()),
                binary(300000)), "binary content");
        check(new File(out, "MyFolder/sub/deep/empty.dat").isFile()
                && new File(out, "MyFolder/sub/deep/empty.dat").length() == 0, "empty file");
        check(new File(out, "MyFolder/空目录").isDirectory(), "empty dir recreated");
        long gotMtime = new File(out, "MyFolder/hello.txt").lastModified();
        check(Math.abs(gotMtime - mtime) < 2000, "mtime preserved: " + gotMtime + " vs " + mtime);
        pass("folder transfer (subdir/empty-dir/empty-file/binary/chinese/mtime)");
    }

    /** GET before approval, wrong manual code, and pending-approval GET all rejected. */
    private static void testUnapprovedAndBadCode(File tmp) throws Exception {
        File f = new File(tmp, "secret.txt");
        write(f, "secret".getBytes(StandardCharsets.UTF_8));
        List<Source> one = new ArrayList<>();
        one.add(new Source.FromFile(f, f.getName()));
        int port = freePort();
        TransferEngine.Share share = new TransferEngine.Share(one, "host-send", "123456", port, quiet());
        // no auto-approve
        Thread t = daemon(share);
        waitListening(share);

        String r1 = raw(port, "GET 0 0 6 00000000000000000000000000000000");
        check(r1.startsWith("ERR"), "unapproved GET rejected: " + r1);

        String r2 = raw(port, "HELLO abc test-device 999999");
        check(r2.contains("bad-code"), "wrong manual code rejected: " + r2);

        // Correct code but sender has not approved yet: GET still rejected.
        Socket ctl = new Socket("127.0.0.1", port);
        ctl.setSoTimeout(10000);
        OutputStream co = ctl.getOutputStream();
        co.write("HELLO abc test-device 123456\n".getBytes(StandardCharsets.UTF_8));
        co.flush();
        Thread.sleep(500); // let the share register the pending request
        String r3 = raw(port, "GET 0 0 6 00000000000000000000000000000000");
        check(r3.startsWith("ERR"), "pending-approval GET rejected: " + r3);
        share.rejectPeer();
        BufferedReader br = new BufferedReader(new InputStreamReader(ctl.getInputStream(), "UTF-8"));
        String r4 = br.readLine();
        check(r4 != null && r4.contains("rejected"), "rejected HELLO gets ERR: " + r4);
        ctl.close();
        share.cancel();
        t.join(3000);
        pass("unapproved GET / wrong manual code / pending GET rejected");
    }

    /** After approval, a wrong token is rejected; the real token works. */
    private static void testWrongToken(File tmp) throws Exception {
        File f = new File(tmp, "tok.txt");
        write(f, "token-data".getBytes(StandardCharsets.UTF_8));
        List<Source> one = new ArrayList<>();
        one.add(new Source.FromFile(f, f.getName()));
        int port = freePort();
        TransferEngine.Share share = new TransferEngine.Share(one, "host-send", "123456", port, quiet());
        share.setAutoApprove(true);
        Thread t = daemon(share);
        waitListening(share);

        Socket ctl = new Socket("127.0.0.1", port);
        ctl.setSoTimeout(10000);
        OutputStream co = ctl.getOutputStream();
        co.write("HELLO abc test-device -\n".getBytes(StandardCharsets.UTF_8));
        co.flush();
        BufferedReader br = new BufferedReader(new InputStreamReader(ctl.getInputStream(), "UTF-8"));
        String head = br.readLine();
        check(head != null && head.startsWith(TransferEngine.MAGIC), "magic v2: " + head);
        String tokenLine = br.readLine();
        check(tokenLine != null && tokenLine.startsWith("TOKEN "), "token line: " + tokenLine);
        String token = tokenLine.substring(6).trim();
        check(token.length() == 32, "128-bit token hex length");

        String bad = raw(port, "GET 0 0 5 ffffffffffffffffffffffffffffffff");
        check(bad.contains("bad-token"), "wrong token rejected: " + bad);
        String good = raw(port, "GET 0 0 5 " + token);
        check(good.startsWith("OK 5"), "correct token accepted: " + good);

        ctl.close();
        share.cancel();
        t.join(3000);
        pass("wrong token rejected, correct token accepted");
    }

    /** Two sources with the same rel path both arrive (second renamed). */
    private static void testDedup(File tmp) throws Exception {
        File a = new File(tmp, "a/name.txt");
        File b = new File(tmp, "b/name.txt");
        mkdirs(a.getParentFile());
        mkdirs(b.getParentFile());
        write(a, "first".getBytes(StandardCharsets.UTF_8));
        write(b, "second".getBytes(StandardCharsets.UTF_8));
        List<Source> two = new ArrayList<>();
        two.add(new Source.FromFile(a, a.getAbsolutePath(), "name.txt"));
        two.add(new Source.FromFile(b, b.getAbsolutePath(), "name.txt"));
        File out = new File(tmp, "out-dedup");
        mkdirs(out);
        runTransfer(two, null, out, true);
        String c1 = read(new File(out, "name.txt"));
        String c2 = read(new File(out, "name (2).txt"));
        check(("first".equals(c1) && "second".equals(c2))
                || ("second".equals(c1) && "first".equals(c2)),
                "both deduped files present: " + c1 + " / " + c2);
        pass("duplicate rel path deduped, both files arrive");
    }

    // -------------------------------------------------------------- helpers

    private static void runTransfer(List<Source> sources, List<String> dirs, File out,
                                    boolean autoApprove) throws Exception {
        int port = freePort();
        TransferEngine.Share share = new TransferEngine.Share(
                sources, "host-send", "123456", port, quiet());
        share.setAutoApprove(autoApprove);
        if (dirs != null) share.setDirs(dirs);
        Thread st = daemon(share);
        waitListening(share);

        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> result = new AtomicReference<>("");
        final AtomicReference<TransferEngine.Pull> pullRef = new AtomicReference<>();
        TransferEngine.Pull pull = new TransferEngine.Pull(
                "127.0.0.1", port, "", out, "host-recv", 4, new TransferEngine.Listener() {
            @Override public void onState(String phase, String detail) {
                if ("confirm".equals(phase)) pullRef.get().accept();
            }
            @Override public void onItems(List<TransferEngine.Item> items) { }
            @Override public void onProgress(long d, long t, double bps, int c) { }
            @Override public void onItemDone(TransferEngine.Item item) { }
            @Override public void onFinished(boolean ok, String msg) {
                result.set(ok + " " + msg);
                done.countDown();
            }
        });
        pullRef.set(pull);
        Thread pt = daemon(pull);
        check(done.await(60, TimeUnit.SECONDS), "transfer timed out");
        check(result.get().startsWith("true"), "transfer ok: " + result.get());
        share.cancel();
        st.join(3000);
        pt.join(3000);
    }

    private static TransferEngine.Listener quiet() {
        return new TransferEngine.Listener() {
            @Override public void onState(String phase, String detail) { }
            @Override public void onItems(List<TransferEngine.Item> items) { }
            @Override public void onProgress(long d, long t, double bps, int c) { }
            @Override public void onItemDone(TransferEngine.Item item) { }
            @Override public void onFinished(boolean ok, String msg) { }
        };
    }

    /** Sends one line, returns the first response line. */
    private static String raw(int port, String line) throws Exception {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(10000);
        OutputStream o = s.getOutputStream();
        o.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        o.flush();
        BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
        String r = br.readLine();
        s.close();
        return r == null ? "" : r;
    }

    private static int freePort() throws Exception {
        ServerSocket ss = new ServerSocket(0);
        int p = ss.getLocalPort();
        ss.close();
        return p;
    }

    private static Thread daemon(Runnable r) {
        Thread t = new Thread(r);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void waitListening(TransferEngine.Share share) throws Exception {
        long until = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < until) {
            if (share.isListening()) return;
            Thread.sleep(50);
        }
        throw new AssertionError("share never listened");
    }

    private static byte[] binary(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) ((i * 31 + (i >>> 8)) & 0xFF);
        return b;
    }

    private static void mkdirs(File f) {
        if (!f.isDirectory() && !f.mkdirs()) throw new AssertionError("mkdir " + f);
    }

    private static void write(File f, byte[] data) throws Exception {
        FileOutputStream o = new FileOutputStream(f);
        o.write(data);
        o.close();
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        f.delete();
    }

    private static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError("FAILED: " + what);
    }

    private static void pass(String what) {
        passed++;
        System.out.println("PASS " + what);
    }
}
