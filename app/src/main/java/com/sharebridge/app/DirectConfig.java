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

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure logic for Direct hotspot mode: credential generation, the
 * {@code cmd wifi} start-command degradation ladder, and broadcast/gateway
 * address math. No Android types, so it is host-testable; the Android
 * plumbing lives in {@link DirectHotspot}.
 *
 * <p>AOSP {@code WifiShellCommand} accepts:
 * {@code cmd wifi start-softap|start-lohs <ssid> (open|wpa2|wpa3|wpa3_transition)
 * <passphrase> [-b 2|5|6|any|bridged...] [-f <channelFreqMHz>...]} and
 * {@code stop-softap|stop-lohs}. There is <em>no</em> channel-width knob in
 * the shell command: bandwidth is chosen by the framework/driver from the
 * band and channel. The bandwidth picker is therefore a preference we
 * record and report, not something we can force through {@code cmd wifi};
 * the ladder below degrades security then band, which are the knobs that
 * actually exist.
 */
public final class DirectConfig {
    private DirectConfig() {}

    // ------------------------------------------------------------ options

    /** Band preference values, in UI order. */
    public static final String[] BAND_VALUES = {"any", "2", "5", "6"};
    public static final String[] BAND_LABELS = {"自动", "2.4GHz", "5GHz", "6GHz"};

    /** Bandwidth preference in MHz; 0 = auto. UI order. */
    public static final int[] BANDWIDTH_VALUES = {0, 20, 40, 80, 160};
    public static final String[] BANDWIDTH_LABELS = {"自动", "20MHz", "40MHz", "80MHz", "160MHz"};

    public static int bandIndex(String band) {
        for (int i = 0; i < BAND_VALUES.length; i++) {
            if (BAND_VALUES[i].equals(band)) return i;
        }
        return 0;
    }

    public static String bandFromIndex(int i) {
        return BAND_VALUES[Math.max(0, Math.min(BAND_VALUES.length - 1, i))];
    }

    public static int bandwidthIndex(int mhz) {
        for (int i = 0; i < BANDWIDTH_VALUES.length; i++) {
            if (BANDWIDTH_VALUES[i] == mhz) return i;
        }
        return 0;
    }

    public static int bandwidthFromIndex(int i) {
        return BANDWIDTH_VALUES[Math.max(0, Math.min(BANDWIDTH_VALUES.length - 1, i))];
    }

    public static String bandLabel(String band) {
        return BAND_LABELS[bandIndex(band)];
    }

    // -------------------------------------------------------- credentials

    /** Unambiguous alphabet: no 0/O, 1/l/I, so credentials read aloud cleanly. */
    static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

    public static String randomSsid(SecureRandom rnd) {
        return "ShareBridge-" + randomToken(rnd, 4);
    }

    /** 10-char hotspot passphrase (WPA minimum is 8). */
    public static String randomPassphrase(SecureRandom rnd) {
        return randomToken(rnd, 10);
    }

