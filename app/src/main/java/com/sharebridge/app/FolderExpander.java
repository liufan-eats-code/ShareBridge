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
import android.provider.DocumentsContract;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Expands a picked folder into flat {@link Source}s with relative paths,
 * plus the list of empty directories (which no file entry would recreate).
 *
 * Limits keep a stray pick of "/" or a symlink loop from wedging the app:
 * depth 64, 200000 files, symlinks escaping the root are skipped and
 * already-visited canonical directories are never re-entered.
 */
public final class FolderExpander {

    public static final int MAX_DEPTH = 64;
    public static final int MAX_FILES = 200000;

    public static final class Result {
        public final List<Source> sources = new ArrayList<>();
        /** Relative paths of empty directories, root folder name included. */
        public final List<String> emptyDirs = new ArrayList<>();
        public int skipped = 0;
        public boolean truncated = false;
    }

    private FolderExpander() {}

    // ------------------------------------------------------------ plain files

    /** Expands a file or directory; rel paths start with the root's name. */
    public static Result expandFile(File root) throws IOException {
        return expandFile(root, root.getName());
    }

    /**
     * Like {@link #expandFile(File)} but the relative root segment is
     * {@code relRootName} (used for Root staging, where the staged copy may
     * live under a different name than the original path).
     */
    public static Result expandFile(File root, String relRootName) throws IOException {
        Result r = new Result();
        if (root.isFile()) {
            r.sources.add(new Source.FromFile(root, root.getAbsolutePath(), relRootName));
            return r;
        }
        if (!root.isDirectory()) throw new IOException("路径不存在或不可读: " + root.getAbsolutePath());
        String rootCanon = root.getCanonicalPath();
        Set<String> visited = new HashSet<>();
        visited.add(rootCanon);
        walkFile(root, relRootName, 0, rootCanon, visited, r);
        return r;
    }

    private static void walkFile(File dir, String rel, int depth, String rootCanon,
                                 Set<String> visited, Result r) {
        if (depth > MAX_DEPTH) { r.skipped++; return; }
        File[] kids = dir.listFiles();
        if (kids == null) { r.skipped++; return; }
        if (kids.length == 0) { r.emptyDirs.add(rel); return; }
        Arrays.sort(kids, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        for (File k : kids) {
            if (r.sources.size() >= MAX_FILES) { r.truncated = true; r.skipped++; continue; }
            String childRel = rel + "/" + k.getName();
            String canon;
            try {
                canon = k.getCanonicalPath();
            } catch (IOException e) {
                r.skipped++;
                continue;
            }
            // Do not follow symlinks that escape the picked root.
            if (!canon.equals(rootCanon) && !canon.startsWith(rootCanon + File.separator)) {
                r.skipped++;
                continue;
            }
            if (k.isDirectory()) {
                if (!visited.add(canon)) { r.skipped++; continue; } // symlink loop
                walkFile(k, childRel, depth + 1, rootCanon, visited, r);
            } else if (k.isFile()) {
                r.sources.add(new Source.FromFile(k, k.getAbsolutePath(), childRel));
            } else {
                r.skipped++; // fifo/socket/device: not transferable
            }
        }
    }

    // ------------------------------------------------------------------- SAF

    /**
     * Expands a SAF tree Uri (ACTION_OPEN_DOCUMENT_TREE result). Relative
     * paths are prefixed with the root folder's display name. All
     * DocumentsContract tree APIs used here exist since API 21 (minSdk).
     */
    public static Result expandTree(ContentResolver resolver, Uri treeUri) throws IOException {
        Result r = new Result();
        String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
        String rootName = queryDisplayName(resolver,
                DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId));
        if (rootName == null || rootName.isEmpty()) rootName = "folder";
        Set<String> visited = new HashSet<>();
        visited.add(rootDocId);
        walkTree(resolver, treeUri, rootDocId, rootName, 0, visited, r);
        return r;
    }

    private static String queryDisplayName(ContentResolver resolver, Uri docUri) {
        Cursor c = null;
        try {
            c = resolver.query(docUri,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return null;
    }

    private static void walkTree(ContentResolver resolver, Uri treeUri, String docId, String rel,
                                 int depth, Set<String> visited, Result r) {
        if (depth > MAX_DEPTH) { r.skipped++; return; }
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        Cursor c = null;
        int seen = 0;
        try {
            c = resolver.query(children, new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null);
            if (c == null) { r.skipped++; return; }
            // Collect first, sort by name, then recurse: cursor order is
            // provider-defined and recursion while iterating is fragile.
            List<String[]> rows = new ArrayList<>();
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                long size = c.isNull(3) ? 0 : c.getLong(3);
                long mtime = c.isNull(4) ? 0 : c.getLong(4);
                if (id == null || name == null) { r.skipped++; continue; }
                rows.add(new String[]{id, name, mime, String.valueOf(size), String.valueOf(mtime)});
            }
            java.util.Collections.sort(rows, new Comparator<String[]>() {
                @Override public int compare(String[] a, String[] b) {
                    return a[1].compareToIgnoreCase(b[1]);
                }
            });
            for (String[] row : rows) {
                seen++;
                if (r.sources.size() >= MAX_FILES) { r.truncated = true; r.skipped++; continue; }
                String childRel = rel + "/" + row[1];
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(row[2])) {
                    if (!visited.add(row[0])) { r.skipped++; continue; }
                    walkTree(resolver, treeUri, row[0], childRel, depth + 1, visited, r);
                } else {
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, row[0]);
                    r.sources.add(new Source.FromUri(resolver, docUri, row[1],
                            parseLong(row[3]), childRel, parseLong(row[4])));
                }
            }
        } catch (Exception e) {
            r.skipped++;
            return;
        } finally {
            if (c != null) c.close();
        }
        if (seen == 0) r.emptyDirs.add(rel);
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return 0; }
    }
}
