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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/** Small helpers: formatting, path escaping, hashing, addresses. */
public final class Fmt {
    private Fmt() {}

    public static String bytes(long b) {
        if (b < 1024) return b + " B";
        double v = b;
        String[] u = {"KB", "MB", "GB", "TB"};
        int i = -1;
        while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
        if (v >= 100) return String.format(Locale.US, "%.0f %s", v, u[i]);
        if (v >= 10) return String.format(Locale.US, "%.1f %s", v, u[i]);
        return String.format(Locale.US, "%.2f %s", v, u[i]);
    }

    public static String speed(double bytesPerSec) {
        if (bytesPerSec < 1) return "0 B/s";
        return bytes(bytesPerSec <= 0 ? 0 : (long) bytesPerSec) + "/s";
    }

    public static String pct(long done, long total) {
        if (total <= 0) return "0%";
        int p = (int) Math.min(100, done * 100 / total);
        return p + "%";
    }

    public static String duration(long ms) {
        long s = Math.max(0, ms / 1000);
        if (s < 60) return s + " 秒";
        long m = s / 60, r = s % 60;
        return m + " 分 " + r + " 秒";
    }

    public static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' || c == ' ' || c == '|' || c == '\n' || c == '\r' || c == '\t' || c < 0x20) {
                b.append('%').append(String.format(Locale.US, "%02X", (int) c));
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    public static String unescape(String s) {
        if (s.indexOf('%') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                try {
                    b.append((char) Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                    continue;
                } catch (NumberFormatException ignored) { }
            }
            b.append(c);
        }
        return b.toString();
    }

    public static String hex(byte[] d) {
        char[] out = new char[d.length * 2];
        final char[] H = "0123456789abcdef".toCharArray();
        for (int i = 0; i < d.length; i++) {
            int v = d[i] & 0xFF;
            out[i * 2] = H[v >>> 4];
            out[i * 2 + 1] = H[v & 0xF];
        }
        return new String(out);
    }

    /** Streaming SHA-256 with an optional progress callback. */
    public interface Progress { void onProgress(long done, long total); }

