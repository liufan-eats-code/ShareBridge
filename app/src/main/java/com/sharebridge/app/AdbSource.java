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

/**
 * Where the ADB privilege mode gets its shell from. Device-level choice
 * (pref {@code adb_source}), shared by sending and receiving - unlike the
 * privilege mode itself, which is picked per direction.
 *
 * <ul>
 *   <li>{@link #BUILTIN} - built-in wireless debugging pairing
 *       (Android 11+, libadb-android); shell identity uid 2000.</li>
 *   <li>{@link #SHIZUKU} - external Shizuku app; uid 2000 when Shizuku
 *       runs via ADB, uid 0 when it runs via Root - and uid 0 unlocks
 *       Root-level capabilities inside ADB mode.</li>
 * </ul>
 *
 * Pure Java: host-testable.
 */
public enum AdbSource {
    BUILTIN("builtin", "内置无线调试"),
    SHIZUKU("shizuku", "外置 Shizuku");

    public final String prefValue;
    public final String label;

    AdbSource(String prefValue, String label) {
        this.prefValue = prefValue;
        this.label = label;
    }

    public static AdbSource fromPref(String v) {
        if (v != null) {
            for (AdbSource s : values()) {
                if (s.prefValue.equals(v)) return s;
            }
        }
        return BUILTIN;
    }

    /**
     * Effective capability level for a mode under this ADB source.
     * {@code shizukuUid} is the uid Shizuku reports (2000 shell, 0 root,
     * -1 unknown/not ready); it only matters for ADB+SHIZUKU. Unknown is
     * treated as shell for UI scope text - actual use is still gated on
     * Shizuku being granted, so nothing is silently upgraded.
     */
    public static int levelFor(PrivilegeMode mode, AdbSource source, int shizukuUid) {
        if (mode == null) return 0;
        switch (mode) {
            case ROOT:
                return 2;
            case ADB:
                return source == SHIZUKU && shizukuUid == 0 ? 2 : 1;
            default:
                return 0;
        }
    }

    /** True when ADB mode is running at Root level via Shizuku uid 0. */
    public static boolean isShizukuRoot(PrivilegeMode mode, AdbSource source,
                                        int shizukuUid) {
        return mode == PrivilegeMode.ADB && source == SHIZUKU && shizukuUid == 0;
    }
}
