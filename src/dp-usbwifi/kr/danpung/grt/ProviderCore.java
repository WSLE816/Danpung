package kr.danpung.grt;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Own, read-only external USB Wi-Fi AP consumer. Never logs, writes or stringifies credentials. */
public final class ProviderCore {
    public static final String SOCKET = "kr.danpung.grt.usbwifi.v1";
    public static final String PROPERTY = "sys.danpung.grt.ap";
    public static final int MAGIC = 0x4c475731, VERSION = 1;
    public static final int READY = 0, BUILTIN_PRESENT = 1, BUILTIN_UNKNOWN = 2,
            GRT_ABSENT = 3, EXTERNAL_ABSENT = 3,
            GRT_STOPPED = 4, EXTERNAL_STOPPED = 4,
            STA_MODE = 5, AP_NOT_READY = 6,
            INVALID_SOURCE = 7, TRANSITION = 8, UNSUPPORTED = 9, STOPPING = 10;
    public static final long LEASE_MS = 3000L, POLL_MS = 1000L;
    public static final int BUILTIN_YES = 1, BUILTIN_NO = 0, BUILTIN_UNCERTAIN = -1, BUILTIN_NO_EXTERNAL = 2;

    public interface Clock { long now(); }
    public interface Probe {
        int builtin();
        Sample ap();
    }

    public static final class Candidate {
        public final String iface, ssid, psk, bssid, ipv4;
        public final int prefix, frequency, channel, security;
        /** Process start times and interface index, never credentials or credential hashes. */
        public final String identity;
        public Candidate(String iface, String ssid, String psk, String bssid, String ipv4,
                int prefix, int frequency, int channel, String identity) {
            this.iface = iface; this.ssid = ssid; this.psk = psk; this.bssid = bssid;
            this.ipv4 = ipv4; this.prefix = prefix; this.frequency = frequency;
            this.channel = channel; this.security = 2; this.identity = identity;
        }
        boolean same(Candidate other) {
            return other != null && eq(iface, other.iface) && eq(ssid, other.ssid)
                    && eq(psk, other.psk) && eq(bssid, other.bssid) && eq(ipv4, other.ipv4)
                    && prefix == other.prefix && frequency == other.frequency
                    && channel == other.channel && eq(identity, other.identity);
        }
    }

    public static final class Sample {
        public final int status;
        public final Candidate candidate;
        public Sample(int status) { this(status, null); }
        public Sample(Candidate candidate) { this(READY, candidate); }
        private Sample(int status, Candidate candidate) { this.status = status; this.candidate = candidate; }
    }

    public static final class Snapshot {
        public final int status;
        public final long epoch, generation, issued, expires;
        public final Candidate candidate;
        Snapshot(int status, long epoch, long generation, long issued, long expires, Candidate candidate) {
            this.status = status; this.epoch = epoch; this.generation = generation;
            this.issued = issued; this.expires = expires; this.candidate = candidate;
        }
        public String discovery() {
            return "1;" + status + ";" + epoch + ";" + generation + ";" + expires;
        }
    }

    /** Explicit negative hardware evidence must remain stable; any positive wins immediately. */
    public static final class BuiltinGate {
        private long first = -1, last = -1;
        private int samples;
        public int accept(int raw, long now) {
            boolean negative = raw == BUILTIN_NO || raw == BUILTIN_NO_EXTERNAL;
            if (now < 0 || (last >= 0 && now < last) || !negative) {
                first = -1; samples = 0; last = now;
                return raw == BUILTIN_YES ? BUILTIN_PRESENT : BUILTIN_UNKNOWN;
            }
            if (first < 0) first = now;
            if (last != now) samples++;
            last = now;
            if (samples >= 3 && now - first >= 5000L) return READY;
            return raw == BUILTIN_NO_EXTERNAL ? TRANSITION : BUILTIN_UNKNOWN;
        }
    }

