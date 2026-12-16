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

import java.util.Locale;

/**
 * Pure logic for the system-media picker (recordings / photos / videos):
 * category metadata, runtime-permission mapping, recorder-directory
 * detection and display formatting. Kept Android-free so it is host
 * testable; the MediaStore queries live in MainActivity.
 */
public final class MediaLibrary {
    private MediaLibrary() {}

    public enum Category {
        RECORDINGS("系统录音", "RECORDINGS — AUDIO", "录音"),
        PHOTOS("照片", "PHOTOS — IMAGES", "照片"),
        VIDEOS("视频", "VIDEOS", "视频");

        public final String label;
        public final String eyebrow;
        /** Short noun used inside sentences ("没有找到录音"). */
        public final String noun;

        Category(String label, String eyebrow, String noun) {
            this.label = label;
            this.eyebrow = eyebrow;
            this.noun = noun;
        }

        public boolean hasDuration() { return this != PHOTOS; }
        public boolean hasThumbnail() { return this != RECORDINGS; }
    }

    /**
     * The single runtime permission this category needs on the given API
     * level, or null when no runtime permission exists (API &lt; 23, where
     * the manifest declaration alone grants access). Android 13+ splits
     * media access per type; older releases share READ_EXTERNAL_STORAGE.
     */
    public static String permissionFor(Category category, int sdkInt) {
        if (sdkInt < 23) return null;
        if (sdkInt >= 33) {
            switch (category) {
                case RECORDINGS: return "android.permission.READ_MEDIA_AUDIO";
                case PHOTOS: return "android.permission.READ_MEDIA_IMAGES";
                case VIDEOS: return "android.permission.READ_MEDIA_VIDEO";
                default: return null;
            }
        }
        return "android.permission.READ_EXTERNAL_STORAGE";
    }

    /**
     * Android 14+ partial visual access: when the user grants only selected
     * photos/videos, MediaStore still returns those items. Returns the
     * partial-access permission for visual categories, else null.
     */
    public static String partialPermissionFor(Category category, int sdkInt) {
        if (sdkInt >= 34 && category != Category.RECORDINGS) {
            return "android.permission.READ_MEDIA_VISUAL_USER_SELECTED";
        }
        return null;
    }

    /** Human name of the permission, for the denied-state explanation. */
    public static String permissionLabel(Category category, int sdkInt) {
        if (sdkInt >= 33) {
            switch (category) {
                case RECORDINGS: return "音乐和音频";
                case PHOTOS: return "照片和视频";
                case VIDEOS: return "照片和视频";
                default: return "媒体";
            }
        }
        return "存储";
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
