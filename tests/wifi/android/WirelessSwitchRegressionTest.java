package kr.danpung.usbexisting;

import android.os.Message;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import kr.danpung.grt.ProviderCore;
import kr.danpung.grt.SystemProbeExternalTest.Radio;

/**
 * Comprehensive host regression tests covering WP-2/WP-3 wireless AP consumer,
 * GPM send/cancel/busy guards, and PhoneProjection switch state machine fixes.
 */
public final class WirelessSwitchRegressionTest {
    private static int checks;

    private static void check(String name, boolean pass) {
        checks++;
        if (!pass) throw new AssertionError(name);
    }

    // --- Minimal synthetic GPM Explorer / CarWifiStub fixtures ---
    static final class FakeStatus {
        public static final FakeStatus STATUS_SUCCESS = new FakeStatus("STATUS_SUCCESS");
        public static final FakeStatus STATUS_PROJECTION_ALREADY_STARTED = new FakeStatus("STATUS_PROJECTION_ALREADY_STARTED");
        public static final FakeStatus STATUS_WIFI_DISABLED = new FakeStatus("STATUS_WIFI_DISABLED");
        private final String name;
        FakeStatus(String name) { this.name = name; }
        @Override public String toString() { return name; }
    }

    static final class FakeGpmService {
        int mode;
        int status;
        boolean waiting;
        int reset = -1;
        FakeConnections mConnectionManager = new FakeConnections();
        Object mWifiTransport, mWirelessExplorer;
        public boolean isStartWaiting() { return waiting; }
        public int getSystemResetType() { return reset; }
        public int getWirelessConnectStatus() { return mConnectionManager.mWirelessSession == null ? 0 : status; }
        boolean fail;
        public int getGpmConnectMode() {
            if (fail) throw new IllegalStateException("gpm mode unavailable");
            return mode;
        }
        public int getGpmStatus(boolean flag) {
            if (fail) throw new IllegalStateException("gpm status unavailable");
            return status;
        }
    }

    static final class FakeConnections {
        Object mWirelessSession;
    }

    static final class FakeSpp {
        String mDevice;
        FakeSpp(String address) { mDevice = address; }
    }

    static final class FakeDipoManager {
        int stat;
        boolean fail;
        Runnable onSample;
        public int getCurrentDiPOStat() {
            if(onSample!=null){Runnable r=onSample;onSample=null;r.run();}
            if (fail) throw new IllegalStateException("dipo stat unavailable");
            return stat;
        }
    }

    static final class FakeExplorer {
        boolean mEnabledWireless = true;
        boolean mDoCancelProcess = false;
        String selected = "";
        Map<String, Object> mALConnectedThread = new HashMap<String, Object>();
        Object mWifiDataValue;
        FakeGpmService mService = new FakeGpmService();
        FakeDipoManager mDipoManager = new FakeDipoManager();
        final List<String> calls = new ArrayList<String>();
        final List<String> disconnects = new ArrayList<String>();
        boolean deferOnCall;
        Runnable afterSelection;

        public String getStartRequestDevice() {
            Runnable work=afterSelection;
            afterSelection=null;
            if (work!=null) work.run();
            return selected;
        }
        String connected = "";
        int prepared;
        public String getConnectedDevice() { return connected; }
        public boolean isEnableWirelessConnect(String peer) {
            if (!mALConnectedThread.containsKey(peer)) return false;
            prepared++;
            mService.mConnectionManager.mWirelessSession = new Object();
            mService.status = 2;
            return true;
        }
        synchronized void sendVersionRequestMessage(String peer, boolean compat) {
            if (deferOnCall && DanpungExistingAp.aaDeferVersion(this, peer, compat)) return;
            synchronized (calls) { calls.add("ver:" + peer + ":" + compat); }
        }
        public void rfcommDisconnect(String peer) {
            synchronized (disconnects) { disconnects.add(peer); }
            mALConnectedThread.remove(peer);
        }
        void sendStartRequestMessage(String peer) {
            if (deferOnCall && DanpungExistingAp.aaDeferStart(this, peer)) return;
            calls.add("start:" + peer);
        }
        void handleRequestInfo(String peer) {
            if (deferOnCall && DanpungExistingAp.aaDeferInfo(this, peer)) return;
            calls.add("info:" + peer);
        }
        void handleStartRequest(String peer) {
            if (deferOnCall && DanpungExistingAp.aaDeferRequest(this, peer)) return;
            calls.add("req:" + peer);
        }
    }

    static final class FakeStub {
        Object mWifiCreds;
        Object mWifiInfoValue;
    }

    static final class FakeApRuntime implements ExistingApClient.Runtime, ProviderCore.Clock {
        long now;
        String discovery = "";
        ApLease next;
        final List<Runnable> posted = new ArrayList<Runnable>();
        public long now() { return now; }
        public String discovery() { return discovery; }
        public ApLease fetch(int role) { return next; }
        public void post(Runnable action) { synchronized (posted) { posted.add(action); } }
        public void cancel() { }
        void drain() {
            while (true) {
                Runnable r;
                synchronized (posted) {
                    if (posted.isEmpty()) return;
                    r = posted.remove(0);
                }
                r.run();
            }
        }
        ApLease makeLease(long epoch, long gen, final long issued, long expires, int freq, int ch) throws Exception {
            final ProviderCore.Candidate c = new ProviderCore.Candidate(
                    "rtwlan0", "TestAP", "synthetic-only-key", "02:11:22:33:44:55",
                    "192.168.43.1", 24, freq, ch, "1:1/2:2/3:3/5");
            ProviderCore.Clock clk = new ProviderCore.Clock() { public long now() { return issued; } };
            ProviderCore.Probe prb = new ProviderCore.Probe() {
                public int builtin() { return ProviderCore.BUILTIN_NO; }
                public ProviderCore.Sample ap() { return new ProviderCore.Sample(c); }
            };
            // Build directly via package-private ApLease constructor.
            return new ApLease(epoch, gen, issued, expires, c.iface, c.ssid, c.psk, c.bssid, c.ipv4,
                    c.prefix, c.frequency, c.channel, c.security);
        }
        void setReady(long epoch, long gen, long issued, long expires, int freq, int ch) throws Exception {
            next = makeLease(epoch, gen, issued, expires, freq, ch);
            discovery = "1;0;" + epoch + ";" + gen + ";" + expires;
            ExistingApClient.pollOnce();
        }
    }

    static final class FakePpService {
        int dgCalls;
        public void dg() { dgCalls++; }
    }

    static final class FakePpHelper {
        static boolean hotspotActive;
        static boolean connectivityActive;
        static final List<String> ops = new ArrayList<String>();
        static void reset(boolean hotspot, boolean connectivity) {
            hotspotActive = hotspot;
            connectivityActive = connectivity;
            ops.clear();
        }
        public static boolean b(Object ctx, String mode) {
            ops.add("b:" + mode);
            if ("HOTSPOT".equals(mode)) return hotspotActive;
            if ("CONNECTIVITY".equals(mode)) return connectivityActive;
            return false;
        }
        public static void l(Object ctx) {
            if (DanpungExistingAp.ppOwn()) { ops.add("l:skipped"); return; }
            hotspotActive = false;
            ops.add("l:off");
        }
        public static void k(Object ctx) {
            if (DanpungExistingAp.ppTurnOn()) { ops.add("k:skipped"); return; }
            connectivityActive = true;
            ops.add("k:on");
        }
    }

    static final class FakeDipoBridge {
        static final List<Object> started = new ArrayList<Object>();
        static int skipped;
        static void reset() { started.clear(); skipped = 0; }
        static void ensureHotspot(Object ctx) {
            if (DanpungExistingAp.dipoOwn()) { skipped++; return; }
            started.add(ctx);
        }
    }

    // --- Synthetic PhoneProjection Switch Runtime & Probe ---
    static final SwitchCore.Peer CP1 = new SwitchCore.Peer("AA:BB:CC:DD:EE:01", "cp1", 1, 1, 0);
    static final SwitchCore.Peer CP2 = new SwitchCore.Peer("AA:BB:CC:DD:EE:02", "cp2", 1, 1, 0);
    static final SwitchCore.Peer AA1 = new SwitchCore.Peer("AA:BB:CC:DD:EE:11", "aa1", 2, 1, 0);
    static final SwitchCore.Peer AA2 = new SwitchCore.Peer("AA:BB:CC:DD:EE:12", "aa2", 2, 1, 0);
    static final SwitchCore.Peer EMPTY = new SwitchCore.Peer("", "", 0, 0, 0);
    static final SwitchCore.Peer WIRED_CP = new SwitchCore.Peer("cable", "usb0", 1, 0, 0);

    static final class FakeSwitchEnv implements DanpungPendingSwitch.Runtime, DanpungPendingSwitch.Probe {
        final Object service;
        FakeSwitchEnv() { this(new Object()); }
        FakeSwitchEnv(Object service) { this.service = service; }
        final Object callback = new Object();
        final Object handler = new Object();
        long now = 1000L;
        int user = 0;
        SwitchCore.Peer current = EMPTY;
        int currentStatus = 0;
        SwitchCore.Peer requested = EMPTY;
        SwitchCore.Peer lookupPeer;
        boolean paired = true;
        boolean cpStopping;
        int switchKeep = 1;
        int holdersMask = 0;
        int gpmStatus = 6;
        int gpmMode = 2;
        int btcmAction = 0;
        int wiredCpFlag = 0;
        boolean hasTimer4 = false;
        boolean dropTimeoutResult = true;
        int endProtocolMode = 1; // 1=true, 0=false(pre-call), -1=throw
        boolean throwOnLookup, throwOnUser, throwOnPaired, throwOnSpp;
        boolean recording;
        int extraReads;
        Runnable onEnqueue, onUser, duringDrop, onGpm;
        Runnable onPaired, onStopRead;
        int endCalls, aaShows, cpShows, sppCalls;
        SwitchCore.Peer lastEnded;
        final Map<String, int[]> records = new HashMap<String, int[]>();
        final List<Message> queue = new ArrayList<Message>();
        final List<Long> delays = new ArrayList<Long>();

        public long now() { return now; }
        public int user(Object s) throws Exception {
            if (throwOnUser) throw new RuntimeException("ipc");
            Runnable hook = onUser; onUser = null;
            if (hook != null) hook.run();
            return user;
        }
        public SwitchCore.Peer current(Object s) { return current; }
        public int currentStatus(Object s) { return currentStatus; }
        public SwitchCore.Peer requested(Object s) { return requested; }
        public SwitchCore.Peer device(Object v) { return (SwitchCore.Peer) v; }
        public SwitchCore.Peer lookup(Object s, SwitchCore.Peer t) throws Exception {
            if (throwOnLookup) throw new RuntimeException("lookup");
            return lookupPeer != null ? lookupPeer : t;
        }
        public boolean paired(Object s, SwitchCore.Peer t) throws Exception {
            if (throwOnPaired) throw new RuntimeException("paired");
            if (onPaired != null) {
                Runnable hook = onPaired;
                onPaired = null;
                hook.run();
            }
            return paired;
        }
        public Object callbackOwner(Object c) { return service; }
        public Object handlerOwner(Object h) { return service; }
        public boolean enqueue(Object s, Message m, long d) {
            Runnable hook = onEnqueue; onEnqueue = null;
            if (hook != null) hook.run();
            queue.add(m); delays.add(d); return true;
        }
        public void remove(Object s, Object token) {
            for (int i = queue.size() - 1; i >= 0; i--) {
                if (queue.get(i).obj == token) { queue.remove(i); delays.remove(i); }
            }
        }
        public boolean logEnabled() { return recording; }
        public boolean endProtocol(Object s, SwitchCore.Peer p) throws Exception {
            if (endProtocolMode < 0) throw new RuntimeException("remote");
            if (endProtocolMode == 0) return false;
            endCalls++; lastEnded = p; return true;
        }
        public int[] oemRecord(Object s, SwitchCore.Peer p) { return records.get(p.address); }
        public boolean dropTimeout(Object s, String a) {
            if (!dropTimeoutResult) return false;
            Runnable hook=duringDrop; duringDrop=null;
            if (hook!=null) hook.run();
            hasTimer4 = false; return true;
        }
        public void showActiveAa(Object s) { aaShows++; }
        public int switchKeep() { return switchKeep; }
        public void showActiveCp(Object s) { cpShows++; }
        public void requestSpp(Object s, SwitchCore.Peer p) throws Exception {
            sppCalls++;
            if (throwOnSpp) throw new RuntimeException("spp");
        }
        boolean reselectOnStop;
        public boolean cpStopping() {
            if(reselectOnStop) { reselectOnStop=false;DanpungPendingSwitch.selectionStart(service); }
            if (onStopRead!=null) { Runnable h=onStopRead; onStopRead=null; h.run(); }
            return cpStopping;
        }

        public int holders(Object s) { return holdersMask; }
        public int gpmStatus(Object s) {
            Runnable hook=onGpm;onGpm=null;
            if(hook!=null)hook.run();
            return gpmStatus;
        }
        public int gpmMode(Object s) { return gpmMode; }
        public int caller() { return 1; }
        public int[] front(Object s) { extraReads++; return new int[]{0, 0}; }
        public int hfp(Object s, String c, String a) { extraReads++; return 0; }
        public int reason(Object s) { return 0; }
        public int timers(Object s) { extraReads++; return hasTimer4 ? 1 : 0; }
        public int btcmSppAction(Object s, String a) { return btcmAction; }
        Runnable onWired;
        public int wiredCp(Object s) {
            if(onWired!=null) {Runnable cb=onWired;onWired=null;cb.run();}
            return wiredCpFlag;
        }

        Message popLast() {
            int idx = queue.size() - 1;
            delays.remove(idx);
            return queue.remove(idx);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("defer-selection")) {
            testDeferDuringSelection();
            System.out.println("GPM selection handoff 20 trials");
            return;
        }
        if (args.length == 1 && args[0].equals("version-guard")) {
            testVersionHandoverDuringProbe();
            System.out.println("Version guard at retry and cleanup: 18 trials");
            return;
        }
        if (args.length == 1 && args[0].equals("no-native")) {
            testMissingLibrary();
            System.out.println("Missing wireless JNI cannot grant AP continuation or tracked timeout cancellation");
            return;
        }
        for(int n=0;n<256;n++) {
            boolean[] f=new boolean[8];
            for(int i=0;i<f.length;i++) f[i]=(n&(1<<i))!=0;
            if(WirelessPolicy.bits(f)!=n)throw new AssertionError("flags array");
            if(WirelessPolicy.bits(f[0],f[1])!=(n&3))throw new AssertionError("flags 2");
            if(WirelessPolicy.bits(f[0],f[1],f[2])!=(n&7))throw new AssertionError("flags 3");
            if(WirelessPolicy.bits(f[0],f[1],f[2],f[3])!=(n&15))throw new AssertionError("flags 4");
            if(WirelessPolicy.bits(f[0],f[1],f[2],f[3],f[4])!=(n&31))throw new AssertionError("flags 5");
            if(WirelessPolicy.bits(f[0],f[1],f[2],f[3],f[4],f[5])!=(n&63))throw new AssertionError("flags 6");
            if(WirelessPolicy.bits(f[0],f[1],f[2],f[3],f[4],f[5],f[6])!=(n&127))throw new AssertionError("flags 7");
            if(WirelessPolicy.bits(f[0],f[1],f[2],f[3],f[4],f[5],f[6],f[7])!=(n&255))throw new AssertionError("flags 8");
        }
        testExistingApAndGpm();
        testDeferDeadlineAtDispatch();
        testDeferDuringSelection();
        testPhoneStartAfterDisconnect();
        testAaVersionStaleSelectedPeerAndAaver();
        testVersionProbeAndReselectionAbort();
        testVersionHandoverDuringProbe();
        testQueueInterleave();
        testPhoneProjectionSwitch();
        testFreshBondReceiveOrder();
        runSwitchMatrix(null);
        testReselection();
        testHandoverRaces();
        ExistingApReadyRaceTest.runAll();
        BuiltInApTest.runAll();
        System.out.println("WirelessSwitchRegressionTest " + checks + "/" + checks
                + " builtin_ap=" + BuiltInApTest.checks + " parity=" + (BuiltInApTest.parityChecked ? "startsession" : "table")
                + " switch_matrix=64");
    }

    interface MatrixObserver {
        void attach(Object service);
        void detach();
    }

    static void testMissingLibrary() {
        FakeSwitchEnv e = new FakeSwitchEnv();
        SwitchFixture.useRuntime(e);
        SwitchFixture.useProbe(e);
        e.current = CP1;
        e.currentStatus = 3;
        e.holdersMask = 1;
        Message timer = Message.obtain();
        timer.what = 4;
        timer.obj = AA1.address;
        DanpungPendingSwitch.queued(e.service, timer);
        DanpungPendingSwitch.selectionStart(e.service);
        check("no-native-no-skip", !DanpungPendingSwitch.selected(e.service, AA1, AA1.address));
        check("no-native-foreign-final", !DanpungPendingSwitch.allowFinalTimeoutCancel(e.service, CP1.address, 1));
        check("no-native-no-tracked-final", !DanpungPendingSwitch.allowFinalTimeoutCancel(e.service, AA1.address, 2));
        DanpungPendingSwitch.apWaitSet(e.service, AA1.address, true, true);
        check("no-native-ap-retired", !DanpungPendingSwitch.apWaitConsume(e.service, AA1.address, 0));
        check("no-native-ap-connect", !DanpungPendingSwitch.apReadyConnect(0, false));
        check("no-native-ap-once", !DanpungPendingSwitch.apWaitConsume(e.service, AA1.address, 0));
        DanpungPendingSwitch.apWaitSet(e.service, AA1.address, true, true);
        DanpungPendingSwitch.selectionStart(e.service);
        check("no-native-new-selection", !DanpungPendingSwitch.apWaitConsume(e.service, AA1.address, 0));
        check("no-native-no-effect", e.queue.isEmpty() && e.endCalls == 0 && e.sppCalls == 0);
        check("no-native-no-authorization", SwitchCore.freshTakeover(CP1, 3, CP1.address, 1, 2, false,
                AA1, 0, 3, 6) < 0);
    }

    static void testHandoverRaces() {
        final FakeSwitchEnv e = new FakeSwitchEnv();
        SwitchFixture.useRuntime(e);
        SwitchFixture.useProbe(e);
        e.current = CP1;
        e.currentStatus = 3;
        e.holdersMask = 1;
        e.recording = true;
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        DanpungPendingSwitch.selectionStart(e.service);
        DanpungPendingSwitch.selected(e.service, AA1, AA1.address);
        e.recording = false;
        DanpungPendingSwitch.apWaitSet(e.service, AA1.address, false, false);
        DanpungPendingSwitch.destroyed(new Object());
        boolean retained = DanpungPendingSwitch.apWaitConsume(e.service, AA1.address, 0);
        boolean replay = DanpungPendingSwitch.apWaitConsume(e.service, AA1.address, 0);
        e.onUser = new Runnable() {
            public void run() { DanpungPendingSwitch.selectionStart(e.service); }
        };
        DanpungPendingSwitch.apWaitSet(e.service, AA1.address, true, true);
        boolean stale = DanpungPendingSwitch.apWaitConsume(e.service, AA1.address, 0);
        DanpungPendingSwitch.selectionStart(e.service);
        DanpungPendingSwitch.selected(e.service, AA1, AA1.address);
        e.onEnqueue = new Runnable() {
            public void run() { DanpungPendingSwitch.selectionStart(e.service); }
        };
        DanpungPendingSwitch.sppRequest(e.service, AA1.address, 0);
        System.out.println("handover old_owner_retained=" + retained + " duplicate=" + replay
                + " stale=" + stale + " orphan_spp=" + e.queue.size() + " diagnostic_reads=" + e.extraReads);
        check("replacement-owner-keeps-wait", retained);
        check("no-double-ap-resume", !replay);
        check("reselection-during-user-read", !stale);
        check("no-orphan-spp-after-reentrant-enqueue", e.queue.isEmpty());
        check("no-additional-front-hfp-timer-queries", e.extraReads == 0);
        Message first = Message.obtain(), second = Message.obtain(), last = Message.obtain(), unknown = Message.obtain();
        first.what = second.what = last.what = unknown.what = 4;
        first.obj = new String(AA1.address);
        second.obj = new String(CP1.address);
        last.obj = new String(AA1.address);
        unknown.obj = new String(AA1.address);
        DanpungPendingSwitch.queued(e.service, first);
        DanpungPendingSwitch.queued(e.service, second);
        DanpungPendingSwitch.queued(e.service, last);
        check("timeout-aba-replaced", !DanpungPendingSwitch.beforeMessage(e.handler, first));
        check("timeout-aba-other", !DanpungPendingSwitch.beforeMessage(e.handler, second));
        check("timeout-aba-current", DanpungPendingSwitch.beforeMessage(e.handler, last));
        check("timeout-aba-unknown", DanpungPendingSwitch.beforeMessage(e.handler, unknown));
        DanpungPendingSwitch.queued(e.service, first);
        check("timeout-aba-reused-token", DanpungPendingSwitch.beforeMessage(e.handler, first));
        SwitchFixture.useRuntime(null);
        SwitchFixture.useProbe(null);
    }

