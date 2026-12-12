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
 */
public abstract class Source {
    public abstract String name();
    public abstract long size();
    public abstract String displayPath();

    /** Opens a channel positioned at 0; caller must close it. */
    public abstract FileChannel openChannel() throws IOException;

    /** Plain stream fallback for fds that cannot be randomly accessed. */
    public abstract InputStream openStream() throws IOException;

    public static final class FromFile extends Source {
        private final File file;
        private final String display;
        public FromFile(File f, String displayPath) {
            this.file = f;
            this.display = displayPath;
        }
        @Override public String name() { return file.getName(); }
        @Override public long size() { return file.length(); }
        @Override public String displayPath() { return display; }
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
        public FromUri(ContentResolver r, Uri u) {
            this.resolver = r;
            this.uri = u;
            String n = "file";
            long s = 0;
            Cursor c = null;
            try {
                c = r.query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null);
                if (c != null && c.moveToFirst()) {
                    int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int si = c.getColumnIndex(OpenableColumns.SIZE);
                    if (ni >= 0) n = c.getString(ni);
                    if (si >= 0 && !c.isNull(si)) s = c.getLong(si);
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.close();
            }
            this.name = n == null ? "file" : n;
            this.size = s;
        }
        @Override public String name() { return name; }
        @Override public long size() { return size; }
        @Override public String displayPath() { return name; }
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
}