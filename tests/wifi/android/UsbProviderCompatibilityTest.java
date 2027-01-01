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

    private static void adapterContract() throws IOException {
        // No real AP, credential or location is used. Exercise the shipped JNI
        // contract independently of the ordinary hostapd discovery path.
        check(kr.danpung.usbexisting.WirelessPolicy.decide(422,0,0100600,1,1,0,88)==1,
                "root-only adapter file on this boot");
        check(kr.danpung.usbexisting.WirelessPolicy.fields(433,31,24,7,
                "tether",NETWORK,MAC,"192.168.50.1","xap/7",NETWORK,MAC,"5220","7")==null,
                "incomplete evidence");
        check(kr.danpung.usbexisting.WirelessPolicy.fields(433,7,24,7,
                "tether",NETWORK,MAC,"192.168.50.1","xap/7",NETWORK,MAC,"5220","7","3","0",null,null)!=null,
                "root handoff with matching live AP");
        String input = "connection=\"tether\"\nhotspot='" + NETWORK + "'\npassword=\"a=b #c d \"\n";
        KernelApProbe.Evidence live = new KernelApProbe.Evidence(0,7,3,5220,NETWORK,MAC);
        ProviderCore.Candidate offer = ProviderCore.fromTether(input,live,null,7,MAC,"192.168.50.1",24);
        check("tether".equals(offer.iface) && NETWORK.equals(offer.ssid)
                && "a=b #c d ".equals(offer.psk) && offer.channel==44 && offer.frequency==5220,
                "literal handoff and kernel channel");
        check(!offer.identity.contains(offer.psk) && !offer.identity.contains(offer.ssid),"opaque identity");
        lease(offer);
        String korean = "한글 AP ";
        String local = input.replace(NETWORK,korean).replace("connection=\"tether\"","connection=tether");
        check(korean.equals(ProviderCore.fromTether(local,
                new KernelApProbe.Evidence(0,7,3,2412,korean,MAC),null,7,MAC,"10.3.4.1",24).ssid),
                "one quote pair and space-preserving UTF8");
        for (String bad : new String[]{"", input.replace("tether","Tether"),input.replace("tether","tether0"),
                input.replace("tether","wlan0"), input.replace("tether"," tether"),input.replace("tether","'tether'"),
                input.replace("hotspot","ssid"), input.replace("connection","unused"),
                input.replace(NETWORK,"wrong"), input.replace("password","invalid"),
                input.replace("a=b #c d ","short"),input.replace("a=b #c d ","한글로는불가합니다"),
                input.replace("a=b #c d ","x\0abcdefghi"),input+"connection=tether\n",
                input+"password=duplicate\n", input+"hotspot="+NETWORK, input+"bad-line\n"}) {
            rejectOffer(bad,live,null);
        }
        rejectOffer(input,null,null);
        for (KernelApProbe.Evidence bad : new KernelApProbe.Evidence[]{
                new KernelApProbe.Evidence(1,7,3,5220,NETWORK,MAC),
                new KernelApProbe.Evidence(0,7,2,5220,NETWORK,MAC),
                new KernelApProbe.Evidence(0,7,3,5221,NETWORK,MAC),
                new KernelApProbe.Evidence(0,0,3,5220,NETWORK,MAC),
                new KernelApProbe.Evidence(0,8,3,5220,NETWORK,MAC),
                new KernelApProbe.Evidence(0,7,3,5220,"old",MAC),
                new KernelApProbe.Evidence(0,7,3,5220,NETWORK,"02:00:00:00:00:04")})
            rejectOffer(input,bad,null);
        ProviderCore.Candidate host = kernel(config("tether","channel=0\n"),5220,3,NETWORK,7);
        rejectOffer(input,null,host);
        String same=input.replace("a=b #c d ","synthetic-key");
        check(ProviderCore.fromTether(same,null,host,7,MAC,"192.168.50.1",24).channel==44,
                "independent verified host agrees");
        rejectOffer(same,null,kernel(config("rtwlan0","channel=0\n"),5220,3,NETWORK,7));
        rejectOffer(same,null,new ProviderCore.Candidate("tether",NETWORK,"synthetic-key",MAC,
                "192.168.50.1",24,5220,44,"ext/1:2/8"));
        rejectOffer(same,null,new ProviderCore.Candidate("tether",NETWORK,"synthetic-key",MAC,
                "192.168.50.1",24,5220,36,"ext/1:2/7"));
        rejectOffer(same,live,host);
        for (int before=0; before<8; before++) for (int flags=0; flags<8; flags++)
            check((kr.danpung.usbexisting.WirelessPolicy.decide(424,before,flags,0,0,0,0)==ProviderCore.READY)
                    == (before==7 && flags==0), "conflicting link during handoff");
    }

    private static void rejectOffer(String text, KernelApProbe.Evidence live, ProviderCore.Candidate known) {
        try {
            ProviderCore.fromTether(text,live,known,7,MAC,"192.168.50.1",24);
            throw new AssertionError("ambiguous adapter accepted");
        } catch (IOException expected) { checks++; }
    }

    public static void main(String[] args) throws Exception {
        Map<String,String> test=ProviderCore.parse("\r\n #x=y\n  # ignored\n n_1[0]\t= v =# \r\nempty=\n",128);
        check(test.size()==2 && " v =# ".equals(test.get("n_1[0]")) && "".equals(test.get("empty")), "literal CRLF");
        for (String invalid : new String[]{"=v","   =a"," a =1\na=2","a.b=2","a-b=3","a\nb=","# hi\nbroken","한=1"}) {
            try {
                ProviderCore.parse(invalid,128);
                throw new AssertionError("invalid configuration accepted");
            } catch (IOException required) { checks++; }
        }
        adapterContract();
        storagePaths();
        stagedFile();
        check(ProviderCore.query(430,0,0,0,"UNKNOWN COMMAND\r\n"), "exact unsupported report");
        check(!ProviderCore.query(430,0,0,0,"UNKNOWN COMMAND\nstate=DISABLED"), "reject mixed status");
        check(ProviderCore.query(429,31,0,0,"bin") && !ProviderCore.query(429,15,0,0,"bin"),
                "kernel helper needs all observations");
        String path="/system/test/fixture.sh";
        for(String shell:new String[]{"sh","/system/bin/sh","/other/sh"}){
            SystemProbe.Process daemon=new SystemProbe.Process(1,0,0,"5",Arrays.asList(shell,path));
            check(daemon.shellScript(path)==!shell.equals("/other/sh"), "expected shell");
            check(!daemon.shellScript(path+".different"), "bound to observed path");
        }
        String grt = config("rtwlan0", "ctrl_interface=/data/misc/wifi/usbwifi_hotspot/ctrl\n"
                + "hw_mode=a\nchannel=149\nieee80211n=1\nignore_broadcast_ssid=0\n");
        String ev6 = config("rtwlan1", "ctrl_interface=/data/local/tmp/ev6kr_usbap/ctrl\n"
                + "hw_mode=a\nchannel=36\ncountry_code=KR\nwpa_key_mgmt=WPA-PSK\n");
        String staged = config("rtwlan0", "hw_mode=g\nchannel=6\ncountry_code=KR\nieee80211n=1\n"
                + "wmm_enabled=1\nauth_algs=1\nwpa_key_mgmt=WPA-PSK\n");
        String dl3 = config("dl3ap0", "ctrl_interface=/data/misc/wifi/hostapd\nchannel=36\n"
                + "hw_mode=a\ncountry_code=KR\nieee80211d=1\nieee80211n=1\nmax_num_sta=5\n"
                + "ignore_broadcast_ssid=0\nwpa_key_mgmt=WPA-PSK\n");
        Map<String,String> original=ProviderCore.parse(grt,16384);
        java.nio.ByteBuffer chosen=SystemProbe.endpoint(original,null,"/data/misc/wifi/usbwifi_hotspot/ctrl");
        check(chosen.getInt()==0 && "rtwlan0".equals(kr.danpung.usbexisting.WirelessPolicy.field(chosen))
                && "/data/misc/wifi/usbwifi_hotspot/ctrl".equals(kr.danpung.usbexisting.WirelessPolicy.field(chosen))
                && !chosen.hasRemaining(), "GRT control path");
        check(SystemProbe.endpoint(original,null,"/data/misc/wifi/other").getInt()==-1,"non-GRT layout");
        for (String name : new String[]{"eth0","ap0"}) {
            java.nio.ByteBuffer checked=SystemProbe.endpoint(original,name,null);
            if ("ap0".equals(name)) {
                check(checked.getInt()==0 && name.equals(kr.danpung.usbexisting.WirelessPolicy.field(checked)), "override");
            } else check(checked.getInt()==ProviderCore.INVALID_SOURCE,"non-radio override");
        }
        for (String change : new String[]{"ctrl_interface","wpa","ssid","wpa_passphrase"}) {
            Map<String,String> rejected=ProviderCore.parse(grt,16384);
            rejected.put(change,change.equals("ssid")?"":change.equals("ctrl_interface")?"/sdcard/temp":"0");
            check(SystemProbe.endpoint(rejected,null,null).getInt()==ProviderCore.INVALID_SOURCE,"invalid AP "+change);
        }
        for (String text : new String[]{grt, ev6, staged, dl3, dl3.replace("dl3ap0", "tether")}) {
            Map<String,String> h=ProviderCore.parse(text,16384);
            String name=h.get("interface");
            int freq=ProviderCore.frequency(Integer.parseInt(h.get("channel")));
            check(SystemProbe.endpoint(h,null,null).getInt()==ProviderCore.READY, "WPA2 configuration");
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
