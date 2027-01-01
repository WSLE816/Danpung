// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

/** Reference grammar of the shipped nonsecret SystemProperties announcement. */
public final class DiscoveryParityTest {
    private static final String[] TOKENS = {"", "0", "1", "00", "01", "06", "08", "10", "11", "42",
            "999", "1000", "1001", "4000", "4001", "9007199254740993", "9223372036854775807",
            "9223372036854775808", "0000000000000000001", "00000000000000000001",
            "+1", "-1", " 1", "2;", ";", "x", "\u0661", "\uFF11", "1\u0000", "9\n"};
    private static final long[] TIMES = {-1, 0, 1, 999, 1000, 1001, 3999, 4000,
            Long.MIN_VALUE, Long.MAX_VALUE - 3001, Long.MAX_VALUE - 3000, Long.MAX_VALUE - 1, Long.MAX_VALUE};
    private static final ApLease LEASE = new ApLease(42, 1, 999, 4000, "test", "", "", "", "", 0, 0, 0, 0);
    private static int checked;

    private static long decimal(String token, int max) {
        if (token.length() == 0 || token.length() > max) return -1;
        for (int i=0; i<token.length(); i++)
            if (token.charAt(i) < '0' || token.charAt(i) > '9') return -1;
        try { return Long.parseLong(token); }
        catch (NumberFormatException tooLarge) { return -1; }
    }

    private static void check(String input, long now) {
        long[] expected = null;
        int status = -1;
        boolean pending = false;
        if (input != null && input.length() <= 91) {
            String[] fields = input.split(";", -1);
            if (fields.length == 5 && "1".equals(fields[0])) {
                long code = decimal(fields[1], 2);
                long epoch = decimal(fields[2], 19);
                long generation = decimal(fields[3], 19);
                long end = decimal(fields[4], 19);
                if (code >= 0 && code <= 10 && epoch > 0 && generation >= 0) status = (int) code;
                if (epoch > 0 && generation > 0) {
                    if ("0".equals(fields[1]) && now >= 0 && end > now && end - now <= 3000)
                        expected = new long[]{epoch, generation, end};
                    pending = ("6".equals(fields[1]) || "8".equals(fields[1])) && "0".equals(fields[4]);
                }
            }
        }
        boolean live = expected != null && expected[0] == 42 && expected[1] == 1 && now >= 999 && now < 4000;
        if (!Arrays.equals(ApLease.gate(input, now), expected) || ApLease.pending(input) != pending
                || LEASE.current(input, now) != live)
            throw new AssertionError("discovery case " + checked);
        for (int used=0; used<=1; used++) {
            int absent = (pending || expected != null) ? 2 : status == 1 || used == 0 ? 0
                    : status == 2 ? 2 : 3;
            if (ExistingApClient.classifyState(input, now, LEASE, used != 0) != (live ? 1 : absent)
                    || ExistingApClient.classifyState(input, now, null, used != 0) != absent)
                throw new AssertionError("route case " + checked);
        }
        checked++;
    }

    // Check the authenticated response itself. A discovery hint alone never supplies credentials.
    private static void reply(boolean valid, String ip, int prefix, String iface, String ssid, String mac)
            throws IOException {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(wire);
        out.writeInt(ApLease.MAGIC); out.writeInt(ApLease.VERSION); out.writeInt(0);
        out.writeLong(42); out.writeLong(1); out.writeLong(1000); out.writeLong(4000);
        out.writeUTF(iface); out.writeUTF(ssid); out.writeUTF("synthetic"); out.writeUTF(mac);
        out.writeUTF(ip); out.writeInt(prefix); out.writeInt(5180); out.writeInt(36); out.writeInt(2);
        try {
            ApLease lease = ApLease.read(new ByteArrayInputStream(wire.toByteArray()), 0, 1000);
            if (!valid || lease == null || !ip.equals(lease.ipv4) || prefix != lease.prefix
                    || !iface.equals(lease.iface) || !ssid.equals(lease.ssid) || !mac.equals(lease.bssid))
                throw new AssertionError("lease response " + checked);
        } catch (IOException rejected) {
            if (valid) throw rejected;
        }
        checked++;
    }