    /** PP의 순정 슬롯·종료·AP 복귀·활성 통지만 합성한다. 선택, 재예약, 임대 판정은 제품 코드로 실행한다. */
    static final class MatrixCase {
        final FakeSwitchEnv e = new FakeSwitchEnv(this);
        final FakeApRuntime ap = new FakeApRuntime();
        final List<String> commands = new ArrayList<String>();
        SwitchCore.Peer waiting;
        int wakes, accepted;

        void open(Radio radio, SwitchCore.Peer current, MatrixObserver observer) throws Exception {
            SwitchFixture.useRuntime(e);
            SwitchFixture.useProbe(e);
            if (observer != null) observer.attach(this);
            ApFixture.reset();
            ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
            FakePpHelper.reset(false, false);
            ApFixture.install(ap, 2);
            DanpungExistingAp.attachPp(this);
            ProviderCore provider = new ProviderCore(radio, ap, 100);
            for (long now : new long[]{1000, 3000, 6000, 7000}) {
                e.now = ap.now = now;
                ProviderCore.Snapshot s = provider.refresh();
                int expected = radio.external == null ? ProviderCore.BUILTIN_PRESENT
                        : now < 7000 ? ProviderCore.TRANSITION : ProviderCore.READY;
                check("matrix-discovery-" + radio + "-" + now, s.status == expected);
                ap.discovery = s.discovery();
                ByteArrayOutputStream wire = new ByteArrayOutputStream();
                ProviderCore.write(s, new DataOutputStream(wire));
                ap.next = ApLease.read(new ByteArrayInputStream(wire.toByteArray()), 0, now);
                ExistingApClient.pollOnce();
                ap.drain();
            }
            ApLease live = ExistingApClient.current();
            check("matrix-route-" + radio, radio.external == null
                    ? live == null && DanpungExistingAp.ppMode() == -1
                    : live != null && radio.external.equals(live.iface) && DanpungExistingAp.ppMode() == 2);
            active(current);
        }
        void close(MatrixObserver observer) {
            if (observer != null) observer.detach();
            DanpungExistingAp.detach(this);
            ApFixture.reset();
            SwitchFixture.useRuntime(null);
            SwitchFixture.useProbe(null);
        }
        void active(SwitchCore.Peer phone) {
            e.current = phone;
            e.currentStatus = 3;
            e.holdersMask = phone.type;
            e.gpmStatus = phone.type == 2 ? 6 : 0;
            e.records.put(phone.address, new int[]{3, 1});
            DanpungPendingSwitch.status(e.callback, phone, 3);
        }
        boolean tap(SwitchCore.Peer phone) {
            Message timeout = Message.obtain();
            timeout.what = 4;
            timeout.obj = new String(phone.address);
            e.hasTimer4 = true;
            DanpungPendingSwitch.queued(this, timeout);
            DanpungPendingSwitch.selectionStart(this);
            boolean shown = DanpungPendingSwitch.selected(this, phone, (String)timeout.obj);
            if (!shown) e.requested = phone;
            return shown;
        }
        // 순정 what=0의 첫 실행이 busy인 경로를 재생해 실제 생성된 재예약의 대상과 횟수를 확인한다.
        Message retry(SwitchCore.Peer from, SwitchCore.Peer to, String name) {
            Message stock = Message.obtain();
            stock.what = 0;
            stock.obj = to.messageText();
            SwitchCore.Peer third = from.type == 1 ? (to == AA1 ? AA2 : AA1) : (to == CP1 ? CP2 : CP1);
            DanpungPendingSwitch.endScheduled(e.callback, third, 4, stock);
            DanpungPendingSwitch.busy(this, to.address, to.serial);
            check(name + "-foreign-end", e.queue.isEmpty() && e.endCalls == 0);
            e.current = EMPTY;
            e.currentStatus = e.holdersMask = e.gpmStatus = 0;
            e.records.put(from.address, new int[]{0, 1});
            DanpungPendingSwitch.status(e.callback, from, 4);
            DanpungPendingSwitch.endScheduled(e.callback, from, 4, stock);
            DanpungPendingSwitch.queued(this, stock);
            check(name + "-stock", DanpungPendingSwitch.beforeMessage(e.handler, stock));
            DanpungPendingSwitch.busy(this, to.address, to.serial);
            DanpungPendingSwitch.busy(this, to.address, to.serial);
            check(name + "-single-retry", e.queue.size() == 1 && e.delays.get(0) == SwitchCore.RETRY_DELAY_MS);
            Message retry = e.popLast();
            check(name + "-target", retry.what == 0 && to.messageText().equals(retry.obj));
            commands.add("retry-" + to.serial + "-" + SwitchCore.RETRY_DELAY_MS);
            return retry;
        }
        void awaitAp(SwitchCore.Peer phone) {
            waiting = phone;
            DanpungPendingSwitch.apWaitSet(this, phone.address, true, false);
            FakePpHelper.k(this);
            if (FakePpHelper.connectivityActive) dg(); // 순정 위임 이후의 AP 준비 통지
        }
        public void dg() {
            wakes++;
            if (waiting != null && DanpungPendingSwitch.apWaitConsume(this, waiting.address, e.user)) {
                accepted++;
                commands.add("ready-" + waiting.serial);
            }
            waiting = null;
            DanpungPendingSwitch.apWaitSet(this, null, false, false);
        }
    }

    static List<String> runSwitchMatrix(MatrixObserver observer) throws Exception {
        List<String> trace = new ArrayList<String>();
        SwitchCore.Peer[] phones = {CP1, CP2, AA1, AA2};
        int same = 0, sibling = 0, cross = 0;
        for (Radio radio : Radio.values()) for (SwitchCore.Peer from : phones) for (SwitchCore.Peer to : phones) {
            MatrixCase c = new MatrixCase();
            FakeSwitchEnv e = c.e;
            String name = radio + "-" + from.serial + "-" + to.serial;
            try {
                c.open(radio, from, observer);
                ApLease lease = ExistingApClient.current();
                boolean shown = c.tap(to);
                check(name + "-selection", shown == (from == to) && e.queue.isEmpty());
                if (shown) {
                    same++;
                    check(name + "-screen", !e.hasTimer4 && e.cpShows + e.aaShows == 1
                            && (to.type == 1 ? e.cpShows : e.aaShows) == 1 && FakePpHelper.ops.isEmpty());
                    c.commands.add("show-" + to.serial);
                } else {
                    if (from.type == to.type) sibling++; else cross++;
                    Message m = c.retry(from, to, name);
                    c.ap.now = e.now += SwitchCore.RETRY_DELAY_MS;
                    check(name + "-deliver-once", DanpungPendingSwitch.beforeMessage(e.handler, m)
                            && !DanpungPendingSwitch.beforeMessage(e.handler, m));
                    c.awaitAp(to);
                    c.ap.drain();
                    check(name + "-resume", c.wakes == 1 && c.accepted == 1 && e.cpShows + e.aaShows == 0
                            && FakePpHelper.ops.equals(Collections.singletonList(lease == null ? "k:on" : "k:skipped")));
                    DanpungPendingSwitch.idleDispatch(c, to.address, to.serial);
                    DanpungPendingSwitch.connectDelegated(c, to.type, to.address, to.serial, to.transfer);
                    c.active(to);
                    DanpungPendingSwitch.status(e.callback, from, 4);
                    DanpungPendingSwitch.status(e.callback, to, 3);
                }
                check(name + "-quiet", e.queue.isEmpty() && e.sppCalls == 0 && e.endCalls == 0
                        && c.ap.posted.isEmpty() && ExistingApClient.current() == lease);
                trace.add(name + " " + c.commands + " " + FakePpHelper.ops);
            } finally { c.close(observer); }
        }
        check("matrix-count", same == 16 && sibling == 16 && cross == 32);
        return trace;
    }

    /** 첫 A의 재예약은 이미 큐에서 꺼냈다. B의 AP 복귀와 A 재선택의 순서를 바꿔도 옛 실행 권한은 사라진다. */
    static void testReselection() throws Exception {
        for (SwitchCore.Peer a : new SwitchCore.Peer[]{CP1, AA1}) for (boolean readyFirst : new boolean[]{false, true}) {
            SwitchCore.Peer b = a == CP1 ? CP2 : AA2;
            SwitchCore.Peer previous = a == CP1 ? AA1 : CP1;
            String name = "aba-" + a.serial + "-" + readyFirst;
            MatrixCase c = new MatrixCase();
            FakeSwitchEnv e = c.e;
            try {
                c.open(Radio.GRT, previous, null);
                ApLease old = ExistingApClient.current();
                check(name + "-first", !c.tap(a));
                Message first = c.retry(previous, a, name);
                c.active(previous);
                check(name + "-second", !c.tap(b));
                c.ap.discovery = "1;8;101;1;0";
                ExistingApClient.pollOnce();
                c.awaitAp(b);
                check(name + "-pending", c.wakes == 0 && !ExistingApClient.current(old));
                c.ap.now = e.now += 100;
                if (readyFirst) c.ap.setReady(101, 2, e.now, e.now + 3000, 5180, 36);
                check(name + "-reselect", !c.tap(a));
                if (!readyFirst) c.ap.setReady(101, 2, e.now, e.now + 3000, 5180, 36);
                c.ap.drain();
                check(name + "-old-ready", c.wakes == 1 && c.accepted == 0 && !ExistingApClient.current(old));
                check(name + "-foreign-final", !DanpungPendingSwitch.allowFinalTimeoutCancel(c, b.address, b.type));
                Message latest = c.retry(previous, a, name);
                c.ap.now = e.now += SwitchCore.RETRY_DELAY_MS;
                check(name + "-same-peer-old-token", !DanpungPendingSwitch.beforeMessage(e.handler, first));
                check(name + "-new-token", DanpungPendingSwitch.beforeMessage(e.handler, latest)
                        && !DanpungPendingSwitch.beforeMessage(e.handler, latest));
                c.awaitAp(a);
                c.ap.drain();
                check(name + "-current-ready", c.wakes == 2 && c.accepted == 1 && e.queue.isEmpty()
                        && e.sppCalls == 0 && e.endCalls == 0 && DanpungPendingSwitch.allowFinalTimeoutCancel(c, a.address, a.type));
            } finally { c.close(null); }
        }
    }

    /** Live wireless AA of AA1 (holders 2, GPM 6, OEM record 2) with no CarPlay holder yet. */
    static FakeSwitchEnv freshBondEnv() {
        FakeSwitchEnv e = new FakeSwitchEnv();
        SwitchFixture.useRuntime(e);
        SwitchFixture.useProbe(e);
        e.holdersMask = 2; e.gpmStatus = 6; e.gpmMode = 2;
        e.records.put(AA1.address, new int[]{2, 1});
        e.records.put(CP1.address, new int[]{2, 0});
        DanpungPendingSwitch.status(e.callback, AA1, 3);
        return e;
    }

    /**
     * R2 P1-1B: HKMC_DiPO's wireless CarPlay status 3 and PhoneProjection's BONDING -> BONDED broadcast of the iPhone
     * paired just now may arrive in either order. The later arrival ends the other phone's live AA exactly once.
     */
    static void testFreshBondReceiveOrder() {
        final int bonded = DanpungPendingSwitch.BOND_BONDED, bonding = DanpungPendingSwitch.BOND_BONDING;
        // Normal order: bond, then status 3.
        FakeSwitchEnv e = freshBondEnv();
        DanpungPendingSwitch.bondChanged(CP1.address, bonded, bonding, e.now);
        e.now += 15000L;
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        check("fb-bond-then-status3-ends-aa-once", e.endCalls == 1 && e.lastEnded.same(AA1));
        e.now += 200L;
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        check("fb-bond-then-status3-rereport-no-second-end", e.endCalls == 1);

        // Both at once: the bond time was read just before the status parked under the lock.
        e = freshBondEnv();
        long bondStamp = e.now;
        e.now += 5L;
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        DanpungPendingSwitch.bondChanged(CP1.address, bonded, bonding, bondStamp);
        check("fb-simultaneous-skewed-stamp-ends-aa-once", e.endCalls == 1 && e.lastEnded.same(AA1));

        // Reversed order: status 3 first is parked, the bond 300 ms later ends the AA once.
        e = freshBondEnv();
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        check("fb-status3-before-bond-parks", e.endCalls == 0);
        e.now += 300L;
        DanpungPendingSwitch.bondChanged(CP1.address, bonded, bonding, e.now);
        check("fb-status3-then-bond-ends-aa-once", e.endCalls == 1 && e.lastEnded.same(AA1));
        e.now += 200L;
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        check("fb-status3-then-bond-rereport-no-second-end", e.endCalls == 1);

        // The parked CarPlay ended before the bond arrived: nothing to take over.
        e = freshBondEnv();
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        e.now += 100L;
        DanpungPendingSwitch.status(e.callback, CP1, 4);
        e.now += 100L;
        DanpungPendingSwitch.bondChanged(CP1.address, bonded, bonding, e.now);
        check("fb-cp-ended-before-bond-keeps-aa", e.endCalls == 0);

        // Another device paired just now (earbuds) never releases a parked iPhone's status.
        e = freshBondEnv();
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        e.now += 100L;
        DanpungPendingSwitch.bondChanged(CP2.address, bonded, bonding, e.now);
        check("fb-other-address-bond-keeps-aa", e.endCalls == 0);
        // A background reconnect of an already bonded phone (no BONDING) does not either.
        DanpungPendingSwitch.bondChanged(CP1.address, bonded, DanpungPendingSwitch.BOND_NONE, e.now);
        check("fb-existing-phone-bond-keeps-aa", e.endCalls == 0);

        // An already paired iPhone's status 3 long before an unrelated re-pair is outside the order window.
        e = freshBondEnv();
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        e.now += SwitchCore.FRESH_ORDER_MS + 1L;
        DanpungPendingSwitch.bondChanged(CP1.address, bonded, bonding, e.now);
        check("fb-stale-parked-status-keeps-aa", e.endCalls == 0);

        // Unpairing the parked phone drops its parked status.
        e = freshBondEnv();
        DanpungPendingSwitch.status(e.callback, CP1, 3);
        DanpungPendingSwitch.bondChanged(CP1.address, DanpungPendingSwitch.BOND_NONE, bonded, e.now);
        e.now += 100L;
        DanpungPendingSwitch.bondChanged(CP1.address, bonded, bonding, e.now);
        check("fb-unpaired-parked-status-dropped", e.endCalls == 0);

        // Pure predicates.
        check("fb-park-only-wireless-cp-status3-without-own-bond",
                SwitchCore.parkEarlyCp(CP1, 3, null) && SwitchCore.parkEarlyCp(CP1, 3, CP2.address)
                && !SwitchCore.parkEarlyCp(CP1, 3, CP1.address) && !SwitchCore.parkEarlyCp(CP1, 2, null)
                && !SwitchCore.parkEarlyCp(AA1, 3, null) && !SwitchCore.parkEarlyCp(WIRED_CP, 3, null));
        check("fb-late-bond-window",
                SwitchCore.freshLateBond(CP1, 1000L, CP1.address.toLowerCase(), 1000L)
                && SwitchCore.freshLateBond(CP1, 1000L, CP1.address, 1000L + SwitchCore.FRESH_ORDER_MS)
                && !SwitchCore.freshLateBond(CP1, 1000L, CP1.address, 1001L + SwitchCore.FRESH_ORDER_MS)
                && SwitchCore.freshLateBond(CP1, 1000L, CP1.address, 999L)
                && !SwitchCore.freshLateBond(CP1, 1000L + SwitchCore.FRESH_ORDER_MS + 1L, CP1.address, 1000L)
                && !SwitchCore.freshLateBond(CP1, 1000L, CP2.address, 1000L)
                && !SwitchCore.freshLateBond(null, 1000L, CP1.address, 1000L)
                && !SwitchCore.freshLateBond(CP1, -1L, CP1.address, 1000L));
        SwitchFixture.useRuntime(new FakeSwitchEnv());
    }

    static void testPhoneStartAfterDisconnect() throws Exception {
        // Reproduce phone StartRequest -> successful SPP response -> service start.
        // The outer frame completes only AFTER the service start has been issued.
        for (int i = 0; i <= 24; i++) {
            FakeApRuntime rt = new FakeApRuntime();
            ApFixture.reset();
            ApFixture.install(rt, 1);
            final FakeExplorer ex = new FakeExplorer();
            ex.mService.mWirelessExplorer = ex;
            DanpungExistingAp.attachGpm(ex.mService);
            ex.mALConnectedThread.put("A", new FakeSpp(i == 24 ? "B" : "A"));
            if (i == 1) ex.selected = "A";
            if (i == 2) ex.selected = "B";
            if (i == 3) ex.mService.mConnectionManager.mWirelessSession = new Object();
            if (i == 4) ex.mService.mode = 1;
            if (i == 5) ex.mDipoManager.stat = 1;
            if (i == 6) ex.mService.waiting = true;
            if (i == 7) ex.mService.reset = 0;
            if (i == 8) ex.mService.fail = true;
            if (i == 9) ex.connected = "B";
            if (i == 19) ex.mService.mWifiTransport = new Object();
            if (i == 20) ex.mALConnectedThread.put("B", new Object());
            if (i == 21) ex.mService.mWirelessExplorer = new Object();
            if (i == 22) ex.mDoCancelProcess = true;
            if (i == 23) ex.mDipoManager.fail = true;
            final int test = i;
            Runnable request = new Runnable() {
                public void run() {
                    if (test != 10) DanpungExistingAp.aaSendBegin(ex, "A", 4);
                    DanpungExistingAp.aaSendBegin(ex, "A", 3);
                    if (test != 11) {
                        DanpungExistingAp.aaSppWriteAttempt("A");
                        DanpungExistingAp.aaSppWriteResult("A", test != 12);
                    }
                    if (test == 13) DanpungExistingAp.aaCancel(ex, true);
                    if (test == 14) ex.mALConnectedThread.put("A", new FakeSpp("A"));
                    if (test == 15) ex.mEnabledWireless = false;
                    if (test == 16) DanpungExistingAp.detach(ex.mService);
                    if (test == 17) ex.selected = "B";
                    DanpungExistingAp.aaSendWritten(ex, "A");
                    // Service detach clears both frames, even after a successful write.
                    boolean sent = test != 12 && test != 16;
                    check("phone-response-write-" + test, DanpungExistingAp.aaSendSuccess(ex, "A", 3) == sent);
                    if (test < 2) check("phone-service-ready-" + test, ex.mService.getWirelessConnectStatus() == 2);
                    if (test != 10) check("phone-request-write-" + test, DanpungExistingAp.aaSendSuccess(ex, "A", 4) == sent);
                }
            };
            if (i == 18) {
                java.util.concurrent.FutureTask<Void> bg = new java.util.concurrent.FutureTask<Void>(request, null);
                new Thread(bg).start();
                bg.get(5, java.util.concurrent.TimeUnit.SECONDS);
            } else request.run();
            if (i < 2) {
                check("phone-start-prepared-before-service-" + i, ex.mService.getWirelessConnectStatus() == 2);
                request.run();
            }
            check("phone-start-only-missing-session-" + i, ex.prepared == (i < 2 ? 1 : 0));
            check("phone-start-no-vehicle-retry-" + i, ex.calls.isEmpty() && ex.disconnects.isEmpty());
            DanpungExistingAp.detach(ex.mService);
        }
        ApFixture.reset();
    }

    static void testDeferDuringSelection() throws Exception {
        StringBuilder failures=new StringBuilder();
        for(int k:new int[]{1,2,4,5})for(int n=0;n<=4;n++){
            final int change=n;
            final FakeApRuntime rt=new FakeApRuntime();
            final Object first=new Object(),second=new Object();
            final FakeExplorer ex=new FakeExplorer();
            ex.selected="A";
            ex.mALConnectedThread.put("A",new Object());
            rt.now=1000L;rt.discovery="1;8;7;1;0";
            ApFixture.reset();ApFixture.install(rt,1);
            DanpungExistingAp.attachGpm(first);
            ExistingApClient.pollOnce();
            ex.afterSelection=new Runnable(){public void run(){
                if(change==1)DanpungExistingAp.aaCancel(ex,true);
                if(change==2)DanpungExistingAp.attachGpm(second);
                if(change==3)try{rt.setReady(7,2,rt.now,rt.now+3000L,5220,44);}
                    catch(Exception failure){throw new AssertionError(failure);}
                if(change==4)ex.mDoCancelProcess=true;
            }};
            boolean defer=k==4?DanpungExistingAp.aaDeferVersion(ex,"A",false):
                    k==1?DanpungExistingAp.aaDeferInfo(ex,"A"):k==2?DanpungExistingAp.aaDeferStart(ex,"A"):
                    DanpungExistingAp.aaDeferRequest(ex,"A");
            ex.mDoCancelProcess=false;
            if(change!=3)rt.setReady(7,2,rt.now,rt.now+3000L,5220,44);
            rt.drain();
            int wanted=change==0||change==3?1:0;
            if(!defer||ex.afterSelection!=null||ex.calls.size()!=wanted)
                failures.append(" k").append(k).append("c").append(change).append(" got=").append(ex.calls.size());
            DanpungExistingAp.detach(change==2?second:first);
        }
        check("pending AP reservation overlapped selection:"+failures,failures.length()==0);
        ApFixture.reset();
    }