    public static String sha256(InputStream in, long total, Progress p) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException("SHA-256 unavailable");
        }
        byte[] buf = new byte[256 * 1024];
        long done = 0;
        long last = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            md.update(buf, 0, n);
            done += n;
            if (p != null && done - last > 4L * 1024 * 1024) {
                last = done;
                p.onProgress(done, total);
            }
        }
        if (p != null) p.onProgress(done, total);
        return hex(md.digest());
    }

    public static String sha256(File f, Progress p) throws IOException {
        InputStream in = new FileInputStream(f);
        try {
            return sha256(in, f.length(), p);
        } finally {
            in.close();
        }
    }

    public static String localIpv4() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            String wifi = null, p2p = null, other = null;
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface nif = ifs.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String nm = nif.getName();
                if (nm == null) continue;
                // A phone with a VPN shows tun0/172.19.x, which is useless for LAN
                // sharing; prefer wlan0/p2p0 and skip tunnels + cellular links.
                if (nm.startsWith("tun") || nm.startsWith("tap") || nm.startsWith("rmnet")
                        || nm.startsWith("dummy") || nm.startsWith("ip6")
                        || nm.startsWith("sit") || nm.startsWith("gre")
                        || nm.startsWith("ifb") || nm.startsWith("erspan")
                        || nm.startsWith("miw") || nm.startsWith("r_rmnet")) continue;
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip == null || ip.startsWith("169.254.")) continue;
                    if (nm.startsWith("wlan")) { wifi = ip; }
                    else if (nm.startsWith("p2p") || nm.startsWith("ap")) { p2p = ip; }
                    else if (other == null) { other = ip; }
                }
            }
            if (wifi != null) return wifi;
            if (p2p != null) return p2p;
            return other;
        } catch (Exception e) {
            return null;
        }
    }

    /** One IPv4 interface address with its broadcast, for beacon fan-out. */
    public static final class IfaceAddr {
        public final String name;
        public final String ip;
        public final int prefixLen;
        public final String broadcast;
        IfaceAddr(String name, String ip, int prefixLen, String broadcast) {
            this.name = name; this.ip = ip;
            this.prefixLen = prefixLen; this.broadcast = broadcast;
        }
    }

    private static boolean skipInterface(String nm) {
        return nm == null || nm.startsWith("tun") || nm.startsWith("tap")
                || nm.startsWith("rmnet") || nm.startsWith("dummy")
                || nm.startsWith("ip6") || nm.startsWith("sit")
                || nm.startsWith("gre") || nm.startsWith("ifb")
                || nm.startsWith("erspan") || nm.startsWith("miw")
                || nm.startsWith("r_rmnet");
    }

    /** All usable IPv4 interface addresses (Wi-Fi, hotspot AP, p2p, eth). */
    public static List<IfaceAddr> interfaceIpv4s() {
        List<IfaceAddr> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs != null && ifs.hasMoreElements()) {
                NetworkInterface nif = ifs.nextElement();
                if (!nif.isUp() || nif.isLoopback() || skipInterface(nif.getName())) continue;
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (ip == null || ip.startsWith("169.254.")) continue;
                    int prefix = ia.getNetworkPrefixLength();
                    InetAddress bc = ia.getBroadcast();
                    String bcs = bc != null ? bc.getHostAddress()
                            : DirectConfig.broadcastOf(ip, prefix);
                    out.add(new IfaceAddr(nif.getName(), ip, prefix, bcs));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * Broadcast targets for the discovery beacon: every interface's subnet
     * broadcast plus the limited broadcast. Covers the hotspot subnet in
     * Direct mode, where the "primary" interface may still be the old LAN.
     */
    public static List<InetAddress> allBroadcasts() {
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        List<InetAddress> out = new ArrayList<>();
        for (IfaceAddr ia : interfaceIpv4s()) {
            if (ia.broadcast != null && seen.add(ia.broadcast)) {
                try { out.add(InetAddress.getByName(ia.broadcast)); }
                catch (Exception ignored) { }
            }
        }
        try {
            InetAddress limited = InetAddress.getByName("255.255.255.255");
            if (seen.add("255.255.255.255")) out.add(limited);
        } catch (Exception ignored) {
        }
        return out;
    }

    /** Hotspot/AP interface IPv4 (ap*, p2p*, wlan1+), or null. */
    public static String hotspotIpv4() {
        String fallback = null;
        for (IfaceAddr ia : interfaceIpv4s()) {
            String nm = ia.name;
            if (nm.startsWith("ap") || nm.startsWith("p2p")
                    || nm.startsWith("softap") || nm.startsWith("swlan")) {
                return ia.ip;
            }
            if (nm.startsWith("wlan") && !"wlan0".equals(nm) && fallback == null) {
                fallback = ia.ip;
            }
        }
        return fallback;
    }

    public static InetAddress subnetBroadcast(String ipv4) {
        // Uses /24 as the practical default for phone hotspots and home LANs.
        try {
            String[] p = ipv4.split("\\.");
            if (p.length != 4) return null;
            return InetAddress.getByName(p[0] + "." + p[1] + "." + p[2] + ".255");
        } catch (Exception e) {
            return null;
        }
    }

    public static String ipFromInt(int v) {
        return ((v >>> 24) & 0xFF) + "." + ((v >>> 16) & 0xFF) + "." + ((v >>> 8) & 0xFF) + "." + (v & 0xFF);
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    public static String safeName(String name) {
        if (name == null || name.isEmpty()) return "unnamed";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ("/\\:*?\"<>|\u0000".indexOf(c) >= 0) b.append('_');
            else b.append(c);
        }
        String s = b.toString().trim();
        if (s.isEmpty() || s.equals(".") || s.equals("..")) s = "unnamed";
        if (s.length() > 120) s = s.substring(0, 120);
        return s;
    }

    public static String randomCode() {
        int n = 100000 + new java.security.SecureRandom().nextInt(900000);
        return Integer.toString(n);
    }

    /** Random hex string of {@code bytes} bytes (2*bytes chars), for session ids/tokens. */
    public static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new java.security.SecureRandom().nextBytes(b);
        return hex(b);
    }

    public static String shortId() {
        return new BigInteger(40, new java.security.SecureRandom()).toString(32);
    }

    public static String join(List<String> parts, String sep) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) b.append(sep);
            b.append(parts.get(i));
        }
        return b.toString();
    }

    public static List<String> split(String s, char sep) {
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == sep) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }

    public static String tag() {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] x = new byte[6];
        new java.security.SecureRandom().nextBytes(x);
        for (byte v : x) b.write(v);
        return hex(b.toByteArray());
    }
}