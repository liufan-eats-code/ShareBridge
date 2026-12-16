import com.sharebridge.app.ConnectQr;

import java.util.Arrays;
import java.util.Collections;

/** Host tests for the QR connect payload codec. No network/Android. */
public final class ConnectQrTest {
    private static int checks;
    private static int failures;

    private static void check(boolean cond, String name) {
        checks++;
        if (!cond) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private static void expectBad(String text, String name) {
        try {
            ConnectQr.decode(text);
            check(false, name + " (should throw)");
        } catch (IllegalArgumentException e) {
            check(e.getMessage() != null && !e.getMessage().isEmpty(), name);
        }
    }

    public static void main(String[] args) {
        // LAN round-trip, multiple hosts, unicode name.
        String lan = ConnectQr.encode(
                Arrays.asList("192.168.1.5", "10.0.0.8"), 47777, "123456",
                "abcdef0123456789", "小米 14 Pro", null, null);
        ConnectQr.Payload p = ConnectQr.decode(lan);
        check(p.version == 2, "lan version");
        check(p.hosts.size() == 2 && "192.168.1.5".equals(p.hosts.get(0))
                && "10.0.0.8".equals(p.hosts.get(1)), "lan hosts");
        check(p.port == 47777, "lan port");
        check("123456".equals(p.code), "lan code");
        check("abcdef0123456789".equals(p.session), "lan session");
        check("小米 14 Pro".equals(p.name), "lan name unicode");
        check(p.ssid.isEmpty() && p.pass.isEmpty(), "lan no hotspot");

        // Direct round-trip with hotspot credentials incl. special chars.
        String direct = ConnectQr.encode(
                Collections.singletonList("192.168.43.1"), 47777, "654321",
                "00ff", "Pixel", "DIRECT-SB-AB12", "a+b c&d=e");
        ConnectQr.Payload d = ConnectQr.decode(direct);
        check("DIRECT-SB-AB12".equals(d.ssid), "direct ssid");
        check("a+b c&d=e".equals(d.pass), "direct pass special chars");
        check(d.hosts.size() == 1, "direct host");

        // Bad inputs get explicit errors, never silent acceptance.
        expectBad(null, "null");
        expectBad("", "empty");
        expectBad("https://example.com", "foreign qr");
        expectBad("sharebridge://connect?host=192.168.1.5", "missing version");
        expectBad("sharebridge://connect?v=1&host=192.168.1.5", "version mismatch");
        expectBad("sharebridge://connect?v=2", "no host");
        expectBad("sharebridge://connect?v=2&host=999.1.1.1", "invalid host only");
        expectBad("sharebridge://connect?v=2&host=192.168.1.5&port=70000", "bad port");
        expectBad("sharebridge://connect?v=x&host=192.168.1.5", "bad version value");

        // Duplicate/invalid hosts are filtered, valid ones kept in order.
        ConnectQr.Payload f = ConnectQr.decode(
                "sharebridge://connect?v=2&host=192.168.1.5,bogus,192.168.1.5,192.168.1.6");
        check(f.hosts.size() == 2 && "192.168.1.6".equals(f.hosts.get(1)),
                "host filtering/dedup");
        check(f.port == 47777, "default port");

        System.out.println("ConnectQrTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) System.exit(1);
    }
}