    static void testDeferDeadlineAtDispatch() throws Exception {
        for (final int elapsed:new int[]{9999,10000,10001}) {
            final FakeApRuntime rt=new FakeApRuntime();
            Object svc=new Object();
            ApFixture.reset();
            ApFixture.install(rt,1);
            DanpungExistingAp.attachGpm(svc);
            FakeExplorer ex=new FakeExplorer();
            ex.mALConnectedThread.put("A",new Object());
            rt.now=1000L;
            rt.discovery="1;8;7;1;0";
            ExistingApClient.pollOnce();
            check("GPM-defer-for-slow-getter",DanpungExistingAp.aaDeferVersion(ex,"A",false));
            rt.now=10999L;
            rt.setReady(7,2,10999L,13999L,5220,44);
            ex.afterSelection=new Runnable() {public void run(){rt.now=1000L+elapsed;}};
            rt.drain();
            check("GPM-late-getter-"+elapsed+"-sent="+ex.calls.size(),
                    ex.afterSelection==null && ex.calls.size()==(elapsed<=10000?1:0));
            DanpungExistingAp.detach(svc);
        }
        ApFixture.reset();
    }

    static void testExistingApAndGpm() throws Exception {
        // #4, #16, #43, #47, #56, #57, #21, #17, #48, obs B
        FakeApRuntime rt = new FakeApRuntime();
        Object svc1 = new Object();
        ApFixture.reset();
        ApFixture.install(rt, 1);
        DanpungExistingAp.attachGpm(svc1);

        // #4 & #16: two different peers + options preserved; lease flap does not wipe AA_PENDING; original deadline kept.
        FakeExplorer ex = new FakeExplorer();
        Object connA = new Object(), connB = new Object();
        ex.mALConnectedThread.put("A", connA);
        ex.mALConnectedThread.put("B", connB);
        rt.now = 1000L;
        rt.discovery = "1;8;7;1;0"; // TRANSITION -> EXTERNAL_PENDING
        ExistingApClient.pollOnce();
        check("ap4-defer-A-v-false", DanpungExistingAp.aaDeferVersion(ex, "A", false));
        check("ap4-defer-B-v-false", DanpungExistingAp.aaDeferVersion(ex, "B", false));
        check("ap4-defer-A-v-true", DanpungExistingAp.aaDeferVersion(ex, "A", true));
        // Duplicate exact key at t=5000 must merge without resetting deadline.
        rt.now = 5000L;
        check("ap16-dedup-A-v-false", DanpungExistingAp.aaDeferVersion(ex, "A", false));

        // Transition READY at t=6000, then flap back to PENDING before main queue drains (#16).
        rt.now = 6000L;
        rt.setReady(7, 2, 6000L, 9000L, 5220, 44);
        rt.discovery = "1;8;7;3;0";
        ExistingApClient.pollOnce();
        rt.drain(); // must NOT drop pending items when AP flapped back to PENDING
        check("ap16-flap-preserves-pending-0-calls", ex.calls.isEmpty());

        // Now READY again at t=7000 -> all 3 distinct items replay 1x!
        rt.now = 7000L;
        rt.setReady(7, 4, 7000L, 10000L, 5220, 44);
        rt.drain();
        check("ap4-all-3-distinct-replayed", ex.calls.size() == 3
                && ex.calls.contains("ver:A:false") && ex.calls.contains("ver:B:false") && ex.calls.contains("ver:A:true"));
        ex.calls.clear();

        // #47: setCancelConnection(true) invalidates deferred items even after setCancelConnection(false).
        rt.now = 11000L;
        rt.discovery = "1;8;7;5;0";
        ExistingApClient.pollOnce();
        check("ap47-defer-before-cancel", DanpungExistingAp.aaDeferStart(ex, "A"));
        DanpungExistingAp.aaCancel(ex, true);
        DanpungExistingAp.aaCancel(ex, false);
        rt.now = 12000L;
        rt.setReady(7, 6, 12000L, 15000L, 5220, 44);
        rt.drain();
        check("ap47-cancelled-item-not-replayed", ex.calls.isEmpty());

        // #56: daemon restart (everExternal == true && status == 2 BUILTIN_UNKNOWN) holds request in EXTERNAL_PENDING!
        rt.now = 16000L;
        rt.discovery = "1;2;8;0;0"; // new epoch, BUILTIN_UNKNOWN
        ExistingApClient.pollOnce();
        check("ap56-reprobe-is-pending", ExistingApClient.state() == ExistingApClient.STATE_EXTERNAL_PENDING);
        check("ap56-holds-start-request", DanpungExistingAp.aaDeferStart(ex, "A"));
        rt.now = 21000L;
        rt.setReady(8, 2, 21000L, 24000L, 5220, 44);
        rt.drain();
        check("ap56-replays-after-reprobe-ready", ex.calls.size() == 1 && "start:A".equals(ex.calls.get(0)));
        ex.calls.clear();

        // #43: EXTERNAL_PENDING -> STOCK flushes pending items to stock path!
        rt.now = 25000L;
        rt.discovery = "1;8;8;3;0";
        ExistingApClient.pollOnce();
        check("ap43-defer-while-pending", DanpungExistingAp.aaDeferVersion(ex, "A", false));
        rt.now = 26000L;
        rt.discovery = "1;1;8;4;0"; // BUILTIN_PRESENT -> STATE_STOCK
        ExistingApClient.pollOnce();
        rt.drain();
        check("ap43-flushed-to-stock-once", ex.calls.size() == 1 && "ver:A:false".equals(ex.calls.get(0)));
        ex.calls.clear();

        // #21: Returning to stock preserves newly written stock credentials on CarWifiStub.
        FakeStub stockStub = new FakeStub();
        Object stockCred = new Object(), stockData = new Object();
        stockStub.mWifiCreds = stockCred;
        stockStub.mWifiInfoValue = stockData;
        DanpungExistingAp.aaTrackCredentials(stockStub);
        check("ap21-stock-creds-retained", stockStub.mWifiCreds == stockCred && stockStub.mWifiInfoValue == stockData);

        // #57: ExistingApClient.current(oldLease) rebinds to renewed live lease with same (epoch, gen) & Wi-Fi params.
        rt.now = 30000L;
        rt.setReady(9, 1, 30000L, 33000L, 5220, 44);
        ApLease firstLease = ExistingApClient.current();
        check("ap57-initial-lease", firstLease != null && firstLease.expires == 33000L);
        rt.now = 32000L;
        rt.setReady(9, 1, 32000L, 35000L, 5220, 44); // renewed same gen!
        rt.now = 32999L; check("ap57-rebind-2999", ExistingApClient.current(firstLease));
        rt.now = 33000L; check("ap57-rebind-3000", ExistingApClient.current(firstLease));
        rt.now = 33001L; check("ap57-rebind-3001", ExistingApClient.current(firstLease));
        rt.now = 35000L; check("ap57-live-expired-rejected", !ExistingApClient.current(firstLease));
        rt.now = 35100L;
        rt.setReady(9, 2, 35100L, 38100L, 5220, 44); // new gen!
        check("ap57-new-gen-rejected", !ExistingApClient.current(firstLease));

        // #48: Busy rejection (STATUS_PROJECTION_ALREADY_STARTED) bypasses defer/fill/guard without touching A's WifiData.
        rt.now = 40000L;
        rt.discovery = "1;4;9;3;0"; // GRT_STOPPED -> UNAVAILABLE
        ExistingApClient.pollOnce();
        Object aWifi = new Object();
        ex.mWifiDataValue = aWifi;
        ex.selected = "A";
        // mode != 0 with gpmStatus < 3 and cpStat <= 0 is NOT busy -> must defer, not drop (#48).
        ex.mService.mode = 2; ex.mService.status = 2; ex.mDipoManager.stat = 0;
        check("ap48-nonbusy-status-lt3-deferred", DanpungExistingAp.aaDeferRequest(ex, "B"));
        ex.mService.mode = 2; ex.mService.status = 3;
        check("ap48-busy-request-not-deferred", !DanpungExistingAp.aaDeferRequest(ex, "B"));
        check("ap48-busy-response-not-deferred", !DanpungExistingAp.aaDeferResponse(ex, "B", FakeStatus.STATUS_PROJECTION_ALREADY_STARTED));
        check("ap48-busy-fill-preserves-A-wifidata",
                DanpungExistingAp.aaFillResponse(ex, "B", FakeStatus.STATUS_PROJECTION_ALREADY_STARTED) && ex.mWifiDataValue == aWifi);
        check("ap48-busy-message-allowed", DanpungExistingAp.aaMessageAllowed());
        // Non-busy (STATUS_SUCCESS) while UNAVAILABLE is still blocked.
        check("ap48-success-still-blocked", DanpungExistingAp.aaDeferResponse(ex, "B", FakeStatus.STATUS_SUCCESS));
        check("ap48-next-send-not-leaked", !DanpungExistingAp.aaMessageAllowed());

        // #17: Nested reentrant send tracking (handleStartRequest -> sendStartResponse -> sendMessage)
        // and no SEND_STACK leak when an uncaught RuntimeException abandons a top-level frame.
        DanpungExistingAp.aaSendBegin(ex, "A", 4);
        DanpungExistingAp.aaSendBegin(ex, "A", 3);
        DanpungExistingAp.aaSendWritten(ex, "A");
        check("ap17-inner-written-true", DanpungExistingAp.aaSendSuccess(ex, "A", 3));
        check("ap17-outer-propagated-true", DanpungExistingAp.aaSendSuccess(ex, "A", 4));
        // Unwritten (blocked or mService==null or IOException): both inner and outer return false!
        DanpungExistingAp.aaSendBegin(ex, "A", 4);
        DanpungExistingAp.aaSendBegin(ex, "A", 3);
        check("ap17-inner-unwritten-false", !DanpungExistingAp.aaSendSuccess(ex, "A", 3));
        check("ap17-outer-unwritten-false", !DanpungExistingAp.aaSendSuccess(ex, "A", 4));
        // Simulated uncaught RuntimeException during sendStartRequestMessage (tag=2) must not leak into next call.
        DanpungExistingAp.aaSendBegin(ex, "A", 2);
        DanpungExistingAp.aaSendWritten(ex, "A");
        // (no aaSendSuccess/aaSendAbort called for abandoned tag=2)
        DanpungExistingAp.aaSendBegin(ex, "A", 1);
        check("ap17-abandoned-frame-not-chained", !DanpungExistingAp.aaSendSuccess(ex, "A", 1));
        check("ap17-stack-clean-after-top-pop", !DanpungExistingAp.aaSendSuccess(ex, "A", 2));

        // A second SPP write in the same send must not borrow the first write's receipt.
        for (int late=0; late<3; late++) {
            DanpungExistingAp.aaSendBegin(ex,"A",4);
            DanpungExistingAp.aaSendBegin(ex,"A",3);
            DanpungExistingAp.aaSppWriteAttempt("A");
            DanpungExistingAp.aaSppWriteResult("A",true);
            DanpungExistingAp.aaSendWritten(ex,"A");
            DanpungExistingAp.aaSppWriteAttempt("A");
            if(late>0)DanpungExistingAp.aaSppWriteResult("A",late==2);
            check("ap17-repeat-inner-"+late, !DanpungExistingAp.aaSendSuccess(ex,"A",3));
            check("ap17-repeat-outer-"+late, !DanpungExistingAp.aaSendSuccess(ex,"A",4));
        }

        // obs B: Service replacement clears stale pendingPp; expired ppDeadline checked on main queue.
        FakePpService pp1 = new FakePpService(), pp2 = new FakePpService();
        ApFixture.reset();
        ApFixture.install(rt, 2);
        DanpungExistingAp.attachPp(pp1);
        rt.now = 50000L;
        rt.discovery = "1;8;10;1;0";
        ExistingApClient.pollOnce();
        check("obsB-pp-turn-on-held", DanpungExistingAp.ppTurnOn());
        DanpungExistingAp.attachPp(pp2); // service replaced!
        rt.now = 51000L;
        rt.setReady(10, 2, 51000L, 54000L, 5220, 44);
        rt.drain();
        check("obsB-replaced-service-0-stale-dg", pp1.dgCalls == 0 && pp2.dgCalls == 0);
        // Expired ppDeadline checked on main queue drain.
        rt.now = 60000L;
        rt.discovery = "1;8;10;3;0";
        ExistingApClient.pollOnce();
        check("obsB-pp2-turn-on", DanpungExistingAp.ppTurnOn());
        rt.now = 65000L;
        rt.setReady(10, 4, 65000L, 68000L, 5220, 44);
        rt.now = 71000L; // past ppDeadline (70000) before main queue executes!
        rt.drain();
        check("obsB-expired-pp-not-dispatched", pp2.dgCalls == 0);

        // C2-07 (#43): PhoneProjection EXTERNAL_PENDING -> STOCK must invoke stock f.k(ctx) SoftAP startup
        // (turning off Hotspot first via f.l(ctx) if active) and call dg() directly ONLY when Connectivity AP was already ON.
        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        FakePpService ppStock = new FakePpService();
        ApFixture.install(rt, 2);
        DanpungExistingAp.attachPp(ppStock);
        // Case 1: SoftAP OFF (alreadyConn == false) -> calls f.k(ctx), keeps dg()=0 for WIFI_AP_STATE_CHANGED.
        FakePpHelper.reset(false, false);
        rt.now = 80000L; rt.discovery = "1;8;11;1;0"; ExistingApClient.pollOnce();
        check("c207-pp-off-held", DanpungExistingAp.ppTurnOn());
        rt.now = 82000L; rt.discovery = "1;1;11;2;0"; ExistingApClient.pollOnce();
        rt.drain();
        check("c207-pp-off-starts-stock-ap-no-premature-dg",
                FakePpHelper.connectivityActive && ppStock.dgCalls == 0
                        && FakePpHelper.ops.equals(java.util.Arrays.asList("b:HOTSPOT", "b:CONNECTIVITY", "k:on")));
        // Case 2: Hotspot active -> turns off Hotspot via f.l(ctx) BEFORE f.k(ctx), dg()=0.
        FakePpHelper.reset(true, false);
        rt.now = 85000L; rt.discovery = "1;8;11;3;0"; ExistingApClient.pollOnce();
        check("c207-pp-hotspot-held", DanpungExistingAp.ppTurnOn());
        rt.now = 86000L; rt.discovery = "1;1;11;4;0"; ExistingApClient.pollOnce();
        rt.drain();
        check("c207-pp-hotspot-off-then-on-no-dg",
                !FakePpHelper.hotspotActive && FakePpHelper.connectivityActive && ppStock.dgCalls == 0
                        && FakePpHelper.ops.equals(java.util.Arrays.asList("b:HOTSPOT", "l:off", "b:CONNECTIVITY", "k:on")));
        // Case 3: Connectivity AP already ON -> calls f.k(ctx) AND owner.dg() 1x!
        FakePpHelper.reset(false, true);
        rt.now = 90000L; rt.discovery = "1;8;11;5;0"; ExistingApClient.pollOnce();
        check("c207-pp-already-conn-held", DanpungExistingAp.ppTurnOn());
        rt.now = 91000L; rt.discovery = "1;1;11;6;0"; ExistingApClient.pollOnce();
        rt.drain();
        check("c207-pp-already-conn-calls-k-and-dg",
                ppStock.dgCalls == 1 && FakePpHelper.ops.equals(java.util.Arrays.asList("b:HOTSPOT", "b:CONNECTIVITY", "k:on")));
        // Case 4: signalPending(false) races into STATE_STOCK before main queue drains -> still runs stock f.k(ctx), not bare dg()!
        ppStock.dgCalls = 0; FakePpHelper.reset(false, false);
        rt.now = 95000L; rt.discovery = "1;8;11;7;0"; ExistingApClient.pollOnce();
        check("c207-pp-race-held", DanpungExistingAp.ppTurnOn());
        rt.now = 96000L; rt.setReady(11, 8, 96000L, 99000L, 5220, 44); // queues signalPending(false)
        rt.discovery = "1;1;11;9;0"; ExistingApClient.pollOnce(); // flips to STOCK before drain!
        rt.drain();
        check("c207-pp-race-into-stock-starts-ap-not-bare-dg",
                FakePpHelper.connectivityActive && ppStock.dgCalls == 0
                        && FakePpHelper.ops.equals(java.util.Arrays.asList("b:HOTSPOT", "b:CONNECTIVITY", "k:on")));
        // Case 5: STATE_UNAVAILABLE -> STATE_STOCK also starts stock SoftAP!
        FakePpHelper.reset(false, false);
        rt.now = 100000L; rt.discovery = "1;4;11;10;0"; ExistingApClient.pollOnce(); // everExternal==true -> UNAVAILABLE
        check("c207-pp-unavail-held", ExistingApClient.state() == ExistingApClient.STATE_UNAVAILABLE && DanpungExistingAp.ppTurnOn());
        rt.now = 101000L; rt.discovery = "1;1;11;11;0"; ExistingApClient.pollOnce(); // -> STOCK
        rt.drain();
        check("c207-pp-unavail-to-stock-starts-ap",
                FakePpHelper.connectivityActive && ppStock.dgCalls == 0
                        && FakePpHelper.ops.equals(java.util.Arrays.asList("b:HOTSPOT", "b:CONNECTIVITY", "k:on")));

        // C2-07 (#43): HKMC_DiPO (WHO_DIPO=4) EXTERNAL_PENDING -> STOCK and UNAVAILABLE -> STOCK re-invoke Bridge.ensureHotspot!
        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        Object dipo1 = new Object(), dipo2 = new Object();
        ApFixture.install(rt, 4);
        DanpungExistingAp.attachDipo(dipo1);
        FakeDipoBridge.reset();
        rt.now = 110000L; rt.discovery = "1;8;12;1;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipo1); // dipoOwn() == true -> held!
        check("c207-dipo-pending-skipped-once", FakeDipoBridge.skipped == 1 && FakeDipoBridge.started.isEmpty());
        rt.now = 112000L; rt.discovery = "1;1;12;2;0"; ExistingApClient.pollOnce(); // EXTERNAL_PENDING -> STOCK
        rt.drain();
        check("c207-dipo-pending-to-stock-starts-hotspot",
                FakeDipoBridge.started.size() == 1 && FakeDipoBridge.started.get(0) == dipo1);
        // EXTERNAL_PENDING -> EXTERNAL_READY consumed on main thread satisfies DiPO so later UNAVAILABLE -> STOCK does not spuriously fire!
        FakeDipoBridge.reset();
        rt.now = 115000L; rt.discovery = "1;8;12;3;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipo1);
        rt.now = 116000L; rt.setReady(12, 4, 116000L, 119000L, 5220, 44);
        rt.drain(); // main thread consumes EXTERNAL_READY
        rt.now = 117000L; rt.discovery = "1;4;12;5;0"; ExistingApClient.pollOnce(); // -> UNAVAILABLE
        rt.now = 118000L; rt.discovery = "1;1;12;6;0"; ExistingApClient.pollOnce(); // -> STOCK
        rt.drain();
        check("c207-dipo-ready-clears-pending-no-spurious-start", FakeDipoBridge.started.isEmpty());
        // Fresh request while UNAVAILABLE -> STOCK triggers Bridge.ensureHotspot 1x!
        FakeDipoBridge.reset();
        rt.now = 120000L; rt.discovery = "1;4;12;7;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipo1);
        check("c207-dipo-unavail-held", FakeDipoBridge.skipped == 1 && FakeDipoBridge.started.isEmpty());
        rt.now = 121000L; rt.discovery = "1;1;12;8;0"; ExistingApClient.pollOnce();
        rt.drain();
        check("c207-dipo-unavail-to-stock-starts-hotspot",
                FakeDipoBridge.started.size() == 1 && FakeDipoBridge.started.get(0) == dipo1);
        // Expired deadline and service replacement do NOT invoke ensureHotspot!
        FakeDipoBridge.reset();
        rt.now = 125000L; rt.discovery = "1;8;12;9;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipo1);
        DanpungExistingAp.attachDipo(dipo2); // service replaced!
        rt.now = 126000L; rt.discovery = "1;1;12;10;0"; ExistingApClient.pollOnce();
        rt.drain();
        check("c207-dipo-replaced-0-calls", FakeDipoBridge.started.isEmpty());
        rt.now = 130000L; rt.discovery = "1;8;12;11;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipo2);
        rt.now = 141000L; rt.discovery = "1;1;12;12;0"; ExistingApClient.pollOnce(); // past 10s deadline!
        rt.drain();
        check("c207-dipo-expired-0-calls", FakeDipoBridge.started.isEmpty());

        // Issue #4 (0.9.6-r3): local SPP write tracking + bounded 1x retry on sendVersionRequestMessage.
        {
            FakeApRuntime rtVer = new FakeApRuntime();
            Object gpmSvc = new Object();
            ApFixture.reset();
            ApFixture.install(rtVer, 1);
            DanpungExistingAp.attachGpm(gpmSvc);
            rtVer.now = 50000L;
            rtVer.discovery = "1;1;1;1;0"; // STATE_STOCK
            ExistingApClient.pollOnce();

            // 1. Missing aaSppWriteResult (e.g. mBluetoothExplorer==null / !isSupportWireless) counts as local failure -> 1 retry.
            FakeExplorer exVer = new FakeExplorer();
            exVer.mService.status = 2;
            Object c1 = new Object();
            exVer.mALConnectedThread.put("V1", c1);
            DanpungExistingAp.aaVersionBegin(exVer, "V1", false);
            DanpungExistingAp.aaSppWriteAttempt("V1");
            DanpungExistingAp.aaSendWritten(exVer, "V1");
            check("ver-no-result-is-false", !DanpungExistingAp.aaSendSuccess(exVer, "V1", 1));
            long startNs = System.nanoTime();
            while (System.nanoTime() - startNs < TimeUnit.MILLISECONDS.toNanos(1500L) && exVer.calls.isEmpty()) {
                rtVer.drain();
                if (!exVer.calls.isEmpty()) break;
                Thread.sleep(20L);
            }
            check("ver-no-result-retries-once", exVer.calls.size() == 1 && "ver:V1:false".equals(exVer.calls.get(0)));

            // 2. aaSendAbort after failed local write must NOT schedule a retry.
            exVer.calls.clear();
            exVer.mALConnectedThread.put("V2", new Object());
            DanpungExistingAp.aaVersionBegin(exVer, "V2", true);
            DanpungExistingAp.aaSppWriteAttempt("V2");
            DanpungExistingAp.aaSppWriteResult("V2", false);
            DanpungExistingAp.aaSendAbort(exVer, "V2", 1);
            Thread.sleep(220L);
            rtVer.drain();
            check("ver-abort-0-retries", exVer.calls.isEmpty());

            // 3. aaVersionAnswered BEFORE aaSendSuccess blocks retry immediately.
            exVer.mALConnectedThread.put("V3", new Object());
            DanpungExistingAp.aaVersionBegin(exVer, "V3", false);
            DanpungExistingAp.aaSppWriteAttempt("V3");
            DanpungExistingAp.aaSppWriteResult("V3", false);
            DanpungExistingAp.aaVersionAnswered(exVer, "V3");
            DanpungExistingAp.aaSendWritten(exVer, "V3");
            check("ver-preanswered-false", !DanpungExistingAp.aaSendSuccess(exVer, "V3", 1));
            Thread.sleep(220L);
            rtVer.drain();
            check("ver-preanswered-0-retries", exVer.calls.isEmpty());

            // 4. Service detach cancels pending version retry.
            exVer.mALConnectedThread.put("V4", new Object());
            DanpungExistingAp.aaVersionBegin(exVer, "V4", false);
            DanpungExistingAp.aaSppWriteAttempt("V4");
            DanpungExistingAp.aaSppWriteResult("V4", false);
            DanpungExistingAp.aaSendWritten(exVer, "V4");
            check("ver-detach-false", !DanpungExistingAp.aaSendSuccess(exVer, "V4", 1));
            DanpungExistingAp.detach(gpmSvc);
            Thread.sleep(220L);
            rtVer.drain();
            check("ver-detach-0-retries", exVer.calls.isEmpty());

            // 5. RetryProbe Case 1: connection swapped DURING 1st write -> 0 retries, 0 disconnects.
            ApFixture.reset();
            ApFixture.install(rtVer, 1);
            DanpungExistingAp.attachGpm(gpmSvc);
            rtVer.now = 50000L;
            rtVer.discovery = "1;1;1;1;0";
            ExistingApClient.pollOnce();
            FakeExplorer exP = new FakeExplorer();
            exP.mService.status = 2;
            exP.mALConnectedThread.put("P1", new Object());
            DanpungExistingAp.aaVersionBegin(exP, "P1", false);
            exP.mALConnectedThread.put("P1", new Object()); // replaced during write!
            DanpungExistingAp.aaSppWriteAttempt("P1");
            DanpungExistingAp.aaSppWriteResult("P1", false);
            DanpungExistingAp.aaSendWritten(exP, "P1");
            check("rp1-swap-during-write-false", !DanpungExistingAp.aaSendSuccess(exP, "P1", 1));
            Thread.sleep(220L);
            rtVer.drain();
            check("rp1-swap-during-write-0-retries", exP.calls.isEmpty() && exP.disconnects.isEmpty());

            // 6. RetryProbe Case 2: cancel + un-cancel DURING 1st write -> 0 retries.
            exP.mALConnectedThread.put("P2", new Object());
            DanpungExistingAp.aaVersionBegin(exP, "P2", false);
            DanpungExistingAp.aaCancel(exP, true);
            DanpungExistingAp.aaCancel(exP, false);
            DanpungExistingAp.aaSppWriteAttempt("P2");
            DanpungExistingAp.aaSppWriteResult("P2", false);
            DanpungExistingAp.aaSendWritten(exP, "P2");
            check("rp2-cancel-during-write-false", !DanpungExistingAp.aaSendSuccess(exP, "P2", 1));
            Thread.sleep(220L);
            rtVer.drain();
            check("rp2-cancel-during-write-0-retries", exP.calls.isEmpty() && exP.disconnects.isEmpty());

            // 7. RetryProbe Case 5: separate tag==1 write succeeds before 100ms retry fires -> suppresses armed retry (0 retries).
            Object c5 = new Object();
            exP.mALConnectedThread.put("P5", c5);
            DanpungExistingAp.aaVersionBegin(exP, "P5", false);
            DanpungExistingAp.aaSppWriteAttempt("P5");
            DanpungExistingAp.aaSppWriteResult("P5", false);
            DanpungExistingAp.aaSendWritten(exP, "P5");
            check("rp5-first-fail-false", !DanpungExistingAp.aaSendSuccess(exP, "P5", 1));
            // Separate successful version write on same connection before retry runs!
            DanpungExistingAp.aaVersionBegin(exP, "P5", false);
            DanpungExistingAp.aaSppWriteAttempt("P5");
            DanpungExistingAp.aaSppWriteResult("P5", true);
            DanpungExistingAp.aaSendWritten(exP, "P5");
            check("rp5-second-ok-true", DanpungExistingAp.aaSendSuccess(exP, "P5", 1));
            Thread.sleep(220L);
            rtVer.drain();
            check("rp5-later-success-suppresses-retry", exP.calls.isEmpty() && exP.disconnects.isEmpty());

            // 8. RetryProbe Case 6 / VersionProbe Case 7: clock advances 30s past 2000ms deadline before retry runs
            //    -> 0 retries, 1 guaranteed rfcommDisconnect cleanup.
            exP.mALConnectedThread.put("P6", new Object());
            rtVer.now = 50000L;
            DanpungExistingAp.aaVersionBegin(exP, "P6", false);
            DanpungExistingAp.aaSppWriteAttempt("P6");
            DanpungExistingAp.aaSppWriteResult("P6", false);
            DanpungExistingAp.aaSendWritten(exP, "P6");
            check("rp6-fail-false", !DanpungExistingAp.aaSendSuccess(exP, "P6", 1));
            Thread.sleep(220L);
            rtVer.now = 80000L; // +30s past 2000ms retry deadline!
            rtVer.drain();
            check("rp6-expired-deadline-0-retries-1-cleanup",
                    exP.calls.isEmpty() && exP.disconnects.size() == 1 && "P6".equals(exP.disconnects.get(0)));

            // 9. RetryProbe Case 7: monitor serialization with handleVersionResponse holding synchronized(ex).
            rtVer.now = 90000L;
            final FakeExplorer ex7 = new FakeExplorer();
            ex7.mService.status = 2;
            ex7.mALConnectedThread.put("P7", new Object());
            DanpungExistingAp.aaVersionBegin(ex7, "P7", false);
            DanpungExistingAp.aaSppWriteAttempt("P7");
            DanpungExistingAp.aaSppWriteResult("P7", false);
            DanpungExistingAp.aaSendWritten(ex7, "P7");
            check("rp7-fail-false", !DanpungExistingAp.aaSendSuccess(ex7, "P7", 1));
            long start7Ns = System.nanoTime();
            while (System.nanoTime() - start7Ns < TimeUnit.MILLISECONDS.toNanos(1500L)) {
                synchronized (rtVer.posted) {
                    if (!rtVer.posted.isEmpty()) break;
                }
                Thread.sleep(20L);
            }
            final Runnable retryTask;
            synchronized (rtVer.posted) {
                check("rp7-task-posted", rtVer.posted.size() == 1);
                retryTask = rtVer.posted.remove(0);
            }
            final java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
            Thread runner = new Thread(new Runnable() {
                public void run() {
                    started.countDown();
                    retryTask.run();
                }
            });
            synchronized (ex7) {
                runner.start();
                check("rp7-runner-started", started.await(2, java.util.concurrent.TimeUnit.SECONDS));
                Thread.sleep(40L); // runner must be blocked on synchronized(ex7) BEFORE calling sendVersionRequestMessage!
                DanpungExistingAp.aaVersionAnswered(ex7, "P7");
            }
            runner.join(2000L);
            check("rp7-monitor-serialized-0-retries", !runner.isAlive() && ex7.calls.isEmpty());

            // 10. Double consecutive SPP write failure -> 1x retry, then 2nd failure triggers one-shot rfcommDisconnect(peer).
            rtVer.now = 100000L;
            FakeExplorer exDbl = new FakeExplorer();
            exDbl.mService.status = 2;
            Object connDbl = new Object();
            exDbl.mALConnectedThread.put("DBL", connDbl);
            // 1st failure -> schedules 100ms retry
            DanpungExistingAp.aaVersionBegin(exDbl, "DBL", true);
            DanpungExistingAp.aaSppWriteAttempt("DBL");
            DanpungExistingAp.aaSppWriteResult("DBL", false);
            DanpungExistingAp.aaSendWritten(exDbl, "DBL");
            check("dbl-1st-fail-false", !DanpungExistingAp.aaSendSuccess(exDbl, "DBL", 1));
            long startDblNs = System.nanoTime();
            while (System.nanoTime() - startDblNs < TimeUnit.MILLISECONDS.toNanos(1500L) && exDbl.calls.isEmpty()) {
                rtVer.drain();
                if (!exDbl.calls.isEmpty()) break;
                Thread.sleep(20L);
            }
            check("dbl-1st-retry-fired-no-disconnect",
                    exDbl.calls.size() == 1 && "ver:DBL:true".equals(exDbl.calls.get(0)) && exDbl.disconnects.isEmpty());
            // 2nd consecutive failure on SAME DeviceInfo -> one-shot rfcommDisconnect("DBL"), 0 more retries.
            DanpungExistingAp.aaVersionBegin(exDbl, "DBL", true);
            DanpungExistingAp.aaSppWriteAttempt("DBL");
            DanpungExistingAp.aaSppWriteResult("DBL", false);
            DanpungExistingAp.aaSendWritten(exDbl, "DBL");
            check("dbl-2nd-fail-false", !DanpungExistingAp.aaSendSuccess(exDbl, "DBL", 1));
            rtVer.drain();
            check("dbl-2nd-fail-disconnects-once",
                    exDbl.calls.size() == 1 && exDbl.disconnects.size() == 1 && "DBL".equals(exDbl.disconnects.get(0)));
            // Re-inserting same connDbl and failing a 3rd time must NOT duplicate cleanup (FINAL_FAILED_CONNECTIONS).
            exDbl.mALConnectedThread.put("DBL", connDbl);
            DanpungExistingAp.aaVersionBegin(exDbl, "DBL", true);
            DanpungExistingAp.aaSppWriteAttempt("DBL");
            DanpungExistingAp.aaSppWriteResult("DBL", false);
            DanpungExistingAp.aaSendWritten(exDbl, "DBL");
            check("dbl-3rd-fail-false", !DanpungExistingAp.aaSendSuccess(exDbl, "DBL", 1));
            rtVer.drain();
            check("dbl-final-cleanup-strictly-once", exDbl.calls.size() == 1 && exDbl.disconnects.size() == 1);
            // Answered before 2nd-failure cleanup drains -> 0 rfcommDisconnect calls.
            Object connDblAns = new Object();
            exDbl.mALConnectedThread.put("DBL2", connDblAns);
            DanpungExistingAp.aaVersionBegin(exDbl, "DBL2", false);
            DanpungExistingAp.aaSppWriteAttempt("DBL2");
            DanpungExistingAp.aaSppWriteResult("DBL2", false);
            DanpungExistingAp.aaSendWritten(exDbl, "DBL2");
            check("dbl2-1st-fail", !DanpungExistingAp.aaSendSuccess(exDbl, "DBL2", 1));
            DanpungExistingAp.aaVersionBegin(exDbl, "DBL2", false);
            DanpungExistingAp.aaSppWriteAttempt("DBL2");
            DanpungExistingAp.aaSppWriteResult("DBL2", false);
            DanpungExistingAp.aaSendWritten(exDbl, "DBL2");
            check("dbl2-2nd-fail", !DanpungExistingAp.aaSendSuccess(exDbl, "DBL2", 1));
            DanpungExistingAp.aaVersionAnswered(exDbl, "DBL2");
            Thread.sleep(220L);
            rtVer.drain();
            check("dbl2-answered-blocks-cleanup", exDbl.disconnects.size() == 1);
            // Keep the synthetic service alive until all retry callbacks have finished.
            DanpungExistingAp.detach(gpmSvc);
        }

        ApFixture.reset();
    }

