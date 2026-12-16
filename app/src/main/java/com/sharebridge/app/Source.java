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

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;

/**
 * A readable file-like object that can be served with kernel sendfile.
 *
 * Kept abstract so the app can send either a real File (fastest: FileChannel
 * backed by a real inode) or a SAF content URI (proxied fd; the engine falls
 * back to a userland copy when the kernel refuses sendfile on it).
 *
 * Each source also carries the relative path it should land at on the
 * receiver (folder transfers) and its last-modified time.
 */
public abstract class Source {
    public abstract String name();
    public abstract long size();
    public abstract String displayPath();

    /** Relative destination path (forward slashes); defaults to the bare name. */
    public String relPath() { return name(); }

    /** Last-modified time in epoch millis, or 0 when unknown. */
    public long lastModified() { return 0; }

    /** Opens a channel positioned at 0; caller must close it. */
    public abstract FileChannel openChannel() throws IOException;

    /** Plain stream fallback for fds that cannot be randomly accessed. */
    public abstract InputStream openStream() throws IOException;

    /**
     * Streams {@code len} bytes starting at {@code offset}. The default
     * opens the full stream and skips; sources with real random access
     * (privileged dd, in-memory bytes) override it. Used by the engine
     * whenever {@link #openChannel()} returns null.
     */
    public InputStream openStreamRange(long offset, long len) throws IOException {
        InputStream in = openStream();
        long skip = offset;
        while (skip > 0) {
            long n = in.skip(skip);
            if (n <= 0) {
                if (in.read() < 0) break;
                n = 1;
            }
            skip -= n;
        }
        return new LimitedInputStream(in, len);
    }

    /** Caps a stream at a byte count (range reads from sequential sources). */
    static final class LimitedInputStream extends InputStream {
        private final InputStream in;
        private long remaining;

        LimitedInputStream(InputStream in, long len) {
            this.in = in;
            this.remaining = len;
        }

        @Override public int read() throws IOException {
            if (remaining <= 0) return -1;
            int c = in.read();
            if (c >= 0) remaining--;
            return c;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, remaining));
            if (n > 0) remaining -= n;
            return n;
        }

        @Override public void close() throws IOException { in.close(); }
    }

    public static final class FromFile extends Source {
        private final File file;
        private final String display;
        private final String rel;
        public FromFile(File f, String displayPath) {
            this(f, displayPath, null);
        }
        public FromFile(File f, String displayPath, String relPath) {
            this.file = f;
            this.display = displayPath;
            this.rel = relPath;
        }
        @Override public String name() { return file.getName(); }
        @Override public long size() { return file.length(); }
        @Override public String displayPath() { return display; }
        @Override public String relPath() { return rel == null ? name() : rel; }
        @Override public long lastModified() { return file.lastModified(); }
        @Override public FileChannel openChannel() throws IOException {
            FileInputStream in = new FileInputStream(file);
            return in.getChannel();
        }
        @Override public InputStream openStream() throws IOException {
            return new FileInputStream(file);
        }
        public File file() { return file; }
    }

    public static final class FromUri extends Source {
        private final ContentResolver resolver;
        private final Uri uri;
        private final String name;
        private final long size;
        private final String rel;
        private final long mtime;

        public FromUri(ContentResolver r, Uri u) {
            this(r, u, null);
        }

        public FromUri(ContentResolver r, Uri u, String relPath) {
            this.resolver = r;
            this.uri = u;
            String n = "file";
            long s = 0;
            long m = 0;
            Cursor c = null;
            try {
                // "last_modified" is DocumentsContract.Document.COLUMN_LAST_MODIFIED;
                // not every provider exposes it, hence the guarded lookup.
                c = r.query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE,
                        "last_modified"}, null, null, null);
                if (c != null && c.moveToFirst()) {
                    int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int si = c.getColumnIndex(OpenableColumns.SIZE);
                    int mi = c.getColumnIndex("last_modified");
                    if (ni >= 0) n = c.getString(ni);
                    if (si >= 0 && !c.isNull(si)) s = c.getLong(si);
                    if (mi >= 0 && !c.isNull(mi)) m = c.getLong(mi);
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.close();
            }
            this.name = n == null ? "file" : n;
            this.size = s;
            this.mtime = m;
            this.rel = relPath;
        }

        /** For folder expansion, where the tree query already returned metadata. */
        public FromUri(ContentResolver r, Uri u, String name, long size, String relPath, long mtime) {
            this.resolver = r;
            this.uri = u;
            this.name = name == null ? "file" : name;
            this.size = size;
            this.rel = relPath;
            this.mtime = mtime;
        }

        @Override public String name() { return name; }
        @Override public long size() { return size; }
        @Override public String displayPath() { return relPath(); }
        @Override public String relPath() { return rel == null ? name : rel; }
        @Override public long lastModified() { return mtime; }
        @Override public FileChannel openChannel() throws IOException {
            ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "r");
            if (pfd == null) throw new IOException("无法读取 " + name);
            FileInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
            return in.getChannel();
        }
        @Override public InputStream openStream() throws IOException {
            InputStream in = resolver.openInputStream(uri);
            if (in == null) throw new IOException("无法读取 " + name);
            return in;
        }
        public Uri uri() { return uri; }
    }

    /**
     * A file this process cannot read directly, streamed on demand from a
     * privileged shell (Root/ADB dd). Zero staging: bytes go from the
     * original inode to the socket, nothing is copied to app storage.
     * Size/mtime come from enumeration-time stat.
     */
    public static final class Privileged extends Source {
        private final PrivShell shell;
        private final String path;
        private final long size;
        private final long mtime;
        private final String rel;

        public Privileged(PrivShell shell, String path, long size, long mtime, String rel) {
            this.shell = shell;
            this.path = path;
            this.size = size;
            this.mtime = mtime;
            this.rel = rel;
        }

        @Override public String name() {
            int i = rel.lastIndexOf('/');
            return i < 0 ? rel : rel.substring(i + 1);
        }
        @Override public long size() { return size; }
        @Override public String displayPath() { return path; }
        @Override public String relPath() { return rel; }
        @Override public long lastModified() { return mtime; }
        /** No channel: the engine streams via {@link #openStreamRange}. */
        @Override public FileChannel openChannel() { return null; }
        @Override public InputStream openStream() throws IOException {
            return shell.openRange(path, 0, size);
        }
        @Override public InputStream openStreamRange(long offset, long len)
                throws IOException {
            return shell.openRange(path, offset, len);
        }
        public String path() { return path; }
    }

    /** In-memory source (app-bundle meta.json): the only "staging" left. */
    public static final class FromBytes extends Source {
        private final byte[] data;
        private final String rel;
        private final long mtime;

        public FromBytes(byte[] data, String rel, long mtime) {
            this.data = data == null ? new byte[0] : data;
            this.rel = rel;
            this.mtime = mtime;
        }

        @Override public String name() {
            int i = rel.lastIndexOf('/');
            return i < 0 ? rel : rel.substring(i + 1);
        }
        @Override public long size() { return data.length; }
        @Override public String displayPath() { return rel; }
        @Override public String relPath() { return rel; }
        @Override public long lastModified() { return mtime; }
        @Override public FileChannel openChannel() { return null; }
        @Override public InputStream openStream() {
            return new java.io.ByteArrayInputStream(data);
        }
        @Override public InputStream openStreamRange(long offset, long len) {
            int from = (int) Math.min(offset, data.length);
            int count = (int) Math.min(len, data.length - from);
            return new java.io.ByteArrayInputStream(data, from, Math.max(0, count));
        }
    }
}
