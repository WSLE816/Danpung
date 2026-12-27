// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.grt;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;

/** Public hostapd layouts with synthetic data. No vehicle, package install or network access. */
public final class UsbProviderCompatibilityTest {
    private static int checks;
    private static final String MAC = "02:00:00:00:00:02";
    private static final String NETWORK = "Fixture-only";

    private static void check(boolean condition, String why) {
        checks++;
        if (!condition) throw new AssertionError(why);
    }

    private static String config(String name, String extra) {
        return "interface=" + name + "\ndriver=nl80211\nssid=" + NETWORK + "\n"
                + "wpa=2\nrsn_pairwise=CCMP\nwpa_passphrase=synthetic-key\n" + extra;
    }

    private static ProviderCore.Candidate kernel(String text, int freq, int type, String ssid, int idx)
            throws IOException {
        KernelApProbe.Evidence live = new KernelApProbe.Evidence(KernelApProbe.OK, idx, type, freq, ssid, MAC);
        return ProviderCore.fromKernel(text, null, live, 7, MAC, "192.168.50.1", 24, "ext/1:1/7");
    }

    private static void reject(String text, int freq, int type, String ssid, int idx) {
        try {
            kernel(text, freq, type, ssid, idx);
            throw new AssertionError("invalid AP accepted");
        } catch (IOException expected) { checks++; }
    }

    private static void stagedFile() throws IOException {
        String root = "/data/nemesis/backup/sample/modules/wifi";
        String cwd = root + "/run/usb-hostapd";
        String exe = root + "/bin/hostapd";
        String basename = "usb-hostapd.conf";
        SystemProbe.Process host = new SystemProbe.Process(123, 1010, 1, "5", Arrays.asList(exe, basename));
        SystemProbe.HostapdArgs args = SystemProbe.parseHostapdArgs(host.arguments);
        check(!args.invalid && basename.equals(args.configPath) && SystemProbe.relativeConfig(basename), "staged name");
        check(SystemProbe.stagedHost(host, cwd, exe), "private daemon");
        check(!SystemProbe.stagedHost(host, "/data/local/tmp", exe), "untrusted work directory");
        check(!SystemProbe.stagedHost(host, "/data/nemesis/../tmp", exe), "escaped work directory");
        check(!SystemProbe.stagedHost(host, cwd, "/system/bin/hostapd"), "changed executable");
        check(!SystemProbe.stagedHost(new SystemProbe.Process(123, 2000, 1, "5", host.arguments),cwd,exe), "uid");
        check(SystemProbe.privateRunStat(1010, 0040700), "private directory");
        check(!SystemProbe.privateRunStat(1010, 0040777), "shared directory");
        check(!SystemProbe.privateRunStat(1010, 0100700), "wrong object type");
        check(SystemProbe.safeConfigStat(1010, 0100600) && SystemProbe.safeConfigStat(0,0100644), "config owner");
        check(!SystemProbe.safeConfigStat(1010,0100660) && !SystemProbe.safeConfigStat(1010,0120777), "writable or symlink");
        check(!SystemProbe.safeConfigStat(2000,0100600), "untrusted uid");
        check(SystemProbe.hostConfig(new File("missing-proc"), host, args) == null, "lost process");
        for (String name : new String[]{"../hostapd.conf","a/b.conf","./usb-hostapd.conf","file..conf",
                ".hidden.conf","not-a-config","x.conf\n","",null}) {
            check(!SystemProbe.relativeConfig(name), "unsafe basename");
        }
        check(SystemProbe.parseHostapdArgs(Arrays.asList(exe, "a.conf", "b.conf")).invalid, "two APs");
        check(SystemProbe.isStockHostapd(new File("missing-proc"),host,
                "/data/misc/wifi/hostapd.conf"), "stock stays out of discovery");
    }

    private static void lease(final ProviderCore.Candidate candidate) {
        final long[] time = {100};
        final boolean[] plugged = {true};
        ProviderCore core = new ProviderCore(new ProviderCore.Probe() {
            public int builtin() { return plugged[0] ? ProviderCore.BUILTIN_NO_EXTERNAL : ProviderCore.BUILTIN_NO; }
            public ProviderCore.Sample ap() {
                return plugged[0] ? new ProviderCore.Sample(candidate) : new ProviderCore.Sample(ProviderCore.EXTERNAL_ABSENT);
            }
        }, new ProviderCore.Clock() { public long now() { return time[0]; } }, 4);
        for (int i = 0; i < 6; i++, time[0] += 1000) {
            check(core.refresh().candidate == null, "hold until stable");
        }
        ProviderCore.Snapshot live = core.refresh();
        check(live.status == ProviderCore.READY && live.candidate == candidate, "fresh lease");
        byte[] pulse = ProjectionWatch.Pulse.from(live, false).frame(time[0], 0);
        check(pulse[4] == ProjectionWatch.USB && pulse[5] == candidate.iface.length(), "external AP");
        time[0] += ProviderCore.LEASE_MS;
        check(core.snapshot().candidate == null, "expired");
        plugged[0] = false;
        check(core.refresh().candidate == null, "unplugged");
        check(ProjectionWatch.Pulse.from(core.snapshot(),false).frame(time[0],0)[4] == ProjectionWatch.ABSENT, "no stale AP");
    }

