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
 * Link layer for a transfer, picked independently for sending and for
 * receiving (prefs {@code send_transport} / {@code recv_transport}).
 *
 * <ul>
 *   <li>{@link #LAN} - both devices on the same Wi-Fi, traffic via router.</li>
 *   <li>{@link #DIRECT} - sender creates a Wi-Fi hotspot, receiver joins it;
 *       dedicated link, no router in between (Scene FastShare style).</li>
 * </ul>
 *
 * The wire protocol is identical either way. Pure Java: host-testable.
 */
public enum TransportMode {
    LAN("lan", "LAN 局域网"),
    DIRECT("direct", "Direct 热点直连");

    public final String prefValue;
    public final String label;

    TransportMode(String prefValue, String label) {
        this.prefValue = prefValue;
        this.label = label;
    }

    public static TransportMode fromPref(String v) {
        if (v != null) {
            for (TransportMode m : values()) {
                if (m.prefValue.equals(v)) return m;
            }
        }
        return LAN;
    }

    public boolean isDirect() { return this == DIRECT; }

    public String sendDescription() {
        return this == DIRECT
                ? "本机开热点/Wi-Fi Direct 组（普通档优先 P2P 请求 5GHz），接收端连上后传输。"
                        + "专属链路不经路由器，通常明显快于局域网；"
                        + "开热点会断开本机 Wi-Fi，建议关闭蓝牙、两台靠近。"
                : "两台连同一 Wi-Fi，经路由器传输。";
    }

    public String receiveDescription() {
        return this == DIRECT
                ? "连接发送端的热点/Wi-Fi Direct 组后传输。连接期间本机无互联网；"
                        + "系统可能弹窗确认加入。"
                : "两台连同一 Wi-Fi，经路由器传输。";
    }
}
