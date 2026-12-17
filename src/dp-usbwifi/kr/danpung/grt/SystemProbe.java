package kr.danpung.grt;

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
            int wlan0Kind = classifyWlan0(new File("/sys/class/net/wlan0"));
            if (wlan0Kind == WLAN0_BUILTIN) {
                return ProviderCore.BUILTIN_YES;
            }
            Object wifi = wifi();
            if (wifi == null) return ProviderCore.BUILTIN_UNCERTAIN;
            Class<?> wifiInterface = Class.forName("android.net.wifi.IWifiManager");
            Object module = wifiInterface.getMethod("getModuleVersion").invoke(wifi);
            Object supported = wifiInterface.getMethod("isWifiSupported").invoke(wifi);
            Boolean sup = supported instanceof Boolean ? (Boolean) supported : null;
            String mod = module instanceof String ? (String) module : null;
            String boot = property("sys.boot_completed");
            // Class 1 via IWifiManager also wins before any /proc scan.
            if (resolveBuiltinClass(WLAN0_NONE, false, sup, mod, boot) == ProviderCore.BUILTIN_YES) {
                return ProviderCore.BUILTIN_YES;
            }
            File procRoot = new File("/proc");
            // Class 2 vs Class 3: scan /proc only after built-in Wi-Fi is not positively identified.
            boolean extHostapd = hasActiveExternalHostapd(procRoot);
            int base = resolveBuiltinClass(wlan0Kind, wlan0Kind == WLAN0_USB && extHostapd, sup, mod, boot);
            if (base != ProviderCore.BUILTIN_NO) return base;
            boolean usbWireless = wlan0Kind == WLAN0_USB || hasSupportedUsbWireless(new File("/sys/class/net"));
            boolean grtDaemon = usbWireless && hasActiveGrtDaemon(procRoot, new File(TMP), property("persist.sys.usbwifi.hotspot"));
            return resolveBuiltinClassWithExternal(wlan0Kind, usbWireless, extHostapd, grtDaemon, sup, mod, boot);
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
        if (dev.exists()) {
            String device = dev.getCanonicalPath();
            if (device.contains("/sys/class/net/") || device.contains("/devices/virtual/")) return WLAN0_NONE;
            return usbPath(device) ? WLAN0_USB : WLAN0_BUILTIN;
        }
        String abs = wlan0.getAbsolutePath();
        String canonical = wlan0.getCanonicalPath();
        if (canonical.equals(abs) || canonical.contains("/sys/class/net/")
                || canonical.contains("/devices/virtual/")) {
            return WLAN0_NONE;
        }
        return usbPath(canonical) ? WLAN0_USB : WLAN0_BUILTIN;
    }

    static String driverBasename(File iface) throws IOException {
        if (iface == null) return "";
        File driver = new File(iface, "device/driver");
        if (!driver.exists()) return "";
        return driver.getCanonicalFile().getName();
    }

    static boolean regularNoSymlink(File file) throws IOException {
        return file != null && file.isFile() && file.getAbsolutePath().equals(file.getCanonicalPath());
    }

    /** Returns true when a sysfs netdev directory proves a physical USB wireless interface. */
    static boolean isUsbWirelessSysfs(File sys) throws IOException {
        if (sys == null || !sys.isDirectory()) return false;
        boolean wireless = new File(sys, "wireless").exists() || new File(sys, "phy80211").exists();
        if (!wireless) return false;
        File dev = new File(sys, "device");
        if (dev.exists()) {
            String device = dev.getCanonicalPath();
            return !device.contains("/sys/class/net/") && !device.contains("/devices/virtual/") && usbPath(device);
        }
        String canonical = sys.getCanonicalPath();
        return !canonical.equals(sys.getAbsolutePath()) && !canonical.contains("/sys/class/net/")
                && !canonical.contains("/devices/virtual/") && usbPath(canonical);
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
            if (daemon == null || daemon.uid != 0) return false;
            String daemonPath = new File(app, "svc/usbwifi-hotspot-daemon.sh").getAbsolutePath();
            return daemon.shellScript(daemonPath);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Backward-compatible 2-class helper delegating to the unified 3-class decision tree. */
    static int resolveBuiltin(boolean wlan0Builtin, Boolean supported, String module, String bootCompleted) {
        return resolveBuiltinClass(wlan0Builtin ? WLAN0_BUILTIN : WLAN0_NONE, false, supported, module, bootCompleted);
    }

    /**
     * Unified Class 1 / Class 2 / Class 3 hardware ownership decision:
     * - Class 1 (built-in HU Wi-Fi): non-USB wlan0 OR isWifiSupported() OR module "WIFI_*" -> BUILTIN_YES.
     * - Class 2 (any USB Wi-Fi package exposing stock-managed wlan0): boot completed, non-built-in HU,
     *   USB wlan0 present AND no active external hostapd -> BUILTIN_YES.
     * - Class 3 (standalone external USB SoftAP): boot completed, non-built-in HU, either no USB wlan0
     *   or an active external hostapd -> BUILTIN_NO.
     */
    static int resolveBuiltinClass(int wlan0Kind, boolean hasExternalHostapd,
            Boolean supported, String module, String bootCompleted) {
        if (wlan0Kind == WLAN0_BUILTIN) return ProviderCore.BUILTIN_YES;
        if (Boolean.TRUE.equals(supported)) return ProviderCore.BUILTIN_YES;
        String name = module != null ? module.trim() : "";
        if (name.startsWith("WIFI_")) return ProviderCore.BUILTIN_YES;
        if ("NONE".equals(name) && Boolean.FALSE.equals(supported) && "1".equals(bootCompleted)) {
            if (wlan0Kind == WLAN0_USB && !hasExternalHostapd) {
                return ProviderCore.BUILTIN_YES;
            }
            return ProviderCore.BUILTIN_NO;
        }
        return ProviderCore.BUILTIN_UNCERTAIN;
    }

    /**
     * Distinguishes plain BUILTIN_NO (no confirmed external USB AP manager) from BUILTIN_NO_EXTERNAL
     * (confirmed supported USB wireless interface + active external hostapd or active GRT daemon,
     * with zero secret file reads). Built-in Class 1/2 always win before any external hold.
     */
    static int resolveBuiltinClassWithExternal(int wlan0Kind, boolean hasUsbWireless,
            boolean hasExternalHostapd, boolean hasExternalGrtDaemon,
            Boolean supported, String module, String bootCompleted) {
        int base = resolveBuiltinClass(wlan0Kind, wlan0Kind == WLAN0_USB && hasExternalHostapd,
                supported, module, bootCompleted);
        if (base != ProviderCore.BUILTIN_NO) return base;
        if (hasUsbWireless && (hasExternalHostapd || hasExternalGrtDaemon)) {
            return ProviderCore.BUILTIN_NO_EXTERNAL;
        }
        return ProviderCore.BUILTIN_NO;
    }

    /** Only the live connectivity AP may receive projection traffic. A saved profile is insufficient. */
    int stockProjectionIndex() {
        try {
            File wlan = new File("/sys/class/net/wlan0");
            if (classifyWlan0(wlan) == WLAN0_NONE) return 0;
            File ifindex = new File(wlan, "ifindex");
            String before = read(ifindex, 32).trim();
            if (!before.matches("[1-9][0-9]{0,8}")) return 0;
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
        return Integer.valueOf(13).equals(state) && Integer.valueOf(2).equals(mode);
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
            String raw = read(new File(new File(procRoot, Integer.toString(ppid)), "cmdline"), 4096);
            int zero = raw.indexOf('\0');
            String exe = zero < 0 ? raw : raw.substring(0, zero);
            return "/system/bin/netd".equals(exe);
        } catch (Throwable ignored) { return false; }
    }

    static boolean isStockHostapd(File procRoot, Process proc, String canonicalConf) {
        if (proc == null) return false;
        if (isNetd(procRoot, proc.parent)) return true;
        return STOCK_HOSTAPD_CONF.equals(canonicalConf);
    }

    static boolean isHostapdExecutable(Process proc) {
        if (proc == null || proc.arguments.isEmpty()) return false;
        String exe = proc.arguments.get(0);
        if (exe == null || exe.length() == 0) return false;
        int slash = exe.lastIndexOf('/');
        String base = slash >= 0 ? exe.substring(slash + 1) : exe;
        if ("hostapd_cli".equals(base) || "hostapd-cli".equals(base)) return false;
        return "hostapd".equals(base)
                || base.matches("hostapd_[A-Za-z0-9._-]+")
                || base.matches("hostapd-[A-Za-z0-9._-]+");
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
        if (argv == null || argv.size() < 2) return new HostapdArgs(null, null, false);
        String ifaceOverride = null;
        List<String> configs = new ArrayList<String>();
        boolean positionalOnly = false;
        for (int i = 1; i < argv.size(); i++) {
            String a = argv.get(i);
            if (a == null || a.length() == 0) return new HostapdArgs(null, null, true);
            if (!positionalOnly && "--".equals(a)) { positionalOnly = true; continue; }
            if (!positionalOnly && a.startsWith("-") && a.length() >= 2) {
                char opt = a.charAt(1);
                if (opt == 'i') {
                    String val = a.length() > 2 ? a.substring(2) : (i + 1 < argv.size() ? argv.get(++i) : null);
                    if (val == null || val.length() == 0 || ifaceOverride != null) return new HostapdArgs(null, null, true);
                    ifaceOverride = val;
                } else if (opt == 'c') {
                    String val = a.length() > 2 ? a.substring(2) : (i + 1 < argv.size() ? argv.get(++i) : null);
                    if (val == null || val.length() == 0) return new HostapdArgs(null, null, true);
                    configs.add(val);
                } else if (opt == 'P' || opt == 'e' || opt == 'g' || opt == 'G' || opt == 'f' || opt == 'u') {
                    if (a.length() == 2) {
                        if (i + 1 >= argv.size()) return new HostapdArgs(null, null, true);
                        i++;
                    }
                }
                continue;
            }
            configs.add(a);
        }
        if (configs.size() > 1) return new HostapdArgs(null, ifaceOverride, true);
        return new HostapdArgs(configs.isEmpty() ? null : configs.get(0), ifaceOverride, false);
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
        return path != null && path.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,62}\\.conf")
                && !path.contains("..");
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
        return host != null && (host.uid == 0 || host.uid == 1010) && !host.arguments.isEmpty()
                && matchesAppPath(host.arguments.get(0), exe)
                && isHostapdExecutable(host)
                && cwd.startsWith("/data/nemesis/") && ProviderCore.approvedRoot(cwd)
                && ((exe.startsWith("/data/nemesis/") && ProviderCore.approvedRoot(exe))
                    || "/system/bin/hostapd".equals(exe));
    }

    static boolean privateRunStat(int uid, int mode) {
        return (uid == 0 || uid == 1010) && (mode & 0170077) == 0040000;
    }

    private static boolean privateRunDirectory(File dir) {
        if (LIBCORE_OS == null || LIBCORE_LSTAT == null || STAT_UID == null || STAT_MODE == null) return false;
        try {
            Object st = LIBCORE_LSTAT.invoke(LIBCORE_OS, dir.getAbsolutePath());
            return privateRunStat(STAT_UID.getInt(st), STAT_MODE.getInt(st));
        } catch (Throwable ignored) { return false; }
    }

    /** Fast /proc/<pid>/comm prefilter; reads full proc metadata only for hostapd* processes. */
    static List<ExternalHostapd> findExternalHostapds(File procRoot) {
        List<ExternalHostapd> found = new ArrayList<ExternalHostapd>();
        if (procRoot == null || !procRoot.isDirectory()) return found;
        String[] entries = procRoot.list();
        if (entries == null) return found;
        for (String name : entries) {
            if (!name.matches("[1-9][0-9]{0,8}")) continue;
            File dir = new File(procRoot, name);
            try {
                String comm = read(new File(dir, "comm"), 128).trim();
                if (!comm.startsWith("hostapd")) continue;
                int pid = Integer.parseInt(name);
                Process p = process(procRoot, pid);
                if (p == null || (p.uid != 0 && p.uid != 1010) || !isHostapdExecutable(p)) continue;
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

    static boolean safeConfigStat(int uid, int mode) {
        return (uid == 0 || uid == 1010)
                && (mode & 0170000) == 0100000
                && (mode & 0000022) == 0;
    }

    static boolean safeSocketStat(int uid, int mode) {
        return (uid == 0 || uid == 1010) && (mode & 0170000) == 0140000;
    }

    static boolean safeConfigOwnership(File file) {
        if (file == null) return false;
        if (LIBCORE_OS == null || LIBCORE_LSTAT == null || STAT_UID == null || STAT_MODE == null) {
            return false;
        }
        try {
            Object st = LIBCORE_LSTAT.invoke(LIBCORE_OS, file.getAbsolutePath());
            return st != null && safeConfigStat(STAT_UID.getInt(st), STAT_MODE.getInt(st));
        } catch (Throwable ignored) { return false; }
    }

    static boolean safeSocketOwnership(File file) {
        if (file == null) return false;
        if (LIBCORE_OS == null || LIBCORE_LSTAT == null || STAT_UID == null || STAT_MODE == null) {
            return false;
        }
        try {
            Object st = LIBCORE_LSTAT.invoke(LIBCORE_OS, file.getAbsolutePath());
            return st != null && safeSocketStat(STAT_UID.getInt(st), STAT_MODE.getInt(st));
        } catch (Throwable ignored) { return false; }
    }

    static boolean safeConfigPath(File config) throws IOException {
        if (config == null || !config.isAbsolute() || !config.isFile()) return false;
        String canonical = config.getCanonicalPath();
        if (!config.getAbsolutePath().equals(canonical)) return false;
        if (STOCK_HOSTAPD_CONF.equals(canonical)) return false;
        return ProviderCore.approvedRoot(canonical);
    }

    static boolean safeConfigPath(File config, String[] approvedRoots) throws IOException {
        if (config == null || approvedRoots == null || !config.isAbsolute() || !config.isFile()) return false;
        String canonical = config.getCanonicalPath();
        if (!config.getAbsolutePath().equals(canonical)) return false;
        if (STOCK_HOSTAPD_CONF.equals(canonical)) return false;
        for (String root : approvedRoots) {
            if (root != null && root.endsWith("/") && canonical.startsWith(root) && canonical.length() > root.length()) {
                return true;
            }
        }
        return false;
    }

    public ProviderCore.Sample ap() {
        boolean grtStaMode = false;
        int fallbackStatus = ProviderCore.EXTERNAL_ABSENT;
        try {
            // Stage 1: GRT fast-path (usbwifi.hotspot), chipset-agnostic USB wireless sysfs.
            File app = hotspotApp();
            if (app != null && app.isDirectory() && app.getAbsolutePath().equals(app.getCanonicalPath())) {
                if (!"1".equals(property("persist.sys.usbwifi.hotspot"))) {
                    fallbackStatus = ProviderCore.GRT_STOPPED;
                } else {
                    String installedConfig = readPlain(new File(app, "config/hotspot.conf"), 32768);
                    Map<String, String> installed = ProviderCore.parse(installedConfig, 32768);
                    String mode = literal(installed.get("WIFI_MODE"));
                    if ("sta".equals(mode)) {
                        grtStaMode = true;
                    } else if ("ap".equals(mode)) {
                        ProviderCore.Sample grt = probeGrtFastPath(app, installedConfig);
                        if (grt != null) return grt;
                        fallbackStatus = ProviderCore.GRT_STOPPED;
                    }
                }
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
            if (daemon.uid != 0 || host.parent != daemon.pid || dhcp.parent != daemon.pid
                    || !daemon.shellScript(daemonPath) || !host.executable(tmpDir.getAbsolutePath() + "/hostapd_usb")
                    || !host.has(wifiDir.getAbsolutePath() + "/hostapd.conf") || !dhcp.executable("/system/bin/dnsmasq")) {
                return null;
            }
            File config = new File(wifiDir, "hostapd.conf");
            if (!safeConfigPath(config) || !safeConfigOwnership(config)) return sample(ProviderCore.INVALID_SOURCE);
            String before;
            try {
                before = readPlain(config, 16384);
            } catch (IOException ignored) {
                return null;
            }
            Map<String, String> h = ProviderCore.parse(before, 16384);
            String iface = h.get("interface");
            if (!ProviderCore.validWirelessIface(iface)) return sample(ProviderCore.UNSUPPORTED);
            if (!validHostapdSecurity(h)) return sample(ProviderCore.INVALID_SOURCE);
            String ctrlDir = ProviderCore.parseCtrlInterfaceDir(h.get("ctrl_interface"));
            if (!wifiDir.getAbsolutePath().concat("/ctrl").equals(ctrlDir)) return null;
            if (!dhcp.has("--interface=" + iface) || !dhcp.has("--dhcp-alternate-port=1067,68")
                    || !dhcp.has("--keep-in-foreground")) {
                return null;
            }
            File sys = new File("/sys/class/net", iface);
            if (!sys.isDirectory()) return sample(ProviderCore.AP_NOT_READY);
            if (!isUsbWirelessSysfs(sys)) return sample(ProviderCore.INVALID_SOURCE);
            String ifindex = read(new File(sys, "ifindex"), 32).trim();
            if (!ifindex.matches("[1-9][0-9]{0,8}")) return sample(ProviderCore.INVALID_SOURCE);
            String address = read(new File(sys, "address"), 64).trim().toLowerCase(Locale.US);
            if (!ProviderCore.mac(address)) return sample(ProviderCore.AP_NOT_READY);
            String[] netInfo = singleHostIpv4(iface);
            if (netInfo == null) return sample(ProviderCore.AP_NOT_READY);
            if (netInfo.length == 0) return sample(ProviderCore.INVALID_SOURCE);
            String ipv4 = netInfo[0];
            int prefix = Integer.parseInt(netInfo[1]);
            File control = new File(wifiDir.getAbsolutePath() + "/ctrl", iface);
            if (!control.exists() || !control.getAbsolutePath().equals(control.getCanonicalPath())
                    || !safeSocketOwnership(control)) {
                return sample(ProviderCore.AP_NOT_READY);
            }
            if (!"PONG".equals(control(control, "PING").trim())) return sample(ProviderCore.AP_NOT_READY);
            String statusText = null;
            KernelApProbe.Evidence kernel = null;
            try { statusText = control(control, "STATUS"); }
            catch (UnsupportedOperationException unsupportedStatus) {
                kernel = KernelApProbe.query(Integer.parseInt(ifindex));
                if (kernel.status == KernelApProbe.UNSUPPORTED) return sample(ProviderCore.UNSUPPORTED);
                if (kernel.status != KernelApProbe.OK) return sample(ProviderCore.AP_NOT_READY);
            }
            String activeText = activeConfig(control);
            if (statusText != null) {
                Map<String, String> status = ProviderCore.parse(statusText, 8192);
                if (!"ENABLED".equals(status.get("state"))) return sample(ProviderCore.AP_NOT_READY);
            }
            // Recheck configuration, hardware ownership, and exact process incarnations so an in-flight restart yields no lease.
            if (!safeConfigOwnership(config) || !before.equals(readPlain(config, 16384))
                    || !daemon.same(tryProcess(new File(tmpDir, "daemon.pid"), procRoot))
                    || !host.same(tryProcess(new File(tmpDir, "hostapd.pid"), procRoot))
                    || !dhcp.same(tryProcess(new File(tmpDir, "dnsmasq.pid"), procRoot))
                    || !installedConfig.equals(readPlain(new File(app, "config/hotspot.conf"), 32768))
                    || !"1".equals(property("persist.sys.usbwifi.hotspot"))
                    || classifyWlan0(new File("/sys/class/net/wlan0")) == WLAN0_BUILTIN
                    || !isUsbWirelessSysfs(sys)
                    || !ifindex.equals(read(new File(sys, "ifindex"), 32).trim())
                    || !address.equals(read(new File(sys, "address"), 64).trim().toLowerCase(Locale.US))) {
                return sample(ProviderCore.TRANSITION);
            }
            String identity = daemon.identity() + "/" + host.identity() + "/" + dhcp.identity() + "/" + ifindex;
            if (kernel != null) {
                return new ProviderCore.Sample(ProviderCore.fromKernel(before, activeText, kernel,
                        Integer.parseInt(ifindex), address, ipv4, prefix, identity));
            }
            return new ProviderCore.Sample(ProviderCore.fromLive(before, statusText, activeText,
                    address, ipv4, prefix, identity));
        } catch (NoSuchMethodException ignored) { return sample(ProviderCore.UNSUPPORTED); }
        catch (UnsupportedOperationException ignored) { return sample(ProviderCore.UNSUPPORTED); }
        catch (Throwable ignored) { return sample(ProviderCore.AP_NOT_READY); }
    }

    ProviderCore.Sample probeGenericExternalAp(boolean grtStaMode, int fallbackStatus, File procRoot) {
        try {
            List<ExternalHostapd> found = findExternalHostapds(procRoot);
            if (found.isEmpty()) {
                return sample(grtStaMode ? ProviderCore.STA_MODE : fallbackStatus);
            }
            if (found.size() != 1) {
                return sample(ProviderCore.INVALID_SOURCE);
            }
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
            String iface = args.ifaceOverride != null ? args.ifaceOverride : h.get("interface");
            if (!ProviderCore.validWirelessIface(iface) || !validHostapdSecurity(h)) {
                return sample(ProviderCore.INVALID_SOURCE);
            }
            File sys = new File("/sys/class/net", iface);
            if (!sys.isDirectory()) return sample(ProviderCore.AP_NOT_READY);
            if (!isUsbWirelessSysfs(sys)) return sample(ProviderCore.INVALID_SOURCE);
            String ifindex = read(new File(sys, "ifindex"), 32).trim();
            if (!ifindex.matches("[1-9][0-9]{0,8}")) return sample(ProviderCore.INVALID_SOURCE);
            int idx = Integer.parseInt(ifindex);
            String address = read(new File(sys, "address"), 64).trim().toLowerCase(Locale.US);
            if (!ProviderCore.mac(address)) return sample(ProviderCore.AP_NOT_READY);
            String[] netInfo = singleHostIpv4(iface);
            if (netInfo == null) return sample(ProviderCore.AP_NOT_READY);
            if (netInfo.length == 0) return sample(ProviderCore.INVALID_SOURCE);
            String ipv4 = netInfo[0];
            int prefix = Integer.parseInt(netInfo[1]);

            String statusText = null;
            String activeText = null;
            KernelApProbe.Evidence kernel = null;
            if (h.containsKey("ctrl_interface")) {
                String ctrlDir = ProviderCore.parseCtrlInterfaceDir(h.get("ctrl_interface"));
                if (!ProviderCore.approvedRoot(ctrlDir)) return sample(ProviderCore.INVALID_SOURCE);
                File control = NemesisApps.resolve(new File(ctrlDir, iface));
                if (control == null || !control.exists() || !control.getAbsolutePath().equals(control.getCanonicalPath())
                        || !ProviderCore.approvedRoot(control.getCanonicalPath())
                        || !safeSocketOwnership(control)) {
                    return sample(ProviderCore.AP_NOT_READY);
                }
                if (!"PONG".equals(control(control, "PING").trim())) return sample(ProviderCore.AP_NOT_READY);
                try { statusText = control(control, "STATUS"); }
                catch (UnsupportedOperationException unsupportedStatus) { statusText = null; }
                activeText = activeConfig(control);
            }
            if (statusText != null) {
                Map<String, String> status = ProviderCore.parse(statusText, 8192);
                if (!"ENABLED".equals(status.get("state"))) return sample(ProviderCore.AP_NOT_READY);
            } else {
                kernel = KernelApProbe.query(idx);
                if (kernel.status == KernelApProbe.UNSUPPORTED) return sample(ProviderCore.UNSUPPORTED);
                if (kernel.status != KernelApProbe.OK) return sample(ProviderCore.AP_NOT_READY);
            }
            // TOCTOU re-check: config bytes, exact hostapd incarnation, hardware ownership, and interface identity must stay unchanged.
            if (!host.same(process(procRoot, host.pid)) || !config.equals(hostConfig(procRoot, host, args))
                    || !safeConfigOwnership(config) || !before.equals(readPlain(config, 16384))
                    || classifyWlan0(new File("/sys/class/net/wlan0")) == WLAN0_BUILTIN
                    || !isUsbWirelessSysfs(sys)
                    || !ifindex.equals(read(new File(sys, "ifindex"), 32).trim())
                    || !address.equals(read(new File(sys, "address"), 64).trim().toLowerCase(Locale.US))) {
                return sample(ProviderCore.TRANSITION);
            }
            String identity = "ext/" + host.identity() + "/" + ifindex;
            if (kernel != null) {
                return new ProviderCore.Sample(ProviderCore.fromKernel(args.ifaceOverride, before, activeText,
                        kernel, idx, address, ipv4, prefix, identity));
            }
            return new ProviderCore.Sample(ProviderCore.fromLive(args.ifaceOverride, before, statusText,
                    activeText, address, ipv4, prefix, identity));
        } catch (NoSuchMethodException ignored) { return sample(ProviderCore.UNSUPPORTED); }
        catch (UnsupportedOperationException ignored) { return sample(ProviderCore.UNSUPPORTED); }
        catch (Throwable ignored) { return sample(ProviderCore.AP_NOT_READY); }
    }

    static boolean validHostapdSecurity(Map<String, String> h) {
        if (h == null) return false;
        String drv = h.get("driver");
        if (drv != null && !"nl80211".equals(drv.trim())) return false;
        String wpa = h.get("wpa");
        if (wpa == null || !"2".equals(wpa.trim())) return false;
        String rsn = h.get("rsn_pairwise");
        String cipher = rsn != null && rsn.trim().length() > 0 ? rsn : h.get("wpa_pairwise");
        if (!ProviderCore.token(cipher, "CCMP")) return false;
        String keyMgmt = h.get("wpa_key_mgmt");
        if (keyMgmt != null && !ProviderCore.token(keyMgmt, "WPA-PSK")) return false;
        String ssid = h.get("ssid");
        int ssidLen = ProviderCore.utf8Length(ssid);
        if (ssidLen < 1 || ssidLen > 32 || !ProviderCore.clean(ssid)) return false;
        return ProviderCore.asciiPass(h.get("wpa_passphrase"));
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
        if (value == null) return "";
        value = value.trim();
        if (value.length() >= 2 && ((value.charAt(0) == '"' && value.endsWith("\""))
                || (value.charAt(0) == '\'' && value.endsWith("'")))) return value.substring(1, value.length() - 1);
        return value;
    }
    static boolean usbPath(String path) { return path.contains("/usb") && !path.contains("/../"); }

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
            if (reply.startsWith("UNKNOWN COMMAND")) throw new UnsupportedOperationException("unsupported control command");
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
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] bytes = new byte[512];
            for (int n; (n = in.read(bytes)) != -1;) {
                if (out.size() + n > maximum) throw new IOException("bounded read exceeded");
                out.write(bytes, 0, n);
            }
            byte[] result = out.toByteArray();
            return decode(result, result.length);
        } finally { in.close(); }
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
        String raw = read(new File("/proc/" + pid + "/cmdline"), 4096);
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
            return arguments.size() == 2 && (arguments.get(0).equals("/system/bin/sh") || arguments.get(0).equals("sh"))
                    && matchesAppPath(arguments.get(1), exact);
        }
        String identity() { return pid + ":" + start; }
        boolean same(Process other) { return other != null && pid == other.pid && uid == other.uid && parent == other.parent
                && start.equals(other.start) && arguments.equals(other.arguments); }
    }
    static Process tryProcess(File pidFile) {
        return tryProcess(pidFile, new File("/proc"));
    }
    static Process tryProcess(File pidFile, File procRoot) {
        try {
            String number = readPlain(pidFile, 32).trim();
            if (!number.matches("[1-9][0-9]{0,8}")) return null;
            return process(procRoot, Integer.parseInt(number));
        } catch (IOException ignored) {
            return null;
        }
    }
    static Process process(File pidFile) throws IOException {
        String number = readPlain(pidFile, 32).trim();
        if (!number.matches("[1-9][0-9]{0,8}")) return null;
        return process(new File("/proc"), Integer.parseInt(number));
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
        int uid = -1;
        for (String line : status.split("\n")) if (line.startsWith("Uid:")) {
            if (uid >= 0) return null;
            String[] ids = line.substring(4).trim().split("\\s+");
            if (ids.length == 4 && ids[1].matches("[0-9]+")) uid = Integer.parseInt(ids[1]);
        }
        if (uid < 0) return null;
        int end = stat.lastIndexOf(')');
        if (end < 0) return null;
        String[] fields = stat.substring(end + 1).trim().split(" +");
        if (fields.length < 20 || !fields[19].matches("[0-9]+") || !fields[1].matches("[0-9]+")) return null;
        List<String> arguments = new ArrayList<String>();
        for (String part : command.split("\u0000", -1)) if (part.length() > 0) arguments.add(part);
        return new Process(pid, uid, Integer.parseInt(fields[1]), fields[19], arguments);
    }
}
