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

/**
 * Root {@link PrivShell}: resident {@code su -c sh} processes from
 * {@link ShellPool}. Authorization probing stays in {@link RootShell}
 * (explicit user action only); this class assumes the user already picked
 * Root mode and granted su.
 */
public final class RootPrivShell extends ShellPool {

    @Override protected Channel createChannel() throws IOException {
        final Process proc;
        try {
            proc = new ProcessBuilder("su", "-c", "sh").start();
        } catch (IOException e) {
            throw new IOException("未找到 su: " + e.getMessage());
        }
        // Drain stderr so a chatty su cannot block on a full pipe; the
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
        }, "root-shell-stderr");
        errDrain.setDaemon(true);
        errDrain.start();
        return processChannel(proc);
    }

    @Override protected String poolName() { return "Root"; }
}