    /** Fix A2 (0.9.6-r4): stale mStartRequestedDeviceAddress bypass for kind==4, busy/active negative guards, and non-PII aaver telemetry. */
    static void testAaVersionStaleSelectedPeerAndAaver() throws Exception {
        Method mConn = DanpungExistingAp.class.getDeclaredMethod("connection", Object.class, String.class, Integer.TYPE);
        mConn.setAccessible(true);

        List<String> sink = Collections.synchronizedList(new ArrayList<String>());
        FakeApRuntime rt = new FakeApRuntime();
        Object gpmSvc = new Object();
        try {
            ApFixture.reset();
            ApFixture.install(rt, 1);
            DanpungExistingAp.attachGpm(gpmSvc);
            rt.now = 10000L;
            rt.discovery = "1;1;30;1;0"; // STATE_STOCK
            ExistingApClient.pollOnce();
            ApFixture.captureAaver(sink);

            String p1 = "AA:BB:CC:DD:EE:01";
            String p2 = "AA:BB:CC:DD:EE:02";
            String pMissing = "AA:BB:CC:DD:EE:03";

            // 1. Stale Phone 1 absent from mALConnectedThread + idle projection -> Phone 2 kind==4 allowed, kind==1/2/5 rejected.
            FakeExplorer ex = new FakeExplorer();
            ex.selected = p1;
            Object conn2 = new Object();
            ex.mALConnectedThread.put(p2, conn2);
            ex.mService.mode = 2;
            ex.mService.status = 2;
            ex.mDipoManager.stat = 0;

            check("a2-stale-p1-kind4-allowed", mConn.invoke(null, ex, p2, Integer.valueOf(4)) == conn2);
            check("a2-stale-p1-kind1-rejected", mConn.invoke(null, ex, p2, Integer.valueOf(1)) == null);
            check("a2-stale-p1-kind2-rejected", mConn.invoke(null, ex, p2, Integer.valueOf(2)) == null);
            check("a2-stale-p1-kind5-rejected", mConn.invoke(null, ex, p2, Integer.valueOf(5)) == null);
            // Missing peer with stale selected returns null (why=3, not why=4).
            check("a2-stale-p1-missing-peer-null", mConn.invoke(null, ex, pMissing, Integer.valueOf(4)) == null);

            // Failed SPP write on Phone 2 with stale Phone 1 -> +100ms retry fires once with compat=true.
            DanpungExistingAp.aaVersionBegin(ex, p2, true);
            DanpungExistingAp.aaSppWriteAttempt(p2);
            DanpungExistingAp.aaSppWriteResult(p2, false);
            DanpungExistingAp.aaSendWritten(ex, p2);
            check("a2-stale-p1-write-fail-false", !DanpungExistingAp.aaSendSuccess(ex, p2, 1));
            long startNs = System.nanoTime();
            while (System.nanoTime() - startNs < TimeUnit.MILLISECONDS.toNanos(1500L) && ex.calls.isEmpty()) {
                rt.drain();
                if (!ex.calls.isEmpty()) break;
                Thread.sleep(20L);
            }
            check("a2-stale-p1-p2-retries-once",
                    ex.calls.size() == 1 && ("ver:" + p2 + ":true").equals(ex.calls.get(0)));

            // 2nd failure on same conn2 triggers one-shot rfcommDisconnect(p2).
            DanpungExistingAp.aaVersionBegin(ex, p2, true);
            DanpungExistingAp.aaSppWriteAttempt(p2);
            DanpungExistingAp.aaSppWriteResult(p2, false);
            DanpungExistingAp.aaSendWritten(ex, p2);
            check("a2-stale-p1-2nd-fail-false", !DanpungExistingAp.aaSendSuccess(ex, p2, 1));
            rt.drain();
            check("a2-stale-p1-2nd-fail-disconnects-once",
                    ex.disconnects.size() == 1 && p2.equals(ex.disconnects.get(0)) && ex.calls.size() == 1);

            // 2. Stale Phone 1 + EXTERNAL_PENDING -> aaDeferVersion queues, dedups, and replays Phone 2 on READY.
            ex.calls.clear();
            ex.mALConnectedThread.put(p2, new Object());
            rt.now = 15000L;
            rt.discovery = "1;8;30;2;0"; // STATE_EXTERNAL_PENDING
            ExistingApClient.pollOnce();
            check("a2-defer-p2-queued", DanpungExistingAp.aaDeferVersion(ex, p2, false));
            check("a2-defer-p2-deduped", DanpungExistingAp.aaDeferVersion(ex, p2, false));
            rt.now = 16000L;
            rt.setReady(30, 3, 16000L, 19000L, 5220, 44);
            rt.drain();
            check("a2-defer-p2-replayed-once",
                    ex.calls.size() == 1 && ("ver:" + p2 + ":false").equals(ex.calls.get(0)));

            // 3. Negative guard: Phone 1 IS active in mALConnectedThread -> Phone 2 kind==4 & kind==1 rejected, 0 retries.
            rt.now = 20000L;
            rt.discovery = "1;1;30;4;0"; // STATE_STOCK
            ExistingApClient.pollOnce();
            FakeExplorer exActive = new FakeExplorer();
            exActive.selected = p1;
            exActive.mALConnectedThread.put(p1, new Object());
            exActive.mALConnectedThread.put(p2, new Object());
            exActive.mService.mode = 2;
            exActive.mService.status = 2;
            exActive.mDipoManager.stat = 0;
            check("a2-active-p1-kind4-rejected", mConn.invoke(null, exActive, p2, Integer.valueOf(4)) == null);
            check("a2-active-p1-kind1-rejected", mConn.invoke(null, exActive, p2, Integer.valueOf(1)) == null);
            DanpungExistingAp.aaVersionBegin(exActive, p2, false);
            DanpungExistingAp.aaSppWriteAttempt(p2);
            DanpungExistingAp.aaSppWriteResult(p2, false);
            DanpungExistingAp.aaSendWritten(exActive, p2);
            check("a2-active-p1-fail-false", !DanpungExistingAp.aaSendSuccess(exActive, p2, 1));
            Thread.sleep(220L);
            rt.drain();
            check("a2-active-p1-0-retries", exActive.calls.isEmpty());

            // 4. Negative guard: AA projection busy (mode!=0, status>=3) -> Phone 2 kind==4 rejected, 0 retries.
            FakeExplorer exBusyAa = new FakeExplorer();
            exBusyAa.selected = p1;
            exBusyAa.mALConnectedThread.put(p2, new Object());
            exBusyAa.mService.mode = 2;
            exBusyAa.mService.status = 3;
            exBusyAa.mDipoManager.stat = 0;
            check("a2-busy-aa-kind4-rejected", mConn.invoke(null, exBusyAa, p2, Integer.valueOf(4)) == null);
            DanpungExistingAp.aaVersionBegin(exBusyAa, p2, false);
            DanpungExistingAp.aaSppWriteAttempt(p2);
            DanpungExistingAp.aaSppWriteResult(p2, false);
            DanpungExistingAp.aaSendWritten(exBusyAa, p2);
            check("a2-busy-aa-fail-false", !DanpungExistingAp.aaSendSuccess(exBusyAa, p2, 1));
            Thread.sleep(220L);
            rt.drain();
            check("a2-busy-aa-0-retries", exBusyAa.calls.isEmpty());

            // 5. Negative guard: CarPlay projection busy (dipoStat > 0) -> Phone 2 kind==4 rejected, 0 retries.
            FakeExplorer exBusyCp = new FakeExplorer();
            exBusyCp.selected = p1;
            exBusyCp.mALConnectedThread.put(p2, new Object());
            exBusyCp.mService.mode = 0;
            exBusyCp.mService.status = 0;
            exBusyCp.mDipoManager.stat = 4;
            check("a2-busy-cp-kind4-rejected", mConn.invoke(null, exBusyCp, p2, Integer.valueOf(4)) == null);

            // 6. Negative guard: wireless disabled or cancelling -> kind==4 rejected (ev=6 why=1).
            FakeExplorer exOff = new FakeExplorer();
            exOff.mEnabledWireless = false;
            exOff.mALConnectedThread.put(p2, new Object());
            check("a2-wireless-off-kind4-rejected", mConn.invoke(null, exOff, p2, Integer.valueOf(4)) == null);
            exOff.mEnabledWireless = true;
            exOff.mDoCancelProcess = true;
            check("a2-cancelling-kind4-rejected", mConn.invoke(null, exOff, p2, Integer.valueOf(4)) == null);

            // 7. Non-PII aaver v=1 schema, monotonic seq, and full event/why coverage assertions.
            List<String> captured;
            synchronized (sink) { captured = new ArrayList<String>(sink); }
            check("a2-aaver-non-empty", !captured.isEmpty());
            Pattern schema = Pattern.compile(
                    "^aaver v=1 seq=([1-9][0-9]{0,7}) ev=([1-6]) compat=[01] state=(-1|[0-4]) why=([0-7])$");
            int prevSeq = 0;
            int evMask = 0;
            int ev5WhyMask = 0;
            int ev6WhyMask = 0;
            for (String line : captured) {
                java.util.regex.Matcher matcher = schema.matcher(line);
                check("a2-aaver-schema:" + line, matcher.matches());
                check("a2-aaver-no-pii:" + line,
                        !line.contains(":") && !line.contains("AA") && !line.contains("EE")
                                && !line.contains("TestAP") && !line.contains("synthetic"));
                int seq = Integer.parseInt(matcher.group(1));
                int ev = Integer.parseInt(matcher.group(2));
                int why = Integer.parseInt(matcher.group(4));
                check("a2-aaver-monotonic-seq:" + line, seq > prevSeq);
                prevSeq = seq;
                evMask |= (1 << ev);
                if (ev == 5) ev5WhyMask |= (1 << why);
                if (ev == 6) ev6WhyMask |= (1 << why);
            }
            // All 6 events ev=1..6, ev=5 why=1..3 (queued/deduped/replayed), ev=6 why=1..4 (off/active/missing/bypass).
            check("a2-aaver-all-events", evMask == ((1 << 1) | (1 << 2) | (1 << 3) | (1 << 4) | (1 << 5) | (1 << 6)));
            check("a2-aaver-ev5-whys", (ev5WhyMask & ((1 << 1) | (1 << 2) | (1 << 3))) == ((1 << 1) | (1 << 2) | (1 << 3)));
            check("a2-aaver-ev6-whys", (ev6WhyMask & ((1 << 1) | (1 << 2) | (1 << 3) | (1 << 4))) == ((1 << 1) | (1 << 2) | (1 << 3) | (1 << 4)));
        } finally {
            ApFixture.captureAaver(null);
            DanpungExistingAp.detach(gpmSvc);
            ApFixture.reset();
        }
    }

