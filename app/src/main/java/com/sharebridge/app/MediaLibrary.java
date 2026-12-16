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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/**
 * Pure logic for the system-media picker: category metadata, runtime
 * permission mapping and combination rules, recorder-directory detection,
 * photo/video merge ordering, kind filtering, preview navigation and
 * display formatting. Kept Android-free so it is host testable; the
 * MediaStore queries and preview views live in MainActivity.
 *
 * <p>Photos and videos share one picker ({@link Category#PHOTOS_VIDEOS}):
 * the two MediaStore collections are queried separately (so a denied
 * category is simply never queried) and merged newest-first here.
 */
public final class MediaLibrary {
    private MediaLibrary() {}

    public enum Category {
        RECORDINGS("系统录音", "RECORDINGS — AUDIO", "录音"),
        PHOTOS_VIDEOS("照片与视频", "PHOTOS & VIDEOS", "照片与视频");

        public final String label;
        public final String eyebrow;
        /** Short noun used inside sentences ("没有找到录音"). */
        public final String noun;

        Category(String label, String eyebrow, String noun) {
            this.label = label;
            this.eyebrow = eyebrow;
            this.noun = noun;
        }

        public boolean isVisual() { return this == PHOTOS_VIDEOS; }
        public boolean hasThumbnail() { return isVisual(); }
    }

    /** Media kind of one picker row; recordings rows have no kind. */
    public enum Kind {
        PHOTO("照片"),
        VIDEO("视频");

        public final String label;
        Kind(String label) { this.label = label; }
        public boolean hasDuration() { return this == VIDEO; }
    }

    /** Top-of-picker filter for the merged photo/video list. */
    public enum Filter {
        ALL("全部"),
        PHOTOS("照片"),
        VIDEOS("视频");

        public final String label;
        Filter(String label) { this.label = label; }

        public boolean matches(Kind kind) {
            if (this == ALL) return true;
            if (kind == null) return false;
            return this == PHOTOS ? kind == Kind.PHOTO : kind == Kind.VIDEO;
        }
    }

    /**
     * Runtime permissions to request for a category, in request order.
     * Empty when no runtime permission exists (API &lt; 23, where the
     * manifest declaration alone grants access). Android 13+ splits media
     * access per type, so the merged picker asks for images and video
     * together; older releases share READ_EXTERNAL_STORAGE.
     */
    public static String[] permissionsFor(Category category, int sdkInt) {
        if (sdkInt < 23) return new String[0];
        if (sdkInt >= 33) {
            if (category == Category.RECORDINGS) {
                return new String[]{"android.permission.READ_MEDIA_AUDIO"};
            }
            return new String[]{
                    "android.permission.READ_MEDIA_IMAGES",
                    "android.permission.READ_MEDIA_VIDEO"};
        }
        return new String[]{"android.permission.READ_EXTERNAL_STORAGE"};
    }

    /**
     * Android 14+ partial visual access: when the user grants only selected
     * photos/videos, MediaStore still returns those items. Returns the
     * partial-access permission for the visual category, else null.
     */
    public static String partialPermissionFor(Category category, int sdkInt) {
        if (sdkInt >= 34 && category.isVisual()) {
            return "android.permission.READ_MEDIA_VISUAL_USER_SELECTED";
        }
        return null;
    }

    /** Human name of the permission, for the denied-state explanation. */
    public static String permissionLabel(Category category, int sdkInt) {
        if (sdkInt >= 33) {
            return category == Category.RECORDINGS ? "音乐和音频" : "照片和视频";
        }
        return "存储";
    }

    /**
     * What the merged photo/video picker may read, given the grant state of
     * each permission. One denied category degrades to showing only the
     * granted one; Android 14 partial access shows the user-selected items
     * of both kinds; neither grant means the picker cannot open at all.
     */
    public static final class VisualAccess {
        public final boolean canImages;
        public final boolean canVideos;
        /** Only user-selected items are visible (Android 14 partial). */
        public final boolean partialOnly;

        VisualAccess(boolean canImages, boolean canVideos, boolean partialOnly) {
            this.canImages = canImages;
            this.canVideos = canVideos;
            this.partialOnly = partialOnly;
        }

