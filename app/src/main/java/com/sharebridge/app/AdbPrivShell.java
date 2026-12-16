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
import java.io.InputStream;
import java.io.OutputStream;

import io.github.muntashirakon.adb.AdbStream;

/**
 * ADB-mode {@link PrivShell}: resident {@code sh} channels over the
 * built-in wireless ADB connection (shell identity, uid 2000), pooled by
 * {@link ShellPool} exactly like Root. Text framing and dd range reads
 * are shared; only channel creation differs.
 */
public final class AdbPrivShell extends ShellPool {

    private final AdbShellManager manager;

    public AdbPrivShell(AdbShellManager manager) {
        this.manager = manager;
    }

    @Override protected Channel createChannel() throws IOException {
        final AdbStream stream;
        try {
            stream = manager.openShellStream();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage());
        }
        return new Channel() {
            @Override public InputStream input() { return stream.openInputStream(); }
            @Override public OutputStream output() { return stream.openOutputStream(); }
            @Override public void destroy() {
                try { stream.close(); } catch (Exception ignored) { }
            }
        };
    }

    @Override protected String poolName() { return "ADB"; }
}
