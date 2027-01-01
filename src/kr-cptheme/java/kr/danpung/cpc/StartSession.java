// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted 2026-11-11 for Danpung from EV Routing 0.4.3-ioniq6.15 StartSession.java.
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import kr.danpung.dnative.NativeFiles;
import android.content.Context;
import java.io.File;
import kr.danpung.usbexisting.WirelessPolicy;
import java.nio.ByteBuffer;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/** Encodes the existing iAP2 CarPlayStartSession frame. All car-specific values come from this HU. */
final class StartSession {
    static final int MAX_FRAME = 512;
    static final int MAX_ADDRESSES = 4;
    // V039 advertises this receiver with Bonjour. Other listeners in DiPO may start before AirPlay.
    static final int DEFAULT_PORT = 7000;
    static final Charset UTF8 = Charset.forName("UTF-8");

    static final int WHY_IDENTITY_ABSENT = 21, WHY_IDENTITY_INVALID = 22, WHY_WIFI = 23, WHY_AP = 24, WHY_KEY = 25,
        WHY_ADDRESS = 26, WHY_FRAME = 27;
    static volatile int why;
    /** Host-test injection points for synthetic AP/address state; null/false in production. */
    static volatile Object testExternalLease;
    static volatile boolean testExternalOwned;
    static volatile List<String> testBuiltInAddresses;

    private StartSession() { }

    static byte[] encode(String ssid, String psk, int channel, List<String> addresses,
                         String device, String pairingId, String sourceVersion) {
        return encode(ssid, psk, channel, addresses, device, pairingId, sourceVersion, DEFAULT_PORT);
    }

    static byte[] encode(String ssid, String psk, int channel, List<String> addresses,
                         String device, String pairingId, String sourceVersion, int port) {
        return encode(ssid, psk, channel, addresses, device, pairingId, sourceVersion, port, false, true, null);
    }

    private static byte[] encode(String ssid, String psk, int channel, List<String> addresses,
                         String device, String pairingId, String sourceVersion, int port, boolean builtIn, boolean themed, int[] facts) {
        if (psk == null || psk.indexOf('\0') >= 0 || psk.length() > 64
                || addresses == null || addresses.size() > MAX_ADDRESSES) throw new IllegalArgumentException();
        String[] data = new String[4 + addresses.size()];
        data[0] = ssid; data[1] = device; data[2] = pairingId; data[3] = sourceVersion;
        for (int i = 4; i < data.length; i++) data[i] = addresses.get(i - 4);
        byte[] key = psk.getBytes(UTF8);
        try {
            // Rust reserves a zero-filled TLV. Only this final copy contains the key.
            int flags = key.length | psk.length() << 8 | (psk.length() == 64 && psk.matches("[0-9a-fA-F]{64}") ? 65536 : 0)
                    | (builtIn ? 1 << 17 : 0) | (themed ? 1 << 18 : 0);
            ByteBuffer encoded = WirelessPolicy.fields(446,flags,channel,port,data);
            if (encoded == null || encoded.remaining() < 10) throw new IllegalArgumentException("start session fields");
            int offset = encoded.getShort() & 65535;
            byte[] frame = new byte[encoded.remaining() - 2];
            encoded.get(frame);
            if (facts != null) {
                facts[4] = channel;
                facts[5] = encoded.get() & 255;
                facts[6] = encoded.get() & 255;
                facts[7] = frame.length;
            }
            System.arraycopy(key,0,frame,offset,key.length);
            return frame;
        } finally { java.util.Arrays.fill(key,(byte)0); }
    }

    static byte[] build(Context context, File directory) {
        return build(context, directory, new int[9]);
    }

    /** Counts and enum codes only. Unknown independent RF/peer observations stay unknown. */
    static byte[] build(Context context, File directory, int[] facts) {
        return build(context, directory, facts, true);
    }