    static final class VersionProbeRuntime implements ExistingApClient.Runtime {
        long time = 10000L;
        int checks;
        Runnable interleave;
        final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<Runnable>();
        public String discovery() { return "1;1;1;1;0"; }
        public ApLease fetch(int role) { return null; }
        public void post(Runnable r) { queue.add(r); }
        public void cancel() { }
        public long now() {
            if (interleave != null && ++checks == 2) {
                Thread t = new Thread(interleave);
                t.start();
                try { t.join(1000L); } catch (Exception e) { throw new AssertionError(e); }
                if (t.isAlive()) throw new AssertionError("version-probe-interleave-hung");
            }
            return time;
        }
    }

    static final class VersionProbeExplorer {
        boolean mEnabledWireless = true;
        boolean mDoCancelProcess = false;
        String selected = "B";
        FakeGpmService mService = new FakeGpmService();
        FakeDipoManager mDipoManager = new FakeDipoManager();
        final Map<String, Object> mALConnectedThread = new HashMap<String, Object>();
        final Object first = new Object();
        int sends;
        int disconnects;
        int other;
        VersionProbeExplorer() {
            mService.mode = 2;
            mService.status = 2;
            mDipoManager.stat = 0;
        }
        Runnable readSelection;
        public String getStartRequestDevice() {
            if(readSelection!=null){Runnable r=readSelection;readSelection=null;r.run();}
            return selected;
        }
        synchronized void sendVersionRequestMessage(String peer, boolean compat) {
            sends++;
            if (first != mALConnectedThread.get(peer)) other++;
        }
        public void rfcommDisconnect(String peer) {
            disconnects++;
            if (first != mALConnectedThread.remove(peer)) other++;
        }
    }

    private static void failVersionWrite(Object ex, String peer, boolean compat) {
        DanpungExistingAp.aaVersionBegin(ex, peer, compat);
        DanpungExistingAp.aaSppWriteAttempt(peer);
        DanpungExistingAp.aaSppWriteResult(peer, false);
        DanpungExistingAp.aaSendWritten(ex, peer);
        check("vp-fail-returns-false", !DanpungExistingAp.aaSendSuccess(ex, peer, 1));
    }

    static final class NoDipoExplorer {
        boolean mEnabledWireless = true;
        boolean mDoCancelProcess = false;
        String selected = "A";
        FakeGpmService mService = new FakeGpmService();
        final Map<String, Object> mALConnectedThread = new HashMap<String, Object>();
        final Object first = new Object();
        int sends;
        int disconnects;
        NoDipoExplorer() {
            mService.mode = 2;
            mService.status = 2;
        }
        public String getStartRequestDevice() { return selected; }
        synchronized void sendVersionRequestMessage(String peer, boolean compat) { sends++; }
        public void rfcommDisconnect(String peer) { disconnects++; mALConnectedThread.remove(peer); }
    }

    /**
     * Round-2 & Round-3 adversarial fixes: all 20 VersionProbe sequences, strict fail-closed idle
     * confirmation on DiPO negative error (-1) / null manager / missing field / exceptions,
     * post-request peer reselection abort (retry, cleanup, and defer), deferred FINAL_FAILED_CONNECTIONS
     * marking on aborted cleanup, and separation of 2,000 ms resend deadline from guaranteed cleanup.
     */
    // Even the lookup that proves a different selection was stale can
    // trigger a new selection, an AP teardown or a live projection.
    static void testVersionHandoverDuringProbe() throws Exception {
        StringBuilder failures=new StringBuilder();
        for(int pass=0;pass<=1;pass++)for(int change=0;change<9;change++){
            final VersionProbeRuntime rt=new VersionProbeRuntime();
            final VersionProbeExplorer ex=new VersionProbeExplorer();
            ex.selected=change<5?"C":"B";
            ex.mALConnectedThread.put("B",ex.first);
            ApFixture.reset();ApFixture.install(rt,1);
            DanpungExistingAp.attachGpm(ex.mService);
            ExistingApClient.pollOnce();
            try {
                failVersionWrite(ex,"B",false);
                Runnable op=rt.queue.poll(3000,TimeUnit.MILLISECONDS);
                if(pass==1){
                    op.run();
                    failVersionWrite(ex,"B",false);
                    op=rt.queue.poll(3000,TimeUnit.MILLISECONDS);
                }
                final int test=change;
                if(test<5)ex.mDipoManager.onSample=new Runnable(){public void run(){
                    if(test==1)ex.selected="D";
                    if(test==2)ex.mALConnectedThread.put("C",new Object());
                    if(test==3)ex.mDoCancelProcess=true;
                    if(test==4)ex.mService.status=6;
                }};
                if(test==5)ex.mService.fail=true;
                if(test==6)ex.mService.status=-1;
                if(test>=7)ex.readSelection=new Runnable(){public void run(){
                    if(test==7)ex.mService.status=6;
                    if(test==8)ex.mEnabledWireless=false;
                }};
                op.run();
                if(ex.sends!=pass+(change==0&&pass==0?1:0)||ex.disconnects!=(change==0?pass:0)||ex.other!=0)
                    failures.append(" p").append(pass).append("c").append(change);
            }finally{DanpungExistingAp.detach(ex.mService);ApFixture.reset();}
        }
        check("late status or selection:"+failures,failures.length()==0);
    }

    static void testVersionProbeAndReselectionAbort() throws Exception {
        final String peer = "B";
        // 1. Full 20-case VersionProbe matrix (0..19).
        for (int test = 0; test < 20; test++) {
            VersionProbeRuntime rt = new VersionProbeRuntime();
            final VersionProbeExplorer ex = new VersionProbeExplorer();
            ex.mALConnectedThread.put(peer, ex.first);
            ApFixture.reset();
            ApFixture.install(rt, 1);
            DanpungExistingAp.attachGpm(ex.mService);
            ExistingApClient.pollOnce();
            try {
                if (test >= 12 && test <= 18) ex.selected = "C";
                if (test == 18) ex.mDipoManager.stat = -1;
                failVersionWrite(ex, peer, false);
                Runnable r = rt.queue.poll(test == 18 ? 250L : 3000L, TimeUnit.MILLISECONDS);
                if (test != 18) check("vp-case-" + test + "-retry-posted", r != null);
                Runnable swap = new Runnable() {
                    public void run() { ex.mALConnectedThread.put(peer, new Object()); }
                };
                if (test == 1 || test == 2 || test == 3 || test == 4) ex.selected = "C";
                if (test == 2) ex.mALConnectedThread.put("C", new Object());
                if (test == 3) ex.mDipoManager.stat = 1;
                if (test == 4) ex.mDipoManager.stat = -1;
                if (test == 5) swap.run();
                if (test == 6) rt.interleave = swap;
                if (test == 7) rt.time += 2001L;
                if (test == 12) ex.mDipoManager.stat = 0;
                if (test == 13) ex.mDipoManager.stat = 1;
                if (test == 14) ex.mDipoManager.fail = true;
                if (test == 15) ex.mDipoManager.stat = -1;
                if (test == 16) ex.mDipoManager = null;
                if (test == 17) ex.selected = "D";
                if (r != null) r.run();
                if ((test >= 8 && test <= 11) || test == 18 || test == 19) {
                    failVersionWrite(ex, peer, false);
                    Runnable cleanup = rt.queue.poll(test == 18 ? 250L : 3000L, TimeUnit.MILLISECONDS);
                    if (test != 18) check("vp-case-" + test + "-cleanup-posted", cleanup != null);
                    if (test == 9) swap.run();
                    if (test == 10) rt.interleave = swap;
                    if (test == 11) rt.time += 2001L;
                    if (test == 19) ex.selected = "C";
                    if (cleanup != null) cleanup.run();
                    if (test == 19) {
                        ex.selected = peer;
                        failVersionWrite(ex, peer, false);
                        Runnable later = rt.queue.poll(300L, TimeUnit.MILLISECONDS);
                        check("vp-19-later-cleanup-posted", later != null);
                        later.run();
                    }
                }
                if (test == 0 || test == 12) {
                    check("vp-" + test + "-normal-1st", ex.sends == 1 && ex.disconnects == 0 && ex.other == 0);
                } else if ((test >= 1 && test <= 5) || (test >= 13 && test <= 18)) {
                    check("vp-" + test + "-aborted", ex.sends == 0 && ex.disconnects == 0 && ex.other == 0);
                } else if (test == 7) {
                    check("vp-7-delayed-1st-cleanup", ex.sends == 0 && ex.disconnects == 1 && ex.other == 0);
                } else if (test == 8 || test == 11 || test == 19) {
                    check("vp-" + test + "-cleanup", ex.sends == 1 && ex.disconnects == 1 && ex.other == 0);
                } else if (test == 9) {
                    check("vp-9-swap-before-2nd-cleanup", ex.sends == 1 && ex.disconnects == 0 && ex.other == 0);
                } else if (test == 6) {
                    check("vp-6-swapped-during-retry", ex.sends == 0 && ex.disconnects == 0 && ex.other == 0);
                } else if (test == 10) {
                    check("vp-10-swapped-during-cleanup", ex.sends == 1 && ex.disconnects == 0 && ex.other == 0);
                }
            } finally {
                DanpungExistingAp.detach(ex.mService);
                ApFixture.reset();
            }
        }

        // 2. Post-request reselection before 2nd-failure cleanup ("B" -> "C") cancels cleanup.
        {
            VersionProbeRuntime rt = new VersionProbeRuntime();
            VersionProbeExplorer ex = new VersionProbeExplorer();
            ex.mALConnectedThread.put(peer, ex.first);
            ApFixture.reset();
            ApFixture.install(rt, 1);
            DanpungExistingAp.attachGpm(ex.mService);
            ExistingApClient.pollOnce();
            try {
                failVersionWrite(ex, peer, false);
                Runnable r = rt.queue.poll(3L, TimeUnit.SECONDS);
                check("vp-reselect-2nd-r", r != null);
                r.run();
                failVersionWrite(ex, peer, false);
                Runnable cleanup = rt.queue.poll(3L, TimeUnit.SECONDS);
                check("vp-reselect-2nd-cleanup", cleanup != null);
                ex.selected = "C";
                cleanup.run();
                check("vp-reselect-2nd-aborted", ex.sends == 1 && ex.disconnects == 0 && ex.other == 0);
            } finally {
                DanpungExistingAp.detach(ex.mService);
                ApFixture.reset();
            }
        }

        // 3. Pre-existing stale "A" vs fail-closed DiPO (-1, null, missing field, throws) / service checks
        //    (at begin & before retry) and reselection transitions ("" -> "C", "A" -> "C").
        String[] staleCases = {
            "stale-A-idle-ok",
            "stale-A-dipo-throws-begin",
            "stale-A-dipo-neg1-begin",
            "stale-A-dipo-null-begin",
            "stale-A-svc-throws-begin",
            "stale-A-mode-neg1-begin",
            "stale-A-status-neg1-begin",
            "stale-A-svc-null-begin",
            "stale-A-dipo-throws-retry",
            "stale-A-dipo-neg1-retry",
            "stale-A-dipo-null-retry",
            "stale-A-svc-throws-retry",
            "stale-A-mode-neg1-retry",
            "stale-A-status-neg1-retry",
            "stale-A-reselect-C-retry",
            "empty-reselect-C-retry",
        };
        for (String name : staleCases) {
            VersionProbeRuntime rt = new VersionProbeRuntime();
            VersionProbeExplorer ex = new VersionProbeExplorer();
            ex.mALConnectedThread.put(peer, ex.first);
            ApFixture.reset();
            ApFixture.install(rt, 1);
            DanpungExistingAp.attachGpm(ex.mService);
            ExistingApClient.pollOnce();
            Object attachedSvc = ex.mService;
            try {
                if (name.startsWith("stale-A-")) ex.selected = "A";
                else if ("empty-reselect-C-retry".equals(name)) ex.selected = "";
                if ("stale-A-dipo-throws-begin".equals(name)) ex.mDipoManager.fail = true;
                if ("stale-A-dipo-neg1-begin".equals(name)) ex.mDipoManager.stat = -1;
                if ("stale-A-dipo-null-begin".equals(name)) ex.mDipoManager = null;
                if ("stale-A-svc-throws-begin".equals(name)) ex.mService.fail = true;
                if ("stale-A-mode-neg1-begin".equals(name)) ex.mService.mode = -1;
                if ("stale-A-status-neg1-begin".equals(name)) { ex.mService.mode = 2; ex.mService.status = -1; }
                if ("stale-A-svc-null-begin".equals(name)) ex.mService = null;
                failVersionWrite(ex, peer, false);
                if (name.endsWith("-begin")) {
                    Runnable r = rt.queue.poll(250L, TimeUnit.MILLISECONDS);
                    if (r != null) r.run();
                    check("vp-" + name + "-0", ex.sends == 0 && ex.disconnects == 0 && ex.other == 0);
                } else {
                    Runnable r = rt.queue.poll(3L, TimeUnit.SECONDS);
                    check("vp-" + name + "-posted", r != null);
                    if ("stale-A-dipo-throws-retry".equals(name)) ex.mDipoManager.fail = true;
                    if ("stale-A-dipo-neg1-retry".equals(name)) ex.mDipoManager.stat = -1;
                    if ("stale-A-dipo-null-retry".equals(name)) ex.mDipoManager = null;
                    if ("stale-A-svc-throws-retry".equals(name)) ex.mService.fail = true;
                    if ("stale-A-mode-neg1-retry".equals(name)) ex.mService.mode = -1;
                    if ("stale-A-status-neg1-retry".equals(name)) { ex.mService.mode = 2; ex.mService.status = -1; }
                    if ("stale-A-reselect-C-retry".equals(name) || "empty-reselect-C-retry".equals(name)) {
                        ex.selected = "C";
                    }
                    r.run();
                    if ("stale-A-idle-ok".equals(name)) {
                        check("vp-stale-A-idle-ok", ex.sends == 1 && ex.disconnects == 0 && ex.other == 0);
                    } else {
                        check("vp-" + name + "-aborted", ex.sends == 0 && ex.disconnects == 0 && ex.other == 0);
                    }
                }
            } finally {
                DanpungExistingAp.detach(attachedSvc);
                ApFixture.reset();
            }
        }
        // Missing mDipoManager field on Explorer also fails closed on stale bypass.
        {
            VersionProbeRuntime rt = new VersionProbeRuntime();
            NoDipoExplorer exNoDipo = new NoDipoExplorer();
            exNoDipo.mALConnectedThread.put(peer, exNoDipo.first);
            ApFixture.reset();
            ApFixture.install(rt, 1);
            DanpungExistingAp.attachGpm(exNoDipo.mService);
            ExistingApClient.pollOnce();
            try {
                failVersionWrite(exNoDipo, peer, false);
                Runnable r = rt.queue.poll(250L, TimeUnit.MILLISECONDS);
                if (r != null) r.run();
                check("vp-stale-A-no-dipo-field-0", exNoDipo.sends == 0 && exNoDipo.disconnects == 0);
            } finally {
                DanpungExistingAp.detach(exNoDipo.mService);
                ApFixture.reset();
            }
        }

        // 4. Delayed retry firing AFTER 2,000 ms deadline AND synchronous 1st-fail already past deadline
        //    both suppress resend and still guarantee one-shot rfcommDisconnect with aaver ev=4 why=1.
        {
            List<String> sink = Collections.synchronizedList(new ArrayList<String>());
            VersionProbeRuntime rt = new VersionProbeRuntime();
            VersionProbeExplorer ex = new VersionProbeExplorer();
            ex.mALConnectedThread.put(peer, ex.first);
            ApFixture.reset();
            ApFixture.install(rt, 1);
            DanpungExistingAp.attachGpm(ex.mService);
            ExistingApClient.pollOnce();
            ApFixture.captureAaver(sink);
            try {
                // 4a. Clock jumps +2001ms before the +100ms retry runs. Only cleanup may be posted.
                failVersionWrite(ex, peer, true);
                rt.time += 2001L;
                Runnable delayed = rt.queue.poll(3L, TimeUnit.SECONDS);
                check("vp-delayed-timer-still-posts", delayed != null);
                delayed.run();
                check("vp-delayed-timer-0-sends-1-cleanup",
                        ex.sends == 0 && ex.disconnects == 1 && ex.other == 0);
                // Re-insert same conn and fail again -> strictly one-shot (FINAL_FAILED_CONNECTIONS).
                ex.mALConnectedThread.put(peer, ex.first);
                failVersionWrite(ex, peer, true);
                Runnable dup = rt.queue.poll(200L, TimeUnit.MILLISECONDS);
                if (dup != null) dup.run();
                check("vp-delayed-timer-strictly-once", ex.sends == 0 && ex.disconnects == 1);

                // 4b. Clock already past 2,000 ms deadline BEFORE 1st aaSendSuccess returns -> immediate cleanup, 0 retries.
                VersionProbeExplorer exSync = new VersionProbeExplorer();
                exSync.mALConnectedThread.put(peer, exSync.first);
                rt.time = 50000L;
                DanpungExistingAp.aaVersionBegin(exSync, peer, false);
                DanpungExistingAp.aaSppWriteAttempt(peer);
                DanpungExistingAp.aaSppWriteResult(peer, false);
                DanpungExistingAp.aaSendWritten(exSync, peer);
                rt.time = 52001L;
                check("vp-sync-expired-1st-fail-false", !DanpungExistingAp.aaSendSuccess(exSync, peer, 1));
                Runnable immediate = rt.queue.poll(3L, TimeUnit.SECONDS);
                check("vp-sync-expired-1st-cleanup-posted", immediate != null);
                immediate.run();
                check("vp-sync-expired-1st-0-sends-1-cleanup",
                        exSync.sends == 0 && exSync.disconnects == 1 && exSync.other == 0);

                // Verify aaver ev=4 why=1 emitted and conforms to non-PII schema.
                boolean sawDeadlineCleanup = false;
                Pattern schema = Pattern.compile(
                        "^aaver v=1 seq=([1-9][0-9]{0,7}) ev=([1-6]) compat=[01] state=(-1|[0-4]) why=([0-7])$");
                List<String> lines;
                synchronized (sink) { lines = new ArrayList<String>(sink); }
                for (String line : lines) {
                    check("vp-aaver-schema:" + line, schema.matcher(line).matches());
                    if (line.contains(" ev=4 ") && line.endsWith(" why=1")) sawDeadlineCleanup = true;
                }
                check("vp-aaver-ev4-why1", sawDeadlineCleanup);
            } finally {
                ApFixture.captureAaver(null);
                DanpungExistingAp.detach(ex.mService);
                ApFixture.reset();
            }
        }

        // 5. Deferred aaDeferVersion (kind==4): post-defer reselection ("B"->"C", "A"->"C") and fail-closed
        //    DiPO exception abort replay on READY, whereas unchanged stale "A" with confirmed idle replays once.
        {
            FakeApRuntime rt = new FakeApRuntime();
            Object gpmSvc = new Object();
            ApFixture.reset();
            ApFixture.install(rt, 1);
            DanpungExistingAp.attachGpm(gpmSvc);
            try {
                // 5a. "B" -> "C" before READY -> 0 replays.
                FakeExplorer ex = new FakeExplorer();
                ex.selected = "B";
                ex.mService.mode = 2; ex.mService.status = 2; ex.mDipoManager.stat = 0;
                ex.mALConnectedThread.put("B", new Object());
                rt.now = 10000L; rt.discovery = "1;8;40;1;0"; ExistingApClient.pollOnce();
                check("vp-defer-B-queued", DanpungExistingAp.aaDeferVersion(ex, "B", false));
                ex.selected = "C";
                rt.now = 11000L; rt.setReady(40, 2, 11000L, 14000L, 5220, 44);
                rt.drain();
                check("vp-defer-B-to-C-aborted", ex.calls.isEmpty());

                // 5b. Pre-existing stale "A" -> "C" before READY -> 0 replays.
                ex.selected = "A";
                rt.now = 15000L; rt.discovery = "1;8;40;3;0"; ExistingApClient.pollOnce();
                check("vp-defer-A-queued", DanpungExistingAp.aaDeferVersion(ex, "B", false));
                ex.selected = "C";
                rt.now = 16000L; rt.setReady(40, 4, 16000L, 19000L, 5220, 44);
                rt.drain();
                check("vp-defer-A-to-C-aborted", ex.calls.isEmpty());

                // 5c. Pre-existing stale "A" + DiPO throws / returns -1 / null before READY -> 0 replays.
                ex.selected = "A"; ex.mDipoManager.fail = false; ex.mDipoManager.stat = 0;
                rt.now = 20000L; rt.discovery = "1;8;40;5;0"; ExistingApClient.pollOnce();
                check("vp-defer-A-dipo-queued", DanpungExistingAp.aaDeferVersion(ex, "B", false));
                ex.mDipoManager.fail = true;
                rt.now = 21000L; rt.setReady(40, 6, 21000L, 24000L, 5220, 44);
                rt.drain();
                check("vp-defer-A-dipo-fail-aborted", ex.calls.isEmpty());

                ex.selected = "A"; ex.mDipoManager.fail = false; ex.mDipoManager.stat = 0;
                rt.now = 22000L; rt.discovery = "1;8;40;7;0"; ExistingApClient.pollOnce();
                check("vp-defer-A-neg1-queued", DanpungExistingAp.aaDeferVersion(ex, "B", false));
                ex.mDipoManager.stat = -1;
                rt.now = 23000L; rt.setReady(40, 8, 23000L, 26000L, 5220, 44);
                rt.drain();
                check("vp-defer-A-neg1-aborted", ex.calls.isEmpty());

                FakeDipoManager savedDipo = ex.mDipoManager;
                ex.selected = "A"; ex.mDipoManager.stat = 0;
                rt.now = 24000L; rt.discovery = "1;8;40;9;0"; ExistingApClient.pollOnce();
                check("vp-defer-A-null-queued", DanpungExistingAp.aaDeferVersion(ex, "B", false));
                ex.mDipoManager = null;
                rt.now = 24500L; rt.setReady(40, 10, 24500L, 27500L, 5220, 44);
                rt.drain();
                check("vp-defer-A-null-aborted", ex.calls.isEmpty());
                ex.mDipoManager = savedDipo;

                // 5d. Pre-existing stale "A" unchanged + confirmed idle -> replays once.
                ex.selected = "A"; ex.mDipoManager.fail = false; ex.mDipoManager.stat = 0;
                rt.now = 25000L; rt.discovery = "1;8;40;11;0"; ExistingApClient.pollOnce();
                check("vp-defer-A-ok-queued", DanpungExistingAp.aaDeferVersion(ex, "B", true));
                rt.now = 26000L; rt.setReady(40, 12, 26000L, 29000L, 5220, 44);
                rt.drain();
                check("vp-defer-A-ok-replayed", ex.calls.size() == 1 && "ver:B:true".equals(ex.calls.get(0)));
            } finally {
                DanpungExistingAp.detach(gpmSvc);
                ApFixture.reset();
            }
        }
    }

