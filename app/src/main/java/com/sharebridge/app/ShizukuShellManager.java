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
import android.content.Intent;
import android.content.pm.PackageManager;

import java.io.IOException;

import rikka.shizuku.Shizuku;

/**
 * External Shizuku as the ADB-mode shell source (alternative to the
 * built-in wireless debugging pairing). Shizuku itself is started by the
 * user (via wireless debugging or Root); ShareBridge only asks it for
 * permission and spawns resident {@code sh} processes through it.
 *
 * Identity depends on how Shizuku was started: uid 2000 (shell) via ADB,
 * uid 0 (root) via Root. The uid is surfaced to the capability matrix -
 * uid 0 unlocks Root-level features inside ADB mode.
 *
 * Based on the official Shizuku API 13.0.0, vendored in libs/ (see
 * libs/LICENSES.txt; 13.1 removed {@code Shizuku.newProcess} from the
 * client API, which the resident-shell pool needs).
 */
public final class ShizukuShellManager {

    public enum Status {
        /** Shizuku app (moe.shizuku.privileged.api) is not installed. */
        NOT_INSTALLED,
        /** Installed but its server is not running (binder dead/absent). */
        NOT_RUNNING,
        /** Running, but ShareBridge has not been granted permission. */
        UNAUTHORIZED,
        /** Running and granted; shell processes can be spawned. */
        GRANTED
    }

    public static final String MANAGER_PACKAGE = "moe.shizuku.privileged.api";
    /** Request code handed to Shizuku.requestPermission. */
    public static final int REQUEST_CODE = 0x5B01;

    private final Context context;
    /** Last known Shizuku uid; -1 unknown. Updated on status checks. */
    private volatile int cachedUid = -1;

    public ShizukuShellManager(Context context) {
        this.context = context.getApplicationContext();
    }

    public boolean isInstalled() {
        try {
            context.getPackageManager().getPackageInfo(MANAGER_PACKAGE, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Binder liveness; never throws (dead binder = not running). */
    public boolean isRunning() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    public Status status() {
        if (!isInstalled()) {
            cachedUid = -1;
            return Status.NOT_INSTALLED;
        }
        if (!isRunning()) {
            cachedUid = -1;
            return Status.NOT_RUNNING;
        }
        try {
            cachedUid = Shizuku.getUid();
        } catch (Throwable t) {
            cachedUid = -1;
        }
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                    ? Status.GRANTED : Status.UNAUTHORIZED;
        } catch (Throwable t) {
            return Status.UNAUTHORIZED;
        }
    }

    /** Shizuku uid (2000 shell / 0 root), or -1 when unknown/not running. */
    public int uid() {
        if (isRunning()) {
            try {
                cachedUid = Shizuku.getUid();
            } catch (Throwable t) {
                cachedUid = -1;
            }
        } else {
            cachedUid = -1;
        }
        return cachedUid;
    }

    /** Last uid seen by a status check, without touching the binder. */
    public int cachedUid() {
        return cachedUid;
    }

    public String describe() {
        switch (status()) {
            case NOT_INSTALLED:
                return "外置 Shizuku：未安装 Shizuku（可切回内置无线调试）";
            case NOT_RUNNING:
                return "外置 Shizuku：已安装但未运行（打开 Shizuku 启动服务）";
            case UNAUTHORIZED:
                return "外置 Shizuku：运行中，未授权（uid=" + cachedUid + "）";
            default:
                return cachedUid == 0
                        ? "外置 Shizuku：已授权（uid=0，Root 级能力）"
                        : "外置 Shizuku：已授权（shell 身份 uid=" + cachedUid + "）";
        }
    }

    /**
     * Asks Shizuku for permission (system dialog from Shizuku itself).
     * Result arrives via OnRequestPermissionResultListener. Returns an
     * error message when the request cannot even be shown, else null.
     */
    public String requestPermission() {
        Status st = status();
        if (st == Status.NOT_INSTALLED) return "未安装 Shizuku，请先安装或切回内置无线调试";
        if (st == Status.NOT_RUNNING) return "Shizuku 未运行，请先打开 Shizuku 启动服务";
        if (st == Status.GRANTED) return null;
        try {
            Shizuku.requestPermission(REQUEST_CODE);
            return null;
        } catch (Throwable t) {
            return "Shizuku 授权请求失败：" + t.getMessage();
        }
    }

    /** Opens the Shizuku app; false when it is not installed/launchable. */
    public boolean openShizuku() {
        try {
            Intent intent = context.getPackageManager()
                    .getLaunchIntentForPackage(MANAGER_PACKAGE);
            if (intent == null) return false;
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Verifies Shizuku is usable for spawning shells; throws with a
     * user-actionable message otherwise. Never silently downgrades.
     */
    public void ensureReady() throws IOException {
        switch (status()) {
            case GRANTED:
                return;
            case NOT_INSTALLED:
                throw new IOException("ADB 来源为外置 Shizuku，但未安装 Shizuku"
                        + "（请安装 Shizuku，或在设置里切回内置无线调试）");
            case NOT_RUNNING:
                throw new IOException("Shizuku 未运行（请打开 Shizuku 启动服务，"
                        + "或切回内置无线调试）");
            default:
                throw new IOException("Shizuku 未授权（请在 ADB 状态区点「请求 Shizuku 授权」）");
        }
    }
}