    private static void leaseReplies() throws IOException {
        String mac = "02:ab:CD:03:04:05", ip = "192.168.1.2";
        for (int prefix=1; prefix<=30; prefix++) {
            // 128.0.0.0 is the network address for every prefix tested.
            int mask = -1 >>> prefix;
            for (int host : new int[]{0, 1, mask - 1, mask}) {
                String s = (128 + (host >>> 24)) + "." + ((host >>> 16) & 255) + "."
                        + ((host >>> 8) & 255) + "." + (host & 255);
                reply(host > 0 && host < mask && (host >>> 24) < 96, s, prefix, "wlan0", "test", mac);
            }
        }
        for (String s : new String[]{"", ".1.1.1", "1.1.1.", "1..2.3", "1.2.3", "1.2.3.4.5",
                "1.1.1.0001", "256.1.2.3", "1.2.3.256", "1.2.3.+1", "1.2.3.\u0661", "1.2.3.4 ",
                "0.1.1.1", "127.0.0.1", "169.254.1.2", "224.1.1.1"})
            reply(false, s, 24, "wlan0", "test", mac);
        for (int prefix : new int[]{0, 31, 32}) reply(false, ip, prefix, "wlan0", "test", mac);
        reply(true, "010.000.001.003", 24, "rtwlan012", "한글", mac);
        reply(true, "192.168.43.1", 24, "dl3ap0", "test", mac);
        reply(true, "192.168.43.1", 24, "tether", "test", mac);
        for (String iface : new String[]{"tether0", "tether+", "tether ", "rndis0", "Tether", "dl3ap", "dl3ap1", "dl3ap00", "dl3ap0+", "kpp0"})
            reply(false, ip, 24, iface, "test", mac);
        reply(true, "169.255.1.2", 24, "ap1", "12345678901234567890123456789한", mac);
        reply(false, ip, 24, "ap1", "123456789012345678901234567890한", mac);
        reply(false, ip, 24, "ap1", "", mac);
        reply(true, ip, 24, "ap1", "AB\ud83c\udf41", mac);
        reply(false, ip, 24, "ap1", "AB\ud83c", mac);
        reply(false, ip, 24, "ap1", "\udf41CD", mac);
        reply(false, ip, 24, "ap1", "\u0000", mac);
        reply(false, ip, 24, "ap1234", "test", mac);
        reply(false, ip, 24, "ap", "test", mac);
        for (String s : new String[]{"01:00:00:00:00:00", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff",
                "02:00:00:00:00:0g", "02:03:04:05:06", "02.00.00.00.00.01"})
            reply(false, ip, 24, "ap1", "test", s);
    }

    public static void main(String[] args) throws IOException {
        if (!WirelessPolicy.available()) throw new AssertionError("wireless JNI required");
        leaseReplies();
        check(null, 0);
        check("", 0);
        check("1;1;1;0;" + new String(new char[83]), 1000);
        check("1;1;1;0;" + new String(new char[84]), 1000);
        for (long now : TIMES) for (String token : TOKENS) {
            check("1;0;42;1;" + token, now);
            check("1;6;42;" + token + ";0", now);
            check("1;8;" + token + ";1;0", now);
            check("1;" + token + ";42;1;4000", now);
        }
        Random r = new Random(3109);
        for (int i=0; i<65536; i++) {
            String[] fields = {"1", String.valueOf(i % 11), "42", "1", i % 11 == 0 ? "4000" : "0"};
            for (int j=0; j < i % 4; j++) fields[r.nextInt(5)] = TOKENS[r.nextInt(TOKENS.length)];
            String input = fields[0]+";"+fields[1]+";"+fields[2]+";"+fields[3]+";"+fields[4];
            check(input, i % 7 == 0 ? 1000 : TIMES[r.nextInt(TIMES.length)]);
        }
        long[] g = ApLease.gate("1;0;42;1;4000",1000);
        g[0] = 0;
        check("1;0;42;1;4000",1000);
        System.out.println("DiscoveryParityTest passed=" + checked);
    }
}