        public boolean isNone() { return !canImages && !canVideos; }
        public boolean isFull() { return canImages && canVideos && !partialOnly; }

        public boolean canRead(Kind kind) {
            return kind == Kind.PHOTO ? canImages : canVideos;
        }

        /** Name of the kind that is hidden, or null when nothing is hidden. */
        public String missingLabel() {
            if (!canImages && !canVideos) return "照片与视频";
            if (!canImages) return "照片";
            if (!canVideos) return "视频";
            return null;
        }

        /**
         * Degraded-state notice for the picker, or null at full access.
         * The picker shows this verbatim so a missing category is never
         * silently absent.
         */
        public String degradedNotice() {
            if (partialOnly) {
                return "当前是部分授权：只显示你已选择的照片与视频。"
                        + "补充授权后可浏览全部照片与视频。";
            }
            String missing = missingLabel();
            if (missing == null) return null;
            String shown = canImages ? "照片" : "视频";
            return "未授予" + missing + "权限，下面只显示" + shown + "。"
                    + "补充授权后可同时浏览照片与视频。";
        }
    }

    /**
     * Combines the individual grants into a {@link VisualAccess}.
     * {@code legacyGranted} is READ_EXTERNAL_STORAGE (API 23-32);
     * {@code partialGranted} only counts on API 34+.
     */
    public static VisualAccess visualAccess(int sdkInt, boolean imagesGranted,
                                            boolean videosGranted,
                                            boolean partialGranted,
                                            boolean legacyGranted) {
        if (sdkInt < 23) return new VisualAccess(true, true, false);
        if (sdkInt < 33) return new VisualAccess(legacyGranted, legacyGranted, false);
        boolean partial = sdkInt >= 34 && partialGranted;
        boolean partialOnly = partial && !imagesGranted && !videosGranted;
        return new VisualAccess(imagesGranted || partial,
                videosGranted || partial, partialOnly);
    }

    /**
     * Newest-first ordering for merged rows: date descending, then id
     * descending, then key, so photo/video interleaving is deterministic
     * even for same-second items. Returns negative when A sorts first.
     */
    public static int compareNewestFirst(long dateA, long idA, String keyA,
                                         long dateB, long idB, String keyB) {
        if (dateA != dateB) return dateA > dateB ? -1 : 1;
        if (idA != idB) return idA > idB ? -1 : 1;
        String a = keyA == null ? "" : keyA;
        String b = keyB == null ? "" : keyB;
        return a.compareTo(b);
    }

    /**
     * Merges two already-sorted (or unsorted) row lists into one sorted
     * list, dropping duplicate keys (first occurrence wins). Used to fold
     * a freshly queried page into the loaded photo/video rows.
     */
    public static <T> List<T> mergeSorted(List<T> a, List<T> b,
                                          Comparator<? super T> cmp,
                                          Function<? super T, String> keyFn) {
        List<T> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (a != null) {
            for (T t : a) {
                if (seen.add(keyFn.apply(t))) out.add(t);
            }
        }
        if (b != null) {
            for (T t : b) {
                if (seen.add(keyFn.apply(t))) out.add(t);
            }
        }
        Collections.sort(out, cmp);
        return out;
    }

    // ------------------------------------------------------- preview logic

    /** Clamps a preview index into [0, size); -1 when the list is empty. */
    public static int clampPreviewIndex(int index, int size) {
        if (size <= 0) return -1;
        if (index < 0) return 0;
        return Math.min(index, size - 1);
    }

    /** Next preview index, clamped at the end (no wrap-around). */
    public static int previewNext(int index, int size) {
        return clampPreviewIndex(index + 1, size);
    }

    /** Previous preview index, clamped at the start (no wrap-around). */
    public static int previewPrev(int index, int size) {
        return clampPreviewIndex(index - 1, size);
    }

    /**
     * Index after a horizontal swipe, or the current index when the swipe
     * is too short / too vertical to count. Swiping left (dx &lt; 0) goes
     * to the next item, swiping right to the previous one.
     */
    public static int previewIndexForSwipe(int index, int size,
                                           float dx, float dy, float thresholdPx) {
        if (size <= 0) return -1;
        if (Math.abs(dx) < thresholdPx) return clampPreviewIndex(index, size);
        if (Math.abs(dy) > Math.abs(dx) * 0.7f) return clampPreviewIndex(index, size);
        return dx < 0 ? previewNext(index, size) : previewPrev(index, size);
    }

