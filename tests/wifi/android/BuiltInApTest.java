package kr.danpung.usbexisting;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 초기화 직후 첫 페어링(외부 USB Wi-Fi 없음, STATE_STOCK)의 내장 SoftAP 회귀.
 * A: Iap2ServerApp 0x5703이 hostapd에 실제로 넘어간 자격 증명·채널을 보낸다(StartSession 규칙 복제).
 * B: vendorSpecific이 없거나 apMode != 2인 저장 설정을 Connectivity AP로 맞추고 필요할 때만 한 번 재시작한다.
 * 모든 SSID/PSK 값은 합성값이다. kr.danpung.cpc.StartSession이 클래스 경로에 있으면 같은 입력으로 실제 규칙과
 * 대조하고, android.os.Parcel 대역이 있으면 0x5703 항목까지 확인한다(tests/wifi/test_builtin_ap.py).
 */
public final class BuiltInApTest {
    static int checks;
    static boolean parityChecked, sendChecked;

    static void check(String name, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(name);
    }

    // --- V039 WifiConfiguration 대역(공개 필드만 사용) ---
    public static final class Config {
        public String SSID, preSharedKey, ConnectivitySSID, ConnectivityPSK, vendorSpecific;
        public int apMode, channel, channel24GHzBand;
        public boolean is24GHzBand;
        public boolean valid = true;
        public boolean isValid() { return valid; }
        Config copy() {
            Config c = new Config();
            c.SSID = SSID; c.preSharedKey = preSharedKey; c.ConnectivitySSID = ConnectivitySSID;
            c.ConnectivityPSK = ConnectivityPSK; c.vendorSpecific = vendorSpecific; c.apMode = apMode;
            c.channel = channel; c.channel24GHzBand = channel24GHzBand; c.is24GHzBand = is24GHzBand; c.valid = valid;
            return c;
        }
    }
    /** apMode/vendorSpecific 필드가 모두 없는 프레임워크. */
    public static final class NoModeConfig {
        public String SSID, preSharedKey, ConnectivitySSID, ConnectivityPSK;
        public int channel;
    }
    /** vendorSpecific만 있고 apMode는 실시간 getWifiApMode()로 판단하는 프레임워크. */
    public static final class VendorOnlyConfig {
        public String SSID, preSharedKey, ConnectivitySSID, ConnectivityPSK, vendorSpecific;
        public int channel;
    }
    /** channel 대신 apChannel을 쓰는 프레임워크. */
    public static final class ApChannelConfig {
        public String SSID, preSharedKey, ConnectivitySSID, ConnectivityPSK, vendorSpecific;
        public int apMode, apChannel;
    }

    /** V039 WifiService(+ WifiApConfigStore, NetworkManagementService.startAccessPoint) 모델. */
    public static class Wifi {
        Config stored;
        Config running;
        boolean enabled;
        int liveMode;
        boolean persistOnStart;
        boolean rejectSave;
        int reads;
        final List<String> ops = new ArrayList<String>();
        public Config getWifiApConfiguration() { reads++; return stored == null ? null : stored.copy(); }
        public boolean isWifiApEnabled() { return enabled; }
        public int getWifiApMode() { return liveMode; }
        /** WifiManager.setWifiApConfiguration(API 18)은 boolean을 돌려준다. */
        public boolean setWifiApConfiguration(Config c) {
            ops.add("store");
            if (rejectSave) return false;
            if (c != null && c.isValid()) stored = c.copy();
            return true;
        }
        public boolean setWifiApEnabledForConnectivity(Config c, boolean on) {
            ops.add(on ? "on" : "off");
            if (c != null && !c.isValid()) return false;
            if (!on) { enabled = false; liveMode = 0; running = null; return true; }
            Config use = c == null ? (stored == null ? null : stored.copy()) : c.copy();
            if (use == null) return false;
            use.apMode = 2;                       // WifiService.setWifiApEnabledForConnectivity
            enabled = true; liveMode = 2; running = use;
            if (persistOnStart) stored = use.copy(); // SoftApStartingState CMD_SET_AP_CONFIG
            return true;
        }
    }

    /** WifiController가 시작·정지 명령을 나중에 처리하는 모델: 순정 ensureHotspot은 재시작 직후 꺼진 AP를 본다. */
    public static final class AsyncWifi extends Wifi {
        final List<Object[]> queued = new ArrayList<Object[]>();
        @Override public boolean setWifiApEnabledForConnectivity(Config c, boolean on) {
            if (c != null && !c.isValid()) return false;
            queued.add(new Object[] { c == null ? null : c.copy(), Boolean.valueOf(on) });
            if (!on) enabled = false;           // 정지 요청 직후 WIFI_AP_STATE_DISABLING
            return true;
        }
        void drain() {
            for (Object[] q : queued) super.setWifiApEnabledForConnectivity((Config) q[0], ((Boolean) q[1]).booleanValue());
            queued.clear();
        }
    }

    /** 저장·재조회는 정상이지만 AP를 켤 때 프레임워크가 첫 부팅 설정으로 되돌리는 모델(재시작 반복 상한 검사). */
    public static final class RevertingWifi extends Wifi {
        @Override public boolean setWifiApEnabledForConnectivity(Config c, boolean on) {
            boolean ok = super.setWifiApEnabledForConnectivity(c, on);
            if (on) stored = firstBoot();
            return ok;
        }
    }

    /** 설정을 읽는 동안 Iap2Service가 다시 붙는 모델: 스냅샷 뒤 잠금 안의 바인딩 확인이 실패한다. */
    public static final class RebindingWifi extends Wifi {
        Object rebindTo;
        @Override public Config getWifiApConfiguration() {
            if (rebindTo != null) DanpungExistingAp.attachIap2(rebindTo);
            return super.getWifiApConfiguration();
        }
    }

    /** NetworkManagementService.startAccessPoint(): 속성 없음 기준 hostapd 자격 증명. */
    static String[] hostapd(Config r) {
        if (r == null) return null;
        return r.vendorSpecific != null && r.apMode == 2
                ? new String[] { r.ConnectivitySSID, r.ConnectivityPSK }
                : new String[] { r.SSID, r.preSharedKey };
    }

    public static final class DipoService {
        final Wifi wifi;
        DipoService(Wifi wifi) { this.wifi = wifi; }
        public Object getSystemService(String name) { return "wifi".equals(name) ? wifi : null; }
    }