    static byte[] build(Context context, File directory, int[] facts, boolean themed) {
        java.util.Arrays.fill(facts, -1);
        try {
            File record = new File(directory, "cpc-airplay");
            why = record.isFile() ? WHY_IDENTITY_INVALID : WHY_IDENTITY_ABSENT;
            String[] identity = identity(record);
            if (identity == null) return null;
            Object lease = externalLease();
            String ssid, psk;
            int channel, frequency = 0;
            List<String> addresses;
            if (lease != null) {
                ssid = WirelessPolicy.field(lease, "ssid");
                psk = WirelessPolicy.field(lease, "psk");
                channel = WirelessPolicy.intField(lease, "channel");
                frequency = WirelessPolicy.intField(lease, "frequency");
                addresses = leaseAddresses(lease);
            } else {
                why = WHY_AP;
                if (externalOwned()) return null;
                why = WHY_WIFI;
                Object wifi = context.getSystemService("wifi");
                if (wifi == null) return null;
                why = WHY_AP;
                Object config = wifi.getClass().getMethod("getWifiApConfiguration").invoke(wifi);
                if (config == null) return null;
                String[] creds = WirelessPolicy.builtInCredentials(wifi, config,
                        DanpungClimate.prop("wifi.info.auth"), DanpungClimate.prop("wifi.info.factory_ssid"),
                        DanpungClimate.prop("wifi.info.factory_pw"), facts);
                ssid = creds == null ? null : creds[0];
                psk = creds == null ? null : creds[1];
                channel = configuredChannel(config, DanpungClimate.prop("wifi.info.channel"));
                addresses = builtInAddresses();
            }
            int flags = WirelessPolicy.bits(lease != null, ssid != null && psk != null, !addresses.isEmpty());
            int plan = WirelessPolicy.decide(900,flags,channel,frequency);
            why = plan >= 0 && plan < 256 ? plan : WHY_FRAME;
            if (plan < 256) return null;
            byte[] frame = encode(ssid, psk, plan & 255, addresses, identity[0], identity[1], identity[2],
                    DEFAULT_PORT, lease == null, themed, facts);
            if (lease != null) facts[0] = 4;
            facts[8] = (plan >>> 9) - 1;
            why = 0;
            return frame;
        } catch (Exception e) {
            // A missing or invalid local field keeps the theme unadvertised. Never include values in logs.
            return null;
        }
    }

    /** Mirrors V039 NetworkManagementService.startAccessPoint() credential selection order. */
    static String[] resolveBuiltInCredentials(Object wifi, Object config,
                                              String authOverride, String factorySsid, String factoryPsk) {
        return WirelessPolicy.builtInCredentials(wifi, config, authOverride, factorySsid, factoryPsk, new int[9]);
    }

    static int configuredChannel(Object config, String override) {
        return WirelessPolicy.configuredChannel(config,override);
    }

    /** Compare only identity fields of the private reply and the current native /info capture. */
    static int identityMatch(byte[] frame, File file, long initialStamp) {
        if (frame == null || frame.length < 10) return -1;
        long stamp = file.lastModified();
        ByteBuffer header = ByteBuffer.wrap(frame);
        int next = WirelessPolicy.decide(449,frame.length,header.getInt(),header.getInt(),header.getShort(),
                initialStamp,stamp);
        if (next < 0) return -1;
        String[] actual = identity(file);
        if (actual == null || stamp != file.lastModified()) return -1;
        byte[] raw = WirelessPolicy.packet(444,0,0,0, java.util.Arrays.copyOfRange(frame,next,frame.length));
        return raw == null ? -1 : java.util.Arrays.equals(actual, strings(raw)) ? 1 : 0;
    }

    private static String[] strings(byte[] raw) {
        ByteBuffer data = ByteBuffer.wrap(raw);
        return new String[]{WirelessPolicy.field(data), WirelessPolicy.field(data), WirelessPolicy.field(data)};
    }