    /** Consensus #2 & #3: all 14 QueueInterleave cases across GPM (role 1), PP (role 2), and DiPO (role 4). */
    static void testQueueInterleave() throws Exception {
        // Case 1: GPM normal (PENDING -> READY = 1, PENDING -> STOCK = 1)
        FakeApRuntime rt = new FakeApRuntime();
        Object gpm1 = new Object();
        ApFixture.reset();
        ApFixture.install(rt, 1);
        DanpungExistingAp.attachGpm(gpm1);
        FakeExplorer ex = new FakeExplorer();
        ex.mALConnectedThread.put("A", new Object());
        rt.now = 1000L; rt.discovery = "1;8;20;1;0"; ExistingApClient.pollOnce();
        check("qi01-gpm-defer-ready", DanpungExistingAp.aaDeferVersion(ex, "A", false));
        rt.now = 1500L; rt.setReady(20, 2, 1500L, 4500L, 5220, 44);
        rt.drain();
        check("qi01-gpm-normal-ready-1", ex.calls.size() == 1 && "ver:A:false".equals(ex.calls.get(0)));
        ex.calls.clear();
        rt.now = 2000L; rt.discovery = "1;8;20;3;0"; ExistingApClient.pollOnce();
        check("qi01-gpm-defer-stock", DanpungExistingAp.aaDeferStart(ex, "A"));
        rt.now = 2500L; rt.discovery = "1;1;20;4;0"; ExistingApClient.pollOnce();
        rt.drain();
        check("qi01-gpm-normal-stock-1", ex.calls.size() == 1 && "start:A".equals(ex.calls.get(0)));
        ex.calls.clear();

        // Case 2: GPM temporary UNAVAILABLE within deadline -> preserve & recover = 1
        rt.now = 10000L; rt.discovery = "1;8;20;5;0"; ExistingApClient.pollOnce();
        check("qi02-gpm-defer", DanpungExistingAp.aaDeferVersion(ex, "A", false));
        rt.now = 11000L; rt.setReady(20, 6, 11000L, 14000L, 5220, 44); // posts runnable
        rt.now = 12000L; rt.discovery = "1;4;20;7;0"; ExistingApClient.pollOnce(); // flips to UNAVAILABLE before drain!
        rt.drain(); // must preserve pending item & restore dispatching=false
        check("qi02-gpm-unavail-preserves", ex.calls.isEmpty());
        rt.now = 13000L; rt.setReady(20, 8, 13000L, 16000L, 5220, 44); // recovers to READY
        rt.drain();
        check("qi02-gpm-unavail-recovers-1", ex.calls.size() == 1 && "ver:A:false".equals(ex.calls.get(0)));
        ex.calls.clear();

        // Case 3: GPM deadline boundary 10,000 ms inclusive (= 1) vs 10,001 ms (= 0)
        rt.now = 20000L; rt.discovery = "1;8;20;9;0"; ExistingApClient.pollOnce();
        check("qi03-gpm-defer-10000", DanpungExistingAp.aaDeferStart(ex, "A"));
        rt.now = 29000L; rt.setReady(20, 10, 29000L, 32000L, 5220, 44);
        rt.now = 30000L; // exactly 10,000 ms elapsed -> inclusive PASS!
        rt.drain();
        check("qi03-gpm-10000ms-pass-1", ex.calls.size() == 1 && "start:A".equals(ex.calls.get(0)));
        ex.calls.clear();
        rt.now = 40000L; rt.discovery = "1;8;20;11;0"; ExistingApClient.pollOnce();
        check("qi03-gpm-defer-10001", DanpungExistingAp.aaDeferStart(ex, "A"));
        rt.now = 49000L; rt.setReady(20, 12, 49000L, 52000L, 5220, 44);
        rt.now = 50001L; // 10,001 ms elapsed -> expired!
        rt.drain();
        check("qi03-gpm-10001ms-expire-0", ex.calls.isEmpty());

        // Case 4: GPM PENDING -> STOCK -> READY flip before main drain (= 1, no fixed forStock drop!)
        rt.now = 60000L; rt.discovery = "1;8;20;13;0"; ExistingApClient.pollOnce();
        check("qi04-gpm-defer", DanpungExistingAp.aaDeferVersion(ex, "A", true));
        rt.now = 61000L; rt.discovery = "1;1;20;14;0"; ExistingApClient.pollOnce(); // -> STOCK (queues runnable)
        rt.now = 62000L; rt.setReady(20, 15, 62000L, 65000L, 5220, 44); // flips -> READY before drain!
        rt.drain();
        check("qi04-gpm-pending-stock-ready-1", ex.calls.size() == 1 && "ver:A:true".equals(ex.calls.get(0)));
        ex.calls.clear();

        // Case 5: PP normal (PENDING -> READY = 1 dg, PENDING -> STOCK = 1 SoftAP)
        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        FakePpService pp1 = new FakePpService();
        ApFixture.install(rt, 2);
        DanpungExistingAp.attachPp(pp1);
        FakePpHelper.reset(false, false);
        rt.now = 100000L; rt.discovery = "1;8;21;1;0"; ExistingApClient.pollOnce();
        check("qi05-pp-defer-ready", DanpungExistingAp.ppTurnOn());
        rt.now = 101000L; rt.setReady(21, 2, 101000L, 104000L, 5220, 44);
        rt.drain();
        check("qi05-pp-normal-ready-1", pp1.dgCalls == 1 && FakePpHelper.ops.isEmpty());
        pp1.dgCalls = 0; FakePpHelper.reset(false, false);
        rt.now = 102000L; rt.discovery = "1;8;21;3;0"; ExistingApClient.pollOnce();
        check("qi05-pp-defer-stock", DanpungExistingAp.ppTurnOn());
        rt.now = 103000L; rt.discovery = "1;1;21;4;0"; ExistingApClient.pollOnce();
        rt.drain();
        check("qi05-pp-normal-stock-1", FakePpHelper.connectivityActive && pp1.dgCalls == 0);

        // Case 6: PP temporary UNAVAILABLE within deadline -> preserve & recover = 1
        pp1.dgCalls = 0; FakePpHelper.reset(false, false);
        rt.now = 110000L; rt.discovery = "1;8;21;5;0"; ExistingApClient.pollOnce();
        check("qi06-pp-defer", DanpungExistingAp.ppTurnOn());
        rt.now = 111000L; rt.setReady(21, 6, 111000L, 114000L, 5220, 44);
        rt.now = 112000L; rt.discovery = "1;4;21;7;0"; ExistingApClient.pollOnce(); // -> UNAVAILABLE before drain!
        rt.drain();
        check("qi06-pp-unavail-preserves", pp1.dgCalls == 0 && !FakePpHelper.connectivityActive);
        rt.now = 113000L; rt.setReady(21, 8, 113000L, 116000L, 5220, 44); // -> READY recovers!
        rt.drain();
        check("qi06-pp-unavail-recovers-1", pp1.dgCalls == 1);

        // Case 7: PP deadline boundary 10,000 ms inclusive (= 1) vs 10,001 ms (= 0)
        pp1.dgCalls = 0;
        rt.now = 120000L; rt.discovery = "1;8;21;9;0"; ExistingApClient.pollOnce();
        check("qi07-pp-defer-10000", DanpungExistingAp.ppTurnOn());
        rt.now = 129000L; rt.setReady(21, 10, 129000L, 132000L, 5220, 44);
        rt.now = 130000L; // exact 10,000 ms -> PASS!
        rt.drain();
        check("qi07-pp-10000ms-pass-1", pp1.dgCalls == 1);
        pp1.dgCalls = 0;
        rt.now = 140000L; rt.discovery = "1;8;21;11;0"; ExistingApClient.pollOnce();
        check("qi07-pp-defer-10001", DanpungExistingAp.ppTurnOn());
        rt.now = 149000L; rt.setReady(21, 12, 149000L, 152000L, 5220, 44);
        rt.now = 150001L; // 10,001 ms -> EXPIRE!
        rt.drain();
        check("qi07-pp-10001ms-expire-0", pp1.dgCalls == 0);

        // Case 8: PP PENDING -> STOCK -> READY flip before main drain (= 1 dg, no fixed forStock drop!)
        pp1.dgCalls = 0; FakePpHelper.reset(false, false);
        rt.now = 160000L; rt.discovery = "1;8;21;13;0"; ExistingApClient.pollOnce();
        check("qi08-pp-defer", DanpungExistingAp.ppTurnOn());
        rt.now = 161000L; rt.discovery = "1;1;21;14;0"; ExistingApClient.pollOnce(); // -> STOCK (queues runnable)
        rt.now = 162000L; rt.setReady(21, 15, 162000L, 165000L, 5220, 44); // flips -> READY before drain!
        rt.drain();
        check("qi08-pp-pending-stock-ready-1", pp1.dgCalls == 1 && !FakePpHelper.connectivityActive);

        // Case 9: DiPO normal + temporary UNAVAILABLE -> recover STOCK = 1
        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        Object dipoA = new Object(), dipoB = new Object();
        ApFixture.install(rt, 4);
        DanpungExistingAp.attachDipo(dipoA);
        FakeDipoBridge.reset();
        rt.now = 200000L; rt.discovery = "1;8;22;1;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipoA);
        rt.now = 201000L; rt.setReady(22, 2, 201000L, 204000L, 5220, 44); // sets everExternal & posts runnable
        rt.now = 202000L; rt.discovery = "1;4;22;3;0"; ExistingApClient.pollOnce(); // -> UNAVAILABLE before drain!
        rt.drain(); // must preserve pendingDipo & restore dipoDispatching=false
        check("qi09-dipo-unavail-preserves", FakeDipoBridge.started.isEmpty());
        rt.now = 203000L; rt.discovery = "1;1;22;4;0"; ExistingApClient.pollOnce(); // -> STOCK recovers!
        rt.drain();
        check("qi09-dipo-unavail-recovers-1", FakeDipoBridge.started.size() == 1 && FakeDipoBridge.started.get(0) == dipoA);

        // Case 10: DiPO deadline boundary 10,000 ms inclusive (= 1) vs 10,001 ms (= 0)
        FakeDipoBridge.reset();
        rt.now = 210000L; rt.discovery = "1;8;22;5;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipoA);
        rt.now = 219000L; rt.discovery = "1;1;22;6;0"; ExistingApClient.pollOnce();
        rt.now = 220000L; // exact 10,000 ms -> PASS!
        rt.drain();
        check("qi10-dipo-10000ms-pass-1", FakeDipoBridge.started.size() == 1);
        FakeDipoBridge.reset();
        rt.now = 230000L; rt.discovery = "1;8;22;7;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipoA);
        rt.now = 239000L; rt.discovery = "1;1;22;8;0"; ExistingApClient.pollOnce();
        rt.now = 240001L; // 10,001 ms -> EXPIRE!
        rt.drain();
        check("qi10-dipo-10001ms-expire-0", FakeDipoBridge.started.isEmpty());

        // Case 11: DiPO PENDING -> STOCK -> READY -> STOCK flip before main drain (= 1 stock SoftAP recovery!)
        FakeDipoBridge.reset();
        rt.now = 250000L; rt.discovery = "1;8;22;9;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipoA);
        rt.now = 251000L; rt.discovery = "1;1;22;10;0"; ExistingApClient.pollOnce(); // -> STOCK (queues runnable)
        rt.now = 252000L; rt.setReady(22, 11, 252000L, 255000L, 5220, 44);         // -> READY (must NOT clear pendingDipo on worker!)
        rt.now = 253000L; rt.discovery = "1;1;22;12;0"; ExistingApClient.pollOnce(); // -> STOCK before drain!
        rt.drain();
        check("qi11-dipo-pending-stock-ready-stock-1",
                FakeDipoBridge.started.size() == 1 && FakeDipoBridge.started.get(0) == dipoA);

        // Case 12: DiPO satisfied by external AP (main drain on READY, and direct dipoOwn on READY) -> later STOCK = 0!
        FakeDipoBridge.reset();
        rt.now = 260000L; rt.discovery = "1;8;22;13;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipoA);
        rt.now = 261000L; rt.setReady(22, 14, 261000L, 264000L, 5220, 44);
        rt.drain(); // main thread sees EXTERNAL_READY -> DiPO demand satisfied!
        rt.now = 262000L; rt.discovery = "1;1;22;15;0"; ExistingApClient.pollOnce(); // later -> STOCK
        rt.drain();
        check("qi12-dipo-satisfied-external-then-stock-0", FakeDipoBridge.started.isEmpty());
        // Also when dipoOwn() runs directly while READY before earlier runnable drains, then later STOCK -> 0!
        FakeDipoBridge.reset();
        rt.now = 265000L; rt.discovery = "1;8;22;16;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipoA);
        rt.now = 266000L; rt.setReady(22, 17, 266000L, 269000L, 5220, 44); // queues runnable (not drained yet)
        FakeDipoBridge.ensureHotspot(dipoA); // direct dipoOwn() sees current() != null -> satisfies & bumps seq!
        rt.now = 267000L; rt.discovery = "1;1;22;18;0"; ExistingApClient.pollOnce(); // later -> STOCK
        rt.drain();
        check("qi12-dipo-direct-ready-then-stock-0", FakeDipoBridge.started.isEmpty());

        // Case 13: PP & DiPO A -> B service replacement interleave (old A runnable MUST NOT wipe B's pending/dispatching -> B = 1!)
        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        FakePpService ppA = new FakePpService(), ppB = new FakePpService();
        ApFixture.install(rt, 2);
        DanpungExistingAp.attachPp(ppA);
        rt.now = 300000L; rt.discovery = "1;8;23;1;0"; ExistingApClient.pollOnce();
        check("qi13-ppA-defer", DanpungExistingAp.ppTurnOn());
        rt.now = 301000L; rt.setReady(23, 2, 301000L, 304000L, 5220, 44); // queues R_A (not drained!)
        DanpungExistingAp.attachPp(ppB); // replace A -> B BEFORE R_A runs!
        rt.now = 302000L; rt.discovery = "1;8;23;3;0"; ExistingApClient.pollOnce();
        check("qi13-ppB-defer", DanpungExistingAp.ppTurnOn());
        rt.now = 303000L; rt.setReady(23, 4, 303000L, 306000L, 5220, 44); // queues R_B behind R_A!
        check("qi13-pp-two-runnables-queued", rt.posted.size() == 2);
        rt.drain(); // R_A runs FIRST, must NOT wipe ppB's pendingPp/ppDispatching; R_B runs SECOND -> ppB = 1!
        check("qi13-pp-replace-A0-B1", ppA.dgCalls == 0 && ppB.dgCalls == 1);

        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        FakeDipoBridge.reset();
        ApFixture.install(rt, 4);
        DanpungExistingAp.attachDipo(dipoA);
        rt.now = 310000L; rt.discovery = "1;8;24;1;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipoA);
        rt.now = 311000L; rt.discovery = "1;1;24;2;0"; ExistingApClient.pollOnce(); // queues R_A (not drained!)
        DanpungExistingAp.attachDipo(dipoB); // replace A -> B BEFORE R_A runs!
        rt.now = 312000L; rt.discovery = "1;8;24;3;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipoB);
        rt.now = 313000L; rt.discovery = "1;1;24;4;0"; ExistingApClient.pollOnce(); // queues R_B behind R_A!
        check("qi13-dipo-two-runnables-queued", rt.posted.size() == 2);
        rt.drain(); // R_A runs FIRST, must NOT wipe dipoB; R_B runs SECOND -> dipoB = 1!
        check("qi13-dipo-replace-A0-B1", FakeDipoBridge.started.size() == 1 && FakeDipoBridge.started.get(0) == dipoB);

        // Case 14: Same-service re-request interleave for PP & DiPO (older runnable MUST NOT wipe newer request -> 1!)
        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        FakePpService ppSame = new FakePpService();
        ApFixture.install(rt, 2);
        DanpungExistingAp.attachPp(ppSame);
        rt.now = 320000L; rt.discovery = "1;8;25;1;0"; ExistingApClient.pollOnce();
        check("qi14-pp-req1", DanpungExistingAp.ppTurnOn());
        rt.now = 321000L; rt.setReady(25, 2, 321000L, 324000L, 5220, 44); // queues R1 (seq=1)
        rt.now = 332000L; rt.discovery = "1;8;25;3;0"; ExistingApClient.pollOnce(); // past req1 deadline!
        check("qi14-pp-req2", DanpungExistingAp.ppTurnOn()); // fresh same-service request (seq=2, new deadline)
        rt.now = 333000L; rt.setReady(25, 4, 333000L, 336000L, 5220, 44); // queues R2 (seq=2) behind R1
        check("qi14-pp-same-two-queued", rt.posted.size() == 2);
        rt.drain(); // R1 sees seq mismatch and exits BEFORE touching pendingPp/ppDispatching; R2 dispatches 1x!
        check("qi14-pp-same-rerequest-1", ppSame.dgCalls == 1);

        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        FakeDipoBridge.reset();
        ApFixture.install(rt, 4);
        DanpungExistingAp.attachDipo(dipoA);
        rt.now = 340000L; rt.discovery = "1;8;26;1;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipoA);
        rt.now = 341000L; rt.discovery = "1;1;26;2;0"; ExistingApClient.pollOnce(); // queues R1 (seq=1)
        rt.now = 352000L; rt.discovery = "1;8;26;3;0"; ExistingApClient.pollOnce(); // past req1 deadline!
        FakeDipoBridge.ensureHotspot(dipoA); // fresh same-service request (seq=2, new deadline)
        rt.now = 353000L; rt.discovery = "1;1;26;4;0"; ExistingApClient.pollOnce(); // queues R2 (seq=2) behind R1
        check("qi14-dipo-same-two-queued", rt.posted.size() == 2);
        rt.drain(); // R1 sees seq mismatch and exits BEFORE touching pendingDipo/dipoDispatching; R2 dispatches 1x!
        check("qi14-dipo-same-rerequest-1", FakeDipoBridge.started.size() == 1 && FakeDipoBridge.started.get(0) == dipoA);
        // Active (unexpired) same-service re-request interleave for PP & DiPO -> still dispatches exactly 1x!
        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        ppSame = new FakePpService();
        ApFixture.install(rt, 2);
        DanpungExistingAp.attachPp(ppSame);
        rt.now = 360000L; rt.discovery = "1;8;27;1;0"; ExistingApClient.pollOnce();
        check("qi14-pp-active-req1", DanpungExistingAp.ppTurnOn());
        rt.now = 361000L; rt.setReady(27, 2, 361000L, 364000L, 5220, 44); // queues R1 (seq=1)
        rt.now = 362000L; rt.discovery = "1;8;27;3;0"; ExistingApClient.pollOnce(); // within deadline!
        check("qi14-pp-active-req2", DanpungExistingAp.ppTurnOn()); // bumps seq=2, clears ppDispatching
        rt.now = 363000L; rt.setReady(27, 4, 363000L, 366000L, 5220, 44); // queues R2 (seq=2)
        check("qi14-pp-active-two-queued", rt.posted.size() == 2);
        rt.drain();
        check("qi14-pp-active-rerequest-1", ppSame.dgCalls == 1);

        ApFixture.reset();
        ApFixture.stockHooks(FakePpHelper.class.getName(), FakeDipoBridge.class.getName(), Object.class);
        FakeDipoBridge.reset();
        ApFixture.install(rt, 4);
        DanpungExistingAp.attachDipo(dipoA);
        rt.now = 370000L; rt.discovery = "1;8;28;1;0"; ExistingApClient.pollOnce();
        FakeDipoBridge.ensureHotspot(dipoA);
        rt.now = 371000L; rt.discovery = "1;1;28;2;0"; ExistingApClient.pollOnce(); // queues R1 (seq=1)
        rt.now = 372000L; rt.discovery = "1;8;28;3;0"; ExistingApClient.pollOnce(); // within deadline!
        FakeDipoBridge.ensureHotspot(dipoA); // bumps seq=2, clears dipoDispatching
        rt.now = 373000L; rt.discovery = "1;1;28;4;0"; ExistingApClient.pollOnce(); // queues R2 (seq=2)
        check("qi14-dipo-active-two-queued", rt.posted.size() == 2);
        rt.drain();
        check("qi14-dipo-active-rerequest-1", FakeDipoBridge.started.size() == 1 && FakeDipoBridge.started.get(0) == dipoA);

        ApFixture.reset();
    }

