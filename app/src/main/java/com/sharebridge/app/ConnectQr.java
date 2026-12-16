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

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * QR-code connect payload (pure logic, host-tested).
 *
 * Format: sharebridge://connect?v=2&host=192.168.1.5,192.168.43.1&port=47777
 *         &code=123456&session=<hex>&name=<device>&ssid=<hotspot>&pass=<pw>
 *
 * Scanning only replaces discovery + typing the code: the sender must
 * still approve the connecting device, and the session token never
 * appears in the code. The hotspot password is included in Direct mode
 * so the receiver can join without typing it (it is already shown in
 * plain text on the sender waiting screen).
 */
public final class ConnectQr {
    private ConnectQr() {}

    public static final int VERSION = 2;
    private static final String PREFIX = "sharebridge://connect?";

    public static final class Payload {
        public int version;
        public final List<String> hosts = new ArrayList<>();
        public int port = TransferEngine.PORT;
        public String code = "";
        public String session = "";
        public String name = "";
        public String ssid = "";
        public String pass = "";
    }

    public static String encode(List<String> hosts, int port, String code,
                                String session, String name,
                                String ssid, String pass) {
        StringBuilder b = new StringBuilder(PREFIX);
        b.append("v=").append(VERSION);
        StringBuilder h = new StringBuilder();
        if (hosts != null) {
            for (String host : hosts) {
                if (host == null || host.trim().isEmpty()) continue;
                if (h.length() > 0) h.append(',');
                h.append(host.trim());
            }
        }
        b.append("&host=").append(enc(h.toString()));
        b.append("&port=").append(port);
        if (code != null && !code.isEmpty()) b.append("&code=").append(enc(code));
        if (session != null && !session.isEmpty()) b.append("&session=").append(enc(session));
        if (name != null && !name.isEmpty()) b.append("&name=").append(enc(name));
        if (ssid != null && !ssid.isEmpty()) b.append("&ssid=").append(enc(ssid));
        if (pass != null && !pass.isEmpty()) b.append("&pass=").append(enc(pass));
        return b.toString();
    }

    /** Parses a scanned string; throws IllegalArgumentException with a user-facing reason. */
    public static Payload decode(String text) {
        if (text == null) throw new IllegalArgumentException("二维码内容为空");
        String t = text.trim();
        if (!t.startsWith(PREFIX))
            throw new IllegalArgumentException("不是 ShareBridge 连接二维码");
        Payload p = new Payload();
        boolean sawVersion = false;
        for (String pair : t.substring(PREFIX.length()).split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq);
            String v = dec(pair.substring(eq + 1));
            if ("v".equals(k)) {
                sawVersion = true;
                try { p.version = Integer.parseInt(v.trim()); }
                catch (NumberFormatException e) {
                    throw new IllegalArgumentException("二维码版本无效");
                }
            } else if ("host".equals(k)) {
                for (String host : v.split(",")) {
                    String h = host.trim();
                    if (!h.isEmpty() && DirectConfig.parseIpv4(h) >= 0
                            && !p.hosts.contains(h)) p.hosts.add(h);
                }
            } else if ("port".equals(k)) {
                try { p.port = Integer.parseInt(v.trim()); }
                catch (NumberFormatException e) {
                    throw new IllegalArgumentException("二维码端口无效");
                }
                if (p.port < 1 || p.port > 65535)
                    throw new IllegalArgumentException("二维码端口无效");
            } else if ("code".equals(k)) p.code = v.trim();
            else if ("session".equals(k)) p.session = v.trim();
            else if ("name".equals(k)) p.name = v;
            else if ("ssid".equals(k)) p.ssid = v;
            else if ("pass".equals(k)) p.pass = v;
        }
        if (!sawVersion) throw new IllegalArgumentException("二维码缺少版本信息");
        if (p.version != VERSION)
            throw new IllegalArgumentException("二维码版本 v" + p.version
                    + " 与本机 v" + VERSION + " 不兼容，请两台设备都升级 ShareBridge");
        if (p.hosts.isEmpty())
            throw new IllegalArgumentException("二维码里没有可用的发送端 IP");
        return p;
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); }
        catch (UnsupportedEncodingException e) { return s; }
    }

    private static String dec(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); }
        catch (Exception e) { return s; }
    }
}