    /** Reads the active Class 3 external AP lease in HKMC_DiPO via reflection (zero compile-time cycle). */
    private static Object externalLease() {
        Object injected = testExternalLease;
        if (injected != null) return injected;
        try {
            return Class.forName("kr.danpung.usbexisting.ExistingApClient").getMethod("peekLease").invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** True when DiPO owns/expects an external AP (active pending/ready hint or revoked) so stock is bypassed. */
    private static boolean externalOwned() {
        if (testExternalLease != null) return false;
        if (testExternalOwned) return true;
        try {
            Object owned = Class.forName("kr.danpung.usbexisting.ExistingApClient").getMethod("externalOwned").invoke(null);
            return Boolean.TRUE.equals(owned);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static String[] identity(File path) {
        try {
            byte[] bytes = readBounded(path, 320);
            if (bytes == null) return null;
            try {
                byte[] raw = WirelessPolicy.packet(441,0,0,0,bytes);
                return raw == null ? null : strings(raw);
            } finally { java.util.Arrays.fill(bytes,(byte)0); }
        } catch (Exception e) { return null; }
    }

    static byte[] readBounded(File file, int limit) throws java.io.IOException {
        if (!file.isFile() || !file.getCanonicalFile().equals(file.getAbsoluteFile()) || file.length() > limit) return null;
        try{return NativeFiles.recordBytes(file,limit);}
        catch(java.io.IOException failed){if(file.length()>limit)return null;throw failed;}
    }

    /** Diagnostics only: 0 no address to offer, 1 built-in, 2 external lease, 3 external not ready, -1 unreadable. */
    private static List<String> leaseAddresses(Object lease) {
        return mergeLeaseAddresses(addresses(WirelessPolicy.field(lease, "iface")),
                WirelessPolicy.field(lease, "ipv4"));
    }

    static int accessPointCode() {
        try {
            Object lease = externalLease();
            if (lease != null) return leaseAddresses(lease).isEmpty() ? 0 : 2;
            return externalOwned() ? 3 : builtInAddresses().isEmpty() ? 0 : 1;
        } catch (Throwable unreadable) {
            return -1;
        }
    }

    private static List<String> builtInAddresses() {
        List<String> injected = testBuiltInAddresses;
        return injected != null ? new ArrayList<String>(injected) : addresses();
    }

    static List<String> addresses() {
        return addresses("wlan0");
    }

    static List<String> addresses(String ifaceName) {
        try {
            if (ifaceName == null || ifaceName.length() == 0) return new ArrayList<String>();
            NetworkInterface iface = NetworkInterface.getByName(ifaceName);
            if (iface == null) return new ArrayList<String>();
            List<InetAddress> found = new ArrayList<InetAddress>();
            for (Enumeration<InetAddress> e = iface.getInetAddresses(); e.hasMoreElements();) {
                found.add(e.nextElement());
            }
            return selectAddresses(found);
        } catch (Exception e) {
            return new ArrayList<String>();
        }
    }

    /** The V039 wireless receiver accepts link-local IPv6 on its AP. Keep IPv4 for IPv4-only APs. */
    static List<String> selectAddresses(List<InetAddress> input) {
        List<String> addresses = new ArrayList<String>();
        if (input == null || input.isEmpty()) return addresses;
        String[] hosts = new String[input.size()];
        for (int i=0; i<hosts.length; i++) {
            InetAddress value = input.get(i);
            if (value != null) hosts[i] = value.getHostAddress();
        }
        ByteBuffer row = WirelessPolicy.fields(443,0,0,0,hosts);
        if (row != null) while (row.hasRemaining()) addresses.add(WirelessPolicy.field(row));
        return addresses;
    }

    /** The interface list already identifies the active AP. Use the lease only while that list is empty. */
    static List<String> mergeLeaseAddresses(List<String> ifaceAddresses, String leaseIpv4) {
        if (ifaceAddresses != null && !ifaceAddresses.isEmpty()) return ifaceAddresses;
        List<String> addresses = new ArrayList<String>();
        if (isSiteLocalIpv4(leaseIpv4)) addresses.add(leaseIpv4);
        return addresses;
    }

    /** RFC 1918 site-local IPv4 check matching Inet4Address.isSiteLocalAddress() and VsChannel.localAddress(). */
    static boolean isSiteLocalIpv4(String text) {
        ByteBuffer result = WirelessPolicy.fields(442,0,0,0,text);
        return result != null && result.getInt() == 1;
    }
}