    /**
     * Power-of-two BitmapFactory sample size that keeps the decoded image
     * at least the requested size in both dimensions (so it still fills
     * the screen) while bounding memory for huge photos.
     */
    public static int sampleSizeFor(int srcW, int srcH, int reqW, int reqH) {
        if (srcW <= 0 || srcH <= 0 || reqW <= 0 || reqH <= 0) return 1;
        int sample = 1;
        while (srcW / (sample * 2) >= reqW && srcH / (sample * 2) >= reqH) {
            sample *= 2;
        }
        return sample;
    }

    /** Clamps a pinch-zoom multiplier into [min, max]. */
    public static float clampScale(float scale, float min, float max) {
        if (Float.isNaN(scale)) return min;
        return Math.max(min, Math.min(max, scale));
    }

    /** Double-tap toggles between fit (1x) and a readable zoom. */
    public static float doubleTapScale(float current, float zoomed, float max) {
        return current > 1.05f ? 1f : clampScale(zoomed, 1f, max);
    }

    /**
     * True when an audio row looks like a system-recorder file rather than
     * music: its relative path, legacy data path or bucket name points at a
     * recorder directory. Covers AOSP (Recordings/), MIUI/HyperOS
     * (MIUI/sound_recorder, Sounds/Recordings, Recordings) and common OEM
     * call-recording folders, in English and Chinese.
     */
    public static boolean isRecording(String relativePath, String dataPath,
                                      String bucketName) {
        return isRecordingPath(relativePath) || isRecordingPath(dataPath)
                || isRecordingBucket(bucketName);
    }

    public static boolean isRecordingPath(String path) {
        if (path == null) return false;
        String p = "/" + path.replace('\\', '/').toLowerCase(Locale.US) + "/";
        // Directory-segment matches (leading/trailing slashes added above).
        String[] segments = {
                "/recordings/", "/recording/", "/sound_recorder/",
                "/sound recorder/", "/voice_recorder/", "/voice recorder/",
                "/call_recording/", "/call_recordings/", "/callrecording/",
                "/recorder/", "/录音/", "/通话录音/", "/录音机/",
        };
        for (String s : segments) {
            if (p.contains(s)) return true;
        }
        // MIUI/HyperOS recorder trees whose leaf folder varies by version
        // (call_rec, app_rec, ...): the sound_recorder segment above covers
        // most, this covers renamed variants under MIUI/.
        if (p.contains("/miui/") && p.contains("record")) return true;
        // HyperOS also drops recordings under Sounds/ on some builds; only
        // trust it when the name itself says recording, so ringtones and
        // notification sounds in Sounds/ are not misfiled as recordings.
        if (p.contains("/sounds/") && (p.contains("record") || p.contains("录音"))) {
            return true;
        }
        return false;
    }

    public static boolean isRecordingBucket(String bucketName) {
        if (bucketName == null) return false;
        String b = bucketName.trim().toLowerCase(Locale.US);
        return b.equals("recordings") || b.equals("recording")
                || b.contains("sound_recorder") || b.contains("sound recorder")
                || b.contains("voice recorder") || b.contains("call recording")
                || b.contains("录音");
    }

    /** Clock-style duration: 0:07, 12:34, 1:02:03. Unknown (<=0) is "--:--". */
    public static String formatDuration(long durationMs) {
        if (durationMs <= 0) return "--:--";
        long totalSec = (durationMs + 500) / 1000;
        long h = totalSec / 3600;
        long m = (totalSec % 3600) / 60;
        long s = totalSec % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%d:%02d", m, s);
    }

    /** Case-insensitive substring match used by the picker search box. */
    public static boolean matches(String name, String bucketName, String filter) {
        if (filter == null || filter.trim().isEmpty()) return true;
        String f = filter.trim().toLowerCase(Locale.US);
        if (name != null && name.toLowerCase(Locale.US).contains(f)) return true;
        return bucketName != null && bucketName.toLowerCase(Locale.US).contains(f);
    }
}
