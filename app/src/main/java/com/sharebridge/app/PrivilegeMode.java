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
 * User-chosen privilege level, picked independently for sending and for
 * receiving (prefs {@code send_privilege} / {@code recv_privilege}).
 *
 * <ul>
 *   <li>{@link #NORMAL} - plain app permissions only. Never pops su/Shizuku.</li>
 *   <li>{@link #ADB} - shell identity (uid 2000) via built-in wireless
 *       debugging pairing or external Shizuku (see {@link AdbSource});
 *       Shizuku running as Root (uid 0) lifts this to Root level.</li>
 *   <li>{@link #ROOT} - su, uid 0.</li>
 * </ul>
 *
 * Capability checks take an <em>effective level</em> (0 normal, 1 shell,
 * 2 root). Pure Java: host-testable.
 */
public enum PrivilegeMode {
    NORMAL("normal", "普通"),
    ADB("adb", "ADB"),
    ROOT("root", "Root");

    public final String prefValue;
    public final String label;

    PrivilegeMode(String prefValue, String label) {
        this.prefValue = prefValue;
        this.label = label;
    }

    public static PrivilegeMode fromPref(String v) {
        if (v != null) {
            for (PrivilegeMode m : values()) {
                if (m.prefValue.equals(v)) return m;
            }
        }
        return NORMAL;
    }

    /** Effective capability level: 0 normal, 1 shell (ADB), 2 root. */
    public int effectiveLevel() {
        return effectiveLevel(AdbSource.BUILTIN, -1);
    }

    /**
     * Effective level under an ADB source; Shizuku uid 0 counts as Root.
     * See {@link AdbSource#levelFor}.
     */
    public int effectiveLevel(AdbSource source, int shizukuUid) {
        return AdbSource.levelFor(this, source, shizukuUid);
    }

    // --------------------------------------------------------- capabilities

    /** Privileged file browser + manual absolute paths (send side). */
    public static boolean canBrowse(int level) { return level >= 1; }

    /** am force-stop before packing / around restore. */
    public static boolean canForceStop(int level) { return level >= 1; }

    /** Silent pm install (shell/root) instead of the system installer UI. */
    public static boolean canSilentInstall(int level) { return level >= 1; }

    /** chown + restorecon after restore (root only). */
    public static boolean canFixOwnership(int level) { return level >= 2; }

    /**
     * Whether an app-bundle data directory may be read on the sender /
     * restored on the receiver at this level. External dirs need shell;
     * internal/user_de need root. In NORMAL mode external dirs may still be
     * included when this process can actually read them - that is a runtime
     * readability check, not a capability grant, so it returns false here.
     */
    public static boolean canAccessBundleDir(int level, String dirName) {
        if ("internal-data".equals(dirName) || "user-de".equals(dirName)) {
            return level >= 2;
        }
        if ("obb".equals(dirName) || "external-data".equals(dirName)
                || "media".equals(dirName)) {
            return level >= 1;
        }
        return false;
    }

    /** Bundle dirs that exist but this level cannot touch (for reporting). */
    public static boolean isInternalBundleDir(String dirName) {
        return "internal-data".equals(dirName) || "user-de".equals(dirName);
    }

    /** Preset Root receive directory: Root mode only, by design. */
    public boolean canRootReceiveDir() { return this == ROOT; }

    // ------------------------------------------------------------ UI text

    public String sendDescription() {
        return sendDescription(AdbSource.BUILTIN, -1);
    }

    public String sendDescription(AdbSource source, int shizukuUid) {
        switch (this) {
            case ADB:
                if (AdbSource.isShizukuRoot(this, source, shizukuUid)) {
                    return "经外置 Shizuku 以 Root 身份（uid=0）直读发送（零暂存）："
                            + "可浏览全机，应用全数据含内部数据。";
                }
                return "经" + (source == AdbSource.SHIZUKU ? "外置 Shizuku" : "内置无线调试")
                        + "以 shell 身份直读发送（零暂存）：可浏览 shell 可读范围，"
                        + "应用传输含 APK + obb + Android/data + media，不含内部数据（/data/user/0）。";
            case ROOT:
                return "经 su 以 Root 直读发送（零暂存）：可浏览全机，应用全数据含内部数据。";
            default:
                return "普通权限：文件/文件夹选择；应用传输仅安装包（外部数据目录恰好可读时一并带上），"
                        + "内部数据需要 ADB/Root。";
        }
    }

    public String receiveDescription() {
        return receiveDescription(AdbSource.BUILTIN, -1);
    }

    public String receiveDescription(AdbSource source, int shizukuUid) {
        switch (this) {
            case ADB:
                if (AdbSource.isShizukuRoot(this, source, shizukuUid)) {
                    return "经外置 Shizuku 以 Root 身份（uid=0）逐个静默安装应用，"
                            + "装好立即把全部数据目录放到对应位置"
                            + "（修正属主与 SELinux，覆盖前备份）。";
                }
                return "经" + (source == AdbSource.SHIZUKU ? "外置 Shizuku" : "内置无线调试")
                        + "逐个静默安装应用，装好立即把 obb / Android/data / media "
                        + "放到对应位置；内部数据放不了，保留在暂存目录并报告路径。";
            case ROOT:
                return "Root 逐个静默安装应用，装好立即把全部数据目录放到对应位置"
                        + "（修正属主与 SELinux，覆盖前备份）；可启用预设 Root 接收目录。";
            default:
                return "普通保存；应用包逐个用系统安装器确认安装，授予「所有文件访问」后"
                        + "装好立即把 obb / Android/data / media 放到对应位置；"
                        + "内部数据需 Root 或 Shizuku uid0。";
        }
    }

    /** Short capability line for the app picker header. */
    public String appTransferScope() {
        return appTransferScope(effectiveLevel());
    }

    public static String appTransferScope(int level) {
        if (level >= 2) return "安装包 + 全部数据目录（含 /data/user/0 内部数据）";
        if (level == 1) return "安装包 + obb / Android/data / media（不含内部数据）";
        return "仅安装包（外部数据目录可读时一并带上）";
    }
}
