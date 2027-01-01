package kr.danpung.grt;

import kr.danpung.usbexisting.WirelessPolicy;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Target-side read-only inspection. This class never starts, stops or configures any external AP. */
public final class SystemProbe implements ProviderCore.Probe {
    static final String TMP = "/data/local/tmp/usbwifi_hotspot";
    static final String WIFI = "/data/misc/wifi/usbwifi_hotspot";
    static final String SCRATCH = "/data/local/tmp/danpung-grt-usbwifi";
    static final String STOCK_HOSTAPD_CONF = "/data/misc/wifi/hostapd.conf";
    static final int WLAN0_NONE = 0, WLAN0_BUILTIN = 1, WLAN0_USB = 2;
    private static final int MAX_EXTERNAL_HOSTAPDS = 8;

    private static final Object LIBCORE_OS;
    private static final Method LIBCORE_LSTAT;
    private static final Field STAT_UID;
    private static final Field STAT_MODE;

    static {
        Object osObj = null;
        Method lstatM = null;
        Field uidF = null;
        Field modeF = null;
        try {
            Object os = Class.forName("libcore.io.Libcore").getField("os").get(null);
            if (os != null) {
                lstatM = Class.forName("libcore.io.Os").getMethod("lstat", String.class);
                Class<?> st = Class.forName("libcore.io.StructStat");
                uidF = st.getField("st_uid");
                modeF = st.getField("st_mode");
                osObj = os;
            }
        } catch (Throwable ignored) { }
        LIBCORE_OS = osObj;
        LIBCORE_LSTAT = lstatM;
        STAT_UID = uidF;
        STAT_MODE = modeF;
    }

    private long controlSequence;

    public int builtin() {
        try {
            // Class 1 (highest priority): non-USB built-in wlan0 -> BUILTIN_YES with zero /proc reads.
            int wlan0Kind = classifyWlan0(WLAN0);
            if (wlan0Kind == WLAN0_BUILTIN) {
                return ProviderCore.BUILTIN_YES;
            }
            Object wifi = wifi();
            if (wifi == null) return ProviderCore.BUILTIN_UNCERTAIN;
            Class<?> wifiInterface = Class.forName("android.net.wifi.IWifiManager");
            Object module = wifiInterface.getMethod("getModuleVersion").invoke(wifi);
            Object supported = wifiInterface.getMethod("isWifiSupported").invoke(wifi);
            int step = initial(wlan0Kind, supported instanceof Boolean ? (Boolean)supported : null,
                    module instanceof String ? (String)module : null, property("sys.boot_completed"));
            if (step==USB) step=observe(step,hasSupportedUsbWireless(new File("/sys/class/net")));
            if (step==HOST_USB || step==HOST) step=observe(step,hasActiveExternalHostapd(new File("/proc")));
            if (step==DAEMON) step=observe(step,hasActiveGrtDaemon(new File("/proc"),new File(TMP),
                    property("persist.sys.usbwifi.hotspot")));
            return step;
        } catch (Throwable ignored) { }
        return ProviderCore.BUILTIN_UNCERTAIN;
    }

    /**
     * Classifies /sys/class/net/wlan0 without falsely treating missing device symlinks or virtual
     * netdevs as built-in hardware:
     * - WLAN0_NONE: absent, virtual, or unresolved path still inside /sys/class/net/.
     * - WLAN0_BUILTIN: physical non-USB wlan0 (Class 1 built-in Wi-Fi).
     * - WLAN0_USB: physical USB wlan0 (Class 2 if stock-managed, Class 3 if driven by external hostapd).
     */
    static int classifyWlan0(File wlan0) throws IOException {
        if (wlan0 == null || !wlan0.exists()) return WLAN0_NONE;
        File dev = new File(wlan0, "device");
        boolean child = dev.exists();
        String canonical = (child ? dev : wlan0).getCanonicalPath();
        boolean unresolved = !child && canonical.equals(wlan0.getAbsolutePath());
        ByteBuffer reply = WirelessPolicy.fields(416, unresolved ? 1 : 0, 0, 0, canonical);
        if (reply == null) throw new IOException("wireless device");
        return reply.getInt();
    }

    /** Returns true when a sysfs netdev directory proves a physical USB wireless interface. */
    static boolean isUsbWirelessSysfs(File sys) throws IOException {
        if (sys == null || !sys.isDirectory()) return false;
        boolean wireless = new File(sys, "wireless").exists() || new File(sys, "phy80211").exists();
        return wireless && classifyWlan0(sys) == WLAN0_USB;
    }

