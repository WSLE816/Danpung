package kr.danpung.grt;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/** Synthetic inputs only. Never prints SSIDs, keys, addresses, configurations or IPC payloads. */
public final class ProviderCoreTest {
    static int checks;
    static final String SSID = "synthetic-ap", PSK = "synthetic-only-key", MAC = "02:11:22:33:44:55";
    static final class Clock implements ProviderCore.Clock {
        long time;
        public long now() { return time; }
    }
    static final class Probe implements ProviderCore.Probe {
        int builtin = ProviderCore.BUILTIN_NO, reads;
        ProviderCore.Sample sample = new ProviderCore.Sample(candidate("100:1/101:2/102:3/5", PSK));
        public int builtin() { return builtin; }
        Runnable duringProbe;
        public ProviderCore.Sample ap() {
            reads++;
            Runnable change=duringProbe;
            duringProbe=null;
            if (change!=null) change.run();
            return sample;
        }
    }
    static void check(String name, boolean pass) {
        checks++;
        if (!pass) throw new AssertionError(name);
        System.out.println("PASS " + name);
    }
    static ProviderCore.Candidate candidate(String identity, String key) {
        return new ProviderCore.Candidate("rtwlan0", SSID, key, MAC, "192.168.43.1", 24, 2437, 6, identity);
    }
    static ProviderCore start(Probe p, Clock c) {
        ProviderCore core = new ProviderCore(p, c, 77);
        for (int i = 0; i <= 6; i++) { c.time = i * 1000L; core.refresh(); }
        check("initial-explicit-negative-evidence-and-live-stability", core.snapshot().status == ProviderCore.READY);
        return core;
    }
    static byte[] encode(ProviderCore.Snapshot snapshot) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ProviderCore.write(snapshot, new DataOutputStream(bytes));
        return bytes.toByteArray();
    }
    static String rendered() {
        return "interface=rtwlan0\ndriver=nl80211\nctrl_interface=/data/misc/wifi/usbwifi_hotspot/ctrl\nssid=" + SSID
                + "\nchannel=6\nhw_mode=g\nwpa=2\nrsn_pairwise=CCMP\nwpa_passphrase=" + PSK + "\n";
    }
    static String status() { return "state=ENABLED\nfreq=2437\nchannel=6\nbssid[0]=" + MAC + "\nssid[0]=" + SSID + "\n"; }
    static String active() { return "ssid=" + SSID + "\nbssid=" + MAC + "\nkey_mgmt=WPA-PSK\nrsn_pairwise_cipher=CCMP\n"; }
    static boolean rejected(String rendered, String status, String active) {
        try { ProviderCore.fromLive(rendered, status, active, MAC, "192.168.43.1", 24, "pids"); return false; }
        catch (IOException e) {
            check("failure-message-omits-input-values-" + checks, !e.getMessage().contains(SSID)
                    && !e.getMessage().contains(PSK) && !e.getMessage().contains(MAC));
            return true;
        }
    }
    public static void main(String[] args) throws Exception {
        builtin(); leases(); transitions(); afterProbe(); lateArrival(); authorization(); formats(); wire(); powerPause();
        externalHoldAndEscapingAndBoundaries();
        System.out.println("ProviderCoreTest " + checks + "/" + checks);
    }
    static void powerPause() {
        Probe p = new Probe(); Clock c = new Clock();
        ProviderCore core = start(p,c);
        long gen = core.snapshot().generation;
        int reads = p.reads;
        ProviderCore.Snapshot parked = core.park();
        check("power-revokes-old-lease", parked.status != ProviderCore.READY && parked.candidate == null
                && parked.generation > gen && parked.expires == 0);
        c.time += 30000;
        check("power-no-reads-while-parked", core.park().generation == parked.generation && reads == p.reads);
        check("power-revalidate-after-wake", core.refresh().status != ProviderCore.READY);
        for (int i=0;i<6;i++) { c.time+=1000; core.refresh(); }
        check("power-new-lease", core.snapshot().generation > parked.generation && core.snapshot().status == ProviderCore.READY);
        core.stop();
        check("power-cannot-resume-stopped", core.park().status == ProviderCore.STOPPING);
    }
    static void builtin() {
        Probe p = new Probe(); Clock c = new Clock(); p.builtin = ProviderCore.BUILTIN_YES;
        ProviderCore core = new ProviderCore(p, c, 1);
        for (int i = 0; i < 20; i++) { c.time += 1000; core.refresh(); }
        check("builtin-positive-never-reads-external-files", p.reads == 0 && core.snapshot().status == ProviderCore.BUILTIN_PRESENT);
        p.builtin = ProviderCore.BUILTIN_UNCERTAIN;
        for (int i = 0; i < 20; i++) { c.time += 1000; core.refresh(); }
        check("builtin-unknown-never-reads-external-files", p.reads == 0 && core.snapshot().status == ProviderCore.BUILTIN_UNKNOWN);
        p.builtin = ProviderCore.BUILTIN_NO;
        for (int i = 0; i < 5; i++) { c.time += 1000; core.refresh(); }
        check("one-missing-interface-is-not-absence-proof", p.reads == 0);
        c.time += 1000; core.refresh();
        check("stable-negative-allows-first-read-only-probe", p.reads == 1 && core.snapshot().status == ProviderCore.TRANSITION);
        p.builtin = ProviderCore.BUILTIN_YES; c.time += 1000; core.refresh();
        check("positive-during-start-cancels-pending-credentials", core.snapshot().candidate == null && p.reads == 1);
    }
    static void afterProbe() throws Exception {
        check("native status key", "ready".equals(ProviderCore.statusName(0))
                && "stopping".equals(ProviderCore.statusName(10))
                && "invalid-source".equals(ProviderCore.statusName(-1)));
        String stale="";
        for (final int mode:new int[]{0,1,2,3,4}) {
            final Probe p=new Probe();
            final Clock c=new Clock();
            final ProviderCore core=start(p,c);
            c.time+=1000L;
            p.duringProbe=new Runnable() { public void run() {
                if (mode==1) p.builtin=ProviderCore.BUILTIN_YES;
                if (mode==2) p.builtin=ProviderCore.BUILTIN_UNCERTAIN;
                if (mode==3) core.stop();
                if (mode==4) core.park();
            }};
            ProviderCore.Snapshot s=core.refresh();
            int expected=mode==0?ProviderCore.READY:mode==1?ProviderCore.BUILTIN_PRESENT:
                    mode==3?ProviderCore.STOPPING:ProviderCore.BUILTIN_UNKNOWN;
            if (s.status!=expected || s!=core.snapshot() || mode!=0 && (s.candidate!=null || encode(s).length!=44))
                stale+=" "+mode+"/"+s.status;
        }
        check("probe publication status"+stale,stale.isEmpty());
    }
    static void leases() throws Exception {
        Probe p = new Probe(); Clock c = new Clock(); ProviderCore core = start(p, c);
        ProviderCore.Snapshot first = core.snapshot();
        check("ready-is-bounded-three-second-lease", first.expires - first.issued == 3000);
        c.time += 1000; core.refresh(); ProviderCore.Snapshot next = core.snapshot();
        check("stable-provider-refresh-keeps-generation", next.generation == first.generation && next.expires > first.expires);
        c.time = next.expires + 1;
        ProviderCore.Snapshot expired = core.snapshot();
        check("dead-poller-cannot-serve-expired-credentials", expired.status == ProviderCore.AP_NOT_READY && expired.candidate == null);
        check("expired-wire-has-no-secret-tail", encode(expired).length == 44);
        c.time = next.issued - 1;
        check("clock-rollback-invalidates-memory-lease", core.snapshot().candidate == null);
        int prior = p.reads; core.refresh();
        check("clock-rollback-restarts-negative-qualification", core.snapshot().status == ProviderCore.BUILTIN_UNKNOWN && p.reads == prior);
        ProviderCore.Snapshot stopped = core.stop(); p.builtin = ProviderCore.BUILTIN_NO; c.time += 10000;
        core.refresh();
        check("stop-cannot-be-reversed-by-inflight-refresh", core.snapshot().status == ProviderCore.STOPPING && p.reads == prior);
        check("stop-discovery-exposes-no-credential", stopped.discovery().endsWith(";0") && !stopped.discovery().contains(SSID));
    }
    static void transitions() {
        int[] states = {ProviderCore.GRT_ABSENT, ProviderCore.GRT_STOPPED, ProviderCore.STA_MODE,
                ProviderCore.AP_NOT_READY, ProviderCore.INVALID_SOURCE, ProviderCore.UNSUPPORTED};
        for (int state : states) {
            Probe p = new Probe(); Clock c = new Clock(); ProviderCore core = start(p, c);
            long gen = core.snapshot().generation;
            p.sample = new ProviderCore.Sample(state); c.time += 1000; core.refresh();
            check("nonready-invalidates-live-lease-" + state, core.snapshot().candidate == null
                    && core.snapshot().expires == 0 && core.snapshot().generation > gen);
        }
        Probe p = new Probe(); Clock c = new Clock(); ProviderCore core = start(p, c);
        long gen = core.snapshot().generation;
        p.sample = new ProviderCore.Sample(candidate("100:1/101:99/102:3/5", PSK)); c.time += 1000; core.refresh();
        check("pid-reuse-with-new-starttime-retires-old-generation", core.snapshot().status == ProviderCore.TRANSITION && core.snapshot().candidate == null);
        c.time += 1000; core.refresh();
        check("new-process-incarnation-needs-stable-new-lease", core.snapshot().status == ProviderCore.READY && core.snapshot().generation > gen);
        p.sample = new ProviderCore.Sample(candidate("100:1/101:99/102:3/5", "second-synthetic-key")); c.time += 1000; core.refresh();
        check("key-change-cannot-mix-old-generation-and-new-key", core.snapshot().status == ProviderCore.TRANSITION && core.snapshot().candidate == null);
        c.time += 1000; core.refresh();
        check("key-change-becomes-one-coherent-new-snapshot", core.snapshot().candidate.psk.equals("second-synthetic-key"));
        p.builtin = ProviderCore.BUILTIN_YES; int reads = p.reads; c.time += 1000; core.refresh();
        check("built-in-positive-after-usb-ready-immediately-retires-lease", core.snapshot().status == ProviderCore.BUILTIN_PRESENT
                && core.snapshot().candidate == null && p.reads == reads);
    }
    static void authorization() {
        String[] names = {"", "com.google.android.projection.sink", "com.daudio.app.phoneprojection",
                "com.tcc.iap2server", "com.daudio.app.dipo"};
        for (int role = 1; role <= 4; role++) {
            check("authorized-system-consumer-" + role, ProviderCore.authorized(1000, 123, names[role], role));
            check("wrong-role-denied-" + role, !ProviderCore.authorized(1000, 123, names[role], role % 4 + 1));
            check("non-system-uid-denied-" + role, !ProviderCore.authorized(10123, 123, names[role], role));
            check("unverified-process-suffix-denied-" + role, !ProviderCore.authorized(1000, 123, names[role] + ":other", role));
        }
        check("navi-is-not-an-authorized-secret-consumer", !ProviderCore.authorized(1000, 123, "com.mnsoft.navi", 1));
        check("root-can-stop-but-cannot-fetch-secrets", ProviderCore.authorized(0, 123, "", 0)
                && !ProviderCore.authorized(0, 123, names[1], 1));
        check("system-consumer-cannot-stop-provider", !ProviderCore.authorized(1000, 123, names[1], 0));
        check("invalid-kernel-pid-denied", !ProviderCore.authorized(1000, 0, names[1], 1));
    }
    static void lateArrival() {
        
        // requalifies it after withdrawal; no reinstall, new ProviderCore or forged credential is involved.
        int[] waiting = {ProviderCore.GRT_ABSENT, ProviderCore.GRT_STOPPED, ProviderCore.STA_MODE,
                ProviderCore.AP_NOT_READY, ProviderCore.INVALID_SOURCE, ProviderCore.UNSUPPORTED};
        for (int state : waiting) {
            Probe p = new Probe(); Clock c = new Clock();
            p.sample = new ProviderCore.Sample(state);
            ProviderCore core = new ProviderCore(p, c, 91);
            for (int i = 0; i <= 7; i++) { c.time = i * 1000L; core.refresh(); }
            check("late-ap-unready-has-no-lease-" + state, core.snapshot().status == state
                    && core.snapshot().candidate == null && core.snapshot().expires == 0);
            p.sample = new ProviderCore.Sample(candidate("late:1/host:2/dhcp:3/6", PSK));
            c.time += 1000; core.refresh();
            check("late-ap-needs-stability-without-reinstall-" + state,
                    core.snapshot().status == ProviderCore.TRANSITION && core.snapshot().candidate == null);
            c.time += 1000; core.refresh();
            ProviderCore.Snapshot first = core.snapshot();
            check("late-ap-ready-on-same-provider-" + state, first.status == ProviderCore.READY
                    && first.epoch == 91 && first.candidate != null && first.expires - first.issued == 3000);
            p.sample = new ProviderCore.Sample(ProviderCore.GRT_STOPPED); c.time += 1000; core.refresh();
            check("late-ap-stop-revokes-lease-" + state, core.snapshot().status == ProviderCore.GRT_STOPPED
                    && core.snapshot().candidate == null && core.snapshot().expires == 0);
            p.sample = new ProviderCore.Sample(candidate("late:1/host:99/dhcp:3/6", PSK));
            c.time += 1000; core.refresh(); c.time += 1000; core.refresh();
            check("late-ap-return-has-new-generation-" + state, core.snapshot().status == ProviderCore.READY
                    && core.snapshot().generation > first.generation && core.snapshot().candidate != null);
        }
    }
    static void formats() throws Exception {
        check("live-control-and-rendered-config-agree", ProviderCore.valid(ProviderCore.fromLive(rendered(), status(), active(), MAC, "192.168.43.1", 24, "pids")));
        check("optional-live-passphrase-agreement", ProviderCore.valid(ProviderCore.fromLive(rendered(), status(), active() + "wpa_passphrase=" + PSK + "\n", MAC, "192.168.43.1", 24, "pids")));
        check("disabled-ap-is-never-ready", rejected(rendered(), status().replace("ENABLED", "DISABLED"), active()));
        check("stale-config-ssid-disagreement-rejected", rejected(rendered(), status(), active().replace(SSID, "different")));
        check("stale-config-key-disagreement-rejected", rejected(rendered(), status(), active() + "wpa_passphrase=other-synthetic-key\n"));
        check("live-bssid-disagreement-rejected", rejected(rendered(), status().replace(MAC, "02:11:22:33:44:66"), active()));
        check("wrong-frequency-rejected", rejected(rendered(), status().replace("2437", "5180"), active()));
        check("open-ap-is-not-wpa2", rejected(rendered().replace("wpa=2", "wpa=0"), status(), active()));
        check("duplicate-config-cannot-hide-two-values", rejected(rendered() + "ssid=other\n", status(), active()));
        check("status-aliases-backward-compatible", ProviderCore.EXTERNAL_ABSENT == ProviderCore.GRT_ABSENT
                && ProviderCore.EXTERNAL_STOPPED == ProviderCore.GRT_STOPPED);
        for (String okIf : new String[] {"rtwlan0", "rtwlan12", "wlan0", "wlan1", "ap0", "uap0", "softap0", "ra0", "ath0", "tether"}) {
            check("generic-wireless-iface-accepted-" + okIf, ProviderCore.validWirelessIface(okIf)
                    && ProviderCore.valid(ProviderCore.fromLive(rendered().replace("rtwlan0", okIf), status(), active(), MAC, "192.168.43.1", 24, "ext/9:1/5")));
        }
        for (String badIf : new String[] {"eth0", "lo", "rmnet0", "rndis0", "bnep0", "tun0", "p2p0", "wlx021122334455", "rtwlan", "wlan1000", "tether0", "tether1", "tether+", "TETHER", ""}) {
            check("non-wireless-or-mac-iface-rejected-" + badIf, !ProviderCore.validWirelessIface(badIf)
                    && rejected(rendered().replace("rtwlan0", badIf), status(), active()));
        }
        check("generic-approved-control-dir-and-dir-group-accepted",
                ProviderCore.valid(ProviderCore.fromLive(rendered().replace("/data/misc/wifi/usbwifi_hotspot/ctrl", "DIR=/data/nemesis/custom/ctrl GROUP=wifi"), status(), active(), MAC, "192.168.43.1", 24, "ext/9:1/5")));
        for (String badCtrl : new String[] {"/sdcard/ctrl", "/storage/emulated/0/ctrl", "/mnt/usb/ctrl", "/data/misc/wifi/../sdcard/ctrl", "relative/ctrl", "/data/misc/wifi/"}) {
            check("unapproved-control-directory-rejected-" + badCtrl,
                    rejected(rendered().replace("/data/misc/wifi/usbwifi_hotspot/ctrl", badCtrl), status(), active()));
        }
        String genericNoCtrl = "   \ninterface=ap0\nssid=" + SSID + "\nchannel=0\nwpa=2\nwpa_pairwise=CCMP TKIP\nwpa_key_mgmt=WPA-PSK\nwpa_passphrase=" + PSK + "\n";
        ProviderCore.Candidate acs2g = ProviderCore.fromLive(genericNoCtrl, "state=ENABLED\nfreq=2437\nbssid[0]=" + MAC + "\nssid[0]=" + SSID + "\n", null, MAC, "192.168.43.1", 24, "ext/10:1/7");
        check("generic-stage2-no-ctrl-acs-zero-2g-and-whitespace-line", ProviderCore.valid(acs2g) && "ap0".equals(acs2g.iface) && acs2g.channel == 6 && acs2g.frequency == 2437);
        ProviderCore.Candidate acs5g = ProviderCore.fromLive(genericNoCtrl.replace("channel=0", "channel=acs_survey"),
                "state=ENABLED\nfreq=5180\nbssid[0]=" + MAC + "\nssid[0]=" + SSID + "\n", null, MAC, "192.168.43.1", 24, "ext/10:1/7");
        check("generic-stage2-acs-survey-5g", ProviderCore.valid(acs5g) && acs5g.channel == 36 && acs5g.frequency == 5180);
        check("acs-invalid-frequency-rejected", rejected(genericNoCtrl, "state=ENABLED\nfreq=2450\nbssid[0]=" + MAC + "\nssid[0]=" + SSID + "\n", null));
        check("no-active-requires-live-status-ssid-and-bssid",
                rejected(genericNoCtrl, "state=ENABLED\nfreq=2437\nbssid[0]=" + MAC + "\n", null));
        ProviderCore.Candidate overridden = ProviderCore.fromLive("uap0", genericNoCtrl.replace("interface=ap0\n", ""),
                "state=ENABLED\nfreq=2437\nbssid[0]=" + MAC + "\nssid[0]=" + SSID + "\n", null, MAC, "192.168.43.1", 24, "ext/10:1/7");
        check("hostapd-cli-iface-override-works", ProviderCore.valid(overridden) && "uap0".equals(overridden.iface));
        check("non-psk-key-mgmt-rejected", rejected(genericNoCtrl.replace("WPA-PSK", "WPA-EAP"), status(), active()));
        check("non-nl80211-driver-rejected", rejected(rendered().replace("nl80211", "wired"), status(), active()));
        KernelApProbe.Evidence liveKernel = new KernelApProbe.Evidence(KernelApProbe.OK, 7, 3, 5220, SSID, MAC);
        ProviderCore.Candidate kernelAcs = ProviderCore.fromKernel(null, genericNoCtrl, null, liveKernel, 7, MAC, "192.168.43.1", 24, "ext/10:1/7");
        check("generic-stage2-kernel-netlink-without-ctrl-socket-acs-5g",
                ProviderCore.valid(kernelAcs) && kernelAcs.channel == 44 && kernelAcs.frequency == 5220);
        check("invalid-password-rejected-without-echo", rejected(rendered().replace(PSK, "short"), status(), active()));
        check("configuration-is-not-executed-as-shell", rejected(rendered() + "touch /tmp/should-not-exist\n", status(), active()));
        check("invalid-channel-cannot-match-negative-frequency", !ProviderCore.valid(new ProviderCore.Candidate("rtwlan0", SSID, PSK, MAC, "192.168.43.1", 24, -1, 0, "pids")));
        check("multicast-bssid-rejected", !ProviderCore.mac("01:11:22:33:44:55"));
        check("zero-bssid-rejected", !ProviderCore.mac("00:00:00:00:00:00"));
        check("network-and-broadcast-ip-rejected", !ProviderCore.hostIp("192.168.43.0", 24) && !ProviderCore.hostIp("192.168.43.255", 24));
        check("loopback-and-linklocal-ip-rejected", !ProviderCore.ip("127.0.0.1") && !ProviderCore.ip("169.254.1.2"));
        check("ssid-utf8-byte-limit-enforced", !ProviderCore.valid(new ProviderCore.Candidate("rtwlan0", "가가가가가가가가가가가", PSK, MAC, "192.168.43.1", 24, 2437, 6, "pids")));
        check("ascii-key-boundary-enforced", !ProviderCore.valid(candidate("pids", "한글은비밀번호가아님")));
    }
    static void wire() throws Exception {
        Probe p = new Probe(); Clock c = new Clock(); ProviderCore core = start(p, c);
        ProviderCore.Snapshot s = core.snapshot();
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(encode(s)));
        check("wire-version-and-status", in.readInt() == ProviderCore.MAGIC && in.readInt() == 1 && in.readInt() == 0);
        check("wire-lease-identity", in.readLong() == s.epoch && in.readLong() == s.generation && in.readLong() == s.issued && in.readLong() == s.expires);
        check("wire-runtime-only-fields-preserved", in.readUTF().equals("rtwlan0") && in.readUTF().equals(SSID)
                && in.readUTF().equals(PSK) && in.readUTF().equals(MAC) && in.readUTF().equals("192.168.43.1"));
        check("wire-radio-fields", in.readInt() == 24 && in.readInt() == 2437 && in.readInt() == 6 && in.readInt() == 2 && in.available() == 0);
        check("discovery-is-nonsecret-and-fits-android-property", s.discovery().length() < 91 && !s.discovery().contains(SSID)
                && !s.discovery().contains(PSK) && !s.discovery().contains(MAC));
        ByteArrayOutputStream request = new ByteArrayOutputStream(); DataOutputStream out = new DataOutputStream(request);
        out.writeInt(ProviderCore.MAGIC); out.writeInt(1); out.writeInt(3);
        check("request-role-parses", ProviderCore.request(new DataInputStream(new ByteArrayInputStream(request.toByteArray()))) == 3);
        byte[] bad = request.toByteArray(); bad[0] ^= 1;
        boolean refused = false;
        try { ProviderCore.request(new DataInputStream(new ByteArrayInputStream(bad))); } catch (IOException expected) { refused = true; }
        check("foreign-protocol-denied", refused);
    }
    static void externalHoldAndEscapingAndBoundaries() throws Exception {
        // #14: BUILTIN_NO_EXTERNAL publishes TRANSITION during the 5s window with zero secret reads,
        // while BUILTIN_YES still wins immediately and plain BUILTIN_NO stays BUILTIN_UNKNOWN.
        Probe pExt = new Probe(); Clock cExt = new Clock(); pExt.builtin = ProviderCore.BUILTIN_NO_EXTERNAL;
        ProviderCore coreExt = new ProviderCore(pExt, cExt, 55);
        for (int i = 0; i < 5; i++) {
            cExt.time = i * 1000L;
            ProviderCore.Snapshot s = coreExt.refresh();
            check("external-wait-transition-zero-reads-" + i,
                    s.status == ProviderCore.TRANSITION && s.candidate == null && pExt.reads == 0);
        }
        cExt.time = 5000L; coreExt.refresh();
        check("external-wait-first-ap-read-at-5s", pExt.reads == 1 && coreExt.snapshot().status == ProviderCore.TRANSITION);
        cExt.time = 6000L; coreExt.refresh();
        check("external-wait-ready-at-6s", coreExt.snapshot().status == ProviderCore.READY);
        pExt.builtin = ProviderCore.BUILTIN_YES; cExt.time = 7000L; coreExt.refresh();
        check("external-wait-builtin-wins-immediately", coreExt.snapshot().status == ProviderCore.BUILTIN_PRESENT && pExt.reads == 2);

        // #15: Forward wpa_ssid_txt matching on ctrl_interface, literal backslash distinction, and raw kernel bytes.
        String kr = "단풍";
        String krEsc = ProviderCore.wpaSsidTxt(kr);
        check("wpa-ssid-txt-korean-bytes", "\\xeb\\x8b\\xa8\\xed\\x92\\x8d".equals(krEsc));
        check("ctrl-utf8-direct-accepted",
                kr.equals(ProviderCore.fromLive(rendered().replace(SSID, kr), status().replace(SSID, kr),
                        active().replace(SSID, kr), MAC, "192.168.43.1", 24, "pids").ssid));
        check("ctrl-status-escaped-accepted",
                kr.equals(ProviderCore.fromLive(rendered().replace(SSID, kr), status().replace(SSID, krEsc),
                        null, MAC, "192.168.43.1", 24, "pids").ssid));
        check("ctrl-getconfig-escaped-accepted",
                kr.equals(ProviderCore.fromLive(rendered().replace(SSID, kr), status().replace(SSID, kr),
                        active().replace(SSID, krEsc), MAC, "192.168.43.1", 24, "pids").ssid));
        check("ctrl-both-escaped-accepted",
                kr.equals(ProviderCore.fromLive(rendered().replace(SSID, kr), status().replace(SSID, krEsc),
                        active().replace(SSID, krEsc), MAC, "192.168.43.1", 24, "pids").ssid));
        // Literal ASCII "\xeb\x8b\xa8\xed\x92\x8d" in config must NOT match unescaped "\xeb..." (which is wpa_ssid_txt("단풍"))!
        check("ctrl-literal-backslash-ambiguity-rejected",
                rejected(rendered().replace(SSID, krEsc), status().replace(SSID, krEsc), active().replace(SSID, krEsc)));
        String doubleEsc = ProviderCore.wpaSsidTxt(krEsc);
        check("ctrl-literal-backslash-forward-escaped-accepted",
                krEsc.equals(ProviderCore.fromLive(rendered().replace(SSID, krEsc), status().replace(SSID, doubleEsc),
                        active().replace(SSID, doubleEsc), MAC, "192.168.43.1", 24, "pids").ssid));
        // Kernel nl80211 must match raw UTF-8 strictly (escaped Korean rejected, raw Korean and raw literal accepted).
        KernelApProbe.Evidence krRawKernel = new KernelApProbe.Evidence(KernelApProbe.OK, 7, 3, 2437, kr, MAC);
        check("kernel-raw-korean-accepted",
                kr.equals(ProviderCore.fromKernel(rendered().replace(SSID, kr), active().replace(SSID, krEsc),
                        krRawKernel, 7, MAC, "192.168.43.1", 24, "pids").ssid));
        KernelApProbe.Evidence krEscKernel = new KernelApProbe.Evidence(KernelApProbe.OK, 7, 3, 2437, krEsc, MAC);
        boolean kernelEscRejected = false;
        try {
            ProviderCore.fromKernel(rendered().replace(SSID, kr), null, krEscKernel, 7, MAC, "192.168.43.1", 24, "pids");
        } catch (IOException expected) { kernelEscRejected = true; }
        check("kernel-escaped-korean-rejected", kernelEscRejected);
        check("kernel-raw-literal-backslash-accepted",
                krEsc.equals(ProviderCore.fromKernel(rendered().replace(SSID, krEsc), null,
                        krEscKernel, 7, MAC, "192.168.43.1", 24, "pids").ssid));

        // #30: Sample vs publish timestamps and unified issued <= now < expires across 2999/3000/3001ms.
        final long[] slowDelay = {0L};
        final Clock c30 = new Clock();
        ProviderCore.Probe p30 = new ProviderCore.Probe() {
            public int builtin() { return ProviderCore.BUILTIN_NO; }
            public ProviderCore.Sample ap() {
                c30.time += slowDelay[0];
                return new ProviderCore.Sample(candidate("100:1/101:2/102:3/5", PSK));
            }
        };
        ProviderCore core30 = new ProviderCore(p30, c30, 88);
        for (int i = 0; i <= 6; i++) { c30.time = i * 1000L; core30.refresh(); }
        check("b30-initial-ready", core30.snapshot().status == ProviderCore.READY);
        // Exact boundary: snapshot() expires at now == expires (issued <= now < expires).
        ProviderCore.Snapshot s30 = core30.snapshot();
        c30.time = s30.expires - 1;
        check("b30-valid-at-2999ms", core30.snapshot().status == ProviderCore.READY);
        c30.time = s30.expires;
        check("b30-expired-at-exact-3000ms", core30.snapshot().status == ProviderCore.AP_NOT_READY);
        // Renew cleanly at t=7000 -> expires=10000; then simulate 2999/3000/3001ms slow ap() probe starting at t=7000.
        c30.time = 7000L; slowDelay[0] = 0L; core30.refresh();
        long gen7 = core30.snapshot().generation;
        check("b30-renewed-to-10000", core30.snapshot().expires == 10000L);
        c30.time = 7000L; slowDelay[0] = 2999L;
        ProviderCore.Snapshot pub2999 = core30.refresh();
        check("b30-slow-ap-2999ms-ready-no-stale-extend",
                pub2999.status == ProviderCore.READY && pub2999.generation == gen7
                        && pub2999.issued == 7000L && pub2999.expires == 10000L
                        && core30.snapshot().status == ProviderCore.READY);
        // 3000ms slow ap() must NOT publish READY (zero READY-published-but-expired-at-consumption).
        c30.time = 10000L; slowDelay[0] = 3000L;
        ProviderCore.Snapshot pub3000 = core30.refresh();
        check("b30-slow-ap-3000ms-refuses-ready",
                pub3000.status == ProviderCore.AP_NOT_READY && pub3000.candidate == null
                        && core30.snapshot().status == ProviderCore.AP_NOT_READY);
        // 3001ms slow ap() must also refuse READY.
        c30.time = 14000L; slowDelay[0] = 3001L;
        ProviderCore.Snapshot pub3001 = core30.refresh();
        check("b30-slow-ap-3001ms-refuses-ready",
                pub3001.status == ProviderCore.AP_NOT_READY && pub3001.candidate == null);
        // Slow builtin() (2999ms) at t=7000 when current.expires=9000 renews READY with same generation (no false TRANSITION).
        final long[] builtinDelay = {0L};
        final Clock cb = new Clock();
        ProviderCore.Probe pb = new ProviderCore.Probe() {
            public int builtin() { cb.time += builtinDelay[0]; return ProviderCore.BUILTIN_NO; }
            public ProviderCore.Sample ap() { return new ProviderCore.Sample(candidate("100:1/101:2/102:3/5", PSK)); }
        };
        ProviderCore coreB = new ProviderCore(pb, cb, 89);
        for (int i = 0; i <= 6; i++) { cb.time = i * 1000L; coreB.refresh(); }
        long genB = coreB.snapshot().generation;
        check("b30-slow-builtin-initial-ready", coreB.snapshot().status == ProviderCore.READY && coreB.snapshot().expires == 9000L);
        cb.time = 7000L; builtinDelay[0] = 2999L;
        ProviderCore.Snapshot pubB = coreB.refresh();
        check("b30-slow-builtin-2999ms-renews-ready",
                pubB.status == ProviderCore.READY && pubB.generation == genB
                        && pubB.issued == 9999L && pubB.expires == 12999L
                        && coreB.snapshot().status == ProviderCore.READY);
    }
}
