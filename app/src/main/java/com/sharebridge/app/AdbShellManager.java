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
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.concurrent.TimeUnit;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbStream;
import io.github.muntashirakon.adb.android.AdbMdns;

/**
 * Built-in wireless ADB (Android 11+ wireless debugging), no Shizuku or
 * computer needed after the one-time pairing: pair once with the 6-digit
 * code from system settings, then reconnect to the local adbd over
 * 127.0.0.1 whenever wireless debugging is on. Based on libadb-android
 * 3.1.1 (vendored in libs/, see libs/LICENSES.txt).
 *
 * The RSA identity lives in app-private storage only and never leaves the
 * device; the pairing code is used once and never stored. Only the local
 * adbd (127.0.0.1) is ever contacted - mDNS is used solely to learn the
 * current pairing/connect ports, which change every time.
 */
public final class AdbShellManager {

    public enum Status {
        /** Android < 11: no wireless debugging. */
        UNSUPPORTED,
        /** Never paired (or pairing lost). */
        UNPAIRED,
        /** Paired before, not currently connected. */
        PAIRED_DISCONNECTED,
        /** Connected to local adbd as shell. */
        CONNECTED
    }

    private final Context context;
    private final SharedPreferences prefs;
    private ConnectionManager manager;
    private PrivateKey privateKey;
    private Certificate certificate;