    static void recheckQueuedPhone() throws Exception {
        StringBuilder stale=new StringBuilder();
        for (SwitchCore.Peer next : new SwitchCore.Peer[]{AA1,CP2}) {
            for(int action=0;action<=5;action++) {
                MatrixCase c=new MatrixCase();
                final FakeSwitchEnv e=c.e;
                try {
                    c.open(Radio.values()[0],CP1,null);
                    check("terminal tap is not a reselect",!c.tap(next));
                    Message copy=c.retry(CP1,next,"terminal");
                    c.ap.now=e.now+=SwitchCore.RETRY_DELAY_MS;
                    final int change=action;
                    Runnable switchPhone=new Runnable() {public void run() {
                        if(change==1||change==4)e.user=1;
                        if(change==2||change==5)e.lookupPeer=AA2;
                        if(change==3)e.requested=AA2;
                    }};
                    if(action<4)e.onPaired=switchPhone; else e.onStopRead=switchPhone;
                    boolean delivered=DanpungPendingSwitch.beforeMessage(e.handler,copy);
                    check("terminal reentry reached", e.onPaired==null && e.onStopRead==null);
                    if(delivered!=(action==0) || DanpungPendingSwitch.beforeMessage(e.handler,copy))
                        stale.append(next.type).append('/').append(action).append(' ');
                } finally { c.close(null); }
            }
        }
        check("terminal stale delivery "+stale,stale.length()==0);
    }

    static void testPhoneProjectionSwitch() throws Exception {
        recheckQueuedPhone();
        for (int i=0;i<5;i++) {
            final int change=i;
            final FakeSwitchEnv phone=new FakeSwitchEnv();
            SwitchFixture.useRuntime(phone);
            SwitchFixture.useProbe(phone);
            phone.holdersMask=1;phone.wiredCpFlag=1;
            DanpungPendingSwitch.selectionStart(phone.service);
            DanpungPendingSwitch.selected(phone.service,AA1,AA1.address);
            phone.onWired=new Runnable() {public void run() {
                if(change==1)phone.user=1;
                if(change==2)phone.paired=false;
                if(change==3)phone.lookupPeer=AA2;
                if(change==4)phone.now+=60000;
            }};
            DanpungPendingSwitch.busy(phone.service,AA1.address,AA1.serial);
            check("wired CP stop must still own the live selection "+change,
                    phone.onWired==null && phone.endCalls==(i==0?1:0));
        }
        // #38: HolderTable epoch-bound cooldown.
        HolderTable ht = new HolderTable();
        ht.report(CP1, 3, 1000L);
        int ep1 = ht.get(1).epoch;
        ht.asked(1, ep1, 1000L);
        check("sw38-same-epoch-blocked-within-8s", !ht.mayAsk(1, ep1, 5000L));
        ht.report(CP1, 3, 2000L); // duplicate status 3 keeps same epoch
        check("sw38-dup-status3-keeps-epoch", ht.get(1).epoch == ep1 && !ht.mayAsk(1, 5000L));
        ht.report(CP1, 1, 3000L); // status=1 is END
        ht.report(CP1, 3, 3500L); // same phone reattaches -> new epoch!
        int ep2 = ht.get(1).epoch;
        check("sw38-reattach-new-epoch-allows-ask-within-8s", ep2 != ep1 && ht.mayAsk(1, ep2, 5000L));

        // #3: Pre-call endProtocol failure rolls back otherAsked & HolderTable cooldown; exception keeps cooldown.
        FakeSwitchEnv env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.holdersMask = 1;
        env.records.put(CP1.address, new int[]{3, 1});
        env.records.put(AA1.address, new int[]{0, 1});
        DanpungPendingSwitch.status(env.callback, CP1, 3);
        env.current = EMPTY; env.currentStatus = 0;
        DanpungPendingSwitch.selectionStart(env.service);
        check("sw3-select-empty-aa", !DanpungPendingSwitch.selected(env.service, AA1, AA1.address));
        env.endProtocolMode = 0; // pre-call d.dV() == false
        DanpungPendingSwitch.busy(env.service, AA1.address, AA1.serial);
        check("sw3-precall-0-ends", env.endCalls == 0);
        env.endProtocolMode = 1; // now succeeds on retry within deadline!
        env.now += 500L;
        DanpungPendingSwitch.busy(env.service, AA1.address, AA1.serial);
        check("sw3-retry-after-precall-rollback-succeeds", env.endCalls == 1 && env.lastEnded.same(CP1));

        // #45: Same wired CP reactivation revives wait & withdraws stale +1000ms timer.
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.holdersMask = 1; env.wiredCpFlag = 1; env.current = EMPTY; env.currentStatus = 0;
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
        DanpungPendingSwitch.busy(env.service, AA1.address, AA1.serial);
        check("sw45-wired-end-requested", env.endCalls == 1);
        env.now = 2000L; env.holdersMask = 0; env.wiredCpFlag = 0;
        DanpungPendingSwitch.status(env.callback, WIRED_CP, 4); // first end at 2000 -> queues +1000ms
        check("sw45-first-end-queued-1000ms", !env.queue.isEmpty() && env.delays.get(env.delays.size() - 1) == 1000L);
        Message staleMsg = env.queue.get(env.queue.size() - 1);
        env.now = 2200L; env.holdersMask = 1; env.wiredCpFlag = 1;
        DanpungPendingSwitch.status(env.callback, WIRED_CP, 3); // reactivates!
        check("sw45-stale-end-withdrawn", !env.queue.contains(staleMsg) && !DanpungPendingSwitch.beforeMessage(env.handler, staleMsg));
        env.now = 2900L; env.holdersMask = 0; env.wiredCpFlag = 0;
        DanpungPendingSwitch.status(env.callback, WIRED_CP, 4); // final actual end at 2900!
        check("sw45-final-end-requeued-1000ms", !env.queue.isEmpty() && env.delays.get(env.delays.size() - 1) == 1000L);
        Message finalMsg = env.popLast();
        env.now = 3900L; // 1000ms after final end (2900)
        check("sw45-delivers-at-final-end-plus-1000", DanpungPendingSwitch.beforeMessage(env.handler, finalMsg));

        // #44: Unmarked cpStopping copy works even when enqueue copies Message, preserves arg1/obj,
        // restores arg2 on delivery, blocked on reselect/reset/resetAll/remove, unrelated stock message kept.
        for (String ev : new String[]{"none", "reselect", "reset", "resetAll", "remove"}) {
            env = new FakeSwitchEnv();
            SwitchFixture.useRuntime(env);
            SwitchFixture.useProbe(env);
            env.current = CP1; env.currentStatus = 3; env.requested = AA1;
            DanpungPendingSwitch.selectionStart(env.service);
            DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
            Message orig = Message.obtain(); orig.what = 0; orig.arg1 = 0; orig.arg2 = 0; orig.obj = AA1.messageText();
            DanpungPendingSwitch.endScheduled(env.callback, CP1, 4, orig);
            env.cpStopping = true;
            check("sw44-defers-" + ev, !DanpungPendingSwitch.beforeMessage(env.handler, orig));
            Message queuedCopy = env.popLast();
            check("sw44-copy-preserves-arg1-obj-" + ev,
                    queuedCopy.what == orig.what && queuedCopy.arg1 == orig.arg1 && queuedCopy.obj == orig.obj);
            // Simulate Fake.enqueue copying Message into a new instance!
            Message delivered = Message.obtain();
            delivered.what = queuedCopy.what; delivered.arg1 = queuedCopy.arg1;
            delivered.arg2 = queuedCopy.arg2; delivered.obj = queuedCopy.obj;
            Message unrelated = Message.obtain(); unrelated.what = 0; unrelated.obj = orig.obj;
            if ("reselect".equals(ev)) DanpungPendingSwitch.selectionStart(env.service);
            else if ("reset".equals(ev)) DanpungPendingSwitch.reset(env.service);
            else if ("resetAll".equals(ev)) DanpungPendingSwitch.resetAll(env.service);
            else if ("remove".equals(ev)) DanpungPendingSwitch.targetRemoved(env.service, AA1.address, AA1.serial);
            env.cpStopping = false;
            boolean ok = DanpungPendingSwitch.beforeMessage(env.handler, delivered);
            check("sw44-delivery-" + ev, ok == "none".equals(ev));
            if ("none".equals(ev)) check("sw44-restores-arg2", delivered.arg2 == 0);
            check("sw44-unrelated-stock-allowed-" + ev, DanpungPendingSwitch.beforeMessage(env.handler, unrelated));
        }

        // Stop copies can outlive the bounded ticket list. The projection
        // handler must never reinterpret a cancelled copy as a fresh tap.
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.cpStopping = true;
        Message oldest = null;
        for (int i = 0; i < 10; i++) {
            DanpungPendingSwitch.selectionStart(env.service);
            Message m = Message.obtain(); m.what = 0; m.obj = AA1.messageText();
            check("defer-queued-" + i, !DanpungPendingSwitch.beforeMessage(env.handler, m));
            Message copy = env.popLast();
            if (i == 0) oldest = copy;
        }
        env.cpStopping = false;
        check("evicted-stop-copy-must-not-reopen-the-first-phone",
                !DanpungPendingSwitch.beforeMessage(env.handler, oldest));
        Message normal = Message.obtain(); normal.obj = oldest.obj;
        check("eviction-keeps-an-unmarked-stock-message", DanpungPendingSwitch.beforeMessage(env.handler, normal));
        for (int changed = 0; changed < 2; changed++) {
            env.cpStopping = true;
            Message m = Message.obtain(); m.what = 0; m.arg1 = 23; m.arg2 = 71; m.obj = AA1.messageText();
            check("oem-args-queued", !DanpungPendingSwitch.beforeMessage(env.handler, m));
            Message copy = env.popLast(), delivered = Message.obtain();
            delivered.obj = copy.obj; delivered.arg1 = copy.arg1; delivered.arg2 = copy.arg2;
            if (changed == 1) DanpungPendingSwitch.selectionStart(env.service);
            env.cpStopping = false;
            check("oem-args-copied-delivery-" + changed,
                    DanpungPendingSwitch.beforeMessage(env.handler, delivered) == (changed == 0));
            if (changed == 0) check("restore-both-oem-args", delivered.arg1 == 23 && delivered.arg2 == 71);
            Message repeat = Message.obtain();
            repeat.obj = copy.obj; repeat.arg1 = copy.arg1; repeat.arg2 = copy.arg2;
            check("deferred-copy-must-be-single-use", !DanpungPendingSwitch.beforeMessage(env.handler, repeat));
        }

        env.queue.clear();
        env.reselectOnStop = true;
        env.cpStopping = true;
        Message changedInside = Message.obtain(); changedInside.obj = AA1.messageText();
        check("reentrant-selection-does-not-retag-old-go", !DanpungPendingSwitch.beforeMessage(env.handler, changedInside)
                && env.queue.isEmpty());

        // #52: Real V039 tap order (c() queues what=4 BEFORE g() calls selectionStart() + selected()):
        // A's late final status does NOT cancel B's what=4; B's own final status cancels B's what=4!
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        Message t4 = Message.obtain(); t4.what = 4; t4.obj = AA2.address;
        env.hasTimer4 = true;
        DanpungPendingSwitch.queued(env.service, t4); // c(AA2) BEFORE g(AA2)
        DanpungPendingSwitch.selectionStart(env.service); // g(AA2) bumps selectionEpoch!
        DanpungPendingSwitch.selected(env.service, AA2, AA2.address); // promotes timeoutSelEpoch!
        check("sw52-foreign-A-blocked-from-cancelling-B", !DanpungPendingSwitch.allowFinalTimeoutCancel(env.service, AA1.address, 2));
        check("sw52-B-own-final-cancels-B", DanpungPendingSwitch.allowFinalTimeoutCancel(env.service, AA2.address, 2));

        // A stale status can carry the same BT address under another user.
        // Its status must not drop the current user's timeout ownership.
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        t4 = Message.obtain(); t4.what = 4; t4.obj = AA2.address;
        DanpungPendingSwitch.queued(env.service, t4);
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA2, AA2.address);
        DanpungPendingSwitch.status(env.callback, new SwitchCore.Peer(AA2.address,"aa2",2,1,1), 3);
        check("sw52-stale-user-same-address-keeps-original-timer",
                !DanpungPendingSwitch.allowFinalTimeoutCancel(env.service, AA1.address, 2));
        env.throwOnUser = true;
        check("sw52-failed-user-lookup-keeps-known-timer",
                !DanpungPendingSwitch.allowFinalTimeoutCancel(env.service, AA2.address, 2));
        env.throwOnUser = false;
        check("sw52-after-lookup-failed-foreign-user-still-cannot-finish",
                !DanpungPendingSwitch.allowFinalTimeoutCancel(env.service, AA1.address, 2));
        check("sw52-original-user-can-still-complete",
                DanpungPendingSwitch.allowFinalTimeoutCancel(env.service, AA2.address, 2));

        // A selection may queue the same String instance more than once.
        // Its address cannot identify the actual 65-second timer.
        final FakeSwitchEnv repeated = new FakeSwitchEnv();
        SwitchFixture.useRuntime(repeated);
        SwitchFixture.useProbe(repeated);
        final Message firstTimer = Message.obtain(), secondTimer = Message.obtain();
        firstTimer.what = secondTimer.what = 4;
        firstTimer.obj = secondTimer.obj = AA2.address;
        DanpungPendingSwitch.queued(repeated.service, firstTimer);
        repeated.onUser = new Runnable() { public void run() {
            DanpungPendingSwitch.queued(repeated.service, secondTimer);
        }};
        check("sw52-reentrant-same-address-final-cannot-cancel-new-timer",
                !DanpungPendingSwitch.allowFinalTimeoutCancel(repeated.service, AA2.address, 2));
        check("sw52-discard-same-address-prior-message",
                !DanpungPendingSwitch.beforeMessage(repeated.handler, firstTimer));
        check("sw52-keep-same-address-live-message",
                DanpungPendingSwitch.beforeMessage(repeated.handler, secondTimer));
        Message[] burst = new Message[5];
        for (int i=0;i<burst.length;i++) {
            Message m = burst[i] = Message.obtain(); m.what = 4; m.obj = new String(AA1.address);
            DanpungPendingSwitch.queued(repeated.service, m);
        }
        for (int i=0;i<burst.length;i++) {
            check("sw52-burst-timeout-" + i,
                    DanpungPendingSwitch.beforeMessage(repeated.handler,burst[i]) == (i==burst.length-1));
        }
        Message unseen = Message.obtain(); unseen.what = 4; unseen.obj = new String(AA2.address);
        check("sw52-unobserved-stock-timeout", DanpungPendingSwitch.beforeMessage(repeated.handler,unseen));
        DanpungPendingSwitch.queued(repeated.service,firstTimer);
        check("sw52-recycled-message-can-own-a-new-timer",
                DanpungPendingSwitch.beforeMessage(repeated.handler, firstTimer));