    /** Iap2Service 대역: getmLock/getmHandleIap2/Iap2WiFiAccessoryConfigInformation. */
    public static final class Iap2Service {
        static int nativeCalls;
        static long lastHandle;
        static boolean nativeThrows;
        final Object wifi;
        Object lock = new Object();
        long handle = 7L;
        Iap2Service(Object wifi) { this.wifi = wifi; }
        public Object getSystemService(String name) { return "wifi".equals(name) ? wifi : null; }
        public Object getmLock() { return lock; }
        Runnable sample;
        public long getmHandleIap2() {
            if(sample!=null){Runnable r=sample;sample=null;r.run();}
            return handle;
        }
        public static java.util.concurrent.BlockingQueue<Object> mMsgQueue=
                new java.util.concurrent.LinkedBlockingQueue<Object>();
        // V040 Iap2Service 명칭. 어느 메서드를 호출할지는 복원된 앱이 결정한다.
        public static final java.util.concurrent.BlockingQueue<Object> dA = mMsgQueue;
        public Object ag() { return lock; }
        // The same mid-read revocation must run for V039 and V040.
        public long ad() { return getmHandleIap2(); }
        public static boolean Iap2WiFiAccessoryConfigInformation(long handle, android.os.Parcel parcel) {
            nativeCalls++; lastHandle = handle;
            if (nativeThrows) throw new IllegalStateException("stub native failure");
            return true;
        }
    }

    /** 순정 Bridge.ensureHotspot 본문: 진입 훅(dipoOwn) 뒤 enabled&&mode 2면 그대로, 아니면 저장 설정으로 시작. */
    public static final class StockBridge {
        static boolean sCpClient, sCpConnected, sCpWireless;
        static void ensureHotspot(DipoService ctx) {
            if (DanpungExistingAp.dipoOwn()) return;
            Wifi w = ctx.wifi;
            if (w.isWifiApEnabled() && w.getWifiApMode() == 2) return;
            w.setWifiApEnabledForConnectivity(w.getWifiApConfiguration(), true);
        }
    }

    static final class Runtime implements ExistingApClient.Runtime {
        long now = 100000L;
        String discovery = "1;1;3;1;0"; // BUILTIN_PRESENT -> STATE_STOCK
        ApLease next;
        final List<Runnable> posted = new ArrayList<Runnable>();
        public long now() { return now; }
        public String discovery() { return discovery; }
        public ApLease fetch(int role) { return next; }
        public void post(Runnable action) { posted.add(action); }
        public void cancel() { }
    }

    static Config firstBoot() {
        Config c = new Config();
        c.SSID = "SynthPlainAP"; c.preSharedKey = "synth-plain-key";
        c.ConnectivitySSID = "SynthConnAP"; c.ConnectivityPSK = "synth-conn-key";
        c.vendorSpecific = null; c.apMode = 0;
        c.channel = 149; c.channel24GHzBand = 6; c.is24GHzBand = true;
        return c;
    }

    // ------------------------------------------------------------------ A: rules
    static Object startSessionClass() {
        try {
            return Class.forName("kr.danpung.cpc.StartSession");
        } catch (Throwable absent) {
            return null;
        }
    }