    public AdbShellManager(Context context, SharedPreferences prefs) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
    }

    public static boolean supported() {
        return Build.VERSION.SDK_INT >= 30; // Android 11 wireless debugging
    }

    public synchronized Status status() {
        if (!supported()) return Status.UNSUPPORTED;
        if (manager != null && manager.isConnected()) return Status.CONNECTED;
        return prefs.getBoolean("adb_paired", false)
                ? Status.PAIRED_DISCONNECTED : Status.UNPAIRED;
    }

    public String describe() {
        switch (status()) {
            case UNSUPPORTED: return "内置 ADB 需要 Android 11 以上（无线调试）";
            case UNPAIRED: return "内置 ADB：未配对（在无线调试里用配对码配对一次）";
            case PAIRED_DISCONNECTED: return "内置 ADB：已配对，未连接（开启无线调试后一键连接）";
            default: return "内置 ADB：已连接（shell 身份 uid=2000）";
        }
    }

    // ------------------------------------------------------------ identity

    private File adbDir() {
        File dir = new File(context.getFilesDir(), "adb");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    /** Loads the stored RSA identity, generating it on first use. */
    private synchronized void ensureIdentity() throws Exception {
        if (privateKey != null && certificate != null) return;
        File keyFile = new File(adbDir(), "key.pkcs8");
        File certFile = new File(adbDir(), "cert.der");
        if (keyFile.isFile() && certFile.isFile()) {
            try {
                byte[] keyBytes = readAll(keyFile);
                privateKey = KeyFactory.getInstance("RSA")
                        .generatePrivate(new PKCS8EncodedKeySpec(keyBytes));
                certificate = AdbCertGen.parse(readAll(certFile));
                return;
            } catch (Exception e) {
                // Corrupt identity: regenerate and require re-pairing.
                prefs.edit().putBoolean("adb_paired", false).apply();
            }
        }
        KeyPair pair = AdbCertGen.generateKeyPair();
        byte[] certDer = AdbCertGen.selfSignedDer(pair.getPublic(), pair.getPrivate());
        writePrivate(keyFile, pair.getPrivate().getEncoded());
        writePrivate(certFile, certDer);
        privateKey = pair.getPrivate();
        certificate = AdbCertGen.parse(certDer);
    }

    private static byte[] readAll(File f) throws IOException {
        InputStream in = new FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static void writePrivate(File f, byte[] data) throws IOException {
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(data);
        } finally {
            out.close();
        }
        // App-private dir already; tighten anyway (best effort).
        f.setReadable(false, false);
        f.setReadable(true, true);
        f.setWritable(false, false);
        f.setWritable(true, true);
    }

    private synchronized ConnectionManager manager() throws Exception {
        ensureIdentity();
        if (manager == null) {
            manager = new ConnectionManager();
            manager.setHostAddress("127.0.0.1");
            manager.setApi(Build.VERSION.SDK_INT);
            manager.setTimeout(15, TimeUnit.SECONDS);
        }
        return manager;
    }

    private final class ConnectionManager extends AbsAdbConnectionManager {
        @Override protected PrivateKey getPrivateKey() { return privateKey; }
        @Override protected Certificate getCertificate() { return certificate; }
        @Override protected String getDeviceName() { return "ShareBridge"; }
    }

    // -------------------------------------------------------- pair/connect

    /**
     * Pairs with local adbd using the code+port shown in wireless debugging
     * settings. The code is used once and never stored.
     */
    public synchronized boolean pair(int port, String code) throws Exception {
        if (!supported()) throw new IOException("内置 ADB 需要 Android 11 以上");
        boolean ok = manager().pair("127.0.0.1", port, code);
        if (ok) prefs.edit().putBoolean("adb_paired", true).apply();
        AppLog.i("adb", "内置无线调试配对" + (ok ? "成功" : "失败"));
        return ok;
    }

    /** Connects to a known connect port on local adbd. */
    public synchronized boolean connect(int port) throws Exception {
        if (!supported()) throw new IOException("内置 ADB 需要 Android 11 以上");
        ConnectionManager m = manager();
        if (m.isConnected()) return true;
        boolean ok = m.connect("127.0.0.1", port);
        if (ok) prefs.edit().putBoolean("adb_paired", true).apply();
        AppLog.i("adb", "内置 ADB 连接" + (ok ? "成功" : "失败"));
        return ok;
    }

    /**
     * One-tap reconnect: discovers the current TLS connect port via mDNS
     * (libadb's connectTls) and connects to 127.0.0.1.
     */
    public synchronized boolean autoConnect() throws Exception {
        if (!supported()) throw new IOException("内置 ADB 需要 Android 11 以上");
        ConnectionManager m = manager();
        if (m.isConnected()) return true;
        boolean ok = m.connectTls(context, 15000);
        if (ok) prefs.edit().putBoolean("adb_paired", true).apply();
        AppLog.i("adb", "内置 ADB 自动连接（mDNS）" + (ok ? "成功" : "失败"));
        return ok;
    }

    /** Ensures a live connection, reconnecting via mDNS when needed. */
    public synchronized void ensureConnected() throws Exception {
        if (status() == Status.CONNECTED) return;
        if (!supported()) throw new IOException("内置 ADB 需要 Android 11 以上（无线调试）");
        boolean ok;
        try {
            ok = autoConnect();
        } catch (Exception e) {
            throw new IOException("内置 ADB 连接失败：" + e.getMessage()
                    + "（请确认无线调试已开启；未配对先配对一次）");
        }
        if (!ok) {
            throw new IOException("内置 ADB 连接失败：没发现本机 adbd"
                    + "（请开启无线调试；未配对先配对一次）");
        }
    }

    public synchronized void disconnect() {
        if (manager != null) {
            try { manager.disconnect(); } catch (Exception ignored) { }
        }
    }

    /**
     * Opens a resident shell channel. {@code exec:sh} is the binary-safe
     * service (no pty echo/CR mangling of dd payloads); falls back to
     * {@code shell:sh} on adbd builds without exec.
     */
    public AdbStream openShellStream() throws Exception {
        ensureConnected();
        ConnectionManager m = manager();
        try {
            return m.openStream("exec:sh");
        } catch (Exception e) {
            // Connection may have died while idle: reconnect once, retry.
            disconnect();
            ensureConnected();
            try {
                return manager().openStream("exec:sh");
            } catch (Exception e2) {
                return manager().openStream("shell:sh");
            }
        }
    }

    // ------------------------------------------------------------ mDNS

    public interface PortListener {
        void onPort(int port);
    }

    /**
     * Discovers the current pairing or connect port via mDNS. The port is
     * reported for use against 127.0.0.1 only. Returns a handle to stop.
     */
    public AdbMdns discoverPort(boolean pairing, final PortListener listener) {
        String type = pairing
                ? AdbMdns.SERVICE_TYPE_TLS_PAIRING
                : AdbMdns.SERVICE_TYPE_TLS_CONNECT;
        AdbMdns mdns = new AdbMdns(context, type,
                new AdbMdns.OnAdbDaemonDiscoveredListener() {
                    @Override public void onPortChanged(java.net.InetAddress address,
                                                        int port) {
                        if (port > 0) listener.onPort(port);
                    }
                });
        mdns.start();
        return mdns;
    }
}