    private final Probe probe;
    private final Clock clock;
    private final long epoch;
    private final BuiltinGate builtin = new BuiltinGate();
    private volatile Snapshot current;
    private Candidate pending;
    private long pendingAt, generation;
    private boolean stopped;

    public ProviderCore(Probe probe, Clock clock, long epoch) {
        if (epoch <= 0) throw new IllegalArgumentException("invalid provider epoch");
        this.probe = probe; this.clock = clock; this.epoch = epoch;
        current = new Snapshot(BUILTIN_UNKNOWN, epoch, 0, 0, 0, null);
    }

    /** Only this method reads the external source, and only after built-in Wi-Fi is ruled out. */
    public synchronized Snapshot refresh() {
        if (stopped) return current;
        long startNow = clock.now();
        int rawBuiltin;
        try { rawBuiltin = probe.builtin(); }
        catch (Throwable ignored) { rawBuiltin = BUILTIN_UNCERTAIN; }
        long afterBuiltin = clock.now();
        if (afterBuiltin < startNow) {
            builtin.accept(BUILTIN_UNCERTAIN, afterBuiltin);
            return replace(BUILTIN_UNKNOWN, null, afterBuiltin);
        }
        int gate = builtin.accept(rawBuiltin, afterBuiltin);
        if (gate != READY) return replace(gate, null, afterBuiltin);
        long sampleAt = afterBuiltin;
        Sample sample;
        try { sample = probe.ap(); }
        catch (Throwable ignored) { sample = new Sample(INVALID_SOURCE); }
        long publishAt = clock.now();
        if (publishAt < sampleAt) {
            builtin.accept(BUILTIN_UNCERTAIN, publishAt);
            return replace(BUILTIN_UNKNOWN, null, publishAt);
        }
        if (sample == null || sample.status < READY || sample.status > STOPPING)
            return replace(INVALID_SOURCE, null, publishAt);
        if (sample.status != READY) return replace(sample.status, null, publishAt);
        if (!valid(sample.candidate)) return replace(INVALID_SOURCE, null, publishAt);
        long expires = sampleAt + LEASE_MS;
        if (publishAt >= expires) return replace(AP_NOT_READY, null, publishAt);
        if (current.status == READY && sample.candidate.same(current.candidate)
                && sampleAt >= current.issued) {
            current = new Snapshot(READY, epoch, generation, sampleAt, expires, sample.candidate);
            return current;
        }
        if (pending == null || !sample.candidate.same(pending) || sampleAt < pendingAt) {
            pending = sample.candidate; pendingAt = sampleAt;
            return replaceKeepingPending(TRANSITION, publishAt);
        }
        if (sampleAt - pendingAt < POLL_MS) return replaceKeepingPending(TRANSITION, publishAt);
        Candidate ready = sample.candidate;
        pending = null;
        generation++;
        current = new Snapshot(READY, epoch, generation, sampleAt, expires, ready);
        return current;
    }

    private Snapshot replaceKeepingPending(int status, long now) {
        if (current.status != status || current.candidate != null) generation++;
        current = new Snapshot(status, epoch, generation, now, 0, null);
        return current;
    }
    private Snapshot replace(int status, Candidate ignored, long now) {
        pending = null;
        return replaceKeepingPending(status, now);
    }
    /** Release discovery information on a confirmed vehicle shutdown. Do not touch the AP itself. */
    public synchronized Snapshot park() {
        if (stopped) return current;
        long now = clock.now();
        builtin.accept(BUILTIN_UNCERTAIN, now);
        return replace(BUILTIN_UNKNOWN, null, now);
    }
    public synchronized Snapshot stop() { stopped = true; return replace(STOPPING, null, clock.now()); }
    public Snapshot snapshot() {
        Snapshot s = current;
        long now = clock.now();
        if (s.status == READY && (now < s.issued || now >= s.expires))
            return new Snapshot(AP_NOT_READY, s.epoch, s.generation, now, 0, null);
        return s;
    }