    /** Returns true when any supported wireless netdev in sysfs is backed by a physical USB device. */
    static boolean hasSupportedUsbWireless(File netRoot) {
        if (netRoot == null || !netRoot.isDirectory()) return false;
        String[] entries = netRoot.list();
        if (entries == null) return false;
        for (String name : entries) {
            if (!ProviderCore.validWirelessIface(name)) continue;
            try {
                if (isUsbWirelessSysfs(new File(netRoot, name))) return true;
            } catch (Throwable ignored) { }
        }
        return false;
    }

    private static File hotspotApp() {
        File logical = new File("/data/nemesis/apps/usbwifi.hotspot");
        if (!logical.isDirectory()) return new File("/data/nemesis/packages/usbwifi.hotspot");
        try { return NemesisApps.resolve(logical); }
        catch (IOException invalid) { return null; }
    }

    /** Non-secret GRT daemon liveness check (never reads hotspot.conf or hostapd.conf). */
    static boolean hasActiveGrtDaemon(File procRoot, File tmpDir, String hotspotProp) {
        if (!"1".equals(hotspotProp)) return false;
        return hasActiveGrtDaemon(hotspotApp(), procRoot, tmpDir, hotspotProp);
    }

    static boolean hasActiveGrtDaemon(File app, File procRoot, File tmpDir, String hotspotProp) {
        if (!"1".equals(hotspotProp) || app == null || !app.isDirectory() || tmpDir == null || procRoot == null) {
            return false;
        }
        try {
            if (!app.getAbsolutePath().equals(app.getCanonicalPath())) return false;
            Process daemon = tryProcess(new File(tmpDir, "daemon.pid"), procRoot);
            if (daemon == null) return false;
            String daemonPath = new File(app, "svc/usbwifi-hotspot-daemon.sh").getAbsolutePath();
            return WirelessPolicy.decide(420,daemon.uid,daemon.shellScript(daemonPath)?1:0,0,0,0,0)==1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static final int USB=3, HOST_USB=4, HOST=5, DAEMON=6;
    static int initial(int kind, Boolean supported, String module, String boot) {
        ByteBuffer result = WirelessPolicy.fields(435,kind,0,supported==null?-1:supported?1:0,module,boot);
        return result==null ? ProviderCore.BUILTIN_UNCERTAIN : result.getInt();
    }

    static int observe(int step, boolean present) {
        return WirelessPolicy.decide(425,step,present?1:0);
    }

    int stockProjectionIndex() {
        try {
            File wlan = WLAN0;
            if (classifyWlan0(wlan) == WLAN0_NONE) return 0;
            File ifindex = new File(wlan, "ifindex");
            String before = read(ifindex, 32).trim();
            if (!ProviderCore.query(428,0,0,0,before)) return 0;
            Object service = wifi();
            if (service == null) return 0;
            Class<?> api = Class.forName("android.net.wifi.IWifiManager");
            if (connectivityMode(api.getMethod("getWifiApEnabledState").invoke(service),
                    api.getMethod("getWifiApMode").invoke(service))
                    && before.equals(read(ifindex, 32).trim())) return Integer.parseInt(before);
        } catch (Throwable unreadable) { }
        return 0;
    }

    static boolean connectivityMode(Object state, Object mode) {
        return state instanceof Integer && mode instanceof Integer
                && WirelessPolicy.decide(402,(Integer)state,(Integer)mode,0,0,0,0) == 1;
    }

    private Object wifi() throws Exception {
        // A root app_process worker has no application Looper. Use the exact firmware's read-only
        // binder queries directly instead of constructing ActivityThread/WifiManager on this thread.
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "wifi");
        if (binder == null) return null;
        return Class.forName("android.net.wifi.IWifiManager$Stub").getMethod("asInterface", android.os.IBinder.class)
                .invoke(null, binder);
    }

    static boolean isNetd(File procRoot, int ppid) {
        if (procRoot == null || ppid <= 0) return false;
        try {
            return "/system/bin/netd".equals(processName(procRoot,ppid));
        } catch (Throwable ignored) { return false; }
    }

    static boolean isStockHostapd(File procRoot, Process proc, String canonicalConf) {
        if (proc == null) return false;
        return WirelessPolicy.decide(421,isNetd(procRoot,proc.parent)?1:0,
                STOCK_HOSTAPD_CONF.equals(canonicalConf)?1:0,0,0,0,0)==1;
    }

    static boolean isHostapdExecutable(Process proc) {
        return proc != null && !proc.arguments.isEmpty()
                && ProviderCore.query(413,0,0,0,proc.arguments.get(0));
    }

    static final class HostapdArgs {
        final String configPath;
        final String ifaceOverride;
        final boolean invalid;
        HostapdArgs(String configPath, String ifaceOverride, boolean invalid) {
            this.configPath = configPath; this.ifaceOverride = ifaceOverride; this.invalid = invalid;
        }
    }

    /** Parse hostapd argv: supports positional .conf, -c <conf>, optional -i <iface>, and flag args. */
    static HostapdArgs parseHostapdArgs(List<String> argv) {
        ByteBuffer reply = WirelessPolicy.fields(414,0,0,0,
                argv == null ? new String[0] : argv.toArray(new String[argv.size()]));
        return reply == null ? new HostapdArgs(null,null,true)
                : new HostapdArgs(WirelessPolicy.field(reply), WirelessPolicy.field(reply), false);
    }

    static final class ExternalHostapd {
        final Process process;
        final HostapdArgs args;
        ExternalHostapd(Process process, HostapdArgs args) { this.process = process; this.args = args; }
    }

    static String canonicalOrRaw(String path) {
        if (path == null) return null;
        try { return new File(path).getCanonicalPath(); }
        catch (IOException ignored) { return path; }
    }

    // A staged hostapd config is relative to that daemon, never to our own cwd.
    static boolean relativeConfig(String path) {
        return ProviderCore.query(415,0,0,0,path);
    }

    static File hostConfig(File procRoot, Process host, HostapdArgs args) throws IOException {
        if (args == null || args.invalid || args.configPath == null) return null;
        File config = new File(args.configPath);
        if (config.isAbsolute()) return NemesisApps.resolve(config);
        if (!relativeConfig(args.configPath) || !isHostapdExecutable(host)) return null;
        File proc = new File(procRoot, Integer.toString(host.pid));
        File cwd = new File(proc, "cwd").getCanonicalFile();
        String exe = new File(proc, "exe").getCanonicalPath();
        if (!stagedHost(host, cwd.getPath(), exe) || !cwd.isDirectory() || !privateRunDirectory(cwd)) return null;
        return new File(cwd, args.configPath);
    }

    static boolean stagedHost(Process host, String cwd, String exe) {
        return host != null && !host.arguments.isEmpty()
                && ProviderCore.query(420, host.uid, matchesAppPath(host.arguments.get(0), exe)
                        && isHostapdExecutable(host) ? 1 : 0, 0, cwd, exe);
    }

    static boolean privateRunStat(int uid, int mode) { return permitted(uid, mode, 3); }

    private static boolean privateRunDirectory(File file) { return owned(file,3); }

    static List<ExternalHostapd> findExternalHostapds(File procRoot) {
        List<ExternalHostapd> found = new ArrayList<ExternalHostapd>();
        if (procRoot == null || !procRoot.isDirectory()) return found;
        String[] entries = procRoot.list();
        if (entries == null) return found;
        for (String name : entries) {
            if (!ProviderCore.query(428,0,0,0,name)) continue;
            File dir = new File(procRoot, name);
            try {
                String comm = read(new File(dir, "comm"), 128).trim();
                if (!comm.startsWith("hostapd")) continue;
                int pid = Integer.parseInt(name);
                Process p = process(procRoot, pid);
                if (p == null || WirelessPolicy.decide(411,p.uid,isHostapdExecutable(p)?1:0,0,0,0,0)!=1) continue;
                HostapdArgs args = parseHostapdArgs(p.arguments);
                if (!args.invalid && args.configPath == null) continue;
                String canonicalConf = args.configPath != null && new File(args.configPath).isAbsolute()
                        ? canonicalOrRaw(args.configPath) : null;
                if (isStockHostapd(procRoot, p, canonicalConf)) continue;
                found.add(new ExternalHostapd(p, args));
                if (found.size() > MAX_EXTERNAL_HOSTAPDS) break;
            } catch (Throwable ignored) { }
        }
        return found;
    }

    static boolean hasActiveExternalHostapd(File procRoot) {
        return !findExternalHostapds(procRoot).isEmpty();
    }

    static boolean safeConfigStat(int uid, int mode) { return permitted(uid,mode,1); }

    private static boolean permitted(int uid, int mode, int kind) {
        return WirelessPolicy.decide(403,uid,mode,kind,0,0,0) == 1;
    }

    private static boolean owned(File file, int kind) {
        if (file == null || LIBCORE_OS == null) return false;
        try {
            Object st = LIBCORE_LSTAT.invoke(LIBCORE_OS,file.getAbsolutePath());
            return st != null && permitted(STAT_UID.getInt(st), STAT_MODE.getInt(st), kind);
        } catch (Throwable ignored) { return false; }
    }

    static boolean safeConfigOwnership(File file) { return owned(file,1); }
    static boolean safeSocketOwnership(File file) { return owned(file,2); }

    static boolean safeConfigPath(File config) throws IOException {
        if (config == null || !config.isAbsolute() || !config.isFile()) return false;
        String canonical = config.getCanonicalPath();
        if (!config.getAbsolutePath().equals(canonical)) return false;
        if (STOCK_HOSTAPD_CONF.equals(canonical)) return false;
        return ProviderCore.approvedRoot(canonical);
    }

    // One observation on each side of the hostapd / kernel calls. A driver
    // can retain its ifindex and MAC while DHCP replaces the IPv4 prefix.
    private final class Radio {
        final String iface,index,address;
        final String[] host;
        final int status;
        private String activeText;
        private Map<String,String> observed;
        private KernelApProbe.Evidence kernel;
        Radio(String iface) throws IOException {
            this.iface=iface;
            File sys=new File("/sys/class/net",iface);
            boolean exists=sys.isDirectory(), usb=exists && isUsbWirelessSysfs(sys);
            index=usb?read(new File(sys,"ifindex"),32).trim():"";
            boolean valid=usb && ProviderCore.query(428,0,0,0,index);
            address=valid?read(new File(sys,"address"),64).trim().toLowerCase(Locale.US):"";
            boolean mac=valid && ProviderCore.mac(address);
            host=mac?singleHostIpv4(iface):null;
            status=WirelessPolicy.decide(407,WirelessPolicy.bits(exists,usb,valid,mac),
                    host==null?-1:host.length,0,0,0,0);
        }
        boolean stable() throws IOException {
            Radio after=new Radio(iface);
            return WirelessPolicy.decide(408,WirelessPolicy.bits(after.status==ProviderCore.READY,
                    index.equals(after.index),address.equals(after.address),
                    java.util.Arrays.equals(host,after.host),
                    classifyWlan0(WLAN0)!=WLAN0_BUILTIN),0,0,0,0,0)==1;
        }
        int observe(File endpoint,boolean generic) throws Exception {
            if (status!=ProviderCore.READY) return status;
            int controlFacts=0,enabled=-1;
            if (endpoint!=null) {
                String canonical=endpoint.getCanonicalPath();
                int flags=WirelessPolicy.bits(endpoint.exists(),endpoint.getAbsolutePath().equals(canonical),
                        safeSocketOwnership(endpoint),generic&&ProviderCore.approvedRoot(canonical));
                if(WirelessPolicy.decide(419,flags,generic?1:0,0,0,0,0)!=1)return ProviderCore.AP_NOT_READY;
                if (!"PONG".equals(control(endpoint,"PING").trim())) return ProviderCore.AP_NOT_READY;
                controlFacts=3;
                try { observed=ProviderCore.parse(control(endpoint,"STATUS"),8192); }
                catch (UnsupportedOperationException unsupported) { observed=null; }
                if (observed!=null) enabled="ENABLED".equals(observed.get("state"))?1:0;
            }
            if (observed==null) kernel=KernelApProbe.query(Integer.parseInt(index));
            int rc=WirelessPolicy.decide(414,controlFacts,enabled,kernel==null?-1:kernel.status,0,0,0);
            if (rc==ProviderCore.READY && endpoint!=null) activeText=activeConfig(endpoint);
            return rc<0?ProviderCore.AP_NOT_READY:rc;
        }
        ProviderCore.Sample finish(Map<String, String> config,String id) throws IOException {
            String identity=id+"/"+index;
            int prefix=Integer.parseInt(host[1]);
            return new ProviderCore.Sample(ProviderCore.fromVerified(iface,config,observed,activeText,kernel,
                    Integer.parseInt(index),address,host[0],prefix,identity));
        }
    }

    private static final File OFFER = new File("/data/nemesis/epp/external-ap");
    private static final File TETHER = new File("/sys/class/net/tether");
    private static final File WLAN0 = new File("/sys/class/net/wlan0");

    // libcore on API 19 has lstat/fstat. Pin the descriptor and compare it
    // against the directory entry so replacement cannot mix two offers.
    private static String offerIdentity(Object stat, int kind) throws Exception {
        Class<?> type = stat.getClass();
        long links = type.getField("st_nlink").getLong(stat);
        long age = System.currentTimeMillis()/1000L - type.getField("st_mtime").getLong(stat);
        if (WirelessPolicy.decide(422,STAT_UID.getInt(stat),STAT_MODE.getInt(stat),
                links == 1 ? 1 : 0,kind,age,android.os.SystemClock.elapsedRealtime()/1000L)!=1)
            throw new IOException("adapter metadata");
        return type.getField("st_dev").getLong(stat)+"/"+type.getField("st_ino").getLong(stat);
    }

    private static String[] readOffer() throws Exception {
        if (!OFFER.equals(OFFER.getCanonicalFile())) throw new IOException("adapter path");
        offerIdentity(LIBCORE_LSTAT.invoke(LIBCORE_OS,OFFER.getParent()),0);
        String id = offerIdentity(LIBCORE_LSTAT.invoke(LIBCORE_OS,OFFER.getPath()),1);
        FileInputStream in = new FileInputStream(OFFER);
        try {
            Object actual = Class.forName("libcore.io.Os").getMethod("fstat",java.io.FileDescriptor.class)
                    .invoke(LIBCORE_OS,in.getFD());
            if (!id.equals(offerIdentity(actual,1))) throw new IOException("adapter transition");
            String contents = read(in,1024);
            if (!id.equals(offerIdentity(LIBCORE_LSTAT.invoke(LIBCORE_OS,OFFER.getPath()),1)))
                throw new IOException("adapter replaced");
            return new String[]{id, contents};
        } finally { in.close(); }
    }

    public ProviderCore.Sample ap() {
        ProviderCore.Sample ordinary = discover();
        ProviderCore.Candidate known = ordinary.candidate;
        int source = WirelessPolicy.decide(423,ordinary.status,WirelessPolicy.bits(
                OFFER.exists(),TETHER.isDirectory(),WLAN0.exists(),
                known != null && "tether".equals(known.iface)),0,0,0,0);
        if (source == 0) return ordinary;
        if (source < 0) return sample(ProviderCore.INVALID_SOURCE);
        try {
            Radio radio = new Radio("tether");
            if (radio.status != ProviderCore.READY) return sample(radio.status);
            NetworkInterface link = NetworkInterface.getByName("tether");
            if (link == null || !link.isUp()) return sample(ProviderCore.AP_NOT_READY);
            String[] before = readOffer();
            if (source == 2) {
                int rc = radio.observe(null,true);
                if (rc != ProviderCore.READY) return sample(rc);
            }
            ProviderCore.Candidate ap = ProviderCore.fromTether(before[1],radio.kernel,known,
                    Integer.parseInt(radio.index),radio.address,radio.host[0],Integer.parseInt(radio.host[1]));
            String[] after = readOffer();
            int rc = WirelessPolicy.decide(424,WirelessPolicy.bits(before[0].equals(after[0]),
                    before[1].equals(after[1]),radio.stable()),
                    WirelessPolicy.bits(!link.isUp(),WLAN0.exists(),!TETHER.isDirectory()),0,0,0,0);
            return rc == ProviderCore.READY ? new ProviderCore.Sample(ap) : sample(ProviderCore.TRANSITION);
        } catch (Exception unavailable) { return sample(ProviderCore.INVALID_SOURCE); }
    }

    private ProviderCore.Sample discover() {
        boolean grtStaMode = false;
        int fallbackStatus = ProviderCore.EXTERNAL_ABSENT;
        try {
            // Stage 1: GRT fast-path (usbwifi.hotspot), chipset-agnostic USB wireless sysfs.
            File app = hotspotApp();
            if (app != null && app.isDirectory() && app.getAbsolutePath().equals(app.getCanonicalPath())) {
                boolean enabled="1".equals(property("persist.sys.usbwifi.hotspot"));
                String source=enabled?readPlain(new File(app,"config/hotspot.conf"),32768):null;
                String mode=enabled?literal(ProviderCore.parse(source,32768).get("WIFI_MODE")):null;
                ByteBuffer result=WirelessPolicy.fields(431,enabled?1:0,0,0,mode);
                int plan=result==null?0:result.getInt();
                if(plan==1){
                    ProviderCore.Sample grt=probeGrtFastPath(app,source);
                    if(grt!=null)return grt;
                }
                if(plan==1||plan==3)fallbackStatus=ProviderCore.GRT_STOPPED;
                grtStaMode=plan==2;
            }
        } catch (Throwable ignored) {
            // If GRT layout changed or failed to read, fall through to Stage 2 generic discovery.
        }
        // Stage 2: Generic standalone external USB AP discovery (vendor/package/chipset-agnostic).
        return probeGenericExternalAp(grtStaMode, fallbackStatus, new File("/proc"));
    }

    /** Returns null when GRT is stopped or its layout differs so Stage 2 generic discovery can run. */
    private ProviderCore.Sample probeGrtFastPath(File app, String installedConfig) {
        return probeGrtFastPath(app, installedConfig, new File(TMP), new File(WIFI), new File("/proc"));
    }

    ProviderCore.Sample probeGrtFastPath(File app, String installedConfig, File tmpDir, File wifiDir, File procRoot) {
        try {
            Process daemon = tryProcess(new File(tmpDir, "daemon.pid"), procRoot);
            Process host = tryProcess(new File(tmpDir, "hostapd.pid"), procRoot);
            Process dhcp = tryProcess(new File(tmpDir, "dnsmasq.pid"), procRoot);
            if (daemon == null || host == null || dhcp == null) return null;
            String daemonPath = new File(app, "svc/usbwifi-hotspot-daemon.sh").getAbsolutePath();
            int layout=WirelessPolicy.bits(host.parent==daemon.pid,dhcp.parent==daemon.pid,
                    daemon.shellScript(daemonPath),host.executable(tmpDir.getAbsolutePath()+"/hostapd_usb"),
                    host.has(wifiDir.getAbsolutePath()+"/hostapd.conf"),dhcp.executable("/system/bin/dnsmasq"));
            if (WirelessPolicy.decide(412,daemon.uid,layout,0,0,0,0)!=1) return null;
            File config = new File(wifiDir, "hostapd.conf");
            if (!safeConfigPath(config) || !safeConfigOwnership(config)) return sample(ProviderCore.INVALID_SOURCE);
            String before;
            try {
                before = readPlain(config, 16384);
            } catch (IOException ignored) {
                return null;
            }
            Map<String, String> h = ProviderCore.parse(before, 16384);
            ByteBuffer path = endpoint(h, null, wifiDir.getAbsolutePath()+"/ctrl");
            int selected = path.getInt();
            if (selected < 0) return null;
            if (selected != ProviderCore.READY) return sample(selected);
            String iface = WirelessPolicy.field(path);
            String ctrlDir = WirelessPolicy.field(path);
            int layoutFlags=WirelessPolicy.bits(ctrlDir!=null,dhcp.has("--interface="+iface),
                    dhcp.has("--dhcp-alternate-port=1067,68"), dhcp.has("--keep-in-foreground"));
            if (WirelessPolicy.decide(413,layoutFlags,0,0,0,0,0)!=1) return null;
            Radio radio=new Radio(iface);
            int rc=radio.observe(new File(ctrlDir,iface),false);
            if (rc!=ProviderCore.READY) return sample(rc);
            // Never read a replaced configuration after its ownership check fails.
            boolean owned=safeConfigOwnership(config);
            int stable=WirelessPolicy.bits(owned,owned && before.equals(readPlain(config,16384)),
                    daemon.same(tryProcess(new File(tmpDir,"daemon.pid"),procRoot)),
                    host.same(tryProcess(new File(tmpDir,"hostapd.pid"),procRoot)),
                    dhcp.same(tryProcess(new File(tmpDir,"dnsmasq.pid"),procRoot)),
                    installedConfig.equals(readPlain(new File(app,"config/hotspot.conf"),32768)),
                    "1".equals(property("persist.sys.usbwifi.hotspot")),radio.stable());
            if (WirelessPolicy.decide(415,1,stable,0,0,0,0)!=ProviderCore.READY) return sample(ProviderCore.TRANSITION);
            return radio.finish(h,daemon.identity()+"/"+host.identity()+"/"+dhcp.identity());
        } catch (NoSuchMethodException ignored) { return sample(ProviderCore.UNSUPPORTED); }
        catch (UnsupportedOperationException ignored) { return sample(ProviderCore.UNSUPPORTED); }
        catch (Throwable ignored) { return sample(ProviderCore.AP_NOT_READY); }
    }

    ProviderCore.Sample probeGenericExternalAp(boolean grtStaMode, int fallbackStatus, File procRoot) {
        try {
            List<ExternalHostapd> found = findExternalHostapds(procRoot);
            int discovery=WirelessPolicy.decide(410,found.size(),grtStaMode?1:0,fallbackStatus,0,0,0);
            if (discovery!=ProviderCore.READY) return sample(discovery<0?ProviderCore.INVALID_SOURCE:discovery);
            ExternalHostapd target = found.get(0);
            Process host = target.process;
            HostapdArgs args = target.args;
            if (args == null || args.invalid || args.configPath == null) {
                return sample(ProviderCore.INVALID_SOURCE);
            }
            File config = hostConfig(procRoot, host, args);
            if (!safeConfigPath(config) || !safeConfigOwnership(config)) {
                return sample(ProviderCore.INVALID_SOURCE);
            }
            String before;
            Map<String, String> h;
            try {
                before = readPlain(config, 16384);
                h = ProviderCore.parse(before, 16384);
            } catch (IOException badConfig) {
                return sample(ProviderCore.INVALID_SOURCE);
            }
            ByteBuffer path = endpoint(h, args.ifaceOverride, null);
            int selected = path.getInt();
            if (selected != ProviderCore.READY) return sample(selected);
            String iface = WirelessPolicy.field(path);
            String ctrlDir = WirelessPolicy.field(path);
            Radio radio=new Radio(iface);
            if (radio.status!=ProviderCore.READY) return sample(radio.status);
            File endpoint=null;
            if (ctrlDir!=null) {
                endpoint=NemesisApps.resolve(new File(ctrlDir,iface));
                if (endpoint==null) return sample(ProviderCore.AP_NOT_READY);
            }
            int rc=radio.observe(endpoint,true);
            if (rc!=ProviderCore.READY) return sample(rc);
            boolean sameHost=host.same(process(procRoot,host.pid));
            boolean sameConfig=sameHost && config.equals(hostConfig(procRoot,host,args));
            boolean owned=sameConfig && safeConfigOwnership(config);
            boolean unchanged=owned && before.equals(readPlain(config,16384));
            int stable=WirelessPolicy.bits(sameHost,sameConfig,owned,unchanged,unchanged && radio.stable());
            if (WirelessPolicy.decide(415,0,stable,0,0,0,0)!=ProviderCore.READY) return sample(ProviderCore.TRANSITION);
            return radio.finish(h,"ext/"+host.identity());
        } catch (NoSuchMethodException ignored) { return sample(ProviderCore.UNSUPPORTED); }
        catch (UnsupportedOperationException ignored) { return sample(ProviderCore.UNSUPPORTED); }
        catch (Throwable ignored) { return sample(ProviderCore.AP_NOT_READY); }
    }

    static ByteBuffer endpoint(Map<String,String> h, String override, String expected) {
        // Do not pass the configuration or passphrase to JNI. A null
        // codec result cannot authorize any host or control socket.
        ByteBuffer result = WirelessPolicy.fields(434,expected==null?0:1,
                ProviderCore.asciiPass(h.get("wpa_passphrase"))?1:0,0,
                override,h.get("interface"),h.get("ctrl_interface"),expected,
                h.get("driver"), h.get("wpa"), h.get("rsn_pairwise"), h.get("wpa_pairwise"),
                h.get("wpa_key_mgmt"), h.get("ssid"));
        return result == null ? ByteBuffer.allocate(4).putInt(0,ProviderCore.INVALID_SOURCE) : result;
    }

    /** Returns null when down/unaddressed, empty array when multiple/invalid IPv4, else {ipv4, prefix}. */
    private static String[] singleHostIpv4(String iface) throws IOException {
        NetworkInterface net = NetworkInterface.getByName(iface);
        if (net == null || !net.isUp()) return null;
        String ipv4 = null;
        int prefix = -1;
        for (InterfaceAddress a : net.getInterfaceAddresses()) {
            if (!(a.getAddress() instanceof Inet4Address) || a.getAddress().isLoopbackAddress()
                    || a.getAddress().isLinkLocalAddress()) continue;
            if (ipv4 != null) return new String[0];
            ipv4 = a.getAddress().getHostAddress();
            prefix = a.getNetworkPrefixLength();
        }
        if (ipv4 == null) return null;
        if (!ProviderCore.hostIp(ipv4, prefix)) return new String[0];
        return new String[] { ipv4, Integer.toString(prefix) };
    }

    private static ProviderCore.Sample sample(int status) { return new ProviderCore.Sample(status); }
    static String literal(String value) {
        ByteBuffer reply = WirelessPolicy.fields(425,0,0,0,value);
        return reply == null ? "" : WirelessPolicy.field(reply);
    }

    /** Hidden public constructor exists in the exact Korean framework; API18 builds use reflection. */
    private String activeConfig(File endpoint) throws Exception {
        // Only an explicit unsupported reply may use the same live SSID+BSSID
        // checks as the no-control path. Timeouts still block a lease.
        try { return control(endpoint, "GET_CONFIG"); }
        catch (UnsupportedOperationException unavailable) { return null; }
    }

    private String control(File endpoint, String command) throws Exception {
        File directory = new File(SCRATCH);
        if (!directory.isDirectory() && !directory.mkdir()) throw new IOException("control directory unavailable");
        if (!directory.getAbsolutePath().equals(directory.getCanonicalPath())) throw new IOException("invalid control directory");
        directory.setReadable(false, false); directory.setWritable(false, false); directory.setExecutable(false, false);
        if (!directory.setReadable(true, true) || !directory.setWritable(true, true) || !directory.setExecutable(true, true))
            throw new IOException("private control directory unavailable");
        File local = new File(directory, "ctrl-" + android.os.Process.myPid() + "-" + (++controlSequence));
        LocalSocket socket = (LocalSocket) LocalSocket.class.getConstructor(int.class).newInstance(Integer.valueOf(1));
        try {
            socket.bind(new LocalSocketAddress(local.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(350);
            socket.connect(new LocalSocketAddress(endpoint.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
            socket.getOutputStream().write(command.getBytes("US-ASCII"));
            byte[] answer = new byte[8193];
            int size = socket.getInputStream().read(answer);
            if (size <= 0 || size > 8192) throw new IOException("invalid control reply");
            String reply = decode(answer, size);
            if (reply.startsWith("UNKNOWN COMMAND")&&reply.length()<=17&&ProviderCore.query(430,0,0,0,reply))
                throw new UnsupportedOperationException("unsupported control command");
            return reply;
        } finally { try { socket.close(); } finally { local.delete(); } }
    }

    private static volatile Method propGet, propSet;

    public static String property(String name) {
        try {
            Method read = propGet;
            if (read == null) propGet = read = Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class);
            return (String) read.invoke(null, name, "");
        } catch (Throwable ignored) { return ""; }
    }

    // Compare the live value, not the previous attempt. A public READY expiry
    // renewal or a lost property update must reach the clients on the next poll.
    public static boolean publish(String value) {
        try {
            if (value.equals(property(ProviderCore.PROPERTY))) return true;
            Method write = propSet;
            if (write == null) propSet = write = Class.forName("android.os.SystemProperties")
                    .getMethod("set", String.class, String.class);
            write.invoke(null, ProviderCore.PROPERTY, value);
            return value.equals(property(ProviderCore.PROPERTY));
        } catch (Throwable ignored) { return false; }
    }

    public static String read(File file, int maximum) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try { return read(in,maximum); }
        finally { in.close(); }
    }
    private static String read(FileInputStream in, int maximum) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] bytes = new byte[512];
        for (int n; (n = in.read(bytes)) != -1;) {
            if (out.size() + n > maximum) throw new IOException("bounded read exceeded");
            out.write(bytes, 0, n);
        }
        byte[] result = out.toByteArray();
        return decode(result, result.length);
    }
    static String decode(byte[] bytes, int length) throws IOException {
        return Charset.forName("UTF-8").newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, 0, length)).toString();
    }
    static String readPlain(File file, int maximum) throws IOException {
        if (!file.isFile() || !file.getAbsolutePath().equals(file.getCanonicalPath())) throw new IOException("invalid source path");
        return read(file, maximum);
    }
    public static String processName(int pid) throws IOException {
        return processName(new File("/proc"),pid);
    }

    private static String processName(File root, int pid) throws IOException {
        String raw = read(new File(new File(root,Integer.toString(pid)), "cmdline"),4096);
        int zero = raw.indexOf('\0');
        return zero < 0 ? raw : raw.substring(0, zero);
    }
    // NEMESIS may retain the logical path in argv after migrating the app.
    private static boolean matchesAppPath(String arg, String exact) {
        if (exact.equals(arg)) return true;
        if (arg == null || !arg.startsWith("/data/nemesis/apps/") || !exact.startsWith("/data/nemesis/storage/apps/"))
            return false;
        try {
            File path = NemesisApps.resolve(new File(arg));
            return path != null && exact.equals(path.getPath());
        } catch (IOException invalid) { return false; }
    }

    static final class Process {
        final int pid;
        final int uid, parent;
        final String start;
        final List<String> arguments;
        Process(int pid, int uid, int parent, String start, List<String> arguments) {
            this.pid = pid; this.uid = uid; this.parent = parent; this.start = start; this.arguments = arguments;
        }
        boolean has(String exact) { return arguments.contains(exact); }
        boolean executable(String exact) { return !arguments.isEmpty() && exact.equals(arguments.get(0)); }
        boolean shellScript(String exact) {
            return arguments.size()==2&&ProviderCore.query(432,matchesAppPath(arguments.get(1),exact)?1:0,
                    0,0,arguments.get(0));
        }
        String identity() { return pid + ":" + start; }
        boolean same(Process other) { return other != null && pid == other.pid && uid == other.uid && parent == other.parent
                && start.equals(other.start) && arguments.equals(other.arguments); }
    }
    static Process tryProcess(File pidFile, File procRoot) {
        try {
            String number = readPlain(pidFile, 32).trim();
            if (!ProviderCore.query(428,0,0,0,number)) return null;
            return process(procRoot, Integer.parseInt(number));
        } catch (IOException ignored) {
            return null;
        }
    }
    static Process process(File procRoot, int pid) throws IOException {
        if (procRoot == null || pid <= 0) return null;
        File dir = new File(procRoot, Integer.toString(pid));
        String status = read(new File(dir, "status"), 8192);
        String stat = read(new File(dir, "stat"), 4096);
        String command = read(new File(dir, "cmdline"), 8192);
        return parseProcess(pid, status, stat, command);
    }
    static Process parseProcess(int pid, String status, String stat, String command) {
        Charset encoding = Charset.forName("UTF-8");
        byte[] account = WirelessPolicy.packet(423,0,0,0,status.getBytes(encoding));
        if (account == null) return null;
        byte[] record = WirelessPolicy.packet(424,0,0,0,stat.getBytes(encoding));
        if (record == null) return null;
        ByteBuffer row = ByteBuffer.wrap(record);
        List<String> arguments = new ArrayList<String>();
        for (String part : command.split("\u0000", -1)) if (part.length() > 0) arguments.add(part);
        return new Process(pid, ByteBuffer.wrap(account).getInt(), row.getInt(), WirelessPolicy.field(row), arguments);
    }
}
