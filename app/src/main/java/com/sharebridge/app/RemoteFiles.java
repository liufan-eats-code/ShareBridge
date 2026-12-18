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

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Post-connection remote file access ("远程文件", MT-manager-FTP style).
 *
 * Once a peer is approved (the existing Share/Pull handshake), both sides
 * may browse/download/upload within the scope of the privilege level the
 * local user picked before connecting - no per-item confirmation. The
 * sender serves remote commands on its existing share listener; the
 * receiver starts its own ephemeral listener after ACCEPT and advertises
 * it on the control channel, so access is symmetric.
 *
 * Every remote command needs the per-session token and must come from the
 * approved peer IP. Paths are scope-checked by {@link RemoteFs} before any
 * file or shell access, peer-supplied names are cleaned to one segment,
 * and shell arguments always go through {@link PrivShell#quote}.
 * Uploads never overwrite: a colliding name is renamed {@code name (2).ext}.
 * There is deliberately no remote delete/rename.
 */
public final class RemoteFiles {

    private RemoteFiles() {}

    /** What the hosting side exposes to its approved peer. */
    public interface Provider {
        /** Effective privilege level 0/1/2 (see PrivilegeMode). */
        int level();
        /** Privileged shell for level >= 1, null for normal. */
        PrivShell shell();
        /** Master switch ("允许远程访问"); false refuses every command. */
        boolean enabled();
        /** Local device name, for logs. */
        String deviceName();
        /** Writable temp dir for upload staging (shell-readable at level>=1). */
        File tempDir();
    }

    /** Where the peer's remote host lives and what it offers. */
    public static final class Peer {
        public final String host;
        public final int port;
        public final String token;
        public final int level;
        public final String label;
        public final boolean enabled;
        public final String deviceName;

        public Peer(String host, int port, String token, int level, String label,
                    boolean enabled, String deviceName) {
            this.host = host;
            this.port = port;
            this.token = token;
            this.level = level;
            this.label = label;
            this.enabled = enabled;
            this.deviceName = deviceName;
        }
    }

    public interface Progress {
        void onProgress(long done, long total, double bytesPerSec);
    }

    private static boolean tokenOk(String expected, String given) {
        if (expected == null || given == null) return false;
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                given.getBytes(StandardCharsets.UTF_8));
    }

    private static void err(LineChannel ch, String code, String msg) {
        try { ch.send("ERR " + code + " " + Fmt.escape(msg)); }
        catch (IOException ignored) { }
    }

    // --------------------------------------------------------------- hosting

    /**
     * Serves one remote command connection. Caller has already read the
     * first line. Returns true when the line was a remote command.
     */
    public static boolean handle(LineChannel ch, String head, String token,
                                 String approvedIp, String peerIp, String peerName,
                                 Provider provider) {
        if (!head.startsWith("RLIST ") && !head.startsWith("RSTAT ")
                && !head.startsWith("RGET ") && !head.startsWith("RPUT ")) {
            return false;
        }
        try {
            if (provider == null || !provider.enabled()) {
                err(ch, "remote-disabled", "对方已关闭「允许远程访问」");
                return true;
            }
            if (approvedIp == null || !approvedIp.equals(peerIp)) {
                err(ch, "bad-peer", "未批准的设备不能远程访问");
                return true;
            }
            String[] p = head.split(" ");
            if (p.length < 3 || !tokenOk(token, p[1])) {
                err(ch, "bad-token", "会话令牌无效");
                return true;
            }
            if (head.startsWith("RLIST ")) doList(ch, Fmt.unescape(p[2]), peerName, provider);
            else if (head.startsWith("RSTAT ")) doStat(ch, Fmt.unescape(p[2]), provider);
            else if (head.startsWith("RGET ")) doGet(ch, p, peerName, provider);
            else doPut(ch, p, peerName, provider);
        } catch (Exception e) {
            err(ch, "io", e.getMessage() == null ? "远程操作失败" : e.getMessage());
        }
        return true;
    }

    private static List<RemoteFs.Entry> listLocal(String dir, Provider provider)
            throws Exception {
        int level = provider.level();
        if (level <= 0) {
            File d = new File(dir);
            String canon = d.getCanonicalPath();
            if (!RemoteFs.isWithin(RemoteFs.SHARED_ROOT, canon)) {
                throw new IOException("路径超出共享存储范围");
            }
            File[] kids = d.listFiles();
            if (kids == null) throw new IOException("无法读取目录（无权限或不存在）");
            List<RemoteFs.Entry> out = new ArrayList<>();
            for (File f : kids) {
                boolean link = !f.getAbsolutePath().equals(f.getCanonicalPath());
                out.add(new RemoteFs.Entry(f.getName(), f.getAbsolutePath(),
                        f.isDirectory(), link, f.isDirectory() ? 0 : f.length(),
                        f.lastModified()));
            }
            sortEntries(out);
            return out;
        }
        PrivShell shell = provider.shell();
        if (shell == null) throw new IOException("特权通道不可用");
        RootBrowser.Result r = RootBrowser.list(dir, shell);
        List<RemoteFs.Entry> out = new ArrayList<>();
        for (RootBrowser.Entry e : r.entries) {
            out.add(new RemoteFs.Entry(e.name, e.path, e.isDir, e.isLink,
                    e.size, e.mtime));
        }
        return out;
    }

    private static void sortEntries(List<RemoteFs.Entry> out) {
        Collections.sort(out, new Comparator<RemoteFs.Entry>() {
            @Override public int compare(RemoteFs.Entry a, RemoteFs.Entry b) {
                if (a.isDir != b.isDir) return a.isDir ? -1 : 1;
                int c = a.name.compareToIgnoreCase(b.name);
                return c != 0 ? c : a.name.compareTo(b.name);
            }
        });
    }

    private static void doList(LineChannel ch, String rawPath, String peerName,
                               Provider provider) throws Exception {
        String path = RemoteFs.normalize(rawPath);
        int level = provider.level();
        if (path == null || !RemoteFs.canRead(level, path)) {
            err(ch, "out-of-scope", "该路径超出对方权限范围");
            AppLog.w("remote", "拒绝列目录（越界）· " + peerName + " · " + rawPath);
            return;
        }
        List<RemoteFs.Entry> entries = listLocal(path, provider);
        ch.send("ROK " + level + " " + Fmt.escape(RemoteFs.scopeLabel(level))
                + " " + entries.size() + " 0");
        for (RemoteFs.Entry e : entries) ch.send(RemoteFs.encodeEntry(e));
        ch.send("END");
        AppLog.i("remote", "对方浏览目录 · " + peerName + " · " + path
                + " · " + entries.size() + " 项");
    }

    private static RemoteFs.Entry statLocal(String path, Provider provider)
            throws Exception {
        if (provider.level() <= 0) {
            File f = new File(path);
            if (!f.exists()) return null;
            String canon = f.getCanonicalPath();
            if (!RemoteFs.isWithin(RemoteFs.SHARED_ROOT, canon)) {
                throw new IOException("路径超出共享存储范围");
            }
            boolean link = !f.getAbsolutePath().equals(canon);
            return new RemoteFs.Entry(f.getName(), path, f.isDirectory(), link,
                    f.isDirectory() ? 0 : f.length(), f.lastModified());
        }
        PrivShell shell = provider.shell();
        if (shell == null) throw new IOException("特权通道不可用");
        String name = path.substring(path.lastIndexOf('/') + 1);
        PrivShell.EnumEntry e = shell.statOne(path, name);
        if (e == null) return null;
        return new RemoteFs.Entry(name, path, e.isDir, false, e.size, e.mtime);
    }

    private static void doStat(LineChannel ch, String rawPath, Provider provider)
            throws Exception {
        String path = RemoteFs.normalize(rawPath);
        if (path == null || !RemoteFs.canRead(provider.level(), path)) {
            err(ch, "out-of-scope", "该路径超出对方权限范围");
            return;
        }
        RemoteFs.Entry e = statLocal(path, provider);
        if (e == null) { err(ch, "not-found", "文件不存在或不可读"); return; }
        ch.send("ROK " + (e.isDir ? "d" : "f") + " " + e.size + " " + e.mtime
                + " " + Fmt.escape(e.path));
    }

    /** RGET <token> <offset> <len> <escapedPath> */
    private static void doGet(LineChannel ch, String[] p, String peerName,
                              Provider provider) throws Exception {
        if (p.length < 5) { err(ch, "bad-request", "参数不足"); return; }
        long offset, len;
        try {
            offset = Long.parseLong(p[2]);
            len = Long.parseLong(p[3]);
        } catch (NumberFormatException e) {
            err(ch, "bad-request", "偏移/长度无效");
            return;
        }
        String path = RemoteFs.normalize(Fmt.unescape(p[4]));
        if (path == null || !RemoteFs.canRead(provider.level(), path)) {
            err(ch, "out-of-scope", "该路径超出对方权限范围");
            AppLog.w("remote", "拒绝下载（越界）· " + peerName + " · " + p[4]);
            return;
        }
        RemoteFs.Entry e = statLocal(path, provider);
        if (e == null || e.isDir) { err(ch, "not-found", "文件不存在或不是文件"); return; }
        if (offset < 0 || len <= 0 || offset > e.size) {
            err(ch, "bad-offset", "偏移超出文件范围");
            return;
        }
        long want = Math.min(len, e.size - offset);
        ch.send("OK " + want + " " + e.size);
        SocketChannel sc = ch.channel();
        long sent = 0;
        if (provider.level() <= 0) {
            File f = new File(path);
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            try {
                FileChannel fc = raf.getChannel();
                long pos = offset;
                long end = offset + want;
                ByteBuffer bb = null;
                while (pos < end) {
                    long n = fc.transferTo(pos, Math.min(end - pos, 4L << 20), sc);
                    if (n <= 0) {
                        // Allocated once per request, never inside the loop:
                        // a transferTo() that keeps returning 0 would leak a
                        // 2 MB direct buffer on every iteration.
                        if (bb == null) {
                            bb = ByteBuffer.allocateDirect(TransferEngine.ioBufferBytes());
                        }
                        bb.clear();
                        int r = fc.read(bb, pos);
                        if (r <= 0) break;
                        bb.flip();
                        while (bb.hasRemaining()) sc.write(bb);
                        n = r;
                    }
                    pos += n;
                    sent += n;
                }
            } finally {
                raf.close();
            }
        } else {
            InputStream in = provider.shell().openRange(path, offset, want);
            try {
                byte[] buf = new byte[512 * 1024];
                while (sent < want) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, want - sent));
                    if (n < 0) break;
                    if (n == 0) continue;
                    ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                    while (bb.hasRemaining()) sc.write(bb);
                    sent += n;
                }
            } finally {
                in.close();
            }
        }
        try { sc.shutdownOutput(); } catch (IOException ignored) { }
        if (offset == 0) {
            AppLog.i("remote", "对方下载 · " + peerName + " · " + path
                    + " · " + Fmt.bytes(e.size));
        }
    }

    /** RPUT <token> <size> <sha|-> <mtime> <escapedDir> <escapedName> */
    private static void doPut(LineChannel ch, String[] p, String peerName,
                              Provider provider) throws Exception {
        if (p.length < 7) { err(ch, "bad-request", "参数不足"); return; }
        long size, mtime;
        try {
            size = Long.parseLong(p[2]);
            mtime = Long.parseLong(p[4]);
        } catch (NumberFormatException e) {
            err(ch, "bad-request", "大小/时间无效");
            return;
        }
        String sha = "-".equals(p[3]) ? null : p[3];
        String dir = RemoteFs.normalize(Fmt.unescape(p[5]));
        String name = RemoteFs.cleanName(Fmt.unescape(p[6]));
        int level = provider.level();
        if (size < 0 || dir == null || name == null || !RemoteFs.canWrite(level, dir)) {
            err(ch, "out-of-scope", "目标目录超出对方可写范围");
            AppLog.w("remote", "拒绝上传（越界）· " + peerName + " · " + p[5]);
            return;
        }
        // De-duplicate against what already lives in the target directory.
        Set<String> existing = new HashSet<>();
        try {
            for (RemoteFs.Entry e : listLocal(dir, provider)) existing.add(e.name);
        } catch (Exception ignored) {
            // Directory may not exist yet; it is created on install.
        }
        String finalName = RemoteFs.dedupName(name, existing);
        String dest = RemoteFs.join(dir, finalName);

        File tmpDir = provider.tempDir();
        if (tmpDir == null) { err(ch, "io", "暂存目录不可用"); return; }
        if (!tmpDir.isDirectory() && !tmpDir.mkdirs()) {
            err(ch, "io", "无法创建暂存目录");
            return;
        }
        File tmp = new File(tmpDir, "remote-put-" + Fmt.randomHex(6) + ".part");
        ch.send("READY");
        ch.channel().socket().setSoTimeout(120000);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long got = 0;
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                // Allocate only after the stream is open: FileOutputStream
                // truncates on open, so preallocating first would throw the
                // blocks away and hand the upload a zero-length file anyway.
                if (TransferEngine.shouldPreallocate(size)) {
                    TransferEngine.preallocate(tmp, size);
                }
                ByteBuffer bb = ByteBuffer.allocateDirect(TransferEngine.ioBufferBytes());
                while (got < size) {
                    bb.clear();
                    bb.limit((int) Math.min(bb.capacity(), size - got));
                    int n = ch.readRaw(bb);
                    if (n < 0) break;
                    if (n == 0) continue;
                    bb.flip();
                    md.update(bb.duplicate());
                    // FileChannel.write may accept fewer bytes than offered;
                    // a single call would silently truncate the landed file.
                    while (bb.hasRemaining()) out.getChannel().write(bb);
                    got += n;
                }
            } finally {
                out.close();
            }
            if (got != size) {
                err(ch, "short", "上传字节数不足 " + got + "/" + size);
                return;
            }
            if (sha != null && !sha.equalsIgnoreCase(Fmt.hex(md.digest()))) {
                err(ch, "sha-mismatch", "上传校验失败");
                AppLog.e("remote", "上传校验失败 · " + peerName + " · " + dest);
                return;
            }
            installUpload(tmp, dir, dest, mtime, provider);
            ch.send("OK " + Fmt.escape(dest));
            AppLog.i("remote", "对方上传 · " + peerName + " · " + dest
                    + " · " + Fmt.bytes(size));
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static void installUpload(File tmp, String dir, String dest, long mtime,
                                      Provider provider) throws Exception {
        if (provider.level() <= 0) {
            File d = new File(dir);
            if (!d.isDirectory() && !d.mkdirs()) throw new IOException("无法创建目标目录");
            String canon = d.getCanonicalPath();
            if (!RemoteFs.isWithin(RemoteFs.NORMAL_WRITE_ROOT, canon)) {
                throw new IOException("目标目录超出可写范围");
            }
            File target = new File(dest);
            if (!tmp.renameTo(target)) {
                // Cross-filesystem: copy then delete.
                InputStream in = new FileInputStream(tmp);
                try {
                    FileOutputStream out = new FileOutputStream(target);
                    try {
                        byte[] buf = new byte[256 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    } finally { out.close(); }
                } finally { in.close(); }
            }
            if (mtime > 0) target.setLastModified(mtime);
            return;
        }
        PrivShell shell = provider.shell();
        if (shell == null) throw new IOException("特权通道不可用");
        String part = dest + ".part-remote-" + Fmt.randomHex(4);
        String cmd = "mkdir -p " + PrivShell.quote(dir)
                + " && cp " + PrivShell.quote(tmp.getAbsolutePath())
                + " " + PrivShell.quote(part)
                + " && mv " + PrivShell.quote(part) + " " + PrivShell.quote(dest);
        PrivShell.Result r = shell.exec(cmd, 600);
        if (!r.ok()) {
            shell.exec("rm -f " + PrivShell.quote(part), 30);
            throw new IOException("落盘失败: " + r.describe());
        }
        // mtime is cosmetic. It used to be appended to the same command behind
        // "; true", which made the whole list exit 0 - a failed cp/mv then
        // reported OK to the peer while the staged bytes were deleted.
        if (mtime > 0) {
            shell.exec("touch -d @" + (mtime / 1000) + " " + PrivShell.quote(dest)
                    + " 2>/dev/null", 30);
        }
    }

    /**
     * Ephemeral remote host for the receiving side (the sender serves on
     * its share listener instead). One approved peer IP, own token.
     */
    public static final class Host implements Runnable {
        private final Provider provider;
        private final String approvedIp;
        private final String peerName;
        private final String token = Fmt.randomHex(16);
        private volatile ServerSocketChannel server;
        private volatile boolean running = true;
        private final List<SocketChannel> open = new ArrayList<>();

        public Host(Provider provider, String approvedIp, String peerName) {
            this.provider = provider;
            this.approvedIp = approvedIp;
            this.peerName = peerName;
        }

        public String token() { return token; }
        public int port() {
            ServerSocketChannel s = server;
            return s == null ? -1 : s.socket().getLocalPort();
        }

        /** Binds synchronously so the port can be advertised at once. */
        public int start() throws IOException {
            ServerSocketChannel ss = ServerSocketChannel.open();
            ss.configureBlocking(true);
            ss.socket().setReuseAddress(true);
            ss.socket().bind(new InetSocketAddress(0), 32);
            server = ss;
            Thread t = new Thread(this, "remote-host");
            t.setDaemon(true);
            t.start();
            return port();
        }

        public void stop() {
            running = false;
            TransferEngine.closeQuietly(server);
            synchronized (open) {
                for (SocketChannel s : open) TransferEngine.closeQuietly(s);
                open.clear();
            }
        }

        @Override public void run() {
            while (running) {
                SocketChannel s;
                try {
                    s = server.accept();
                } catch (IOException e) {
                    break;
                }
                synchronized (open) { open.add(s); }
                final SocketChannel conn = s;
                Thread t = new Thread(new Runnable() {
                    @Override public void run() {
                        LineChannel ch = null;
                        try {
                            conn.socket().setSoTimeout(30000);
                            ch = new LineChannel(conn);
                            String head = ch.readRequired();
                            String ip = "";
                            SocketAddress a = conn.socket().getRemoteSocketAddress();
                            if (a instanceof InetSocketAddress) {
                                InetAddress ia = ((InetSocketAddress) a).getAddress();
                                if (ia != null) {
                                    ip = ia.getHostAddress();
                                    if (ip != null && ip.startsWith("::ffff:")
                                            && ip.indexOf('.') > 0) ip = ip.substring(7);
                                }
                            }
                            if (!handle(ch, head, token, approvedIp, ip, peerName, provider)) {
                                err(ch, "bad-request", "未知命令");
                            }
                        } catch (Exception ignored) {
                        } finally {
                            if (ch != null) ch.close();
                            else TransferEngine.closeQuietly(conn);
                            synchronized (open) { open.remove(conn); }
                        }
                    }
                }, "remote-conn");
                t.setDaemon(true);
                t.start();
            }
        }
    }

    // ---------------------------------------------------------------- client

    public static final class ListResult {
        public final int level;
        public final String label;
        public final List<RemoteFs.Entry> entries;
        ListResult(int level, String label, List<RemoteFs.Entry> entries) {
            this.level = level;
            this.label = label;
            this.entries = entries;
        }
    }

    private static LineChannel connect(Peer peer, int timeoutMs) throws IOException {
        SocketChannel s = LineChannel.connectChannel(peer.host, peer.port, timeoutMs);
        s.socket().setSoTimeout(30000);
        return new LineChannel(s);
    }

    private static IOException remoteErr(String line) {
        String[] p = line.split(" ", 3);
        String msg = p.length >= 3 ? Fmt.unescape(p[2]) : line;
        if (line.contains("remote-disabled")) return new IOException("对方已关闭「允许远程访问」");
        if (line.contains("out-of-scope")) return new IOException("超出对方权限范围：" + msg);
        return new IOException(msg);
    }

    public static ListResult list(Peer peer, String path) throws IOException {
        LineChannel ch = connect(peer, 10000);
        try {
            ch.send("RLIST " + peer.token + " " + Fmt.escape(path));
            String head = ch.readRequired();
            if (head.startsWith("ERR")) throw remoteErr(head);
            String[] p = head.split(" ");
            if (p.length < 5 || !"ROK".equals(p[0])) throw new IOException("对方响应无效");
            int level;
            int count;
            try {
                level = Integer.parseInt(p[1]);
                count = Integer.parseInt(p[3]);
            } catch (NumberFormatException e) {
                throw new IOException("对方响应无效");
            }
            // The count comes from the peer: without a bound a bad or hostile
            // reply parks this thread reading lines until the 30s timeout.
            if (count < 0 || count > 200000) throw new IOException("目录条目过多");
            String label = Fmt.unescape(p[2]);
            List<RemoteFs.Entry> entries = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                RemoteFs.Entry e = RemoteFs.decodeEntry(ch.readRequired());
                if (e != null) entries.add(e);
            }
            if (!"END".equals(ch.readRequired())) throw new IOException("目录清单未正常结束");
            sortEntries(entries);
            return new ListResult(level, label, entries);
        } finally {
            ch.close();
        }
    }

    public static RemoteFs.Entry stat(Peer peer, String path) throws IOException {
        LineChannel ch = connect(peer, 10000);
        try {
            ch.send("RSTAT " + peer.token + " " + Fmt.escape(path));
            String head = ch.readRequired();
            if (head.startsWith("ERR")) throw remoteErr(head);
            String[] p = head.split(" ");
            if (p.length < 5 || !"ROK".equals(p[0])) throw new IOException("对方响应无效");
            String name = path.substring(path.lastIndexOf('/') + 1);
            try {
                return new RemoteFs.Entry(name, Fmt.unescape(p[4]), "d".equals(p[1]),
                        false, Long.parseLong(p[2]), Long.parseLong(p[3]));
            } catch (NumberFormatException e) {
                throw new IOException("对方响应无效");
            }
        } finally {
            ch.close();
        }
    }

    /**
     * Downloads one remote file with parallel range connections (same
     * worker policy as manifest transfers). Writes via a .part sibling and
     * renames on completion; an existing destination is de-duplicated,
     * never overwritten. Returns the final local file.
     */
    public static File download(Peer peer, RemoteFs.Entry entry, File destDir,
                                Progress progress, AtomicBoolean cancelled)
            throws IOException {
        if (!destDir.isDirectory() && !destDir.mkdirs()) {
            throw new IOException("无法创建下载目录");
        }
        Set<String> existing = new HashSet<>();
        File[] kids = destDir.listFiles();
        if (kids != null) for (File f : kids) existing.add(f.getName());
        String finalName = RemoteFs.dedupName(
                RemoteFs.cleanName(entry.name) == null ? "unnamed"
                        : RemoteFs.cleanName(entry.name), existing);
        File dest = new File(destDir, finalName);
        File part = new File(dest.getAbsolutePath() + ".part");
        if (entry.size == 0) {
            new FileOutputStream(part).close();
            if (!part.renameTo(dest)) throw new IOException("重命名失败");
            if (entry.mtime > 0) dest.setLastModified(entry.mtime);
            return dest;
        }
        if (TransferEngine.shouldPreallocate(entry.size)) {
            TransferEngine.preallocate(part, entry.size);
        }
        int workers = TransferEngine.autoWorkers(entry.size, 1);
        final long chunk = TransferEngine.chunkBytes(entry.size, workers);
        final AtomicLong nextOff = new AtomicLong(0);
        final AtomicLong done = new AtomicLong();
        final List<String> errs = new ArrayList<>();
        final long t0 = System.nanoTime();
        Thread reporter = null;
        if (progress != null) {
            reporter = new Thread(new Runnable() {
                @Override public void run() {
                    while (!Thread.currentThread().isInterrupted()) {
                        double secs = (System.nanoTime() - t0) / 1e9;
                        progress.onProgress(done.get(), entry.size,
                                secs > 0.2 ? done.get() / secs : 0);
                        try { Thread.sleep(250); }
                        catch (InterruptedException e) { return; }
                    }
                }
            }, "remote-dl-progress");
            reporter.setDaemon(true);
            reporter.start();
        }
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    // One direct buffer per worker, reused by every chunk: a
                    // fresh 2 MB allocation per range connection hands the
                    // collector ~100 MB of churn on a large file.
                    ByteBuffer io = ByteBuffer.allocateDirect(TransferEngine.ioBufferBytes());
                    while (cancelled == null || !cancelled.get()) {
                        long from = nextOff.getAndAdd(chunk);
                        if (from >= entry.size) return;
                        long len = Math.min(chunk, entry.size - from);
                        try {
                            fetchRange(peer, entry.path, part, from, len, done, cancelled, io);
                        } catch (Exception e) {
                            synchronized (errs) { errs.add(e.getMessage()); }
                            return;
                        }
                    }
                }
            }, "remote-dl-" + w);
            t.setDaemon(true);
            threads.add(t);
            t.start();
        }
        for (Thread t : threads) {
            try { t.join(); } catch (InterruptedException ignored) { }
        }
        if (reporter != null) reporter.interrupt();
        if (cancelled != null && cancelled.get()) {
            throw new IOException("已取消");
        }
        if (!errs.isEmpty()) throw new IOException(errs.get(0));
        // Preallocation already gave the .part its target length, so length no
        // longer proves a complete transfer: compare the bytes the range
        // readers actually received.
        if (done.get() != entry.size) {
            throw new IOException("字节数不足 " + done.get() + "/" + entry.size);
        }
        TransferEngine.forceOnce(part);
        if (!part.renameTo(dest)) throw new IOException("重命名失败");
        if (entry.mtime > 0) dest.setLastModified(entry.mtime);
        if (progress != null) progress.onProgress(entry.size, entry.size, 0);
        AppLog.i("remote", "已下载对方文件 · " + entry.path + " → "
                + dest.getAbsolutePath() + " · " + Fmt.bytes(entry.size));
        return dest;
    }

    private static void fetchRange(Peer peer, String path, File part, long offset,
                                   long len, AtomicLong done, AtomicBoolean cancelled,
                                   ByteBuffer bb)
            throws IOException {
        LineChannel ch = connect(peer, 8000);
        RandomAccessFile raf = null;
        try {
            ch.send("RGET " + peer.token + " " + offset + " " + len + " "
                    + Fmt.escape(path));
            String ok = ch.readRequired();
            if (ok.startsWith("ERR")) throw remoteErr(ok);
            if (!ok.startsWith("OK ")) throw new IOException("对方拒绝: " + ok);
            long expect = Long.parseLong(ok.split(" ")[1]);
            raf = new RandomAccessFile(part, "rw");
            FileChannel fc = raf.getChannel();
            long got = 0;
            long written = 0;
            while (got < expect && (cancelled == null || !cancelled.get())) {
                bb.clear();
                int r = ch.readRaw(bb);
                if (r < 0) break;
                if (r == 0) continue;
                bb.flip();
                while (bb.hasRemaining()) written += fc.write(bb, offset + written);
                got += r;
                done.addAndGet(r);
            }
            // No per-range force(); download() flushes once at the end.
            if (got != expect) throw new IOException("字节数不足 " + got + "/" + expect);
        } finally {
            if (raf != null) raf.close();
            ch.close();
        }
    }

    /**
     * Uploads one local source into the peer's directory. SHA-256 is
     * computed first (streaming, zero staging) so the host can verify
     * before landing the file; returns the final remote path.
     */
    public static String upload(Peer peer, Source src, String remoteDir,
                                Progress progress, AtomicBoolean cancelled)
            throws IOException {
        String name = RemoteFs.cleanName(src.name());
        if (name == null) throw new IOException("文件名无效: " + src.name());
        String sha = null;
        if (src.size() > 0) {
            InputStream in = src.openStream();
            try {
                sha = Fmt.sha256(in, src.size(), null);
            } finally {
                in.close();
            }
        }
        LineChannel ch = connect(peer, 10000);
        try {
            ch.send("RPUT " + peer.token + " " + src.size() + " "
                    + (sha == null ? "-" : sha) + " " + src.lastModified() + " "
                    + Fmt.escape(remoteDir) + " " + Fmt.escape(name));
            String ready = ch.readRequired();
            if (ready.startsWith("ERR")) throw remoteErr(ready);
            if (!"READY".equals(ready)) throw new IOException("对方响应无效: " + ready);
            ch.channel().socket().setSoTimeout(120000);
            long sent = 0;
            long t0 = System.nanoTime();
            FileChannel fc = src.openChannel();
            if (fc != null) {
                try {
                    long pos = 0;
                    while (pos < src.size() && (cancelled == null || !cancelled.get())) {
                        long n = fc.transferTo(pos,
                                Math.min(src.size() - pos, 4L << 20), ch.channel());
                        if (n <= 0) break;
                        pos += n;
                        sent += n;
                        reportUpload(progress, sent, src.size(), t0);
                    }
                } finally {
                    fc.close();
                }
            } else {
                InputStream in = src.openStreamRange(0, src.size());
                try {
                    byte[] buf = new byte[512 * 1024];
                    while (sent < src.size()
                            && (cancelled == null || !cancelled.get())) {
                        int n = in.read(buf, 0,
                                (int) Math.min(buf.length, src.size() - sent));
                        if (n < 0) break;
                        if (n == 0) continue;
                        ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                        while (bb.hasRemaining()) ch.channel().write(bb);
                        sent += n;
                        reportUpload(progress, sent, src.size(), t0);
                    }
                } finally {
                    in.close();
                }
            }
            if (cancelled != null && cancelled.get()) throw new IOException("已取消");
            if (sent != src.size()) throw new IOException("发送字节数不足");
            String ok = ch.readRequired();
            if (ok.startsWith("ERR")) throw remoteErr(ok);
            if (!ok.startsWith("OK ")) throw new IOException("对方响应无效: " + ok);
            String dest = Fmt.unescape(ok.substring(3).trim());
            AppLog.i("remote", "已上传到对方 · " + dest + " · " + Fmt.bytes(src.size()));
            return dest;
        } finally {
            ch.close();
        }
    }

    private static void reportUpload(Progress p, long sent, long total, long t0) {
        if (p == null) return;
        double secs = (System.nanoTime() - t0) / 1e9;
        p.onProgress(sent, total, secs > 0.2 ? sent / secs : 0);
    }
}