    public static String statusName(int status) {
        String[] names = {"ready", "builtin-present", "builtin-unknown", "grt-absent", "grt-stopped",
                "sta-mode", "ap-not-ready", "invalid-source", "transition", "unsupported", "stopping"};
        return status >= 0 && status < names.length ? names[status] : "invalid-source";
    }

    /** Authenticate the kernel peer identity, never a caller-supplied package string. */
    public static boolean authorized(int uid, int pid, String process, int role) {
        if (pid <= 0) return false;
        if (role == 0) return uid == 0;
        if (uid != 1000 || process == null) return false;
        String[] packages = {"", "com.google.android.projection.sink", "com.daudio.app.phoneprojection",
                "com.tcc.iap2server", "com.daudio.app.dipo"};
        if (role < 1 || role >= packages.length) return false;
        return process.equals(packages[role]);
    }

    public static void write(Snapshot s, DataOutputStream out) throws IOException {
        out.writeInt(MAGIC); out.writeInt(VERSION); out.writeInt(s.status);
        out.writeLong(s.epoch); out.writeLong(s.generation); out.writeLong(s.issued); out.writeLong(s.expires);
        if (s.status == READY) {
            Candidate c = s.candidate;
            if (!valid(c)) throw new IOException("invalid ready snapshot");
            out.writeUTF(c.iface); out.writeUTF(c.ssid); out.writeUTF(c.psk);
            out.writeUTF(c.bssid); out.writeUTF(c.ipv4);
            out.writeInt(c.prefix); out.writeInt(c.frequency); out.writeInt(c.channel); out.writeInt(c.security);
        }
        out.flush();
    }
    public static int request(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC || in.readInt() != VERSION) throw new IOException("unsupported protocol");
        int role = in.readInt();
        if (role < 0 || role > 4) throw new IOException("invalid role");
        return role;
    }

    static boolean eq(String a, String b) { return a != null && a.equals(b); }
    /** Generic wireless interface allowlist: excludes non-wireless and MAC-embedding wlx* names. */
    public static boolean validWirelessIface(String iface) {
        return iface != null && iface.length() >= 2 && iface.length() <= 15
                && ("dl3ap0".equals(iface) || "tether".equals(iface)
                    || iface.matches("(?:rtwlan|wlan|ap|uap|softap|ra|ath)[0-9]{1,3}"));
    }
    public static boolean valid(Candidate c) {
        return c != null && validWirelessIface(c.iface)
                && utf8Length(c.ssid) >= 1 && utf8Length(c.ssid) <= 32 && clean(c.ssid)
                && asciiPass(c.psk) && mac(c.bssid) && ip(c.ipv4)
                && hostIp(c.ipv4, c.prefix) && c.frequency > 0 && frequency(c.channel) == c.frequency
                && c.security == 2 && c.identity != null && c.identity.length() > 0 && c.identity.length() <= 256;
    }
    static int utf8Length(String s) {
        if (s == null) return -1;
        try { return s.getBytes("UTF-8").length; } catch (Exception ignored) { return -1; }
    }
    static boolean clean(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < 32 || s.charAt(i) == 127) return false;
        return true;
    }
    static boolean asciiPass(String s) {
        if (s == null || s.length() < 8 || s.length() > 63) return false;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < 32 || s.charAt(i) > 126) return false;
        return true;
    }
    public static boolean mac(String s) {
        return s != null && s.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")
                && !"00:00:00:00:00:00".equals(s) && !"ff:ff:ff:ff:ff:ff".equalsIgnoreCase(s)
                && (Integer.parseInt(s.substring(0, 2), 16) & 1) == 0;
    }
    public static boolean ip(String s) {
        if (s == null || !s.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        String[] parts = s.split("\\.");
        for (String p : parts) if (Integer.parseInt(p) > 255) return false;
        int first = Integer.parseInt(parts[0]);
        return first > 0 && first < 224 && first != 127 && !"169.254".equals(parts[0] + "." + parts[1]);
    }
    public static int frequency(int channel) {
        if (channel >= 1 && channel <= 13) return 2407 + channel * 5;
        if (channel == 14) return 2484;
        if (channel >= 36 && channel <= 177) return 5000 + channel * 5;
        return -1;
    }
    /** Derives a verified 2.4/5 GHz channel number from a live frequency MHz (used for ACS). */
    public static int channelForFrequency(int freq) {
        if (freq >= 2412 && freq <= 2472 && (freq - 2407) % 5 == 0) return (freq - 2407) / 5;
        if (freq == 2484) return 14;
        if (freq >= 5180 && freq <= 5885 && (freq - 5000) % 5 == 0) return (freq - 5000) / 5;
        return -1;
    }

    static boolean approvedRoot(String path) {
        if (path == null || !path.startsWith("/") || path.indexOf('\0') >= 0
                || path.contains("/../") || path.endsWith("/..")) {
            return false;
        }
        return (path.startsWith("/data/misc/wifi/") && path.length() > "/data/misc/wifi/".length())
                || (path.startsWith("/data/local/tmp/") && path.length() > "/data/local/tmp/".length())
                || (path.startsWith("/data/nemesis/") && path.length() > "/data/nemesis/".length())
                || (path.startsWith("/data/system/") && path.length() > "/data/system/".length());
    }

    /** Parses hostapd ctrl_interface in either "/path" or "DIR=/path [GROUP=...]" form. */
    static String parseCtrlInterfaceDir(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.length() == 0) return null;
        if (trimmed.startsWith("/")) {
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if (c <= 32 || c == 127) return "";
            }
            return trimmed;
        }
        String dir = null;
        for (String part : trimmed.split("\\s+")) {
            if (part.startsWith("DIR=")) {
                if (dir != null) return "";
                dir = part.substring(4);
            } else if (!part.matches("GROUP=[A-Za-z0-9._-]+")) {
                return "";
            }
        }
        return dir != null && dir.startsWith("/") ? dir : "";
    }

    static boolean hostIp(String text, int prefix) {
        if (!ip(text) || prefix < 1 || prefix > 30) return false;
        long address = 0;
        for (String part : text.split("\\.")) address = (address << 8) | Integer.parseInt(part);
        long hostMask = (1L << (32 - prefix)) - 1;
        long host = address & hostMask;
        return host != 0 && host != hostMask;
    }

    /** Forward hostapd wpa_ssid_txt() / printf_encode() encoding of UTF-8 SSID bytes. */
    static String wpaSsidTxt(String raw) {
        if (raw == null) return null;
        byte[] bytes;
        try { bytes = raw.getBytes("UTF-8"); }
        catch (Exception ignored) { return null; }
        StringBuilder out = new StringBuilder(bytes.length * 4);
        final char[] hex = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xff;
            if (b == '"') out.append("\\\"");
            else if (b == '\\') out.append("\\\\");
            else if (b == 0x1b) out.append("\\e");
            else if (b == '\n') out.append("\\n");
            else if (b == '\r') out.append("\\r");
            else if (b == '\t') out.append("\\t");
            else if (b >= 32 && b <= 126) out.append((char) b);
            else {
                out.append("\\x");
                out.append(hex[(b >>> 4) & 0x0f]);
                out.append(hex[b & 0x0f]);
            }
        }
        return out.toString();
    }

    /**
     * Match a hostapd ctrl_interface SSID reply (STATUS ssid[0] / GET_CONFIG ssid) against config bytes.
     * Always accepts forward wpa_ssid_txt(configSsid). Accepts raw configSsid only when it cannot collide
     * with a wpa_ssid_txt-encoded form of a different SSID (i.e., either pure ASCII without '\\' or '"',
     * or containing non-ASCII bytes which wpa_ssid_txt never emits). Ambiguous ASCII backslash/quote raw
     * replies are rejected.
     */
    static boolean matchesCtrlSsid(String configSsid, String replySsid) {
        if (configSsid == null || replySsid == null) return false;
        String escaped = wpaSsidTxt(configSsid);
        if (escaped != null && escaped.equals(replySsid)) return true;
        boolean hasNonAscii = false;
        boolean hasEscapeChar = false;
        for (int i = 0; i < configSsid.length(); i++) {
            char c = configSsid.charAt(i);
            if (c > 126) hasNonAscii = true;
            else if (c == '\\' || c == '"') hasEscapeChar = true;
        }
        if (hasEscapeChar && !hasNonAscii) return false;
        return configSsid.equals(replySsid);
    }

    /** Validate the rendered AP configuration against live hostapd control/kernel replies. */
    public static Candidate fromLive(String rendered, String statusText, String activeText,
            String actualBssid, String ipv4, int prefix, String identity) throws IOException {
        return fromLive(null, rendered, statusText, activeText, actualBssid, ipv4, prefix, identity);
    }

    public static Candidate fromLive(String ifaceOverride, String rendered, String statusText, String activeText,
            String actualBssid, String ipv4, int prefix, String identity) throws IOException {
        return fromVerified(ifaceOverride, rendered, statusText, activeText, true, actualBssid, ipv4, prefix, identity);
    }

    private static Candidate fromVerified(String ifaceOverride, String rendered, String statusText, String activeText,
            boolean statusCtrlEscaped, String actualBssid, String ipv4, int prefix, String identity) throws IOException {
        Map<String, String> h = parse(rendered, 16384);
        Map<String, String> status = parse(statusText, 8192);
        Map<String, String> active = activeText == null ? null : parse(activeText, 8192);
        String drv = h.get("driver");
        String wpa = h.get("wpa");
        String rsn = h.get("rsn_pairwise");
        String cipher = rsn != null && rsn.trim().length() > 0 ? rsn : h.get("wpa_pairwise");
        String keyMgmt = h.get("wpa_key_mgmt");
        if ((drv != null && !"nl80211".equals(drv.trim()))
                || wpa == null || !"2".equals(wpa.trim())
                || !token(cipher, "CCMP")
                || (keyMgmt != null && !token(keyMgmt, "WPA-PSK"))
                || !"ENABLED".equals(status.get("state"))) {
            throw new IOException("AP mismatch");
        }
        if (h.containsKey("ctrl_interface") && !approvedRoot(parseCtrlInterfaceDir(h.get("ctrl_interface")))) {
            throw new IOException("AP mismatch");
        }
        String configSsid = h.get("ssid");
        if (active != null) {
            if (!matchesCtrlSsid(configSsid, active.get("ssid"))
                    || !token(active.get("key_mgmt"), "WPA-PSK")
                    || !token(active.get("rsn_pairwise_cipher"), "CCMP")) {
                throw new IOException("AP mismatch");
            }
            if (active.containsKey("bssid")
                    && (actualBssid == null || !actualBssid.equalsIgnoreCase(active.get("bssid")))) {
                throw new IOException("AP mismatch");
            }
            if (active.containsKey("wpa_passphrase") && !eq(h.get("wpa_passphrase"), active.get("wpa_passphrase"))) {
                throw new IOException("AP mismatch");
            }
        } else {
            if (!status.containsKey("ssid[0]") || !status.containsKey("bssid[0]")) {
                throw new IOException("AP mismatch");
            }
        }
        String bssid = status.get("bssid[0]");
        if (bssid == null && active != null) bssid = active.get("bssid");
        boolean statusSsidOk = !status.containsKey("ssid[0]")
                || (statusCtrlEscaped
                        ? matchesCtrlSsid(configSsid, status.get("ssid[0]"))
                        : eq(configSsid, status.get("ssid[0]")));
        if (actualBssid == null || bssid == null || !actualBssid.equalsIgnoreCase(bssid) || !statusSsidOk) {
            throw new IOException("AP mismatch");
        }
        try {
            String iface = ifaceOverride != null ? ifaceOverride : h.get("interface");
            String chRaw = h.get("channel");
            String freqRaw = status.get("freq");
            if (chRaw == null || freqRaw == null) throw new IOException("invalid AP data");
            int frequency = Integer.parseInt(freqRaw.trim());
            String chTrim = chRaw.trim();
            int channel;
            if ("0".equals(chTrim) || "acs_survey".equals(chTrim)) {
                channel = channelForFrequency(frequency);
                if (channel <= 0) throw new IOException("invalid AP data");
            } else {
                if (!chTrim.matches("[1-9][0-9]{0,2}")) throw new IOException("invalid AP data");
                channel = Integer.parseInt(chTrim);
            }
            if (status.containsKey("channel") && channel != Integer.parseInt(status.get("channel").trim())) {
                throw new IOException("AP mismatch");
            }
            Candidate candidate = new Candidate(iface, configSsid, h.get("wpa_passphrase"),
                    actualBssid.toLowerCase(java.util.Locale.US), ipv4, prefix, frequency, channel, identity);
            if (!valid(candidate)) throw new IOException("invalid AP data");
            return candidate;
        } catch (RuntimeException ignored) { throw new IOException("invalid AP data"); }
    }

    /** Android 4.4 hostapd has no STATUS (or ctrl_interface may be absent). Readiness here comes from
     * kernel GET_INTERFACE: AP iftype + SSID set by successful start_ap + driver's actual channel + live MAC.
     * Kernel SSID bytes are raw UTF-8 (never wpa_ssid_txt-escaped) and must match config bytes literally.
     */
    public static Candidate fromKernel(String rendered, String activeText, KernelApProbe.Evidence live,
            int expectedIndex, String actualBssid, String ipv4, int prefix, String identity) throws IOException {
        return fromKernel(null, rendered, activeText, live, expectedIndex, actualBssid, ipv4, prefix, identity);
    }

    public static Candidate fromKernel(String ifaceOverride, String rendered, String activeText,
            KernelApProbe.Evidence live, int expectedIndex, String actualBssid,
            String ipv4, int prefix, String identity) throws IOException {
        if (live == null || live.status != KernelApProbe.OK || live.iftype != 3 || live.ifindex != expectedIndex
                || expectedIndex <= 0 || live.frequency <= 0 || !clean(live.ssid) || !mac(live.bssid)
                || actualBssid == null || !actualBssid.equalsIgnoreCase(live.bssid))
            throw new IOException("kernel AP mismatch");
        String normalized = "state=ENABLED\nfreq=" + live.frequency + "\nbssid[0]=" + live.bssid
                + "\nssid[0]=" + live.ssid + "\n";
        return fromVerified(ifaceOverride, rendered, normalized, activeText, false, actualBssid, ipv4, prefix, identity);
    }
    static boolean token(String value, String expected) {
        if (value == null) return false;
        String trimmed = value.trim();
        if (trimmed.length() == 0) return false;
        for (String part : trimmed.split("\\s+")) if (part.equals(expected)) return true;
        return false;
    }

    /** Literal bounded key/value grammar. This is never executed as a shell configuration. */
    public static Map<String, String> parse(String text, int max) throws IOException {
        if (text == null || text.length() > max || text.indexOf('\0') >= 0) throw new IOException("invalid configuration");
        Map<String, String> result = new HashMap<String, String>();
        for (String raw : text.split("\n", -1)) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            String trimmed = line.trim();
            if (trimmed.length() == 0 || trimmed.startsWith("#")) continue;
            int at = line.indexOf('=');
            if (at <= 0) throw new IOException("invalid configuration line");
            String key = line.substring(0, at).trim();
            String value = line.substring(at + 1);
            if (!key.matches("[A-Za-z0-9_\\[\\]]+") || result.put(key, value) != null)
                throw new IOException("ambiguous configuration");
        }
        return result;
    }
}