    static Object invokeStatic(Class<?> type, String name, Class<?>[] sig, Object... args) throws Throwable {
        Method m = type.getDeclaredMethod(name, sig);
        m.setAccessible(true);
        try {
            return m.invoke(null, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    static String channelOutcome(Class<?> startSession, Object config, String override) {
        try {
            int v = startSession == null
                    ? DanpungExistingAp.builtInChannel(config, override)
                    : ((Integer) invokeStatic(startSession, "configuredChannel",
                            new Class<?>[] { Object.class, String.class }, config, override)).intValue();
            return "ch=" + v;
        } catch (Throwable t) {
            return "throw:" + (t instanceof NumberFormatException ? "number" : t instanceof IllegalArgumentException ? "range" : t.getClass().getName());
        }
    }

    static String[] credsOutcome(Class<?> startSession, Object wifi, Object config, String auth, String fs, String fp) throws Throwable {
        if (startSession == null) return DanpungExistingAp.builtInCredentials(wifi, config, auth, fs, fp);
        return (String[]) invokeStatic(startSession, "resolveBuiltInCredentials",
                new Class<?>[] { Object.class, Object.class, String.class, String.class, String.class },
                wifi, config, auth, fs, fp);
    }

    static final class Case {
        final String name; final Object wifi, config; final String auth, fs, fp, override;
        final String[] creds; final String channel;
        Case(String name, Object wifi, Object config, String auth, String fs, String fp, String override,
             String[] creds, String channel) {
            this.name = name; this.wifi = wifi; this.config = config; this.auth = auth; this.fs = fs; this.fp = fp;
            this.override = override; this.creds = creds; this.channel = channel;
        }
    }

    static String[] pair(String a, String b) { return new String[] { a, b }; }

    /** 기대값은 StartSession.builtInCredentials(214-245행)·configuredChannel(247-257행)을 손으로 따라간 결과다. */
    static List<Case> cases() {
        List<Case> list = new ArrayList<Case>();
        Wifi live2 = new Wifi(); live2.liveMode = 2;
        Wifi live1 = new Wifi(); live1.liveMode = 1;

        Config conn = firstBoot(); conn.vendorSpecific = "0000020021"; conn.apMode = 2;
        conn.SSID = "\"SynthPlainAP\""; conn.preSharedKey = "\"synth-plain-key\"";
        list.add(new Case("connectivity", null, conn, "", "", "", "",
                pair("SynthConnAP", "synth-conn-key"), "ch=149"));
        list.add(new Case("auth-override-plain-unquoted", null, conn, "1", "", "", "",
                pair("SynthPlainAP", "synth-plain-key"), "ch=149"));
        list.add(new Case("factory-pair", null, conn, "", "SynthFactoryAP", "synth-factory", "",
                pair("SynthFactoryAP", "synth-factory"), "ch=149"));
        list.add(new Case("factory-ssid-only-ignored", null, conn, "", "SynthFactoryAP", "", "",
                pair("SynthConnAP", "synth-conn-key"), "ch=149"));
        list.add(new Case("channel-override", null, conn, "", "", "", "36",
                pair("SynthConnAP", "synth-conn-key"), "ch=36"));
        list.add(new Case("channel-override-not-number", null, conn, "", "", "", "abc",
                pair("SynthConnAP", "synth-conn-key"), "throw:number"));
        list.add(new Case("channel-override-out-of-range", null, conn, "", "", "", "300",
                pair("SynthConnAP", "synth-conn-key"), "throw:range"));

        Config first = firstBoot();
        list.add(new Case("first-boot-plain-24ghz", null, first, "", "", "", "",
                pair("SynthPlainAP", "synth-plain-key"), "ch=6"));
        Config first5 = firstBoot(); first5.is24GHzBand = false;
        list.add(new Case("first-boot-plain-5ghz", null, first5, "", "", "", "",
                pair("SynthPlainAP", "synth-plain-key"), "ch=149"));
        Config noVendorMode2 = firstBoot(); noVendorMode2.apMode = 2;
        list.add(new Case("mode2-without-vendor-plain", null, noVendorMode2, "", "", "", "",
                pair("SynthPlainAP", "synth-plain-key"), "ch=149"));
        Config vendorMode0 = firstBoot(); vendorMode0.vendorSpecific = "0000020021";
        list.add(new Case("vendor-mode0-plain", null, vendorMode0, "", "", "", "",
                pair("SynthPlainAP", "synth-plain-key"), "ch=6"));
        Config emptyVendor = firstBoot(); emptyVendor.vendorSpecific = ""; emptyVendor.apMode = 2;
        list.add(new Case("empty-vendor-counts-as-present", null, emptyVendor, "", "", "", "",
                pair("SynthConnAP", "synth-conn-key"), "ch=149"));
        Config missingPsk = conn.copy(); missingPsk.ConnectivityPSK = null;
        list.add(new Case("connectivity-pair-missing", null, missingPsk, "", "", "", "", null, "ch=149"));
        Config emptySsid = conn.copy(); emptySsid.ConnectivitySSID = "";
        list.add(new Case("connectivity-ssid-empty", null, emptySsid, "", "", "", "", null, "ch=149"));
        Config badChannel = conn.copy(); badChannel.channel = -1;
        list.add(new Case("config-channel-negative", null, badChannel, "", "", "", "",
                pair("SynthConnAP", "synth-conn-key"), "throw:range"));
        Config oneQuote = first.copy(); oneQuote.SSID = "\""; oneQuote.preSharedKey = "\"synth-plain-key";
        list.add(new Case("single-quote-kept", null, oneQuote, "", "", "", "",
                pair("\"", "\"synth-plain-key"), "ch=6"));

        NoModeConfig noMode = new NoModeConfig();
        noMode.SSID = "\"SynthPlainAP\""; noMode.preSharedKey = "synth-plain-key";
        noMode.ConnectivitySSID = "SynthConnAP"; noMode.ConnectivityPSK = "synth-conn-key"; noMode.channel = 11;
        list.add(new Case("no-mode-fields-pair-present", null, noMode, "", "", "", "",
                pair("SynthConnAP", "synth-conn-key"), "ch=11"));
        NoModeConfig noModeNoPair = new NoModeConfig();
        noModeNoPair.SSID = "\"SynthPlainAP\""; noModeNoPair.preSharedKey = "synth-plain-key";
        noModeNoPair.ConnectivitySSID = "SynthConnAP"; noModeNoPair.channel = 11;
        list.add(new Case("no-mode-fields-pair-absent", null, noModeNoPair, "", "", "", "",
                pair("SynthPlainAP", "synth-plain-key"), "ch=11"));

        VendorOnlyConfig vendorOnly = new VendorOnlyConfig();
        vendorOnly.SSID = "SynthPlainAP"; vendorOnly.preSharedKey = "synth-plain-key";
        vendorOnly.ConnectivitySSID = "SynthConnAP"; vendorOnly.ConnectivityPSK = "synth-conn-key";
        vendorOnly.vendorSpecific = "0000020021"; vendorOnly.channel = 40;
        list.add(new Case("vendor-only-live-mode2", live2, vendorOnly, "", "", "", "",
                pair("SynthConnAP", "synth-conn-key"), "ch=40"));
        list.add(new Case("vendor-only-live-mode1", live1, vendorOnly, "", "", "", "",
                pair("SynthPlainAP", "synth-plain-key"), "ch=40"));
        list.add(new Case("vendor-only-no-wifi", null, vendorOnly, "", "", "", "",
                pair("SynthPlainAP", "synth-plain-key"), "ch=40"));

        ApChannelConfig apChannel = new ApChannelConfig();
        apChannel.SSID = "SynthPlainAP"; apChannel.preSharedKey = "synth-plain-key";
        apChannel.ConnectivitySSID = "SynthConnAP"; apChannel.ConnectivityPSK = "synth-conn-key";
        apChannel.vendorSpecific = "0000020021"; apChannel.apMode = 2; apChannel.apChannel = 44;
        list.add(new Case("ap-channel-field", null, apChannel, "", "", "", "",
                pair("SynthConnAP", "synth-conn-key"), "ch=44"));
        list.add(new Case("null-config", null, null, "", "", "", "", null, "ch=0"));
        return list;
    }

    static void testRules() throws Throwable {
        Object ss = startSessionClass();
        Class<?> startSession = ss instanceof Class ? (Class<?>) ss : null;
        for (Case c : cases()) {
            String[] mine = DanpungExistingAp.builtInCredentials(c.wifi, c.config, c.auth, c.fs, c.fp);
            String mineChannel = channelOutcome(null, c.config, c.override);
            check("rule-creds-" + c.name, Arrays.equals(mine, c.creds));
            check("rule-channel-" + c.name + "=" + mineChannel, c.channel.equals(mineChannel));
            if (startSession != null) {
                String[] theirs = credsOutcome(startSession, c.wifi, c.config, c.auth, c.fs, c.fp);
                check("parity-creds-" + c.name, Arrays.equals(mine, theirs));
                check("parity-channel-" + c.name, mineChannel.equals(channelOutcome(startSession, c.config, c.override)));
            }
        }
        parityChecked = startSession != null;
    }

    // ------------------------------------------------------------------ B: built-in Connectivity AP
    static Runtime stockDipo(Object owner) {
        Runtime rt = new Runtime();
        android.os.ServiceManager.gpmAvailable = true;
        com.hkmc.gpm.IGpmInterfaces.Stub.status = 1;
        com.hkmc.gpm.IGpmInterfaces.Stub.mode = 0;
        com.hkmc.gpm.IGpmInterfaces.Stub.fail = false;
        ApFixture.reset();
        ApFixture.stockHooks("absent.PpHelper", StockBridge.class.getName(), Object.class);
        ApFixture.install(rt, 4);
        DanpungExistingAp.attachDipo(owner);
        ExistingApClient.pollOnce();
        check("dipo-stock-state", ExistingApClient.state() == ExistingApClient.STATE_STOCK);
        return rt;
    }

    static void firstBootRestart(boolean persistOnStart) {
        String tag = persistOnStart ? "persist" : "no-persist";
        Wifi wifi = new Wifi();
        wifi.persistOnStart = persistOnStart;
        wifi.stored = firstBoot();
        // 초기화 첫 부팅: startAccessPoint()가 vendorSpecific 없는 설정으로 일반 SSID hostapd를 띄웠다.
        Config boot = firstBoot(); boot.apMode = 2;
        wifi.running = boot; wifi.enabled = true; wifi.liveMode = 2;
        check("b-" + tag + "-precondition-plain", Arrays.equals(hostapd(wifi.running), pair("SynthPlainAP", "synth-plain-key")));
        DipoService dipo = new DipoService(wifi);
        Runtime rt = stockDipo(dipo);
        List<String> log = new ArrayList<String>();
        ApFixture.captureBuiltIn(log);

        StockBridge.ensureHotspot(dipo);
        check("b-" + tag + "-ops=" + wifi.ops, wifi.ops.equals(Arrays.asList("store", "off", "on")));
        check("b-" + tag + "-stored-vendor", "0000020021".equals(wifi.stored.vendorSpecific) && wifi.stored.apMode == 2);
        check("b-" + tag + "-running-connectivity", Arrays.equals(hostapd(wifi.running), pair("SynthConnAP", "synth-conn-key")));
        // Iap2ServerApp(다른 프로세스)이 읽는 저장 설정으로 고른 0x5703 값이 실행 중 hostapd와 같다.
        Config seen = wifi.getWifiApConfiguration();
        check("b-" + tag + "-iap2-matches-hostapd",
                Arrays.equals(DanpungExistingAp.builtInCredentials(wifi, seen, "", "", ""), hostapd(wifi.running)));
        check("b-" + tag + "-iap2-channel", DanpungExistingAp.builtInChannel(seen, "") == 149);
        check("b-" + tag + "-log-codes-only", log.size() == 1
                && log.get(0).equals("builtin-ap v=1 fix=1 restart=1 vendor=0 mode=0 on=1 live=2"));
        for (String line : log) {
            check("b-" + tag + "-log-no-credentials", line.indexOf("Synth") < 0 && line.indexOf("synth") < 0);
            // DCore logd structured_tag_line: `<name> v=1 key=정수...`만 수집한다.
            check("b-" + tag + "-log-structured", line.matches("[a-z][a-z0-9-]{0,23} v=1( [a-z]+=-?[0-9]+)+"));
        }

        // 반복 기동 요청은 올바른 설정을 그대로 둔다.
        wifi.ops.clear();
        StockBridge.ensureHotspot(dipo);
        check("b-" + tag + "-idempotent-dipoOwn", !DanpungExistingAp.dipoOwn());
        check("b-" + tag + "-idempotent-no-ops", wifi.ops.isEmpty() && log.size() == 1);
        DanpungExistingAp.detach(dipo);
        ApFixture.reset();
        rt.posted.clear();
    }

    static void testSessionLookup() {
        testAaRestartGuard();
        Wifi active = new Wifi();
        active.stored = firstBoot();
        active.enabled = true;
        active.liveMode = 2;
        DipoService owner = new DipoService(active);
        Runtime sessionRuntime = stockDipo(owner);
        StockBridge.sCpClient = true;
        try {
            StockBridge.ensureHotspot(owner);
            check("live-cp-keeps-running-ap", active.ops.isEmpty() && active.enabled);
        } finally {
            StockBridge.sCpClient = false;
        }
        Class<?> session = (Class<?>) startSessionClass();
        if (session != null) {
            try {
                check("session-stock-lease", invokeStatic(session, "externalLease", new Class<?>[0]) == null);
                check("session-stock-owner", Boolean.FALSE.equals(invokeStatic(session, "externalOwned", new Class<?>[0])));
            } catch (Throwable failure) { throw new AssertionError(failure); }
            check("session-only-observes", active.ops.isEmpty() && sessionRuntime.posted.isEmpty());
        }
        DanpungExistingAp.detach(owner);
    }

    static void testAaRestartGuard() {
        StringBuilder leaks=new StringBuilder();
        for(final int change:new int[]{0,1,2,3,4,5,6,7,8}) {
            final Runtime[] rt=new Runtime[1];
            Wifi wifi=new Wifi() {
                @Override public boolean setWifiApConfiguration(Config c) {
                    boolean accepted=super.setWifiApConfiguration(c);
                    if(change==1)liveMode=1;
                    if(change==2)enabled=false;
                    if(change==3)stored.valid=false;
                    if(change==4)rt[0].discovery="1;6;3;2;0";
                    if(change==5||change==6)com.hkmc.gpm.IGpmInterfaces.Stub.afterMode=new Runnable() {
                        public void run() {
                            if(change==5)com.hkmc.gpm.IGpmInterfaces.Stub.status=6;
                            if(change==6)StockBridge.sCpConnected=true;
                        }
                    };
                    if(change==7)stored.vendorSpecific="other";
                    return accepted;
                }
                @Override public boolean setWifiApEnabledForConnectivity(Config c,boolean on) {
                    if(change==8&&!on){ops.add("refused");return false;}
                    return super.setWifiApEnabledForConnectivity(c,on);
                }
            };
            wifi.stored=firstBoot();wifi.enabled=true;wifi.liveMode=2;
            DipoService owner=new DipoService(wifi);
            rt[0]=stockDipo(owner);
            boolean handled=DanpungExistingAp.dipoOwn();
            List<String> expected=change==0?Arrays.asList("store","off","on"):
                    change==8?Arrays.asList("store","refused"):Arrays.asList("store");
            if(handled!=(change==4)||!wifi.ops.equals(expected))leaks.append(" c").append(change).append(wifi.ops);
            StockBridge.sCpConnected=false;
            com.hkmc.gpm.IGpmInterfaces.Stub.afterMode=null;
            DanpungExistingAp.detach(owner);
        }
        check("late built-in AP changes:"+leaks,leaks.length()==0);
        for (int[] state : new int[][]{{-1,0},{2,0},{3,0},{6,2},{7,2},{0,2},{1,2},{0,1},{1,0},{0,0}}) {
            Wifi wifi = new Wifi();
            wifi.stored = firstBoot(); wifi.enabled = true; wifi.liveMode = 2;
            DipoService owner = new DipoService(wifi);
            stockDipo(owner);
            com.hkmc.gpm.IGpmInterfaces.Stub.status = state[0];
            com.hkmc.gpm.IGpmInterfaces.Stub.mode = state[1];
            StockBridge.ensureHotspot(owner);
            boolean idle = (state[0] == 0 || state[0] == 1) && state[1] == 0;
            check("gpm-status-mode", idle ? wifi.ops.equals(Arrays.asList("store","off","on")) : wifi.ops.isEmpty());
            DanpungExistingAp.detach(owner);
        }
        for (int i=0; i<3; i++) {
            final boolean lateAa = i == 2;
            Wifi wifi = new Wifi() {
                public boolean setWifiApConfiguration(Config c) {
                    boolean saved = super.setWifiApConfiguration(c);
                    if (lateAa) com.hkmc.gpm.IGpmInterfaces.Stub.status = 6;
                    return saved;
                }
            };
            wifi.stored = firstBoot(); wifi.enabled = true; wifi.liveMode = 2;
            DipoService owner = new DipoService(wifi);
            stockDipo(owner);
            android.os.ServiceManager.gpmAvailable = i != 0;
            com.hkmc.gpm.IGpmInterfaces.Stub.fail = i == 1;
            StockBridge.ensureHotspot(owner);
            check("gpm-unavailable-or-active-before-off", wifi.enabled &&
                    (lateAa ? wifi.ops.equals(Arrays.asList("store")) : wifi.ops.isEmpty()));
            DanpungExistingAp.detach(owner);
        }
    }

    static void testConnectivityAp() {
        testSessionLookup();
        firstBootRestart(true);
        firstBootRestart(false);

        // 비동기 WifiController: 순정 본문이 꺼진 AP를 보고 다시 시작해도 저장소 FIFO로 고쳐진 설정을 읽는다.
        for (int persist = 0; persist < 2; persist++) {
            AsyncWifi wifi = new AsyncWifi();
            wifi.persistOnStart = persist == 1;
            wifi.stored = firstBoot();
            Config boot = firstBoot(); boot.apMode = 2;
            wifi.running = boot; wifi.enabled = true; wifi.liveMode = 2;
            DipoService dipo = new DipoService(wifi);
            stockDipo(dipo);
            StockBridge.ensureHotspot(dipo);
            check("b-async-stock-restarted", wifi.ops.equals(Arrays.asList("store")) && wifi.queued.size() == 3);
            wifi.drain();
            check("b-async-" + persist + "-running-connectivity",
                    wifi.enabled && Arrays.equals(hostapd(wifi.running), pair("SynthConnAP", "synth-conn-key")));
            check("b-async-" + persist + "-stored-connectivity",
                    "0000020021".equals(wifi.stored.vendorSpecific) && wifi.stored.apMode == 2);
            DanpungExistingAp.detach(dipo);
        }
        // AP 꺼짐 + 깨진 설정: 저장만 고치고 시작은 순정 ensureHotspot이 고쳐진 설정으로 한다(이중 시작 없음).
        {
            Wifi wifi = new Wifi();
            wifi.stored = firstBoot();
            DipoService dipo = new DipoService(wifi);
            stockDipo(dipo);
            StockBridge.ensureHotspot(dipo);
            check("b-off-ops=" + wifi.ops, wifi.ops.equals(Arrays.asList("store", "on")));
            check("b-off-running-connectivity", Arrays.equals(hostapd(wifi.running), pair("SynthConnAP", "synth-conn-key")));
            DanpungExistingAp.detach(dipo);
        }
        // 핫스팟(mode 1) 실행 중: 순정이 Connectivity로 시작하며 고쳐진 설정을 읽는다.
        {
            Wifi wifi = new Wifi();
            wifi.stored = firstBoot(); wifi.stored.vendorSpecific = "0000020021"; wifi.stored.apMode = 1;
            wifi.enabled = true; wifi.liveMode = 1; wifi.running = wifi.stored.copy();
            DipoService dipo = new DipoService(wifi);
            stockDipo(dipo);
            StockBridge.ensureHotspot(dipo);
            check("b-hotspot-ops=" + wifi.ops, wifi.ops.equals(Arrays.asList("store", "on")));
            check("b-hotspot-running-connectivity", Arrays.equals(hostapd(wifi.running), pair("SynthConnAP", "synth-conn-key")));
            DanpungExistingAp.detach(dipo);
        }
        // 이미 올바른 Connectivity AP: 어떤 쓰기도 없다.
        {
            Wifi wifi = new Wifi();
            wifi.stored = firstBoot(); wifi.stored.vendorSpecific = "0000020021"; wifi.stored.apMode = 2;
            wifi.enabled = true; wifi.liveMode = 2; wifi.running = wifi.stored.copy();
            DipoService dipo = new DipoService(wifi);
            stockDipo(dipo);
            StockBridge.ensureHotspot(dipo);
            check("b-correct-no-ops", wifi.ops.isEmpty());
            DanpungExistingAp.detach(dipo);
        }
        // 빈 vendorSpecific도 고친다.
        {
            Wifi wifi = new Wifi();
            wifi.stored = firstBoot(); wifi.stored.vendorSpecific = ""; wifi.stored.apMode = 2;
            wifi.enabled = true; wifi.liveMode = 2; wifi.running = wifi.stored.copy();
            DipoService dipo = new DipoService(wifi);
            stockDipo(dipo);
            StockBridge.ensureHotspot(dipo);
            check("b-empty-vendor-ops=" + wifi.ops, wifi.ops.equals(Arrays.asList("store", "off", "on")));
            check("b-empty-vendor-fixed", "0000020021".equals(wifi.stored.vendorSpecific));
            DanpungExistingAp.detach(dipo);
        }
        // 무효 설정이면 AP를 끄지 않는다.
        {
            Wifi wifi = new Wifi();
            wifi.stored = firstBoot(); wifi.stored.valid = false;
            wifi.enabled = true; wifi.liveMode = 2; wifi.running = wifi.stored.copy();
            DipoService dipo = new DipoService(wifi);
            stockDipo(dipo);
            check("b-invalid-dipoOwn-false", !DanpungExistingAp.dipoOwn());
            check("b-invalid-no-ops", wifi.ops.isEmpty() && wifi.enabled);
            DanpungExistingAp.detach(dipo);
        }
        // 저장을 조용히 버리는 프레임워크: 다시 읽은 설정이 그대로면 재시작하지 않고(hostapd와 저장 설정 불일치 방지),
        // 쿨다운(60 s)과 프로세스당 상한(3회)으로 반복을 막는다. 건너뜀(fix=2) 행은 마지막 시도당 한 번만 남는다.
        {
            Wifi wifi = new Wifi() {
                @Override public boolean setWifiApConfiguration(Config c) { ops.add("store"); return true; }
            };
            wifi.stored = firstBoot();
            wifi.enabled = true; wifi.liveMode = 2;
            DipoService dipo = new DipoService(wifi);
            Runtime rt = stockDipo(dipo);
            List<String> log = new ArrayList<String>();
            ApFixture.captureBuiltIn(log);
            DanpungExistingAp.dipoOwn();
            check("b-loop-first=" + wifi.ops, wifi.ops.equals(Arrays.asList("store")) && wifi.enabled);
            check("b-loop-first-log=" + log, log.size() == 1 && log.get(0).equals("builtin-ap v=1 fix=0 step=2 restart=1"));
            rt.now += 59999L;
            for (int i = 0; i < 5; i++) DanpungExistingAp.dipoOwn();
            check("b-loop-cooldown=" + log, wifi.ops.size() == 1 && log.size() == 2
                    && log.get(1).equals("builtin-ap v=1 fix=2 vendor=0 mode=0 on=1 live=2 tries=1"));
            rt.now += 1L;
            DanpungExistingAp.dipoOwn();
            check("b-loop-second-after-cooldown", wifi.ops.size() == 2 && log.size() == 3);
            rt.now += 60000L;
            DanpungExistingAp.dipoOwn();
            check("b-loop-third", wifi.ops.size() == 3 && log.size() == 4);
            for (int i = 0; i < 5; i++) {
                rt.now += 120000L;
                DanpungExistingAp.dipoOwn();
            }
            check("b-loop-cap-3=" + log, wifi.ops.size() == 3 && log.size() == 5
                    && log.get(4).endsWith(" tries=3"));
            check("b-loop-never-restarted", !wifi.ops.contains("off") && !wifi.ops.contains("on") && wifi.enabled);
            for (String line : log) check("b-loop-log-structured", line.matches("[a-z][a-z0-9-]{0,23} v=1( [a-z]+=-?[0-9]+)+"));
            DanpungExistingAp.detach(dipo);
        }
        // 저장은 되지만 켤 때마다 되돌려지는 프레임워크: 실제 재시작(store/off/on)도 60 s 간격, 최대 3회로 묶인다.
        {
            RevertingWifi wifi = new RevertingWifi();
            wifi.stored = firstBoot();
            Config boot = firstBoot(); boot.apMode = 2;
            wifi.running = boot; wifi.enabled = true; wifi.liveMode = 2;
            DipoService dipo = new DipoService(wifi);
            Runtime rt = stockDipo(dipo);
            List<String> log = new ArrayList<String>();
            ApFixture.captureBuiltIn(log);
            List<String> once = Arrays.asList("store", "off", "on");
            DanpungExistingAp.dipoOwn();
            check("b-revert-first=" + wifi.ops, wifi.ops.equals(once));
            rt.now += 30000L;
            for (int i = 0; i < 4; i++) DanpungExistingAp.dipoOwn();
            check("b-revert-cooldown=" + log, wifi.ops.size() == 3 && log.size() == 2
                    && log.get(1).startsWith("builtin-ap v=1 fix=2 "));
            for (int i = 0; i < 6; i++) {
                rt.now += 60000L;
                DanpungExistingAp.dipoOwn();
                DanpungExistingAp.dipoOwn();
            }
            check("b-revert-cap=" + wifi.ops.size(), wifi.ops.size() == 9);
            int restarts = 0, skips = 0;
            for (String line : log) {
                if (line.startsWith("builtin-ap v=1 fix=1 restart=1 ")) restarts++;
                if (line.startsWith("builtin-ap v=1 fix=2 ")) skips++;
            }
            // 시도마다 건너뜀 행은 한 번: 1차 뒤 1행, 2차 뒤 1행, 3차(상한) 뒤 1행.
            check("b-revert-log restarts=" + restarts + " skips=" + skips, restarts == 3 && skips == 3);
            DanpungExistingAp.detach(dipo);
        }
        // setWifiApConfiguration이 false(저장 거부)를 돌려주면 끄지도 다시 켜지도 않는다.
        {
            Wifi wifi = new Wifi();
            wifi.rejectSave = true;
            wifi.stored = firstBoot();
            Config boot = firstBoot(); boot.apMode = 2;
            wifi.running = boot; wifi.enabled = true; wifi.liveMode = 2;
            DipoService dipo = new DipoService(wifi);
            stockDipo(dipo);
            List<String> log = new ArrayList<String>();
            ApFixture.captureBuiltIn(log);
            check("b-save-rejected-dipoOwn-false", !DanpungExistingAp.dipoOwn());
            check("b-save-rejected-ops=" + wifi.ops, wifi.ops.equals(Arrays.asList("store")) && wifi.enabled);
            check("b-save-rejected-running-untouched", wifi.running == boot);
            check("b-save-rejected-log=" + log, log.equals(Arrays.asList("builtin-ap v=1 fix=0 step=1 restart=1")));
            DanpungExistingAp.detach(dipo);
        }
        // 펌웨어·OEM이 둔 기존 vendorSpecific은 유지하고 apMode만 2로 맞춘다.
        {
            Wifi wifi = new Wifi();
            wifi.stored = firstBoot(); wifi.stored.vendorSpecific = "00000200ff"; wifi.stored.apMode = 1;
            wifi.enabled = true; wifi.liveMode = 2; wifi.running = wifi.stored.copy();
            DipoService dipo = new DipoService(wifi);
            stockDipo(dipo);
            StockBridge.ensureHotspot(dipo);
            check("b-oem-vendor-ops=" + wifi.ops, wifi.ops.equals(Arrays.asList("store", "off", "on")));
            check("b-oem-vendor-kept", "00000200ff".equals(wifi.stored.vendorSpecific) && wifi.stored.apMode == 2);
            check("b-oem-vendor-running", "00000200ff".equals(wifi.running.vendorSpecific)
                    && Arrays.equals(hostapd(wifi.running), pair("SynthConnAP", "synth-conn-key")));
            DanpungExistingAp.detach(dipo);
        }
        // 외부 AP 대기(EXTERNAL_PENDING)·준비(READY)에서는 내장 설정을 읽지도 않는다.
        {
            Wifi wifi = new Wifi();
            wifi.stored = firstBoot();
            wifi.enabled = true; wifi.liveMode = 2;
            DipoService dipo = new DipoService(wifi);
            Runtime rt = stockDipo(dipo);
            rt.discovery = "1;6;3;2;0";
            ExistingApClient.pollOnce();
            check("b-pending-owned", DanpungExistingAp.dipoOwn());
            rt.next = new ApLease(3, 4, rt.now, rt.now + 3000L, "rtwlan0", "SynthExtAP", "synth-ext-key",
                    "02:00:00:00:00:01", "192.168.43.1", 24, 5180, 36, 2);
            rt.discovery = "1;0;3;4;" + (rt.now + 3000L);
            ExistingApClient.pollOnce();
            check("b-ready-owned", DanpungExistingAp.dipoOwn());
            check("b-external-untouched", wifi.ops.isEmpty() && wifi.reads == 0);
            DanpungExistingAp.detach(dipo);
        }
        // 호스트·대체 소유자(getSystemService 없음)와 Context 형식 불일치: 조용히 순정.
        {
            Object plain = new Object();
            stockDipo(plain);
            check("b-plain-owner-stock", !DanpungExistingAp.dipoOwn());
            DanpungExistingAp.detach(plain);
            Wifi wifi = new Wifi();
            wifi.stored = firstBoot(); wifi.enabled = true; wifi.liveMode = 2;
            DipoService dipo = new DipoService(wifi);
            stockDipo(dipo);
            ApFixture.stockHooks("absent.PpHelper", "absent.Bridge", android.content.Context.class);
            check("b-non-context-stock", !DanpungExistingAp.dipoOwn() && wifi.reads == 0 && wifi.ops.isEmpty());
            DanpungExistingAp.detach(dipo);
        }
        ApFixture.reset();
    }

    // ------------------------------------------------------------------ A: Iap2ServerApp 0x5703
    static boolean parcelUsable() {
        try {
            android.os.Parcel p = android.os.Parcel.obtain();
            p.recycle();
            return true;
        } catch (Throwable stub) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    static List<String> sentItems() throws Exception {
        Class<?> msg = Class.forName("com.tcc.iap2.Iap2NotiMsg");
        Field f = msg.getField("ITEMS");
        return (List<String>) f.get(null);
    }

    /** Iap2NotiMsg 대역은 test_builtin_ap.py 클래스 경로에만 있으므로 반사로 설정한다. */
    static void setMessageFailure(boolean fail) throws Exception {
        Class.forName("com.tcc.iap2.Iap2NotiMsg").getField("FAIL").setBoolean(null, fail);
    }

    static void setProp(String key, String value) throws Exception {
        Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class).invoke(null, key, value);
    }

    static List<String> sendBuiltIn(Wifi wifi) throws Exception {
        Iap2Service svc = attachedIap2(wifi);
        List<String> items = sentItems();
        items.clear();
        Iap2Service.nativeCalls = 0;
        check("a-send-handled", DanpungExistingAp.iap2Send(svc));
        check("a-send-native-once", Iap2Service.nativeCalls == 1 && Iap2Service.lastHandle == 7L);
        DanpungExistingAp.detach(svc);
        return new ArrayList<String>(items);
    }

    static Iap2Service attachedIap2(Wifi wifi) {
        Runtime rt = new Runtime();
        Iap2Service svc = new Iap2Service(wifi);
        ApFixture.reset();
        ApFixture.stockHooks("absent.PpHelper", "absent.Bridge", Object.class);
        ApFixture.install(rt, 3);
        DanpungExistingAp.attachIap2(svc);
        ExistingApClient.pollOnce();
        check("a-stock-state", ExistingApClient.state() == ExistingApClient.STATE_STOCK);
        return svc;
    }

    static Wifi connectivityWifi() {
        Wifi conn = new Wifi(); conn.stored = firstBoot();
        conn.stored.vendorSpecific = "0000020021"; conn.stored.apMode = 2;
        return conn;
    }

    static void testIap2Send() throws Exception {
        // 조회 불가(대역 소유자)나 Connectivity 쌍 부재는 순정 OnSendWifiInformation으로 넘긴다.
        {
            Runtime rt = new Runtime();
            Object plain = new Object();
            ApFixture.reset();
            ApFixture.stockHooks("absent.PpHelper", "absent.Bridge", Object.class);
            ApFixture.install(rt, 3);
            DanpungExistingAp.attachIap2(plain);
            ExistingApClient.pollOnce();
            check("a-plain-owner-stock", !DanpungExistingAp.iap2Send(plain));
            DanpungExistingAp.detach(plain);

            Wifi wifi = new Wifi();
            wifi.stored = firstBoot(); wifi.stored.vendorSpecific = "0000020021"; wifi.stored.apMode = 2;
            wifi.stored.ConnectivityPSK = null;
            Iap2Service svc = new Iap2Service(wifi);
            DanpungExistingAp.attachIap2(svc);
            ExistingApClient.pollOnce();
            Iap2Service.nativeCalls = 0;
            check("a-missing-pair-stock", !DanpungExistingAp.iap2Send(svc) && Iap2Service.nativeCalls == 0);
            ApFixture.stockHooks("absent.PpHelper", "absent.Bridge", android.content.Context.class);
            Wifi ok = new Wifi(); ok.stored = firstBoot();
            Iap2Service svc2 = new Iap2Service(ok);
            DanpungExistingAp.attachIap2(svc2);
            check("a-non-context-stock", !DanpungExistingAp.iap2Send(svc2) && ok.reads == 0);
            DanpungExistingAp.detach(svc2);
            ApFixture.reset();
        }
        if (!parcelUsable()) return;

        {
            final Runtime rt=new Runtime();
            Iap2Service svc=new Iap2Service(connectivityWifi());
            ApFixture.reset();ApFixture.install(rt,3);
            ApFixture.stockHooks("absent.PpHelper","absent.Bridge",Object.class);
            DanpungExistingAp.attachIap2(svc);
            ExistingApClient.pollOnce();
            Iap2Service.nativeCalls=0;
            Iap2Service.mMsgQueue.clear();
            svc.sample=new Runnable(){public void run(){rt.discovery="1;6;3;2;0";}};
            check("iap2-revoked-while-getting-handle",DanpungExistingAp.iap2Send(svc)
                    &&svc.sample==null&&Iap2Service.nativeCalls==0);
            rt.next=new ApLease(3,3,rt.now,rt.now+3000L,"rtwlan0","SynthExtAP","synth-ext-key",
                    "02:00:00:00:00:01","192.168.43.1",24,5180,36,2);
            rt.discovery="1;0;3;3;"+(rt.now+3000L);
            ExistingApClient.pollOnce();
            for(Runnable r:new ArrayList<Runnable>(rt.posted))r.run();
            check("iap2-resume-latest-once",Iap2Service.mMsgQueue.size()==1
                    && ((android.os.Message)Iap2Service.mMsgQueue.peek()).what==12);
            DanpungExistingAp.detach(svc);
        }
        // 첫 부팅(Fix B 이전·실패): hostapd와 같은 일반 SSID/PSK와, StartSession.configuredChannel 규칙으로 고른
        // 2.4 GHz 채널(비-모드2 → channel24GHzBand)을 항목 4로 보낸다(순정은 Connectivity 쌍만, 채널 없음).
        Wifi plain = new Wifi(); plain.stored = firstBoot();
        check("a-first-boot-items", sendBuiltIn(plain).equals(Arrays.asList(
                "1:10:SynthPlainAP", "2:10:synth-plain-key", "3:8:2", "4:4:6")));
        // 저장된 vendorSpecific은 있으나 apMode != 2(Fix B 상한·쿨다운): 강제 mode 2 hostapd는 Connectivity 쌍을 쓰므로
        // 그 쌍을 보내는 순정 OnSendWifiInformation에 맡긴다.
        {
            Wifi stale = new Wifi(); stale.stored = firstBoot();
            stale.stored.vendorSpecific = "0000020021"; stale.stored.apMode = 0;
            stale.enabled = true; stale.liveMode = 2;
            Iap2Service svc = attachedIap2(stale);
            sentItems().clear();
            Iap2Service.nativeCalls = 0;
            check("a-stale-mode-vendor-stock", !DanpungExistingAp.iap2Send(svc)
                    && Iap2Service.nativeCalls == 0 && sentItems().isEmpty());
            DanpungExistingAp.detach(svc);
            // wifi.info.auth는 apMode와 무관하게 일반 쌍을 고르므로 그대로 직접 보낸다(채널은 같은 configuredChannel 규칙).
            setProp("wifi.info.auth", "1");
            check("a-stale-mode-auth-items", sendBuiltIn(stale).equals(Arrays.asList(
                    "1:10:SynthPlainAP", "2:10:synth-plain-key", "3:8:2", "4:4:6")));
            setProp("wifi.info.channel", "44");
            check("a-stale-mode-channel-override", sendBuiltIn(stale).equals(Arrays.asList(
                    "1:10:SynthPlainAP", "2:10:synth-plain-key", "3:8:2", "4:4:44")));
            setProp("wifi.info.auth", "");
            setProp("wifi.info.channel", "");
        }
        // 네이티브 송신 전 실패(잠금 없음, 핸들 0, 메시지 생성 실패, 개명된 송신 메서드)는 순정에 맡긴다.
        {
            Iap2Service noLock = attachedIap2(connectivityWifi());
            noLock.lock = null;
            Iap2Service.nativeCalls = 0;
            check("a-no-lock-stock", !DanpungExistingAp.iap2Send(noLock) && Iap2Service.nativeCalls == 0);
            DanpungExistingAp.detach(noLock);

            Iap2Service noHandle = attachedIap2(connectivityWifi());
            noHandle.handle = 0L;
            check("a-no-handle-stock", !DanpungExistingAp.iap2Send(noHandle) && Iap2Service.nativeCalls == 0);
            DanpungExistingAp.detach(noHandle);

            Iap2Service badMsg = attachedIap2(connectivityWifi());
            setMessageFailure(true);
            try {
                check("a-message-failure-stock", !DanpungExistingAp.iap2Send(badMsg) && Iap2Service.nativeCalls == 0);
            } finally {
                setMessageFailure(false);
            }
            DanpungExistingAp.detach(badMsg);

            // 설정을 읽는 사이 서비스가 다시 붙었으면(스냅샷 뒤 잠금 안의 바인딩 확인 실패) 순정 본문에 맡긴다.
            RebindingWifi rebinding = new RebindingWifi();
            rebinding.stored = connectivityWifi().stored;
            Iap2Service old = attachedIap2(rebinding);
            Iap2Service fresh = new Iap2Service(connectivityWifi());
            rebinding.rebindTo = fresh;
            check("a-stale-binding-stock", !DanpungExistingAp.iap2Send(old) && Iap2Service.nativeCalls == 0
                    && rebinding.reads == 1);
            DanpungExistingAp.detach(fresh);

            // 네이티브 호출이 시작된 뒤의 실패는 이중 송신을 막기 위해 순정으로 넘기지 않는다.
            Iap2Service throwing = attachedIap2(connectivityWifi());
            Iap2Service.nativeThrows = true;
            try {
                check("a-native-failure-handled", DanpungExistingAp.iap2Send(throwing) && Iap2Service.nativeCalls == 1);
            } finally {
                Iap2Service.nativeThrows = false;
            }
            DanpungExistingAp.detach(throwing);
            ApFixture.reset();
        }
        // Connectivity AP: Connectivity 쌍과 운용 채널.
        Wifi conn = new Wifi(); conn.stored = firstBoot();
        conn.stored.vendorSpecific = "0000020021"; conn.stored.apMode = 2;
        check("a-connectivity-items", sendBuiltIn(conn).equals(Arrays.asList(
                "1:10:SynthConnAP", "2:10:synth-conn-key", "3:8:2", "4:4:149")));
        // 자동 채널(0)은 항목 4를 생략한다.
        Wifi auto = new Wifi(); auto.stored = firstBoot();
        auto.stored.vendorSpecific = "0000020021"; auto.stored.apMode = 2; auto.stored.channel = 0;
        check("a-auto-channel-no-item4", sendBuiltIn(auto).equals(Arrays.asList(
                "1:10:SynthConnAP", "2:10:synth-conn-key", "3:8:2")));
        // wifi.info.* 속성: factory 쌍과 채널 덮어쓰기, 잘못된 채널은 항목 4만 생략.
        setProp("wifi.info.factory_ssid", "SynthFactoryAP");
        setProp("wifi.info.factory_pw", "synth-factory");
        setProp("wifi.info.channel", "44");
        check("a-factory-items", sendBuiltIn(conn).equals(Arrays.asList(
                "1:10:SynthFactoryAP", "2:10:synth-factory", "3:8:2", "4:4:44")));
        setProp("wifi.info.channel", "bogus");
        check("a-bad-channel-prop-no-item4", sendBuiltIn(conn).equals(Arrays.asList(
                "1:10:SynthFactoryAP", "2:10:synth-factory", "3:8:2")));
        setProp("wifi.info.factory_ssid", "");
        setProp("wifi.info.factory_pw", "");
        setProp("wifi.info.channel", "");
        setProp("wifi.info.auth", "1");
        check("a-auth-items", sendBuiltIn(conn).equals(Arrays.asList(
                "1:10:SynthPlainAP", "2:10:synth-plain-key", "3:8:2", "4:4:149")));
        setProp("wifi.info.auth", "");

        // 외부 USB Wi-Fi 리스는 이전과 같이 항목 4를 항상 싣고 내장 설정을 읽지 않는다.
        {
            Runtime rt = new Runtime();
            Wifi wifi = new Wifi(); wifi.stored = firstBoot();
            Iap2Service svc = new Iap2Service(wifi);
            ApFixture.reset();
            ApFixture.stockHooks("absent.PpHelper", "absent.Bridge", Object.class);
            ApFixture.install(rt, 3);
            DanpungExistingAp.attachIap2(svc);
            rt.next = new ApLease(5, 6, rt.now, rt.now + 3000L, "rtwlan0", "SynthExtAP", "synth-ext-key",
                    "02:00:00:00:00:01", "192.168.43.1", 24, 5180, 36, 2);
            rt.discovery = "1;0;5;6;" + (rt.now + 3000L);
            ExistingApClient.pollOnce();
            List<String> items = sentItems();
            items.clear();
            Iap2Service.nativeCalls = 0;
            check("a-external-handled", DanpungExistingAp.iap2Send(svc) && Iap2Service.nativeCalls == 1);
            check("a-external-items", items.equals(Arrays.asList(
                    "1:10:SynthExtAP", "2:10:synth-ext-key", "3:8:2", "4:4:36")));
            check("a-external-no-builtin-read", wifi.reads == 0);
            DanpungExistingAp.detach(svc);
        }
        ApFixture.reset();
        sendChecked = true;
    }

    public static void runAll() throws Exception {
        try {
            testRules();
        } catch (Exception e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new Exception(t);
        }
        testConnectivityAp();
        testIap2Send();
    }

    public static void main(String[] args) throws Throwable {
        if (args.length == 1 && "--first-pair".equals(args[0])) {
            testIap2Send();
            check("first-pair-parcel", sendChecked);
            return;
        }
        if (args.length == 1 && "--session-ap".equals(args[0])) {
            check("start-session-present", startSessionClass() != null);
            testSessionLookup();
            Wifi wifi = new Wifi();
            wifi.stored = firstBoot();
            wifi.enabled = true;
            wifi.liveMode = 2;
            DipoService owner = new DipoService(wifi);
            stockDipo(owner);
            StockBridge.ensureHotspot(owner);
            check("idle-ap-corrected", "0000020021".equals(wifi.stored.vendorSpecific) && wifi.stored.apMode == 2
                    && wifi.ops.equals(Arrays.asList("store", "off", "on")));
            return;
        }
        runAll();
        List<String> required = Arrays.asList(args);
        if (required.contains("--require-parity") && !parityChecked) throw new AssertionError("StartSession parity not run");
        if (required.contains("--require-send") && !sendChecked) throw new AssertionError("0x5703 send items not checked");
        System.out.println("builtin_ap=ok checks=" + checks + " parity=" + (parityChecked ? "startsession" : "table")
                + " send=" + (sendChecked ? "items" : "skipped"));
    }
}