    static String randomToken(SecureRandom rnd, int len) {
        StringBuilder b = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            b.append(ALPHABET.charAt(rnd.nextInt(ALPHABET.length())));
        }
        return b.toString();
    }

    // ---------------------------------------------- custom credentials

    /** True when the user set a custom value (empty = random each time). */
    public static boolean hasCustom(String s) {
        return s != null && !s.isEmpty();
    }

    /**
     * Validates a custom hotspot SSID; empty is fine (means random).
     * Returns a user-readable error, or null when acceptable. SSIDs are
     * 1-32 bytes on the wire, counted in UTF-8.
     */
    public static String ssidError(String ssid) {
        if (!hasCustom(ssid)) return null;
        int bytes = ssid.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (bytes > 32) {
            return "热点名称太长（UTF-8 " + bytes + " 字节，上限 32 字节，中文约 10 个字）";
        }
        for (int i = 0; i < ssid.length(); i++) {
            char c = ssid.charAt(i);
            if (c < 0x20 || c == 0x7F) return "热点名称不能包含控制字符";
        }
        return null;
    }

    /**
     * Validates a custom WPA passphrase; empty is fine (means random).
     * WPA requires 8-63 printable ASCII characters.
     */
    public static String passphraseError(String pass) {
        if (!hasCustom(pass)) return null;
        if (pass.length() < 8 || pass.length() > 63) {
            return "热点密码需 8–63 位（当前 " + pass.length() + " 位）";
        }
        for (int i = 0; i < pass.length(); i++) {
            char c = pass.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return "热点密码只能用可打印 ASCII 字符（字母、数字、符号、空格）";
            }
        }
        return null;
    }

    /**
     * P2P group name for a custom SSID: Wi-Fi Direct names must start
     * with {@code DIRECT-}, added here when missing. Returns null for
     * empty input (caller generates a random group name).
     */
    public static String p2pSsidFor(String customSsid) {
        if (!hasCustom(customSsid)) return null;
        return isP2pSsid(customSsid) ? customSsid : P2P_PREFIX + customSsid;
    }

    /**
     * Extra validation when the custom SSID will be used as a P2P group
     * name (normal tier, API 29+): after the DIRECT- prefix it must fit
     * the SSID limit and the conservative P2P charset. Returns an error
     * or null. Privileged cmd-wifi hotspots do not need this.
     */
    public static String p2pSsidError(String customSsid) {
        String group = p2pSsidFor(customSsid);
        if (group == null) return null;
        if (group.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 32) {
            return "普通档组名会自动加 DIRECT- 前缀，总长不能超过 32 字节，"
                    + "请缩短名称（或切到 ADB/Root 使用完整名称）";
        }
        if (!isValidP2pSsid(group)) {
            return "普通档 Wi-Fi Direct 组名只能用字母、数字、- 和 _"
                    + "（实际组名 " + group + "）；中文/空格名称请切到 ADB/Root";
        }
        return null;
    }

    /** True when every char is in our generated charset (shell-safe). */
    public static boolean isGeneratedCredential(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (ALPHABET.indexOf(c) < 0 && c != '-' && c != 'S' && c != 'h'
                    && c != 'a' && c != 'r' && c != 'e' && c != 'B'
                    && c != 'i' && c != 'd' && c != 'g') {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------ Wi-Fi Direct

    /**
     * Wi-Fi Direct group SSIDs must start with {@code DIRECT-} (the
     * {@code WifiP2pConfig.Builder} rejects anything else on API 29+).
     * Ours look like {@code DIRECT-SB-AB12}: prefix + app tag + token,
     * well under the 32-byte SSID limit.
     */
    public static final String P2P_PREFIX = "DIRECT-";

    public static String randomP2pSsid(SecureRandom rnd) {
        return P2P_PREFIX + "SB-" + randomToken(rnd, 4);
    }

    /** True when the SSID claims to be a Wi-Fi Direct group. */
    public static boolean isP2pSsid(String ssid) {
        return ssid != null && ssid.startsWith(P2P_PREFIX);
    }

    /**
     * Whether an SSID is acceptable as a P2P group name we create/join:
     * DIRECT- prefix, non-empty suffix, SSID length limit, and only
     * characters that survive every ROM's supplicant (letters, digits,
     * dash, underscore).
     */
    public static boolean isValidP2pSsid(String ssid) {
        if (!isP2pSsid(ssid)) return false;
        if (ssid.length() <= P2P_PREFIX.length() || ssid.length() > 32) return false;
        for (int i = 0; i < ssid.length(); i++) {
            char c = ssid.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    /**
     * {@code WifiP2pConfig.GROUP_OWNER_BAND_*} values, mirrored so the
     * mapping is host-testable without Android types:
     * AUTO=0, 2GHZ=1, 5GHZ=2 (verified against android-35 android.jar).
     */
    public static final int P2P_BAND_AUTO = 0;
    public static final int P2P_BAND_2GHZ = 1;
    public static final int P2P_BAND_5GHZ = 2;

    /** Maps a band preference ("any"/"2"/"5") to the P2P band constant. */
    public static int p2pBandConstant(String band) {
        if ("2".equals(band)) return P2P_BAND_2GHZ;
        if ("5".equals(band)) return P2P_BAND_5GHZ;
        return P2P_BAND_AUTO;
    }

    /**
     * Band label for an actual operating frequency in MHz (from
     * {@code WifiP2pGroup.getFrequency()}), or null when unknown (0) or
     * outside the Wi-Fi bands. This reports what the group really got,
     * which may differ from the requested 5GHz.
     */
    public static String frequencyBandLabel(int freqMhz) {
        if (freqMhz >= 2400 && freqMhz <= 2500) return "2.4GHz";
        if (freqMhz >= 4900 && freqMhz < 5925) return "5GHz";
        if (freqMhz >= 5925 && freqMhz <= 7125) return "6GHz";
        return null;
    }

    /** e.g. "5GHz（5180MHz）", or null when the frequency is unknown. */
    public static String frequencyLabel(int freqMhz) {
        String band = frequencyBandLabel(freqMhz);
        if (band == null) return null;
        return band + "（" + freqMhz + "MHz）";
    }

    /** Sender Direct start strategy, in preference order. */
    public enum SenderPlan {
        /** Root/ADB: cmd wifi ladder, then public local-only hotspot. */
        PRIVILEGED_CMD,
        /** Normal, API 29+: P2P group requesting 5GHz, then local-only. */
        P2P_THEN_LOCAL,
        /** Normal, API 26-28: system-named P2P group, then local-only. */
        P2P_LEGACY_THEN_LOCAL,
        /** No P2P attempt: public local-only hotspot only. */
        LOCAL_ONLY
    }

    public static SenderPlan senderPlan(int sdk, boolean privileged) {
        if (privileged) return SenderPlan.PRIVILEGED_CMD;
        if (sdk >= 29) return SenderPlan.P2P_THEN_LOCAL;
        if (sdk >= 26) return SenderPlan.P2P_LEGACY_THEN_LOCAL;
        return SenderPlan.LOCAL_ONLY;
    }

    /** Receiver Direct join strategy, in preference order. */
    public enum ReceiverPlan {
        /** DIRECT- SSID on API 29+: P2P connect, then WifiNetworkSpecifier. */
        P2P_THEN_SPECIFIER,
        /** WifiNetworkSpecifier only (hotspot SSID or old Android). */
        SPECIFIER
    }

    public static ReceiverPlan receiverPlan(int sdk, String ssid) {
        if (sdk >= 29 && isP2pSsid(ssid)) return ReceiverPlan.P2P_THEN_SPECIFIER;
        return ReceiverPlan.SPECIFIER;
    }

    /** Receiver hotspot-join failure -> actionable user text. */
    public static String joinFailureText(Throwable e) {
        String detail = e == null ? "" : String.valueOf(e.getMessage());
        return joinFailureText(detail, e instanceof SecurityException);
    }

    /**
     * Shared prefix of the permission-refusal text. {@link #joinFailedForPermission}
     * uses it instead of the caller re-spelling the wording, so the WPA3 retry
     * decision and the message can never drift apart; DirectConfigTest pins
     * both. Deliberately no hidden marker: this string is shown to the user.
     */
    static final String JOIN_PERMISSION_TEXT = "加入热点失败：系统未授予切换网络所需权限";

    /** Was this failure a missing-permission refusal (retrying WPA3 is futile)? */
    public static boolean joinFailedForPermission(String message) {
        return message != null && message.startsWith(JOIN_PERMISSION_TEXT);
    }

    public static String joinFailureText(String detail, boolean security) {
        String d = detail == null ? "" : detail;
        String lower = d.toLowerCase(java.util.Locale.ROOT);
        String wayOut = "。也可以先在系统 Wi-Fi 设置里手动连接发送端热点，"
                + "再切到 LAN 局域网模式接收";
        if (security || lower.contains("change_network_state")
                || lower.contains("write_settings")
                || lower.contains("not granted")
                || lower.contains("permission")) {
            return JOIN_PERMISSION_TEXT
                    + "（请更新到包含该权限声明的版本，或在系统设置中检查"
                    + " ShareBridge 的附近设备/定位权限）" + wayOut;
        }
        if (lower.contains("wifi") && (lower.contains("disabled")
                || lower.contains("not enabled"))) {
            return "加入热点失败：Wi-Fi 未开启，请先打开 Wi-Fi 后重试" + wayOut;
        }
        if (d.trim().isEmpty() || "null".equalsIgnoreCase(d.trim())) {
            return "加入热点失败：系统未返回具体原因，请确认热点名、密码"
                    + "和系统弹窗" + wayOut;
        }
        // Keep a short provider/system detail, but never surface a raw
        // permission dump as the whole explanation.
        String clean = d.replaceAll("\\s+", " ").trim();
        if (clean.length() > 160) clean = clean.substring(0, 160) + "…";
        return "加入热点失败：" + clean + wayOut;
    }

    /** WifiP2pManager ActionListener failure reason -> user text. */
    public static String p2pFailureText(int reason) {
        switch (reason) {
            case 0: return "Wi-Fi Direct 操作失败（ERROR）";
            case 1: return "设备不支持 Wi-Fi Direct（P2P_UNSUPPORTED）";
            case 2: return "Wi-Fi Direct 忙（可能已有组或正在连接，BUSY）";
            case 3: return "Wi-Fi Direct 无可用服务（NO_SERVICE_REQUESTS）";
            default: return "Wi-Fi Direct 操作失败（代码 " + reason + "）";
        }
    }

    // --------------------------------------------------- discovery probe

    /**
     * Unicast discovery probe: on a P2P/hotspot subnet, broadcast beacons
     * are not always delivered to the group owner/clients, so the
     * receiver also sends this probe unicast to the gateway/group-owner
     * IP; the sender answers with its normal beacon payload. The probe
     * carries no secret and the reply is the same public beacon.
     */
    public static final String PROBE = "SHAREBRIDGE-PROBE/2";

    public static byte[] probeBytes() {
        return PROBE.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    public static boolean isProbe(byte[] data, int len) {
        if (data == null || len != PROBE.length()) return false;
        for (int i = 0; i < len; i++) {
            if (data[i] != (byte) PROBE.charAt(i)) return false;
        }
        return true;
    }

    // ----------------------------------------------------- cmd wifi ladder

    /** One rung of the degradation ladder. */
    public static final class Attempt {
        public final String command;
        /** e.g. "start-lohs · WPA3 兼容 · 5GHz" for status/reporting. */
        public final String description;
        public final boolean localOnly;
        public final String security;
        public final String band;

        Attempt(String command, String description, boolean localOnly,
                String security, String band) {
            this.command = command;
            this.description = description;
            this.localOnly = localOnly;
            this.security = security;
            this.band = band;
        }
    }

    /**
     * Security token for the first attempt. WPA3 uses transition mode so
     * older receivers can still join; 6GHz requires WPA3, so it is forced
     * there even when the WPA3 toggle is off.
     */
    public static String securityFor(String band, boolean wpa3) {
        if ("6".equals(band) || wpa3) return "wpa3_transition";
        return "wpa2";
    }

    public static String securityLabel(String security) {
        if ("wpa3_transition".equals(security)) return "WPA3（兼容模式）";
        if ("wpa3".equals(security)) return "WPA3";
        return "WPA2";
    }

    static String startCommand(boolean localOnly, String ssid, String security,
                               String passphrase, String band) {
        StringBuilder b = new StringBuilder("cmd wifi ");
        b.append(localOnly ? "start-lohs " : "start-softap ");
        b.append(PrivShell.quote(ssid)).append(' ')
                .append(security).append(' ')
                .append(PrivShell.quote(passphrase));
        if (band != null && !"any".equals(band)) {
            b.append(" -b ").append(band);
        }
        return b.toString();
    }

    public static String stopCommand(boolean localOnly) {
        return localOnly ? "cmd wifi stop-lohs" : "cmd wifi stop-softap";
    }

    /**
     * Degradation ladder, most-preferred first:
     * local-only hotspot with requested band/security, then tethered
     * hotspot, then drop WPA3 to WPA2, then drop the band preference.
     * Duplicates (e.g. WPA2 already) are removed, order preserved.
     * The caller falls back to the public LocalOnlyHotspot API after the
     * whole ladder fails.
     */
    public static List<Attempt> attempts(String ssid, String passphrase,
                                         String band, boolean wpa3) {
        List<Attempt> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        String sec = securityFor(band, wpa3);
        addAttempt(out, seen, true, ssid, passphrase, sec, band);
        addAttempt(out, seen, false, ssid, passphrase, sec, band);
        if (!"wpa2".equals(sec) && !"6".equals(band)) {
            addAttempt(out, seen, true, ssid, passphrase, "wpa2", band);
            addAttempt(out, seen, false, ssid, passphrase, "wpa2", band);
        }
        if (band != null && !"any".equals(band)) {
            String anySec = securityFor("any", wpa3);
            addAttempt(out, seen, true, ssid, passphrase, anySec, "any");
            addAttempt(out, seen, false, ssid, passphrase, anySec, "any");
            if (!"wpa2".equals(anySec)) {
                addAttempt(out, seen, true, ssid, passphrase, "wpa2", "any");
                addAttempt(out, seen, false, ssid, passphrase, "wpa2", "any");
            }
        }
        return out;
    }

    private static void addAttempt(List<Attempt> out, Set<String> seen,
                                   boolean localOnly, String ssid, String passphrase,
                                   String security, String band) {
        String cmd = startCommand(localOnly, ssid, security, passphrase, band);
        if (!seen.add(cmd)) return;
        String desc = (localOnly ? "本地热点" : "系统热点")
                + " · " + securityLabel(security)
                + " · " + bandLabel(band);
        out.add(new Attempt(cmd, desc, localOnly, security, band));
    }

    /**
     * Whether a {@code cmd wifi} start result looks like success. The shell
     * command prints progress lines and returns 0 even for some failures,
     * so check the text as well as the exit code.
     */
    public static boolean startLooksSuccessful(int exit, String stdout) {
        if (exit != 0) return false;
        if (stdout == null) return true;
        String s = stdout.toLowerCase(java.util.Locale.US);
        if (s.contains("failed") || s.contains("error")
                || s.contains("exception") || s.contains("unknown")) {
            return false;
        }
        return true;
    }

    // --------------------------------------------------------- addressing

    /**
     * Broadcast address for an IPv4 address + prefix length, or null when
     * the input is not a dotted quad / prefix is out of range.
     */
    public static String broadcastOf(String ipv4, int prefixLen) {
        long ip = parseIpv4(ipv4);
        if (ip < 0 || prefixLen < 0 || prefixLen > 32) return null;
        long mask = prefixLen == 0 ? 0L : (0xFFFFFFFFL << (32 - prefixLen)) & 0xFFFFFFFFL;
        long bc = (ip & mask) | (~mask & 0xFFFFFFFFL);
        return formatIpv4(bc);
    }

    /** Parses a dotted quad to an unsigned 32-bit value, or -1. */
    public static long parseIpv4(String s) {
        if (s == null) return -1;
        String[] p = s.trim().split("\\.");
        if (p.length != 4) return -1;
        long v = 0;
        for (String part : p) {
            if (part.isEmpty() || part.length() > 3) return -1;
            int n;
            try {
                n = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                return -1;
            }
            if (n < 0 || n > 255) return -1;
            v = (v << 8) | n;
        }
        return v;
    }

    public static String formatIpv4(long v) {
        return ((v >>> 24) & 0xFF) + "." + ((v >>> 16) & 0xFF) + "."
                + ((v >>> 8) & 0xFF) + "." + (v & 0xFF);
    }

    /**
     * Likely hotspot gateway for a receiver-side address: same /24 with
     * host part 1 (Android tethering convention). Used only as a manual
     * connect candidate when beacon discovery times out.
     */
    public static String guessGateway(String ipv4) {
        long ip = parseIpv4(ipv4);
        if (ip < 0) return null;
        return formatIpv4((ip & 0xFFFFFF00L) | 1L);
    }
}
