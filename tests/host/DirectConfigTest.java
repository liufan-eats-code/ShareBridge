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

import com.sharebridge.app.DirectConfig;
import com.sharebridge.app.TransportMode;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Host tests for Direct hotspot pure logic: credential generation,
 * cmd-wifi degradation ladder, start-result detection, broadcast/gateway
 * math, and transport-mode pref round-trips. No network, no Android APIs.
 */
public final class DirectConfigTest {
    private static int passed = 0;
    private static int failed = 0;

    private static void check(boolean cond, String name) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL: " + name);
        }
    }

    public static void main(String[] args) {
        testCredentials();
        testLadder();
        testStartDetection();
        testAddressing();
        testTransportPref();
        testOptionRoundTrips();
        testP2pNaming();
        testP2pBandAndFrequency();
        testFallbackPlans();
        testProbe();
        testCustomCredentials();
        testJoinFailureText();
        System.out.println("DirectConfigTest: " + passed + " passed, "
                + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    private static void testCredentials() {
        SecureRandom rnd = new SecureRandom();
        Set<String> ssids = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            String ssid = DirectConfig.randomSsid(rnd);
            check(ssid.startsWith("ShareBridge-") && ssid.length() == 16,
                    "ssid shape " + ssid);
            check(DirectConfig.isGeneratedCredential(ssid), "ssid charset");
            ssids.add(ssid);
            String pass = DirectConfig.randomPassphrase(rnd);
            check(pass.length() == 10, "passphrase length");
            check(DirectConfig.isGeneratedCredential(pass), "passphrase charset");
            check(pass.indexOf('0') < 0 && pass.indexOf('O') < 0
                    && pass.indexOf('1') < 0 && pass.indexOf('l') < 0,
                    "passphrase unambiguous");
        }
        check(ssids.size() > 150, "ssids are random");
        check(!DirectConfig.isGeneratedCredential("a;b$(reboot)"),
                "injection charset rejected");
        check(!DirectConfig.isGeneratedCredential(""), "empty rejected");
        check(!DirectConfig.isGeneratedCredential(null), "null rejected");
    }

    private static void testLadder() {
        // 5GHz + WPA3: lohs wpa3_transition -b 5, softap, wpa2, any-band...
        List<DirectConfig.Attempt> a = DirectConfig.attempts(
                "ShareBridge-AB12", "XYZ2345678", "5", true);
        check(a.size() >= 4, "ladder length " + a.size());
        check(a.get(0).command.equals(
                "cmd wifi start-lohs 'ShareBridge-AB12' wpa3_transition 'XYZ2345678' -b 5"),
                "ladder first: " + a.get(0).command);
        check(a.get(1).command.startsWith("cmd wifi start-softap ")
                && a.get(1).command.contains("wpa3_transition")
                && a.get(1).command.endsWith("-b 5"), "ladder second tethered");
        boolean sawWpa2Band = false;
        boolean sawAnyBand = false;
        Set<String> cmds = new HashSet<>();
        for (DirectConfig.Attempt at : a) {
            check(cmds.add(at.command), "ladder dedup " + at.command);
            if (at.command.contains(" wpa2 ") && at.command.endsWith("-b 5")) {
                sawWpa2Band = true;
            }
            if (!at.command.contains("-b ")) sawAnyBand = true;
            check(!at.command.contains("160") && !at.command.contains("MHz"),
                    "no fake bandwidth knob");
        }
        check(sawWpa2Band, "ladder drops WPA3 before band");
        check(sawAnyBand, "ladder drops band last");

        // WPA2 + any band: only lohs/softap, no redundant rungs.
        List<DirectConfig.Attempt> b = DirectConfig.attempts(
                "ShareBridge-AB12", "XYZ2345678", "any", false);
        check(b.size() == 2, "wpa2/any ladder size " + b.size());
        check(b.get(0).command.equals(
                "cmd wifi start-lohs 'ShareBridge-AB12' wpa2 'XYZ2345678'"),
                "wpa2/any first");

        // 6GHz forces WPA3 even with the toggle off, never degrades to WPA2.
        List<DirectConfig.Attempt> c = DirectConfig.attempts(
                "ShareBridge-AB12", "XYZ2345678", "6", false);
        check(c.get(0).command.contains("wpa3_transition")
                && c.get(0).command.endsWith("-b 6"), "6GHz forces wpa3");
        for (DirectConfig.Attempt at : c) {
            if (at.command.endsWith("-b 6")) {
                check(!at.command.contains(" wpa2 "), "6GHz never wpa2");
            }
        }

        check(DirectConfig.stopCommand(true).equals("cmd wifi stop-lohs"),
                "stop lohs");
        check(DirectConfig.stopCommand(false).equals("cmd wifi stop-softap"),
                "stop softap");
        check("wpa3_transition".equals(DirectConfig.securityFor("5", true)),
                "security wpa3 transition");
        check("wpa2".equals(DirectConfig.securityFor("5", false)),
                "security wpa2");
    }

    private static void testStartDetection() {
        check(DirectConfig.startLooksSuccessful(0,
                "onStateChanged with state: 13\n SAP is enabled successfully"),
                "start success text");
        check(!DirectConfig.startLooksSuccessful(0,
                "Soft AP failed to start. Please check config parameters"),
                "start failure text despite exit 0");
        check(!DirectConfig.startLooksSuccessful(1, ""), "start nonzero exit");
        check(!DirectConfig.startLooksSuccessful(0,
                "java.lang.IllegalArgumentException: Unknown network type"),
                "start exception text");
        check(DirectConfig.startLooksSuccessful(0, ""), "start empty ok");
        check(DirectConfig.startLooksSuccessful(0, null), "start null ok");
    }

    private static void testAddressing() {
        check("192.168.43.255".equals(DirectConfig.broadcastOf("192.168.43.1", 24)),
                "broadcast /24");
        check("192.168.255.255".equals(DirectConfig.broadcastOf("192.168.43.1", 16)),
                "broadcast /16");
        check("10.0.0.255".equals(DirectConfig.broadcastOf("10.0.0.5", 24)),
                "broadcast 10/24");
        check("255.255.255.255".equals(DirectConfig.broadcastOf("1.2.3.4", 0)),
                "broadcast /0");
        check("1.2.3.4".equals(DirectConfig.broadcastOf("1.2.3.4", 32)),
                "broadcast /32");
        check(DirectConfig.broadcastOf("999.1.1.1", 24) == null, "broadcast bad ip");
        check(DirectConfig.broadcastOf("1.2.3", 24) == null, "broadcast short ip");
        check(DirectConfig.broadcastOf("1.2.3.4", 33) == null, "broadcast bad prefix");
        check(DirectConfig.broadcastOf(null, 24) == null, "broadcast null");
        check("192.168.43.1".equals(DirectConfig.guessGateway("192.168.43.128")),
                "gateway guess");
        check(DirectConfig.guessGateway("not-an-ip") == null, "gateway bad ip");
        check(DirectConfig.parseIpv4("0.0.0.0") == 0, "parse zero");
        check(DirectConfig.parseIpv4("255.255.255.255") == 0xFFFFFFFFL, "parse max");
        check(DirectConfig.parseIpv4("1.2.3.4.5") < 0, "parse too long");
        check(DirectConfig.parseIpv4("1.2.3.-4") < 0, "parse negative");
    }

    private static void testTransportPref() {
        check(TransportMode.fromPref("direct") == TransportMode.DIRECT, "pref direct");
        check(TransportMode.fromPref("lan") == TransportMode.LAN, "pref lan");
        check(TransportMode.fromPref(null) == TransportMode.LAN, "pref null default");
        check(TransportMode.fromPref("garbage") == TransportMode.LAN,
                "pref garbage default");
        for (TransportMode m : TransportMode.values()) {
            check(TransportMode.fromPref(m.prefValue) == m, "pref round trip " + m);
        }
    }

    private static void testOptionRoundTrips() {
        for (String band : DirectConfig.BAND_VALUES) {
            check(band.equals(DirectConfig.bandFromIndex(
                    DirectConfig.bandIndex(band))), "band round trip " + band);
        }
        check(DirectConfig.bandIndex("bogus") == 0, "band bogus -> auto");
        for (int bw : DirectConfig.BANDWIDTH_VALUES) {
            check(bw == DirectConfig.bandwidthFromIndex(
                    DirectConfig.bandwidthIndex(bw)), "bw round trip " + bw);
        }
        check(DirectConfig.bandwidthIndex(999) == 0, "bw bogus -> auto");
        check("5GHz".equals(DirectConfig.bandLabel("5")), "band label");
    }

    private static void testP2pNaming() {
        SecureRandom rnd = new SecureRandom();
        Set<String> ssids = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            String ssid = DirectConfig.randomP2pSsid(rnd);
            check(ssid.startsWith("DIRECT-SB-") && ssid.length() == 14,
                    "p2p ssid shape " + ssid);
            check(DirectConfig.isP2pSsid(ssid), "p2p ssid detected");
            check(DirectConfig.isValidP2pSsid(ssid), "p2p ssid valid");
            ssids.add(ssid);
        }
        check(ssids.size() > 150, "p2p ssids are random");
        check(!DirectConfig.isP2pSsid("ShareBridge-AB12"), "hotspot not p2p");
        check(!DirectConfig.isP2pSsid(null), "null not p2p");
        check(!DirectConfig.isP2pSsid("direct-SB-AB12"), "lowercase not p2p");
        check(DirectConfig.isValidP2pSsid("DIRECT-xy-Phone_1"), "valid p2p name");
        check(!DirectConfig.isValidP2pSsid("DIRECT-"), "empty suffix invalid");
        check(!DirectConfig.isValidP2pSsid("DIRECT-SB AB12"), "space invalid");
        check(!DirectConfig.isValidP2pSsid("DIRECT-SB;rm"), "injection invalid");
        check(!DirectConfig.isValidP2pSsid(
                "DIRECT-ABCDEFGHIJKLMNOPQRSTUVWXYZ012345"), "overlong invalid");
        check(!DirectConfig.isValidP2pSsid("ShareBridge-AB12"),
                "non-direct invalid as p2p");
    }

    private static void testP2pBandAndFrequency() {
        // Mirrored WifiP2pConfig.GROUP_OWNER_BAND_* values.
        check(DirectConfig.P2P_BAND_AUTO == 0, "p2p band auto value");
        check(DirectConfig.P2P_BAND_2GHZ == 1, "p2p band 2ghz value");
        check(DirectConfig.P2P_BAND_5GHZ == 2, "p2p band 5ghz value");
        check(DirectConfig.p2pBandConstant("5") == 2, "band 5 -> 5GHZ");
        check(DirectConfig.p2pBandConstant("2") == 1, "band 2 -> 2GHZ");
        check(DirectConfig.p2pBandConstant("any") == 0, "band any -> AUTO");
        check(DirectConfig.p2pBandConstant("6") == 0, "band 6 -> AUTO (no P2P 6GHz)");
        check(DirectConfig.p2pBandConstant(null) == 0, "band null -> AUTO");

        check("2.4GHz".equals(DirectConfig.frequencyBandLabel(2412)), "freq 2412");
        check("2.4GHz".equals(DirectConfig.frequencyBandLabel(2484)), "freq 2484");
        check("5GHz".equals(DirectConfig.frequencyBandLabel(5180)), "freq 5180");
        check("5GHz".equals(DirectConfig.frequencyBandLabel(5745)), "freq 5745");
        check("5GHz".equals(DirectConfig.frequencyBandLabel(5825)), "freq 5825");
        check("6GHz".equals(DirectConfig.frequencyBandLabel(5955)), "freq 5955");
        check(DirectConfig.frequencyBandLabel(0) == null, "freq 0 unknown");
        check(DirectConfig.frequencyBandLabel(900) == null, "freq 900 unknown");
        check("5GHz（5180MHz）".equals(DirectConfig.frequencyLabel(5180)),
                "freq label");
        check(DirectConfig.frequencyLabel(0) == null, "freq label unknown");

        check(DirectConfig.p2pFailureText(2).contains("BUSY"), "failure busy");
        check(DirectConfig.p2pFailureText(1).contains("P2P_UNSUPPORTED"),
                "failure unsupported");
        check(DirectConfig.p2pFailureText(99).contains("99"), "failure code");
    }

    private static void testFallbackPlans() {
        check(DirectConfig.senderPlan(35, true)
                == DirectConfig.SenderPlan.PRIVILEGED_CMD, "sender root cmd");
        check(DirectConfig.senderPlan(35, false)
                == DirectConfig.SenderPlan.P2P_THEN_LOCAL, "sender normal p2p");
        check(DirectConfig.senderPlan(29, false)
                == DirectConfig.SenderPlan.P2P_THEN_LOCAL, "sender api29 p2p");
        check(DirectConfig.senderPlan(28, false)
                == DirectConfig.SenderPlan.P2P_LEGACY_THEN_LOCAL,
                "sender api28 legacy p2p");
        check(DirectConfig.senderPlan(26, false)
                == DirectConfig.SenderPlan.P2P_LEGACY_THEN_LOCAL,
                "sender api26 legacy p2p");
        check(DirectConfig.senderPlan(25, false)
                == DirectConfig.SenderPlan.LOCAL_ONLY, "sender api25 local only");

        check(DirectConfig.receiverPlan(35, "DIRECT-SB-AB12")
                == DirectConfig.ReceiverPlan.P2P_THEN_SPECIFIER,
                "receiver direct ssid p2p");
        check(DirectConfig.receiverPlan(35, "ShareBridge-AB12")
                == DirectConfig.ReceiverPlan.SPECIFIER,
                "receiver hotspot ssid specifier");
        check(DirectConfig.receiverPlan(28, "DIRECT-SB-AB12")
                == DirectConfig.ReceiverPlan.SPECIFIER,
                "receiver api28 specifier");
        check(DirectConfig.receiverPlan(35, null)
                == DirectConfig.ReceiverPlan.SPECIFIER, "receiver null specifier");
    }

    private static void testProbe() {
        byte[] probe = DirectConfig.probeBytes();
        check(DirectConfig.isProbe(probe, probe.length), "probe round trip");
        check(!DirectConfig.isProbe(probe, probe.length - 1),
                "probe truncated rejected");
        byte[] beacon = "SHAREBRIDGE/2|abc|47777|dev|3"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        check(!DirectConfig.isProbe(beacon, beacon.length),
                "beacon is not a probe");
        byte[] padded = new byte[probe.length + 4];
        System.arraycopy(probe, 0, padded, 0, probe.length);
        check(DirectConfig.isProbe(padded, probe.length),
                "probe with buffer slack");
        check(!DirectConfig.isProbe(padded, padded.length),
                "probe with trailing bytes rejected");
        check(!DirectConfig.isProbe(null, 0), "probe null rejected");
    }

    private static void testCustomCredentials() {
        // Empty means random: always acceptable.
        check(DirectConfig.ssidError("") == null, "empty ssid ok (random)");
        check(DirectConfig.ssidError(null) == null, "null ssid ok (random)");
        check(DirectConfig.passphraseError("") == null, "empty pass ok (random)");
        check(!DirectConfig.hasCustom(""), "empty not custom");
        check(DirectConfig.hasCustom("x"), "non-empty custom");

        // SSID: 1-32 UTF-8 bytes, no control chars.
        check(DirectConfig.ssidError("MyHotspot") == null, "ascii ssid ok");
        check(DirectConfig.ssidError("我的热点") == null, "chinese ssid ok");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 32; i++) sb.append('a');
        check(DirectConfig.ssidError(sb.toString()) == null, "32-byte ssid ok");
        check(DirectConfig.ssidError(sb.toString() + "a") != null,
                "33-byte ssid rejected");
        StringBuilder cn = new StringBuilder();
        for (int i = 0; i < 11; i++) cn.append('热');
        check(DirectConfig.ssidError(cn.toString()) != null,
                "11 chinese chars = 33 bytes rejected");
        check(DirectConfig.ssidError("bad\nname") != null,
                "control char ssid rejected");
        check(DirectConfig.ssidError("with space") == null, "space ssid ok");

        // Passphrase: 8-63 printable ASCII.
        check(DirectConfig.passphraseError("1234567") != null, "7-char pass rejected");
        check(DirectConfig.passphraseError("12345678") == null, "8-char pass ok");
        StringBuilder pb = new StringBuilder();
        for (int i = 0; i < 63; i++) pb.append('x');
        check(DirectConfig.passphraseError(pb.toString()) == null, "63-char pass ok");
        check(DirectConfig.passphraseError(pb.toString() + "x") != null,
                "64-char pass rejected");
        check(DirectConfig.passphraseError("密码password") != null,
                "non-ascii pass rejected");
        check(DirectConfig.passphraseError("with space!") == null,
                "space/symbol pass ok");
        check(DirectConfig.passphraseError("tab\there123") != null,
                "tab pass rejected");

        // P2P group name construction.
        check(DirectConfig.p2pSsidFor("") == null, "p2p empty -> random");
        check(DirectConfig.p2pSsidFor(null) == null, "p2p null -> random");
        check("DIRECT-MyNet".equals(DirectConfig.p2pSsidFor("MyNet")),
                "p2p prefix added");
        check("DIRECT-MyNet".equals(DirectConfig.p2pSsidFor("DIRECT-MyNet")),
                "p2p prefix not doubled");
        check(DirectConfig.p2pSsidError("MyNet") == null, "p2p name ok");
        check(DirectConfig.p2pSsidError("") == null, "p2p empty ok");
        check(DirectConfig.p2pSsidError("我的热点") != null,
                "p2p chinese name rejected");
        check(DirectConfig.p2pSsidError("with space") != null,
                "p2p space name rejected");
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 26; i++) longName.append('a');
        check(DirectConfig.p2pSsidError(longName.toString()) != null,
                "p2p prefixed over 32 rejected");
        check(DirectConfig.ssidError(longName.toString()) == null,
                "same name fine for cmd wifi");
    }

    private static void testJoinFailureText() {
        String perm = DirectConfig.joinFailureText(
                "com.sharebridge.app was not granted either of these permissions:"
                        + "android.permission.CHANGE_NETWORK_STATE,"
                        + "android.permission.WRITE_SETTINGS", true);
        check(perm.contains("切换网络所需权限"), "join permission friendly");
        check(perm.contains("手动连接发送端热点"), "join permission way out");
        check(!perm.contains("CHANGE_NETWORK_STATE"), "join no raw permission dump");
        check(DirectConfig.joinFailureText(new SecurityException("denied"))
                .contains("切换网络所需权限"), "join security exception");
        check(DirectConfig.joinFailureText("", false).contains("未返回具体原因"),
                "join empty detail");
        check(DirectConfig.joinFailureText("password mismatch", false)
                .contains("password mismatch"), "join detail kept short");
        // The WPA3 retry decision relies on this classifier, so pin it.
        check(DirectConfig.joinFailedForPermission(perm), "join permission classified");
        check(!DirectConfig.joinFailedForPermission(
                DirectConfig.joinFailureText("password mismatch", false)),
                "join non-permission not classified");
        check(!DirectConfig.joinFailedForPermission(null), "join null not classified");
    }
}
