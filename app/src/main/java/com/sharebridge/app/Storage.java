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
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;

import java.io.File;

/**
 * Where received files go.
 *
 * Priority: per-transfer choice > global custom folder > Download/ShareBridge.
 *
 * Public folders (Download, or a folder picked via SAF) need "All files access"
 * on Android 11+. When that is not granted we transparently fall back to the
 * app-specific external dir and export into Download afterwards, so receiving
 * never fails because of a permission.
 */
public final class Storage {
    public static final String PREF_CUSTOM_DIR = "save_dir_global";
    public static final String DEFAULT_SUBDIR = "ShareBridge";

    private Storage() {}

    /** Public Download/ShareBridge path (the default destination). */
    public static File defaultDir() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                DEFAULT_SUBDIR);
    }

    /** App-private fallback used when public storage is not granted. */
    public static File fallbackDir(Context c) {
        File ext = c.getExternalFilesDir(null);
        return new File(ext == null ? c.getFilesDir() : ext, "received");
    }

    public static boolean hasAllFilesAccess(Context c) {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return c.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /** Global custom folder as a real path, or null when unset/unusable. */
    public static File globalCustom(Context c) {
        SharedPreferences p = c.getSharedPreferences("sharebridge", Context.MODE_PRIVATE);
        String path = p.getString(PREF_CUSTOM_DIR, null);
        return path == null || path.trim().isEmpty() ? null : new File(path);
    }

    public static void setGlobalCustom(Context c, String path) {
        SharedPreferences p = c.getSharedPreferences("sharebridge", Context.MODE_PRIVATE);
        if (path == null) p.edit().remove(PREF_CUSTOM_DIR).apply();
        else p.edit().putString(PREF_CUSTOM_DIR, path).apply();
    }

    /**
     * Resolves the destination for one receive operation.
     *
     * @param perTransfer folder chosen on the confirm screen, may be null
     * @param out         receives the user-visible logical path
     */
    public static File resolve(Context c, String perTransfer, File[] out) {
        File chosen = null;
        if (perTransfer != null && !perTransfer.trim().isEmpty()) chosen = new File(perTransfer);
        else chosen = globalCustom(c);
        boolean custom = chosen != null;
        if (!custom) chosen = defaultDir();

        File actual;
        if (hasAllFilesAccess(c)) {
            actual = chosen;
        } else {
            // Cannot write the public path: write fast into app storage and
            // export into Download when the transfer completes.
            actual = new File(fallbackDir(c), "tmp");
        }
        if (out != null && out.length > 0) out[0] = chosen;
        return actual;
    }

    /** Turns a SAF tree uri into a real filesystem path when it is on primary storage. */
    public static String pathFromTree(Uri uri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(uri);
            if (docId == null) return null;
            int colon = docId.indexOf(':');
            String volume = colon < 0 ? docId : docId.substring(0, colon);
            String rel = colon < 0 ? "" : docId.substring(colon + 1);
            if (!"primary".equalsIgnoreCase(volume)) return null;
            File base = Environment.getExternalStorageDirectory();
            return rel.isEmpty() ? base.getAbsolutePath() : new File(base, rel).getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }
}