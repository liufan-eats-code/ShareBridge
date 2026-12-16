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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Self-signed X.509 certificate for the built-in wireless ADB identity,
 * hand-encoded DER so we do not need Bouncy Castle's x509 stack (only the
 * small crypto subset libadb itself uses is vendored). Pure Java and
 * host-testable: generate, parse back with CertificateFactory, verify.
 */
public final class AdbCertGen {

    private AdbCertGen() {}

    public static KeyPair generateKeyPair() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048, new SecureRandom());
        return gen.generateKeyPair();
    }

    /** DER-encoded self-signed certificate (CN=ShareBridge, 10 years). */
    public static byte[] selfSignedDer(PublicKey pub, PrivateKey priv) throws Exception {
        // sha256WithRSAEncryption AlgorithmIdentifier
        byte[] algId = seq(concat(
                oid(new int[]{1, 2, 840, 113549, 1, 1, 11}),
                new byte[]{0x05, 0x00})); // NULL parameters
        byte[] name = distinguishedName("ShareBridge");
        long now = System.currentTimeMillis();
        byte[] validity = seq(concat(
                utcTime(new Date(now - 24L * 3600 * 1000)),
                utcTime(new Date(now + 10L * 365 * 24 * 3600 * 1000))));
        byte[] serial = integer(new BigInteger(63, new SecureRandom()).add(BigInteger.ONE));
        byte[] version = explicit(0, integer(BigInteger.valueOf(2))); // v3
        byte[] tbs = seq(concat(version, serial, algId, name, validity, name,
                pub.getEncoded())); // SubjectPublicKeyInfo is already DER
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(priv);
        sig.update(tbs);
        byte[] signature = sig.sign();
        byte[] bitString = concat(new byte[]{0x03}, length(signature.length + 1),
                new byte[]{0x00}, signature);
        return seq(concat(tbs, algId, bitString));
    }

    public static Certificate parse(byte[] der) throws Exception {
        return CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
    }

    // ------------------------------------------------------------ DER bits

    private static byte[] distinguishedName(String cn) throws Exception {
        // Name ::= SEQUENCE OF RelativeDistinguishedName (SET OF Attribute)
        byte[] attr = seq(concat(
                oid(new int[]{2, 5, 4, 3}), // commonName
                utf8String(cn)));
        return seq(set(attr));
    }

    private static byte[] utf8String(String s) throws Exception {
        byte[] v = s.getBytes("UTF-8");
        return concat(new byte[]{0x0C}, length(v.length), v);
    }

    private static byte[] utcTime(Date d) throws Exception {
        SimpleDateFormat f = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        byte[] v = f.format(d).getBytes("US-ASCII");
        return concat(new byte[]{0x17}, length(v.length), v);
    }

    private static byte[] integer(BigInteger v) {
        byte[] bytes = v.toByteArray();
        return concat(new byte[]{0x02}, length(bytes.length), bytes);
    }

    private static byte[] oid(int[] arcs) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int arc = arcs[i];
            // base-128, most significant group first
            int groups = 1;
            for (int t = arc; t >= 128; t >>= 7) groups++;
            for (int g = groups - 1; g >= 0; g--) {
                int b = (arc >> (7 * g)) & 0x7F;
                body.write(g > 0 ? b | 0x80 : b);
            }
        }
        byte[] b = body.toByteArray();
        return concat(new byte[]{0x06}, length(b.length), b);
    }

    private static byte[] seq(byte[] body) {
        return concat(new byte[]{0x30}, length(body.length), body);
    }

    private static byte[] set(byte[] body) {
        return concat(new byte[]{0x31}, length(body.length), body);
    }

    private static byte[] explicit(int tag, byte[] body) {
        return concat(new byte[]{(byte) (0xA0 + tag)}, length(body.length), body);
    }

    private static byte[] length(int len) {
        if (len < 128) return new byte[]{(byte) len};
        int bytes = 0;
        for (int t = len; t > 0; t >>= 8) bytes++;
        byte[] out = new byte[bytes + 1];
        out[0] = (byte) (0x80 | bytes);
        for (int i = bytes; i >= 1; i--) {
            out[i] = (byte) (len & 0xFF);
            len >>= 8;
        }
        return out;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }
}