        // A real what=4 carries the projection type in arg1. A delayed CP
        // terminal callback must not delete AA's timeout for the same peer.
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        t4 = Message.obtain(); t4.what = 4; t4.arg1 = 2; t4.obj = AA2.address;
        DanpungPendingSwitch.queued(env.service,t4);
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service,AA2,AA2.address);
        check("sw52-cross-protocol-final", !DanpungPendingSwitch.allowFinalTimeoutCancel(env.service,AA2.address,1));
        check("sw52-own-protocol-final", DanpungPendingSwitch.allowFinalTimeoutCancel(env.service,AA2.address,2));

        DanpungPendingSwitch.queued(env.service,t4);
        DanpungPendingSwitch.status(env.callback,new SwitchCore.Peer(AA2.address,"cp",1,1,0),3);
        check("sw52-cross-protocol-status", !DanpungPendingSwitch.allowFinalTimeoutCancel(env.service,AA1.address,2));
        check("sw52-own-protocol-status", DanpungPendingSwitch.allowFinalTimeoutCancel(env.service,AA2.address,2));

        // Failed IUserService read at enqueue must not turn a known device's
        // timer into an all-profile wildcard until the tap identifies the user.
        env.throwOnUser = true;
        DanpungPendingSwitch.queued(env.service,t4);
        env.throwOnUser = false;
        env.user = 1;
        check("sw52-missing-registration-user", !DanpungPendingSwitch.allowFinalTimeoutCancel(env.service,AA2.address,2));
        env.user = 0;
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service,AA2,AA2.address);
        check("sw52-identified-by-matching-tap", DanpungPendingSwitch.allowFinalTimeoutCancel(env.service,AA2.address,2));

        DanpungPendingSwitch.queued(env.service,t4);
        int revision=DanpungPendingSwitch.timeoutRevision();
        check("sw52-no-cp-completion-for-aa", !DanpungPendingSwitch.allowConnectedTimeoutCancel(env.service,
                new SwitchCore.Peer(AA2.address,"cp",1,1,0),revision));
        check("sw52-no-wired-completion", !DanpungPendingSwitch.allowConnectedTimeoutCancel(env.service,
                new SwitchCore.Peer(AA2.address,"aa",2,0,0),revision));
        check("sw52-no-other-profile", !DanpungPendingSwitch.allowConnectedTimeoutCancel(env.service,
                new SwitchCore.Peer(AA2.address,"aa",2,1,1),revision));
        check("sw52-no-other-device", !DanpungPendingSwitch.allowConnectedTimeoutCancel(env.service,AA1,revision));
        DanpungPendingSwitch.queued(env.service,t4);
        check("sw52-same-phone-requeued-during-connected",
                !DanpungPendingSwitch.allowConnectedTimeoutCancel(env.service,AA2,revision));
        int current=DanpungPendingSwitch.timeoutRevision();
        DanpungPendingSwitch.status(env.callback,AA2,3);
        check("sw52-confirmed-still-awaiting-oem",
                !DanpungPendingSwitch.allowFinalTimeoutCancel(env.service,AA1.address,2));
        check("sw52-correct-connection-finishes",
                DanpungPendingSwitch.allowConnectedTimeoutCancel(env.service,AA2,current));
        check("sw52-no-owned-timer-stock", DanpungPendingSwitch.allowFinalTimeoutCancel(env.service,AA1.address,2));
        // #54: apWaitSet / apWaitConsume freshness across valid, selectionStart, resetAll, targetRemoved, user switch.
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        DanpungPendingSwitch.apWaitSet(env.service, AA1.address, true, true);
        check("sw54-valid-ap-wait-consumes-true", DanpungPendingSwitch.apWaitConsume(env.service, AA1.address, 0));
        DanpungPendingSwitch.apWaitSet(env.service, AA1.address, false, false);
        DanpungPendingSwitch.selectionStart(env.service);
        check("sw54-reselect-invalidates-ap-wait", !DanpungPendingSwitch.apWaitConsume(env.service, AA1.address, 0));
        DanpungPendingSwitch.apWaitSet(env.service, AA1.address, false, false);
        DanpungPendingSwitch.resetAll(env.service);
        check("sw54-resetAll-invalidates-ap-wait", !DanpungPendingSwitch.apWaitConsume(env.service, AA1.address, 0));
        DanpungPendingSwitch.apWaitSet(env.service, AA1.address, false, false);
        check("sw54-wrong-user-invalidates-ap-wait", !DanpungPendingSwitch.apWaitConsume(env.service, AA1.address, 1));

        // #53: holders=-1 preserves HolderTable, while confirmed mask>=0 bit-clear marks holder stale (DualSwitchTest:88).
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.records.put(CP1.address, new int[]{3, 1});
        env.records.put(AA1.address, new int[]{0, 1});
        DanpungPendingSwitch.status(env.callback, CP1, 3);
        env.current = EMPTY; env.currentStatus = 0;
        env.holdersMask = -1; // Binder failure -> preserve HolderTable!
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
        env.holdersMask = 1; // Recover -> CP1 still in HolderTable and gets ended!
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
        DanpungPendingSwitch.busy(env.service, AA1.address, AA1.serial);
        check("sw53-binder-minus1-preserves-holder", env.endCalls == 1 && env.lastEnded.same(CP1));
        env.now += 9000L; // past cooldown
        env.holdersMask = 0; // Confirmed bit-clear (mask >= 0) -> marks CP1 stale!
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
        env.holdersMask = 1; // Without new CP status, stale entry stays cleared!
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
        DanpungPendingSwitch.busy(env.service, AA1.address, AA1.serial);
        check("sw53-confirmed-bitclear-stales-holder", env.endCalls == 1);

        // Handler cancellation can race a profile, selection, holder or timeout change.
        // Never issue an old screen launch or erase a replacement timer in the callback.
        String stale="";
        for (final SwitchCore.Peer selected:new SwitchCore.Peer[]{AA1,CP1}) {
            for (final int action:new int[]{0,1,2,3,4,5,6}) {
                final FakeSwitchEnv tap=new FakeSwitchEnv();
                SwitchFixture.useRuntime(tap); SwitchFixture.useProbe(tap);
                tap.holdersMask=selected.type;
                tap.records.put(selected.address,new int[]{3,1});
                DanpungPendingSwitch.status(tap.callback,selected,3);
                if (selected==AA1) { tap.current=AA1; tap.currentStatus=3; }
                DanpungPendingSwitch.selectionStart(tap.service);
                tap.duringDrop=new Runnable() { public void run() {
                    if (action==1) tap.user=1;
                    if (action==2) DanpungPendingSwitch.selectionStart(tap.service);
                    if (action==3) {
                        tap.holdersMask=0;
                        DanpungPendingSwitch.status(tap.callback,selected,4);
                    }
                    if (action==4) {
                        Message timer=Message.obtain();timer.what=4;timer.obj=new String(selected.address);
                        DanpungPendingSwitch.queued(tap.service,timer);
                    }
                    if (action==5) DanpungPendingSwitch.resetAll(tap.service);
                    if (action==6) DanpungPendingSwitch.destroyed(tap.service);
                }};
                tap.hasTimer4=true;
                boolean handled=DanpungPendingSwitch.selected(tap.service,selected,selected.address);
                int count=tap.aaShows+tap.cpShows;
                if (!handled || tap.hasTimer4) stale+=" resumed-after-removal:"+selected.type+"/"+action;
                if (tap.duringDrop!=null || count!=(action==0?1:0)) stale+=" "+selected.type+"/"+action+"="+count;
                if (action==4 && DanpungPendingSwitch.allowFinalTimeoutCancel(tap.service,AA2.address,2))
                    stale+=" lost:"+selected.type;
            }
        }
        check("live tap staleness"+stale,stale.isEmpty());

        // #58 & #59: Sole AA in slot & sole CP with empty slot open screen 1x with 0 self-termination;
        // connectionTimedOut never wipes live HolderTable entry.
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.holdersMask = 2; env.gpmStatus = 6; env.gpmMode = 2;
        env.records.put(AA1.address, new int[]{3, 1});
        DanpungPendingSwitch.status(env.callback, AA1, 3);
        env.current = AA1; env.currentStatus = 3; env.requested = EMPTY;
        DanpungPendingSwitch.selectionStart(env.service);
        check("sw58-sole-aa-in-slot-handled", DanpungPendingSwitch.selected(env.service, AA1, AA1.address) && env.aaShows == 1);

        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.holdersMask = 1;
        env.records.put(CP1.address, new int[]{3, 1});
        DanpungPendingSwitch.status(env.callback, CP1, 3);
        env.current = EMPTY; env.currentStatus = 0; env.requested = EMPTY;
        DanpungPendingSwitch.selectionStart(env.service);
        check("sw59-sole-cp-empty-slot-handled", DanpungPendingSwitch.selected(env.service, CP1, CP1.address) && env.cpShows == 1);
        // connectionTimedOut for CP1 must NOT wipe CP1 from HolderTable -> subsequent AA tap still ends CP1!
        DanpungPendingSwitch.connectionTimedOut(env.service, CP1.address, 1);
        env.records.put(AA1.address, new int[]{0, 1});
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
        DanpungPendingSwitch.busy(env.service, AA1.address, AA1.serial);
        check("sw59-cp-holder-survived-timeout-and-ended-on-switch", env.endCalls == 1 && env.lastEnded.same(CP1));

        // #60: CP end at 9000..10000ms grants single +1000ms handover; 10001ms is rejected; normal selection still expires at 10001ms.
        for (long endAt : new long[]{9000L, 9001L, 9999L, 10000L}) {
            env = new FakeSwitchEnv();
            SwitchFixture.useRuntime(env);
            SwitchFixture.useProbe(env);
            env.now = 0L; env.current = CP1; env.currentStatus = 3; env.requested = AA1;
            DanpungPendingSwitch.selectionStart(env.service);
            DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
            env.now = endAt;
            check("sw60-endNotReady-" + endAt, DanpungPendingSwitch.endNotReady(env.callback, CP1, 4));
            Message m = env.popLast();
            env.now = endAt + 1000L; env.current = EMPTY; env.currentStatus = 0;
            check("sw60-delivers-at-" + (endAt + 1000L), DanpungPendingSwitch.beforeMessage(env.handler, m));
        }
        // #61: connectDelegated consumes +1s reservation ONLY for matching (service, user, target, ppType, transfer).
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.now = 0L; env.current = CP1; env.currentStatus = 3; env.requested = AA1;
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
        env.now = 500L;
        check("sw61-queued-handover", DanpungPendingSwitch.endNotReady(env.callback, CP1, 4));
        check("sw61-wrong-phone-does-not-consume", env.queue.size() == 1);
        DanpungPendingSwitch.connectDelegated(env.service, 2, AA2.address, AA2.serial, 1);
        check("sw61-still-queued-after-wrong-phone", env.queue.size() == 1);
        DanpungPendingSwitch.connectDelegated(env.service, 2, AA1.address, AA1.serial, 1);
        check("sw61-consumed-after-matching-delegation", env.queue.isEmpty());

        // A retry can observe an old user/peer at entry and a different one after the pairing lookup.
        String retried="";
        for (final int action:new int[]{0,1,2,3,4,5}) {
            final FakeSwitchEnv phone=new FakeSwitchEnv();
            SwitchFixture.useRuntime(phone); SwitchFixture.useProbe(phone);
            phone.now=0; phone.current=CP1; phone.currentStatus=3; phone.requested=AA1;
            DanpungPendingSwitch.selectionStart(phone.service);
            DanpungPendingSwitch.selected(phone.service,AA1,AA1.address);
            DanpungPendingSwitch.sppRequest(phone.service,AA1.address,0);
            Message retry=phone.popLast();
            phone.now=3500L;
            phone.onPaired=new Runnable() { public void run() {
                if (action==1) phone.user=1;
                if (action==2) phone.lookupPeer=AA2;
                if (action==3) phone.requested=AA2;
                if (action==4) DanpungPendingSwitch.selectionStart(phone.service);
                if (action==5) phone.now=12001L;
            }};
            DanpungPendingSwitch.beforeMessage(phone.handler,retry);
            if (phone.onPaired!=null || phone.sppCalls!=(action==0?1:0)
                    || phone.queue.size()!=(action==0?1:0))
                retried+=" "+action+"="+phone.sppCalls+"/"+phone.queue.size();
        }
        check("SPP retry after pairing changes (calls/queued)"+retried,retried.isEmpty());

        // #7, #18, #37, #51, #53 + obs A: SPP retry checks.
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.now = 0L; env.current = CP1; env.currentStatus = 3; env.requested = AA1;
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
        // #18: expired ticket does NOT arm SPP retry!
        env.now = 10001L;
        DanpungPendingSwitch.sppRequest(env.service, AA1.address, 0);
        check("sw18-expired-ticket-does-not-arm-spp", env.queue.isEmpty());

        // Fresh ticket -> arm -> foreign phone SPP (#51) -> transient holders=-1 & lookup exception (#7/obs A) -> 2 fires sealed (#37).
        env.now = 0L;
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
        DanpungPendingSwitch.sppRequest(env.service, AA1.address, 0);
        check("sw51-armed", env.queue.size() == 1);
        DanpungPendingSwitch.sppRequest(env.service, AA2.address, 0); // foreign phone!
        check("sw51-foreign-does-not-cancel", env.queue.size() == 1);

        // Fire 1 at 3500 with holders=-1 (obs A) -> defers +1000ms without aborting!
        Message sppMsg = env.popLast();
        env.now = 3500L; env.holdersMask = -1;
        DanpungPendingSwitch.beforeMessage(env.handler, sppMsg);
        check("obsA-negative-mask-defers-1s", env.queue.size() == 1 && env.delays.get(0) == 1000L && env.sppCalls == 0);

        // Fire at 4500 with lookup exception (#7) -> defers +1000ms without aborting!
        sppMsg = env.popLast();
        env.now = 4500L; env.holdersMask = 0; env.throwOnLookup = true;
        DanpungPendingSwitch.beforeMessage(env.handler, sppMsg);
        check("sw7-lookup-exception-defers-1s", env.queue.size() == 1 && env.delays.get(0) == 1000L && env.sppCalls == 0);

        // Recover at 5500 -> fire 1 succeeds, queues fire 2 (+3500ms); fire 2 at 9000 succeeds -> sealed (#37)!
        sppMsg = env.popLast();
        env.now = 5500L; env.throwOnLookup = false;
        DanpungPendingSwitch.beforeMessage(env.handler, sppMsg);
        check("sw7-fire1-sent", env.sppCalls == 1 && env.queue.size() == 1);
        sppMsg = env.popLast();
        env.now = 9000L;
        DanpungPendingSwitch.beforeMessage(env.handler, sppMsg);
        check("sw37-fire2-sent-and-sealed", env.sppCalls == 2 && env.queue.isEmpty());
        // Another sppRequest for same ticket must NOT restart counters (#37)!
        env.now = 9500L;
        DanpungPendingSwitch.sppRequest(env.service, AA1.address, 0);
        check("sw37-exhausted-ticket-does-not-rearm", env.queue.isEmpty());

        // #7: Exception inside requestSpp (unknown receipt) does NOT schedule another auto-repeat!
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.now = 0L; env.current = CP1; env.currentStatus = 3; env.requested = AA1;
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
        DanpungPendingSwitch.sppRequest(env.service, AA1.address, 0);
        sppMsg = env.popLast();
        env.now = 3500L; env.throwOnSpp = true;
        DanpungPendingSwitch.beforeMessage(env.handler, sppMsg);
        check("sw7-unknown-receipt-no-auto-repeat", env.sppCalls == 1 && env.queue.isEmpty());

        // Issue #1 (0.9.6-r3): live wireless AA (mask=2, gpm=6, oem=2) + empty slot -> CP tap ends AA first,
        // 20ms handover after AA END, early mask bit-2 clear holds once for 20ms, AA reactivation revives wait,
        // gpm!=6 does not enable endFirst, and selectDual (reason=17) retains ready[1]==1 guard.
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.holdersMask = 2; env.gpmStatus = 6; env.gpmMode = 2;
        env.records.put(AA1.address, new int[]{2, 1});
        env.records.put(CP1.address, new int[]{0, 0});
        DanpungPendingSwitch.status(env.callback, AA1, 2);
        DanpungPendingSwitch.connectionTimedOut(env.service, AA1.address, 2);
        env.current = EMPTY; env.currentStatus = 0; env.requested = EMPTY;
        DanpungPendingSwitch.selectionStart(env.service);
        check("sw-r3-aa-empty-select", !DanpungPendingSwitch.selected(env.service, CP1, CP1.address));
        check("sw-r3-immediate-0ms", env.queue.size() == 1 && env.delays.get(0) == 0L);
        Message r3m0 = env.popLast();
        check("sw-r3-m0-delivers", DanpungPendingSwitch.beforeMessage(env.handler, r3m0));
        DanpungPendingSwitch.busy(env.service, CP1.address, CP1.serial);
        check("sw-r3-ends-aa-once", env.endCalls == 1 && env.lastEnded.same(AA1));
        env.now = 2000L; env.holdersMask = 0; env.gpmStatus = 0;
        DanpungPendingSwitch.status(env.callback, AA1, 4);
        check("sw-r3-handover-20ms", env.queue.size() == 1 && env.delays.get(0) == 20L);
        Message staleAaEnd = env.queue.get(0);
        // AA reactivates before 20ms CP handover -> withdraws stale 20ms handover and revives wait.
        env.now = 2010L; env.holdersMask = 2; env.gpmStatus = 6;
        DanpungPendingSwitch.status(env.callback, AA1, 3);
        check("sw-r3-reactivate-withdraws-20ms", !env.queue.contains(staleAaEnd) && !DanpungPendingSwitch.beforeMessage(env.handler, staleAaEnd));
        env.now = 2400L; env.holdersMask = 0; env.gpmStatus = 0;
        DanpungPendingSwitch.status(env.callback, AA1, 4);
        check("sw-r3-final-end-20ms", env.queue.size() == 1 && env.delays.get(0) == 20L);
        Message finalCp = env.popLast();
        env.now = 2420L;
        check("sw-r3-final-cp-delivers", DanpungPendingSwitch.beforeMessage(env.handler, finalCp));

        // Guard: gpmStatus != 6 does NOT enable aaFirst endFirst.
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.holdersMask = 2; env.gpmStatus = 4; env.gpmMode = 2;
        env.records.put(AA1.address, new int[]{2, 1});
        env.records.put(CP1.address, new int[]{0, 0});
        DanpungPendingSwitch.status(env.callback, AA1, 2);
        env.current = EMPTY; env.currentStatus = 0;
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, CP1, CP1.address);
        check("sw-r3-gpm4-not-immediate", env.queue.size() == 1 && env.delays.get(0) == 500L);
        Message mGpm4 = env.popLast();
        env.now += 500L;
        DanpungPendingSwitch.beforeMessage(env.handler, mGpm4);
        DanpungPendingSwitch.busy(env.service, CP1.address, CP1.serial);
        check("sw-r3-gpm4-keeps-ready-guard", env.endCalls == 0);

        // Guard: selectDual (reason=17, same-slot dual holder) still enforces ready[1]==1 (why=9).
        env = new FakeSwitchEnv();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.holdersMask = 3; env.gpmStatus = 6; env.gpmMode = 2;
        env.records.put(AA1.address, new int[]{3, 1});
        env.records.put(CP1.address, new int[]{3, 0}); // ready[1]==0!
        DanpungPendingSwitch.status(env.callback, AA1, 3);
        DanpungPendingSwitch.status(env.callback, CP1, 3);
        env.current = CP1; env.currentStatus = 3; env.requested = CP1;
        DanpungPendingSwitch.selectionStart(env.service);
        DanpungPendingSwitch.selected(env.service, CP1, CP1.address);
        Message origDual = Message.obtain(); origDual.what = 0; origDual.obj = CP1.messageText();
        DanpungPendingSwitch.endScheduled(env.callback, CP1, 4, origDual);
        DanpungPendingSwitch.busy(env.service, CP1.address, CP1.serial);
        check("sw-r3-selectDual-keeps-ready-guard", env.endCalls == 0);

        // Audit P1 (SlotReview): 4 during-paired TOCTOU counterexamples (epoch, other, expired, user -> endCalls=0; baseline -> 1).
        for (final String mode : new String[]{"baseline", "epoch", "other", "expired", "user"}) {
            final FakeSwitchEnv senv = new FakeSwitchEnv();
            SwitchFixture.useRuntime(senv);
            SwitchFixture.useProbe(senv);
            senv.holdersMask = 2; senv.gpmStatus = 6; senv.gpmMode = 2;
            senv.records.put(AA1.address, new int[]{2, 1});
            senv.records.put(CP1.address, new int[]{0, 0});
            DanpungPendingSwitch.status(senv.callback, AA1, 2);
            DanpungPendingSwitch.connectionTimedOut(senv.service, AA1.address, 2);
            senv.current = EMPTY; senv.currentStatus = 0; senv.requested = EMPTY;
            DanpungPendingSwitch.selectionStart(senv.service);
            check("sw-toctou-select-" + mode, !DanpungPendingSwitch.selected(senv.service, CP1, CP1.address));
            Message sm0 = senv.popLast();
            check("sw-toctou-before-" + mode, DanpungPendingSwitch.beforeMessage(senv.handler, sm0));
            if ("epoch".equals(mode)) {
                senv.onPaired = new Runnable() {
                    public void run() {
                        DanpungPendingSwitch.status(senv.callback, AA1, 4);
                        DanpungPendingSwitch.status(senv.callback, AA1, 2);
                    }
                };
            } else if ("other".equals(mode)) {
                senv.onPaired = new Runnable() {
                    public void run() {
                        senv.records.put(AA2.address, new int[]{3, 1});
                        DanpungPendingSwitch.status(senv.callback, AA2, 3);
                    }
                };
            } else if ("expired".equals(mode)) {
                senv.onPaired = new Runnable() {
                    public void run() {
                        senv.now += SwitchCore.TICKET_MAX_MS + 1000L;
                    }
                };
            } else if ("user".equals(mode)) {
                senv.onPaired = new Runnable() {
                    public void run() {
                        senv.user = 1;
                    }
                };
            }
            DanpungPendingSwitch.busy(senv.service, CP1.address, CP1.serial);
            if ("baseline".equals(mode)) {
                check("sw-toctou-baseline-ends-aa1",
                        senv.endCalls == 1 && senv.lastEnded != null && senv.lastEnded.same(AA1));
            } else {
                check("sw-toctou-during-paired-" + mode + "-0-ends", senv.endCalls == 0);
            }
        }

        // #14: SystemProbe 3-class + external decision check (via reflection or direct package check in SystemProbeTest).
        SwitchFixture.useRuntime(null);
        SwitchFixture.useProbe(null);
    }
}
