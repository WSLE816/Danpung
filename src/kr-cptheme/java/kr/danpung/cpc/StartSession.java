// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted 2026-11-11 for Danpung from EV Routing 0.4.3-ioniq6.15 StartSession.java.
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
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
    static final String ASSET = "44C9FA31EC";
    static final int ASSET_VERSION = 985;
    static final String SDK = "19.0";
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
        return encode(ssid, psk, channel, addresses, device, pairingId, sourceVersion, port, false, true);
    }

    private static byte[] encode(String ssid, String psk, int channel, List<String> addresses,
                         String device, String pairingId, String sourceVersion, int port, boolean builtIn, boolean themed) {
        byte[] ssidBytes = string(ssid, 32);
        byte[] pskBytes = string(psk, 64);
        if (psk.length() < 8 || (psk.length() == 64 && !psk.matches("[0-9a-fA-F]{64}")))
            throw new IllegalArgumentException("invalid hotspot key length");
        if (channel < 0 || channel > 255 || addresses == null || addresses.isEmpty() || addresses.size() > MAX_ADDRESSES)
            throw new IllegalArgumentException("missing hotspot address or channel");
        if (port < 1 || port > 65535)
            throw new IllegalArgumentException("invalid AirPlay port");
        if (device == null || !device.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}"))
            throw new IllegalArgumentException("invalid AirPlay device identifier");
        if (pairingId == null || !pairingId.matches("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw new IllegalArgumentException("invalid AirPlay pairing identifier");
        if (sourceVersion == null || !sourceVersion.matches("[0-9]+(\\.[0-9]+)*") || sourceVersion.length() > 31)
            throw new IllegalArgumentException("invalid receiver version");
        ByteArrayOutputStream wireless = new ByteArrayOutputStream();
        param(wireless, 0, ssidBytes);
        param(wireless, 1, pskBytes);
        if (builtIn || channel > 0) {
            param(wireless, 2, new byte[] { (byte)channel });
        }
        ByteArrayOutputStream ipList = new ByteArrayOutputStream();
        for (String address : addresses) {
            if (address == null || !address.matches("[0-9a-fA-F:.]+"))
                throw new IllegalArgumentException("invalid hotspot address");
            byte[] ip = string(address, 45);
            ipList.write(ip, 0, ip.length);
        }
        // Wireless attribute 3 is one list of NUL-terminated addresses.
        param(wireless, 3, ipList.toByteArray());
        byte[] wirelessBytes = wireless.toByteArray();
        ByteArrayOutputStream params = new ByteArrayOutputStream();
        param(params, 1, wirelessBytes);
        param(params, 2, u32(port));
        param(params, 3, string(device, 17));
        param(params, 4, string(pairingId, 36));
        param(params, 5, string(sourceVersion, 31));
        param(params, 6, string(SDK, 8));
        if (themed) {
            ByteArrayOutputStream asset = new ByteArrayOutputStream();
            param(asset, 0, string(ASSET, 10));
            param(asset, 1, u32(ASSET_VERSION));
            param(params, 7, asset.toByteArray());
        }
        byte[] body = params.toByteArray();
        int length = 6 + body.length;
        if (length > MAX_FRAME) {
            java.util.Arrays.fill(pskBytes, (byte)0);
            java.util.Arrays.fill(wirelessBytes, (byte)0);
            java.util.Arrays.fill(body, (byte)0);
            throw new IllegalArgumentException("start-session frame too large");
        }
        byte[] frame = new byte[length];
        frame[0] = 0x40; frame[1] = 0x40;
        frame[2] = (byte)(length >>> 8); frame[3] = (byte)length;
        frame[4] = 0x43; frame[5] = 1;
        System.arraycopy(body, 0, frame, 6, body.length);
        java.util.Arrays.fill(pskBytes, (byte)0);
        java.util.Arrays.fill(wirelessBytes, (byte)0);
        java.util.Arrays.fill(body, (byte)0);
        return frame;
    }

    private static byte[] string(String value, int maximum) {
        if (value == null || value.length() == 0 || value.indexOf('\0') >= 0)
            throw new IllegalArgumentException("empty or invalid protocol string");
        byte[] bytes = value.getBytes(UTF8);
        if (bytes.length > maximum) throw new IllegalArgumentException("protocol string too long");
        byte[] out = new byte[bytes.length + 1];
        System.arraycopy(bytes, 0, out, 0, bytes.length);
        return out;
    }

    private static void param(ByteArrayOutputStream out, int id, byte[] bytes) {
        int length = bytes.length + 4;
        out.write(length >>> 8); out.write(length); out.write(id >>> 8); out.write(id);
        out.write(bytes, 0, bytes.length);
    }

    private static byte[] u32(int v) {
        return new byte[] { (byte)(v >>> 24), (byte)(v >>> 16), (byte)(v >>> 8), (byte)v };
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
            if (lease != null) {
                String ssid = field(lease, "ssid");
                String psk = field(lease, "psk");
                String iface = field(lease, "iface");
                String ipv4 = field(lease, "ipv4");
                int channel = intField(lease, "channel");
                if (channel <= 0 || channel > 255) channel = 0;
                List<String> addresses = mergeLeaseAddresses(addresses(iface), ipv4);
                why = ssid == null || psk == null ? WHY_KEY : addresses.isEmpty() ? WHY_ADDRESS : WHY_FRAME;
                byte[] frame = encode(ssid, psk, channel, addresses, identity[0], identity[1], identity[2],
                        DEFAULT_PORT, false, themed);
                facts[0] = 4;
                frameFacts(facts, addresses, channel, frame.length);
                int frequency = intField(lease, "frequency");
                if (frequency > 0 && channel > 0) {
                    int expected = channel == 14 ? 2484 : channel <= 13 ? 2407 + 5 * channel
                        : channel >= 36 && channel <= 177 ? 5000 + 5 * channel : -1;
                    facts[8] = expected == frequency ? 1 : 0;
                }
                why = 0;
                return frame;
            }
            if (externalOwned()) {
                why = WHY_AP;
                return null;
            }
            why = WHY_WIFI;
            Object wifi = context.getSystemService("wifi");
            if (wifi == null) return null;
            why = WHY_AP;
            Object config = wifi.getClass().getMethod("getWifiApConfiguration").invoke(wifi);
            if (config == null) return null;
            String[] creds = builtInCredentials(
                wifi, config,
                DanpungClimate.prop("wifi.info.auth"),
                DanpungClimate.prop("wifi.info.factory_ssid"),
                DanpungClimate.prop("wifi.info.factory_pw"), facts);
            String ssid = creds != null ? creds[0] : null;
            String psk = creds != null ? creds[1] : null;
            // The working V039 CarPlayStartSession (0x4301) carries the channel field
            // even when the built-in AP uses automatic channel selection.
            int channel = configuredChannel(config, DanpungClimate.prop("wifi.info.channel"));
            List<String> addresses = builtInAddresses();
            why = ssid == null || psk == null ? WHY_KEY : addresses.isEmpty() ? WHY_ADDRESS : WHY_FRAME;
            byte[] frame = encode(ssid, psk, channel, addresses, identity[0], identity[1], identity[2],
                    DEFAULT_PORT, true, themed);
            frameFacts(facts, addresses, channel, frame.length);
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
        return builtInCredentials(wifi, config, authOverride, factorySsid, factoryPsk, new int[9]);
    }

    private static String[] builtInCredentials(Object wifi, Object config, String authOverride,
                                               String factorySsid, String factoryPsk, int[] facts) {
        if (config == null) return null;
        String[] normal = { unquote(field(config, "SSID")), unquote(field(config, "preSharedKey")) };
        String connSsid = field(config, "ConnectivitySSID"), connPsk = field(config, "ConnectivityPSK");
        boolean hasMode = hasField(config, "apMode"), hasVendor = hasField(config, "vendorSpecific");
        int mode = hasMode ? intField(config, "apMode") : liveWifiApMode(wifi);
        boolean vendor = rawField(config, "vendorSpecific") != null;
        facts[1] = mode >= 0 && mode <= 2 ? mode : -1;
        facts[2] = hasVendor ? (vendor ? 1 : 0) : -1;
        String[] chosen;
        if (authOverride != null && authOverride.length() > 0) {
            facts[0] = 1;
            chosen = normal;
        } else if (factorySsid != null && factorySsid.length() > 0
                && factoryPsk != null && factoryPsk.length() > 0) {
            facts[0] = 2;
            chosen = new String[] { factorySsid, factoryPsk };
        } else if ((hasMode || hasVendor) ? ((!hasVendor || vendor) && mode == 2)
                                         : connSsid != null && connPsk != null) {
            facts[0] = 3;
            chosen = (connSsid != null && connPsk != null) ? new String[] { connSsid, connPsk } : null;
        } else {
            facts[0] = 1;
            chosen = normal;
        }
        // V039 OnSendWifiInformation advertises the connectivity pair from its configuration.
        // This compares the same fields now, not a capture of the transmitted 0x5703.
        if (chosen != null && connSsid != null && connPsk != null)
            facts[3] = connSsid.equals(chosen[0]) && connPsk.equals(chosen[1]) ? 1 : 0;
        return chosen;
    }

    static int configuredChannel(Object config, String override) {
        // V039 startAccessPoint reads mode and band from the very same WifiConfiguration.
        int channel;
        if (override != null && override.length() != 0) channel = Integer.parseInt(override);
        else if (intField(config, "apMode") != 2 && Boolean.TRUE.equals(rawField(config, "is24GHzBand")))
            channel = intField(config, "channel24GHzBand");
        else if (hasField(config, "channel")) channel = intField(config, "channel");
        else channel = intField(config, "apChannel");
        if (channel < 0 || channel > 255) throw new IllegalArgumentException("invalid AP channel");
        return channel;
    }

    private static void frameFacts(int[] facts, List<String> addresses, int channel, int length) {
        facts[4] = channel; facts[5] = 0; facts[6] = 0; facts[7] = length;
        for (String address : addresses) {
            if (address.indexOf(':') >= 0) facts[6]++;
            else facts[5]++;
        }
    }

    /** Compare only identity fields of the private reply and the current native /info capture. */
    static int identityMatch(byte[] frame, File file, long initialStamp) {
        long stamp = file.lastModified();
        if (frame == null || stamp == 0 || stamp == initialStamp) return -1;
        String[] actual = identity(file);
        if (actual == null || stamp != file.lastModified()) return -1;
        int matched = 0;
        for (int pos = 6; pos + 4 <= frame.length;) {
            int n = ((frame[pos] & 255) << 8) | (frame[pos+1] & 255);
            int tag = ((frame[pos+2] & 255) << 8) | (frame[pos+3] & 255);
            if (n < 4 || n > frame.length-pos) return -1;
            if (tag >= 3 && tag <= 5) {
                if (n < 6 || frame[pos+n-1] != 0) return -1;
                if (!actual[tag-3].equals(new String(frame, pos+4, n-5, UTF8))) return 0;
                matched |= 1 << (tag-3);
            }
            pos += n;
        }
        return matched == 7 ? 1 : -1;
    }

    private static int liveWifiApMode(Object wifi) {
        if (wifi == null) return -1;
        try {
            Object value = wifi.getClass().getMethod("getWifiApMode").invoke(wifi);
            return value instanceof Integer ? ((Integer) value).intValue() : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean hasField(Object target, String name) {
        try {
            target.getClass().getField(name);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static Object rawField(Object target, String name) {
        try {
            return target.getClass().getField(name).get(target);
        } catch (Exception e) {
            return null;
        }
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

    private static int intField(Object target, String name) {
        try {
            return target.getClass().getField(name).getInt(target);
        } catch (Exception e) { return 0; }
    }

    static String[] identity(File path) {
        try {
            byte[] bytes = readBounded(path, 320);
            if (bytes == null) return null;
            String device = null, pairing = null, version = null;
            for (String line : new String(bytes, UTF8).split("\n")) {
                if (line.startsWith("deviceID=") && device == null) device = line.substring(9);
                else if (line.startsWith("pi=") && pairing == null) pairing = line.substring(3);
                else if (line.startsWith("sourceVersion=") && version == null) version = line.substring(14);
                else return null;
            }
            java.util.Arrays.fill(bytes, (byte)0);
            return device != null && pairing != null && version != null ? new String[] { device, pairing, version } : null;
        } catch (Exception e) { return null; }
    }

    static byte[] readBounded(File file, int limit) throws java.io.IOException {
        if (!file.isFile() || !file.getCanonicalFile().equals(file.getAbsoluteFile()) || file.length() > limit) return null;
        InputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[limit + 1];
            int n;
            while ((n = in.read(b)) >= 0) {
                if (out.size() + n > limit) return null;
                out.write(b, 0, n);
            }
            return out.toByteArray();
        } finally { in.close(); }
    }

    private static String field(Object config, String name) {
        try {
            Object value = config.getClass().getField(name).get(config);
            return value instanceof String && ((String)value).length() > 0 ? (String)value : null;
        } catch (Exception e) { return null; }
    }

    private static String unquote(String value) {
        return value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
            ? value.substring(1, value.length() - 1) : value;
    }

    /** Diagnostics only: 0 no address to offer, 1 built-in, 2 external lease, 3 external not ready, -1 unreadable. */
    static int accessPointCode() {
        try {
            Object lease = externalLease();
            if (lease != null) return mergeLeaseAddresses(addresses(field(lease, "iface")), field(lease, "ipv4")).isEmpty() ? 0 : 2;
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
        List<String> v4 = new ArrayList<String>();
        List<String> v6 = new ArrayList<String>();
        if (input != null) {
            for (InetAddress address : input) {
                List<String> family;
                if (address instanceof Inet6Address && address.isLinkLocalAddress()) family = v6;
                else if (address instanceof Inet4Address && address.isSiteLocalAddress()) family = v4;
                else continue;
                String text = address.getHostAddress();
                if (text == null || text.length() == 0) continue;
                int scope = text.indexOf('%');
                if (scope >= 0) text = text.substring(0, scope);
                if (family.size() < MAX_ADDRESSES && !family.contains(text)) family.add(text);
            }
        }
        return v6.isEmpty() ? v4 : v6;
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
        if (text == null || text.length() < 7 || text.length() > 15) return false;
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] oct = new int[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.length() == 0 || p.length() > 3) return false;
            int v = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') return false;
                v = v * 10 + (c - '0');
            }
            if (v > 255 || (p.length() > 1 && p.charAt(0) == '0')) return false;
            oct[i] = v;
        }
        return oct[0] == 10
            || (oct[0] == 172 && oct[1] >= 16 && oct[1] <= 31)
            || (oct[0] == 192 && oct[1] == 168);
    }
}
