package kr.danpung.grt;

import kr.danpung.usbexisting.WirelessPolicy;
import java.nio.ByteBuffer;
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
            return WirelessPolicy.line(32,status,(int)(epoch>>>32),(int)epoch,(int)(generation>>>32),
                    (int)generation,(int)(expires>>>32),(int)expires);
        }
    }

    /** Explicit negative hardware evidence must remain stable; any positive wins immediately. */
    public static final class BuiltinGate {
        private final int[] history = {-1, -1, -1, -1, 0};
        public int accept(int raw, long now) { return observe(raw,0,now,now); }
        private int observe(int raw,int phase,long before,long now) {
            int state = (int)WirelessPolicy.evaluate(402,raw,phase,0,history,before,now);
            if (state < 0) throw new IllegalStateException("AP policy");
            return state;
        }
    }

    private final Probe probe;
    private final Clock clock;
    private final long epoch;
    private final BuiltinGate builtin = new BuiltinGate();
    private volatile Snapshot current;
    private Candidate pending;
    private final int[] lease = new int[9];
    private boolean stopped;

    public ProviderCore(Probe probe, Clock clock, long epoch) {
        if (epoch <= 0) throw new IllegalArgumentException("invalid provider epoch");
        this.probe = probe; this.clock = clock; this.epoch = epoch;
        current = new Snapshot(BUILTIN_UNKNOWN, epoch, 0, 0, 0, null);
    }

    private int radio() {
        try { return probe.builtin(); }
        catch (Throwable unavailable) { return BUILTIN_UNCERTAIN; }
    }

    /** External reads require stable absence. Recheck before publishing a live station. */
    public synchronized Snapshot refresh() {
        if (stopped) return current;
        Snapshot started=current;
        long before=clock.now();
        int raw=radio();
        long at=clock.now();
        if (started!=current) return current;
        int gate=builtin.observe(raw,0,before,at);
        if (gate!=READY) return replace(gate,at);
        Sample sample;
        try { sample=probe.ap(); }
        catch (Throwable unavailable) { sample=null; }
        if (started!=current) return current;
        int status=sample==null?INVALID_SOURCE:sample.status;
        int finalRadio=status==READY?radio():raw;
        long now=clock.now();
        if (started!=current) return current;
        int check=builtin.observe(finalRadio,1,at,now);
        if (check!=READY) return replace(check,now);
        return publish(status,sample==null?null:sample.candidate,at,now);
    }

    private long pair(int at) {
        return ((long)lease[at+1]<<32) | (lease[at]&0xffffffffL);
    }

    private Snapshot publish(int status, Candidate c, long start, long now) {
        int flags = c == null ? 0 : (valid(c) ? 1 : 0)
                | (c.same(current.candidate) ? 2 : 0) | (c.same(pending) ? 4 : 0);
        int result = (int)WirelessPolicy.evaluate(401, current.status, status, flags, lease, start, now);
        if (result < 0) throw new IllegalStateException("AP publish");
        pending = lease[8] == 1 ? c : null;
        current = new Snapshot(result, epoch, pair(0), pair(4), pair(6), result == READY ? c : null);
        return current;
    }

    private Snapshot replace(int status, long now) { return publish(status, null, now, now); }
    /** Release discovery information on a confirmed vehicle shutdown. Do not touch the AP itself. */
    public synchronized Snapshot park() {
        if (stopped) return current;
        long now = clock.now();
        if (stopped) return current;
        builtin.accept(BUILTIN_UNCERTAIN, now);
        return replace(BUILTIN_UNKNOWN, now);
    }
    public synchronized Snapshot stop() { stopped = true; return replace(STOPPING, clock.now()); }
    public Snapshot snapshot() {
        long now = clock.now();
        Snapshot s = current;
        if (WirelessPolicy.decide(405, s.status, 0, 0, 0, s.issued, now) != 1)
            return new Snapshot(AP_NOT_READY, s.epoch, s.generation, now, 0, null);
        return s;
    }

    public static String statusName(int status) {
        ByteBuffer result=WirelessPolicy.fields(426,status,0,0);
        return result==null?"invalid-source":WirelessPolicy.field(result);
    }

    /** Authenticate the kernel peer identity, never a caller-supplied package string. */
    public static boolean authorized(int uid, int pid, String process, int role) {
        return query(407, uid, pid, role, process);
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
        int magic = in.readInt(), version = in.readInt(), role = in.readInt();
        if (WirelessPolicy.decide(404, magic, version, role, 0, 0, 0) != 1)
            throw new IOException("unsupported request");
        return role;
    }

    static boolean eq(String a, String b) { return a != null && a.equals(b); }
    static boolean query(int kind, int a, int b, int c, String... values) {
        ByteBuffer reply = WirelessPolicy.fields(kind, a, b, c, values);
        return reply != null && reply.getInt() == 1;
    }

    public static boolean validWirelessIface(String s) { return query(400, 0, 0, 0, s); }
    public static boolean mac(String s) { return query(401, 0, 0, 0, s); }
    public static boolean ip(String s) { return query(402, 0, 0, 0, s); }
    static boolean hostIp(String s, int prefix) { return query(403, prefix, 0, 0, s); }
    static boolean approvedRoot(String s) { return query(404, 0, 0, 0, s); }
    public static int frequency(int ch) { return WirelessPolicy.decide(400,ch,0,0,0,0,0); }
    public static int channelForFrequency(int f) { return WirelessPolicy.decide(401,f,0,0,0,0,0); }
    static String wpaSsidTxt(String raw) {
        ByteBuffer b = WirelessPolicy.fields(406, 0, 0, 0, raw);
        return b == null ? null : new String(b.array(),java.nio.charset.Charset.forName("US-ASCII"));
    }

    public static boolean valid(Candidate c) {
        return c != null && WirelessPolicy.networkName(c.ssid,c.security) && asciiPass(c.psk)
                && query(408,c.prefix,c.frequency,c.channel,c.iface,c.ssid,c.bssid,c.ipv4,c.identity);
    }

    // Never copy the passphrase into native memory, logs, or discovery data.
    static boolean asciiPass(String s) { return WirelessPolicy.passphrase(s); }

    /** Validate the rendered AP configuration against live hostapd control/kernel replies. */
    public static Candidate fromLive(String rendered, String statusText, String activeText,
            String actualBssid, String ipv4, int prefix, String identity) throws IOException {
        return fromLive(null, rendered, statusText, activeText, actualBssid, ipv4, prefix, identity);
    }

    public static Candidate fromLive(String ifaceOverride, String rendered, String statusText, String activeText,
            String actualBssid, String ipv4, int prefix, String identity) throws IOException {
        return fromVerified(ifaceOverride, parse(rendered,16384), parse(statusText,8192), activeText, null, 0, actualBssid, ipv4, prefix, identity);
    }

    static Candidate fromVerified(String override, Map<String,String> h, Map<String,String> status, String activeText,
            KernelApProbe.Evidence k, int index, String mac, String ip, int prefix, String id) throws IOException {
        if ((k==null)==(status==null)) throw new IOException("ambiguous AP status");
        Map<String,String> s = k == null ? status : java.util.Collections.<String,String>emptyMap();
        Map<String,String> a = activeText == null ? java.util.Collections.<String,String>emptyMap() : parse(activeText, 8192);
        String iface = override != null ? override : h.get("interface");
        String pass = h.get("wpa_passphrase");
        if(!WirelessPolicy.networkName(h.get("ssid"),2))throw new IOException("invalid network name");
        int flags = (asciiPass(pass) ? 1 : 0)
                | (!a.containsKey("wpa_passphrase") || eq(pass, a.get("wpa_passphrase")) ? 2 : 0)
                | (activeText != null ? 4 : 0) | (k != null ? 8 : 0);
        ByteBuffer result = WirelessPolicy.fields(410, flags, prefix, index,
                h.get("driver"), h.get("wpa"), h.get("rsn_pairwise"), h.get("wpa_pairwise"),
                h.get("wpa_key_mgmt"), h.get("ssid"), iface, h.get("ctrl_interface"), h.get("channel"),
                mac, ip, id, s.get("state"), k == null ? s.get("freq") : Integer.toString(k.frequency),
                k == null ? s.get("bssid[0]") : k.bssid, k == null ? s.get("ssid[0]") : k.ssid,
                s.get("channel"), a.get("ssid"), a.get("key_mgmt"), a.get("rsn_pairwise_cipher"),
                a.get("bssid"), k == null ? null : Integer.toString(k.status),
                k == null ? null : Integer.toString(k.iftype), k == null ? null : Integer.toString(k.ifindex));
        if (result == null) throw new IOException("AP mismatch");
        return new Candidate(iface, h.get("ssid"), pass, mac.toLowerCase(java.util.Locale.US), ip,
                prefix, result.getInt(), result.getInt(), id);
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
        if (live == null) throw new IOException("kernel AP missing");
        return fromVerified(ifaceOverride, parse(rendered,16384), null, activeText, live, expectedIndex,
                actualBssid, ipv4, prefix, identity);
    }

    /** Literal bounded key/value grammar. This is never executed as a shell configuration. */
    // Only the Android process handles the root service's passphrase.
    // Strip exactly one matching pair, preserving spaces and literal '='.
    private static String unquote(String s) {
        if (s == null || s.length() < 2) return s;
        char first = s.charAt(0);
        return (first == '"' || first == '\'') && first == s.charAt(s.length() - 1)
                ? s.substring(1, s.length() - 1) : s;
    }

    static Candidate fromTether(String text, KernelApProbe.Evidence live, Candidate known,
            int index, String mac, String ip, int prefix) throws IOException {
        Map<String,String> map = parse(text, 1024);
        String connection = unquote(map.get("connection"));
        String ssid = unquote(map.get("hotspot"));
        String psk = unquote(map.get("password"));
        if (known == null && live == null) throw new IOException("no independent AP observation");
        String id = known == null ? "xap/" + index : known.identity;
        int facts = WirelessPolicy.bits(asciiPass(psk), WirelessPolicy.networkName(ssid,2),
                live != null, known != null, known != null && eq(psk,known.psk));
        ByteBuffer verified = known == null
                ? WirelessPolicy.fields(433,facts,prefix,index,connection,ssid,mac,ip,id,
                        live.ssid,live.bssid,Integer.toString(live.frequency),Integer.toString(live.ifindex),
                        Integer.toString(live.iftype),Integer.toString(live.status),null,null)
                : WirelessPolicy.fields(433,facts,prefix,index,connection,ssid,mac,ip,id,
                        known.ssid,known.bssid,Integer.toString(known.frequency),Integer.toString(index),
                        known.iface,known.ipv4,Integer.toString(known.prefix),Integer.toString(known.channel));
        if (verified == null) throw new IOException("adapter AP mismatch");
        return new Candidate(connection,ssid,psk,mac,ip,prefix,verified.getInt(),verified.getInt(),"offer/"+id);
    }

    public static Map<String, String> parse(String text, int max) throws IOException {
        if (text==null || WirelessPolicy.decide(409,text.length(),max,text.indexOf('\0')<0?0:1,0,0,0)!=1)
            throw new IOException("invalid configuration");
        Map<String, String> result = new HashMap<String, String>();
        for (String raw : text.split("\n", -1)) {
            int at = raw.indexOf('=');
            String key = (at < 0 ? raw : raw.substring(0, at)).trim();
            boolean comment = key.startsWith("#");
            int facts = WirelessPolicy.bits(comment, key.isEmpty(), raw.endsWith("\r"), result.containsKey(key));
            ByteBuffer range = WirelessPolicy.fields(427, facts, at, raw.length(), at <= 0 || comment ? null : key);
            if (range == null) throw new IOException("invalid configuration line");
            int end = range.getInt();
            if (end >= 0) result.put(key, raw.substring(at + 1, end));
        }
        return result;
    }
}