    private static void storagePaths() {
        String apps = "/data/nemesis/apps", moved = "/data/nemesis/storage/apps";
        for (String tail : new String[]{"/danpung/bin/DCore", "/usbwifi.hotspot/svc/usbwifi-hotspot-daemon.sh",
                "/sample/hostapd.conf", "/sample/ctrl/rtwlan0"}) {
            String name = apps + tail, target = moved + tail;
            check(name.equals(NemesisApps.physical(name, apps, null, name)), "unmoved");
            check(target.equals(NemesisApps.physical(name, moved, moved, target)), "official link");
            check(NemesisApps.physical(name, apps, null, target) == null, "redirected child");
            check(NemesisApps.physical(name, moved, moved, target + ".old") == null, "changed target");
            check(NemesisApps.physical(name, moved, moved, name) == null, "changed mount");
            for (String bad : new String[]{null, "storage/apps", moved+"/", moved+"\n", "/tmp/apps", apps})
                check(NemesisApps.physical(name, moved, bad, target) == null, "nonliteral link");
        }
        for (String bad : new String[]{apps+"X/danpung",apps+"/../danpung",apps+"/a/./b",apps+"/a/.."})
            check(NemesisApps.physical(bad, apps, null, bad) == null, "not an app path");
    }

    public static void main(String[] args) throws Exception {
        storagePaths();
        stagedFile();
        String grt = config("rtwlan0", "ctrl_interface=/data/misc/wifi/usbwifi_hotspot/ctrl\n"
                + "hw_mode=a\nchannel=149\nieee80211n=1\nignore_broadcast_ssid=0\n");
        String ev6 = config("rtwlan1", "ctrl_interface=/data/local/tmp/ev6kr_usbap/ctrl\n"
                + "hw_mode=a\nchannel=36\ncountry_code=KR\nwpa_key_mgmt=WPA-PSK\n");
        String staged = config("rtwlan0", "hw_mode=g\nchannel=6\ncountry_code=KR\nieee80211n=1\n"
                + "wmm_enabled=1\nauth_algs=1\nwpa_key_mgmt=WPA-PSK\n");
        String dl3 = config("dl3ap0", "ctrl_interface=/data/misc/wifi/hostapd\nchannel=36\n"
                + "hw_mode=a\ncountry_code=KR\nieee80211d=1\nieee80211n=1\nmax_num_sta=5\n"
                + "ignore_broadcast_ssid=0\nwpa_key_mgmt=WPA-PSK\n");
        for (String text : new String[]{grt, ev6, staged, dl3, dl3.replace("dl3ap0", "tether")}) {
            Map<String,String> h=ProviderCore.parse(text,16384);
            String name=h.get("interface");
            int freq=ProviderCore.frequency(Integer.parseInt(h.get("channel")));
            check(SystemProbe.validHostapdSecurity(h), "WPA2 configuration");
            ProviderCore.Candidate candidate = kernel(text, freq, 3, NETWORK, 7);
            check(candidate.iface.equals(name) && candidate.frequency==freq, "kernel reply");
            lease(candidate);
            String status="state=ENABLED\nfreq="+freq+"\nssid[0]="+NETWORK+"\nbssid[0]="+MAC+"\n";
            check(ProviderCore.fromLive(text,status,null,MAC,"192.168.43.1",24,"fixture")!=null, "STATUS only");
            try {
                ProviderCore.fromLive(text,status.replace("ssid[0]="+NETWORK+"\n",""),null,MAC,
                        "192.168.43.1",24,"fixture");
                throw new AssertionError("unchecked STATUS");
            } catch (IOException expected) { checks++; }
            reject(text,freq,2,NETWORK,7);
            reject(text,freq,3,NETWORK,9);
            reject(text,freq,3,"Different",7);
            reject(text.replace("wpa=2","wpa=1"),freq,3,NETWORK,7);
            reject(text.replace("CCMP","TKIP"),freq,3,NETWORK,7);
            reject(text.replace(name,"eth0"),freq,3,NETWORK,7);
        }
        for (String name : new String[]{"dl3ap","dl3ap00","dl3ap1","dl3ap0+","kpp0","wlx001122334455","tether0","tether+","tether/","rndis0","TETHER"}) {
            reject(dl3.replace("dl3ap0",name),5180,3,NETWORK,7);
        }
        System.out.println("USB Wi-Fi AP profiles, stale leases, ownership and STA isolation: " + checks);
    }
}
