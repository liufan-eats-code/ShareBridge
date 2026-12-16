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

import java.io.IOException;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;

/**
 * ADB-mode {@link PrivShell} backed by external Shizuku: resident
 * {@code sh} processes spawned through {@code Shizuku.newProcess}
 * (shell uid 2000, or root uid 0 when Shizuku runs via Root), pooled by
 * {@link ShellPool} exactly like Root and built-in ADB. Text framing and
 * dd range reads are shared; only channel creation differs.
 */
public final class ShizukuPrivShell extends ShellPool {

    private final ShizukuShellManager manager;

    public ShizukuPrivShell(ShizukuShellManager manager) {
        this.manager = manager;
    }

    @Override protected Channel createChannel() throws IOException {
        manager.ensureReady();
        final ShizukuRemoteProcess proc;
        try {
            proc = Shizuku.newProcess(new String[]{"sh"}, null, null);
        } catch (Throwable t) {
            throw new IOException("Shizuku 启动 shell 失败：" + t.getMessage()
                    + "（确认 Shizuku 正在运行且已授权）");
        }
        if (proc == null) {
            throw new IOException("Shizuku 启动 shell 失败：newProcess 返回空");
        }
        // Drain stderr so a chatty shell cannot block on a full pipe; the
        // pool's init command merges shell stderr into the framed stream.
        Thread errDrain = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    java.io.InputStream err = proc.getErrorStream();
                    byte[] chunk = new byte[8192];
                    while (err.read(chunk) > 0) { /* discard */ }
                } catch (Exception ignored) {
                }
            }
        }, "shizuku-shell-stderr");
        errDrain.setDaemon(true);
        errDrain.start();
        return processChannel(proc);
    }

    @Override protected String poolName() { return "Shizuku"; }
}
