// Danpung shared climate host regression, 2026-11-12. 0.9.7-r3: D-native single rail, fail-closed.
package kr.danpung.cpc;

import java.io.*;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import android.app.Activity;
import android.os.SystemProperties;
import android.view.View;
import com.google.android.projection.protocol.GalReceiver;
import com.google.android.projection.protocol.VendorExtensionBase;
import kr.danpung.DanpungAaClimateClient;
import kr.danpung.DanpungCarControl;
import kr.danpung.DanpungCcProto;
import kr.danpung.AaCodecProbe;
import kr.danpung.SmartSeatSessionTest;
import kr.danpung.dnative.AaClimateBridgeFixture;
import kr.danpung.dnative.DCarPlayBridge;

/**
 * 공조 레일 호스트 회귀. 공조 판독·명령 변환은 DCore(dp-climate)가 소유하므로 여기서는 DiPO·GPM 쪽 계약만 본다:
 * DCL1 워드 ↔ CarPlay 값(DCoreCpMap), DCB1(DClimateProtocol·DClimateOem·DClimateListeners), CarPlay 카탈로그·VS 세션,
 * DCC4 번호의 양쪽 일치, GPM Car Control 표(DanpungCcProto), 그리고 레일 폐쇄 시 아무것도 보내지 않는 fail-closed.
 */
public final class AaClimateRailTest {
    private static final int AUTO_ID = 354419978;
    private static final byte[] AUTO_PROPERTY = {8, (byte) 0x8a, (byte) 0x8a, (byte) 0x80,
            (byte) 0xa9, 1, 18, 4, 18, 2, 1, 4};

    static void check(String name,boolean ok) {
        System.out.println((ok?"ok   ":"FAIL ")+name);
        if (!ok) throw new AssertionError(name);
    }

    // DCC4 응답 워드 고정값: 0.9.7-r2 DiPO 레거시 판독기가 같은 차량 상태에서 만든 값이다(OPERABLE에 DCore의
    // HVAC 상태 비트 28/29는 없다). GPM 표(DanpungCcProto)의 입력으로만 쓰며, 데몬 쪽 생성 대조는 이 파일의 범위
    // 밖이다. 순서: status, 운전석 half-C, 송풍, 열선 4석, 쓰기 모드,
    // 조수석 half-C, A/C, AUTO, 앞유리, 내기, 송풍구, SYNC, Driver Only, 뒷유리, OPERABLE, 통풍 4석, 외기, 좌석 사양,
    // 핸들 열선, 핸들 단계.
    static final int U = AaClimateMap.AMBIENT_UNKNOWN;
    /** 22.5 C, 송풍 3, 앞좌석 열선 0(사양 6/2), 얼굴 송풍, 모든 토글 조작 가능. */
    static final int[] BASE = {0, 45, 3, 0, 0, -1, -1, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000, 0, -1, -1, -1, U, 0x3311, -1, 0};
    /** 열선 사양 {6,2,1,5}: 앞좌석 3단, 뒷좌석 2단. */
    static final int[] SEATS4 = {0, 45, 3, 0, 0, 0, 0, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000, 0, -1, -1, 0, U, 0x3f19, -1, 0};
    /** 열선 사양 {1,5}: 앞좌석 2단, 둘 다 1단. */
    static final int[] TWO_STAGE = {0, 45, 3, 1, 1, -1, -1, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000, -1, 0, -1, -1, U, 0x302, -1, 0};
    /** 열선+통풍 사양 {5,6,5,6}: 통풍 2단/3단 교대. */
    static final int[] VENT4 = {0, 45, 3, 0, 0, 0, 0, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000, 0, 0, 0, 0, U, 0xafaf, -1, 0};
    /** 송풍기 꺼짐. */
    static final int[] OFF = {0, 45, 0, 0, 0, -1, -1, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000, 0, -1, -1, -1, U, 0x3311, -1, 0};
    static final int[] STEER1 = {0, 45, 3, 0, 0, -1, -1, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000, 0, -1, -1, -1, U, 0x3311, 0, 1};
    static final int[] STEER2 = {0, 45, 3, 0, 0, -1, -1, 2, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000, 0, -1, -1, -1, U, 0x3311, 0, 2};
    static final int[] STEER0 = BASE;
    /** 국내 isNewTempRange: HI 27.5 C(55), SYNC로 조수석도 55. */
    static final int[] KR_HI = {0, 55, 3, 0, 0, -1, -1, 1, 55, 0, 0, 0, 0, 1, 1, 0, 0, 0x400fe000, 0, -1, -1, -1, U, 0x3311, -1, 0};
    /** 전원 미판독: 송풍 -1, POWER_TOGGLE(19) 조작 비트 없음. */
    static final int[] POWER_UNKNOWN = {0, 45, -1, 0, 0, -1, -1, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0x7e000, 0, -1, -1, -1, U, 0x3311, -1, 0};
    /** 캐스퍼 싱글존: 조수석·SYNC·Driver Only -1, 뒷좌석·핸들 없음. */
    static final int[] AX1 = {0, 45, 2, 0, 0, -1, -1, 1, -1, 1, 0, 0, 0, 1, -1, -1, 0, 0xce000, 0, -1, -1, -1, U, 0x301, -1, 0};
    /** 21 C, 운전석 2단 통풍 최대(사양 5). */
    static final int[] SMART_SEED = {0, 45, 3, 0, 0, -1, -1, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000, 2, -1, -1, -1, 42, 0x2301, -1, 0};
    /** 12 C, 앞좌석 열선+통풍 3단(사양 6/6), 모두 꺼짐. */
    static final int[] IDLE = {0, 45, 3, 0, 0, -1, -1, 1, 47, 0, 0, 0, 0, 1, 0, 0, 0, 0xfe000, 0, 0, -1, -1, 24, 0x3333, -1, 0};
    static final int[] DUAL = {0, 44, 2, -1, -1, -1, -1, 1, 46, 1, 0, 0, 0, 1, 0, 0, 0, 0xfe000, -1, -1, -1, -1, U, 0, -1, 0};
    static final int[] CASPER = {0, 44, 2, -1, -1, -1, -1, 1, -1, 1, 0, 0, 0, 1, -1, -1, 0, 0xce000, -1, -1, -1, -1, U, 0, -1, 0};
    /** 단위 미상(-1): 온도 없음, 열선 {6,6,1,1}, 1단 핸들 열선. */
    static final int[] NO_TEMP = {0, -1, 3, 0, 0, -1, -1, 1, -1, 0, 0, 0, 0, 1, -1, -1, 0, 0xce000, 0, 0, -1, -1, U, 0x3f33, 0, 1};

    static int[] with(int[] base, int... pairs) {
        int[] s = base.clone();
        for (int i = 0; i < pairs.length; i += 2) s[pairs[i]] = pairs[i + 1];
        return s;
    }

    /** DCC4 status 3 응답(값·조작 비트 없음). */
    static int[] unknown() {
        int[] s = new int[AaClimateMap.REPLY_WORDS];
        Arrays.fill(s, -1);
        s[0] = 3; s[7] = 0; s[AaClimateMap.OPERABLE] = 0; s[AaClimateMap.AMBIENT_HALF_C] = U;
        s[AaClimateMap.SEAT_CAPS] = 0; s[AaClimateMap.STEER_MAX] = 0;
        return s;
    }

    /** Independent OEM reads must not leave previous values in the shared row. */
    public static final class BatteryProbe {
        static boolean failSoc, failRange;
        public static BatteryProbe getDefaultAdapter(android.content.Context context) {
            return new BatteryProbe();
        }
        public float remainBatteryPercentage() {
            if (failSoc) throw new IllegalStateException();
            return 54f;
        }
        public int ableDriveDistance(byte index) {
            if (failRange || index != 0) throw new IllegalStateException();
            return 196;
        }
    }

    private static void batteryReads() throws Exception {
        Class<?> worker = Class.forName("kr.danpung.DanpungCarControl$GalEvents");
        Constructor<?> constructor = worker.getDeclaredConstructor(Object.class, Object.class);
        constructor.setAccessible(true);
        Object sample = constructor.newInstance(null, new Object());
        Field scan = worker.getDeclaredField("scan");
        scan.setAccessible(true);
        scan.set(sample, BatteryProbe.class);
        Method read = worker.getDeclaredMethod("energy", int[].class);
        read.setAccessible(true);
        int[] row = new int[38];
        Arrays.fill(row, 719);
        for (int flags=0; flags<4; flags++) {
            BatteryProbe.failSoc=(flags&1)!=0;
            BatteryProbe.failRange=(flags&2)!=0;
            read.invoke(sample, (Object)row);
            check("EV fields "+flags, Float.intBitsToFloat(row[0]) == (BatteryProbe.failSoc?-1f:54f)
                    && row[1] == (BatteryProbe.failRange?-1:196) && row[2] == -1
                    && row[27] == 719 && row[28] == 719);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && !"authority".equals(args[0])) {
            System.load(args[0]);
            System.load(args[1]);
            System.setProperty("test.daa", args[0]);
            System.setProperty("test.dcarplay", args[1]);
        }
        // The rail tests stand in for a bound libCarPlayCore (S1/S2 possible); the S0 case is checked explicitly.
        DanpungClimate.projectionWidthPx = 1920;
        DanpungClimate.carplayOverride = 1;
        if (args.length == 2 && args[0].equals("authority")) {
            ClimateOwnerFixture.exercise(args[1]);
            return;
        }
        batteryReads();
        ClimateOwnerFixture.run();
        DipoBinderPortTest.main(new String[0]);
        int[] expectedFields = {-1,1,1,2,2,3,4,5,6,8,8,9,10,11,12,13,14,15,16,2,1,8,2,
                3,4,5,6,13,18,19,20,21,24};
        for (int op=0; op<expectedFields.length; op++)
            check("DCore and CarPlay response word " + op, AaClimateMap.field(op)==expectedFields[op]);
        cpClientFrames();
        cpLateRead();
        cpMapVectors();
        CpClimateCatalogTest.run();
        final boolean[] published = new boolean[1];
        VsChannel cancelled = new VsChannel(0, new File("."), new VsChannel.Log() {
            public void log(String message) {}
        }, new VehicleState[1], new VsChannel[2], new Runnable() {
            public void run() { published[0] = true; }
        });
        cancelled.stopListener();
        cancelled.start();
        try {
            cancelled.join(2000);
            check("VS shutdown before listener startup never publishes or retains a port",
                    !cancelled.isAlive() && !published[0] && cancelled.server == null);
        } finally {
            cancelled.stopListener();
        }
        for (int generation = 0; generation < 2; generation++) {
            final java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(1);
            VsChannel active = new VsChannel(0, new File("."), new VsChannel.Log() {
                public void log(String message) {}
            }, new VehicleState[1], new VsChannel[2], new Runnable() {
                public void run() { ready.countDown(); }
            });
            active.start();
            try {
                check("VS next generation can bind the released port",
                        ready.await(3, java.util.concurrent.TimeUnit.SECONDS));
            } finally {
                active.stopListener();
                active.join(2000);
            }
            check("VS accept exits when stopped", !active.isAlive() && active.server == null);
        }
        failClosed();
        dipoRail();
        cpAmbientSnapshot();
        cpDecodedSnapshot();
        cpAutoExpiredSnapshot();
        stepAndParity();
        ccProto();
        steeringWheelHeat();
        kr.danpung.SmartSeatSessionTest.heatingRecovery(STEER2);
        customLayouts();
        linkedAutoSession();
        reviewClimateFixes();
        railModesAndCrashGuard();
        shortClimateStarts();
        kr.danpung.SmartSeatSessionTest.run(SMART_SEED);
        int[][] physicalVent = new int[3][];
        for (int i = 0; i < physicalVent.length; i++) physicalVent[i] = with(IDLE, AaClimateMap.PASSENGER_VENT, i + 1);
        kr.danpung.SmartSeatSessionTest.exerciseWorker(IDLE, physicalVent);
        kr.danpung.SmartSeatSessionTest.tempPassDual(DUAL, CASPER);
        kr.danpung.PowerRailSessionTest.run(IDLE);
        check("no code path opened a local climate socket", android.net.LocalSocket.connects == 0);
        serviceReleaseGuard();
        startLoops();
        startStampRules();
        startStampDoubts();
    }

    /**
     * GPM: DanpungAaClimateClient는 DAaBridge(libDAA ↔ DCore DCL1)만 쓴다. 설정 off·미바인딩·레일 off(DiPO 폐쇄)·
     * 킬스위치에서는 아무것도 보내지 않고 null(FAIL_CONNECT)이며 LocalSocket 대체 경로가 없다.
     */
    static void failClosed() throws Exception {
        int[] why = new int[2];
        android.os.SystemProperties.VALUES.put("persist.danpung.aa.climate","0");
        check("AA disabled: even a valid poll returns before the rail (FAIL_SETTING)",
            DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.READ,-1,why)==null
            && why[0]==DanpungAaClimateClient.FAIL_SETTING && why[1]==-1);
        android.os.SystemProperties.VALUES.put("persist.danpung.aa.climate","1");
        AaClimateBridgeFixture.uninstall();
        check("AA enabled, libDAA not bound: null, FAIL_CONNECT, nothing sent, no LocalSocket fallback",
            DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.READ,-1,why)==null
            && why[0]==DanpungAaClimateClient.FAIL_CONNECT && why[1]==-1 && android.net.LocalSocket.connects==0);
        final int[] last = {-1, -1};
        AaClimateBridgeFixture.install(new AaClimateBridgeFixture.Daemon() {
            public int[] reply(int op, int expected) { last[0] = op; last[1] = expected; return BASE.clone(); }
        });
        try {
            int[] reply = DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.READ,-1,why);
            check("bound DCL1 rail: the daemon's 26 words come back unchanged",
                Arrays.equals(reply, BASE) && why[0]==DanpungAaClimateClient.FAIL_NONE && why[1]==-1
                && AaClimateBridgeFixture.calls==1 && last[0]==0 && last[1]==-1);
            reply = DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.SET_STEER_HEAT,0x0001,why);
            check("write op and expected word reach the daemon as given", reply!=null && last[0]==32 && last[1]==1);
            android.os.SystemProperties.VALUES.put("sys.danpung.accstop", "1");
            try {
                check("power off refuses a read and write before the bridge",
                    DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.READ,-1,why)==null
                    && DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.SET_STEER_HEAT,0x0001,why)==null
                    && why[0]==DanpungAaClimateClient.FAIL_SETTING && AaClimateBridgeFixture.calls==2);
            } finally {
                android.os.SystemProperties.VALUES.remove("sys.danpung.accstop");
            }
            check("Invalid AUTO expectation, op past the table and READ with an expected value are refused before the rail",
                DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.LAST_OP+1,0,why)==null
                && DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.READ,0,why)==null
                && DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.AUTO_TOGGLE,-1,why)==null
                && AaClimateBridgeFixture.calls==2);
            check("short local result array cannot send a write",
                DanpungAaClimateClient.exchange(null,32,1,new int[1])==null && AaClimateBridgeFixture.calls==2);
            AaClimateBridgeFixture.rail = "off";
            check("sys.danpung.d.climate=off (DiPO closed the rail): null, FAIL_CONNECT, nothing sent",
                DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.READ,-1,why)==null
                && why[0]==DanpungAaClimateClient.FAIL_CONNECT && AaClimateBridgeFixture.calls==2);
            AaClimateBridgeFixture.rail = "dcore";
            AaClimateBridgeFixture.daemon = null;
            reply = DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.READ,-1,why);
            check("daemon down with the rail open: status 3 (WHY 12), not a rail closure, no retry of the request",
                reply!=null && reply.length==AaClimateMap.REPLY_WORDS && reply[0]==3 && reply[1]==12
                && AaClimateMap.step(reply)==AaClimateMap.WHY_OTHER && AaClimateBridgeFixture.calls==3);
        } finally {
            AaClimateBridgeFixture.uninstall();
        }
        check("AA client never opened a local socket", android.net.LocalSocket.connects == 0);
    }

    /** DiPO: 레일 판정은 dcore 또는 off뿐이며 dcore → off 단방향. 회수는 표식을 먼저 내리고 두 작업자를 멈춘다. */
    static void dipoRail() throws Exception {
        File tmp = java.nio.file.Files.createTempDirectory("danpung-rail-").toFile();
        File boot = new File(tmp, "boot_id"), flag = new File(tmp, "cpclimate.on");
        java.nio.file.Files.write(boot.toPath(), "boot-r\n".getBytes("US-ASCII"));
        int savedOverride = DanpungClimate.climateOverride;
        File savedDir = DanpungClimate.dir;
        File savedFlag = DanpungClimate.activeClimateFlag;
        String savedOn = android.os.SystemProperties.get(DanpungClimate.PROP_ON);
        try {
            check("flag file", flag.createNewFile());
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, "1");
            DanpungClimate.activeClimateFlag = flag;
            DanpungClimate.rail = null;
            DanpungClimate.climateOverride = 1;
            check("bound DSO, no switch: rail dcore",
                ClimateAuthority.DCORE.equals(DanpungClimate.selectRail(tmp, boot)) && DanpungClimate.dcoreRail()
                && DanpungClimate.controlsOn(flag));
            DanpungClimate.activeControl = tmp;
            DanpungClimate.activeBootId = boot;
            DanpungClimate.dir = tmp;
            check("ready marker and caps before revocation", DanpungClimate.writeReady(tmp, 4242)
                && CpClimateCatalog.publish(tmp, CpClimateCatalog.CAPS, CpClimateCatalog.record(4242, 321)) && DanpungClimate.dcoreStillAuthorized());
            DCoreClimateClient client = new DCoreClimateClient(new VehicleState[1], new DCoreClimateClient.Wire());
            DanpungClimate.dcore = client;
            check("kill switch file", new File(tmp, "DClimate.off").createNewFile());
            check("kill switch revokes the authority", !DanpungClimate.dcoreStillAuthorized());
            DanpungClimate.checkRail();
            check("revoke: rail off, no ready/caps, dcore client released, no CP climate",
                DanpungClimate.railOff()
                && !new File(tmp, DanpungClimate.READY).exists() && !new File(tmp, CpClimateCatalog.CAPS).exists()
                && DanpungClimate.readyCapsMask() == -1 && DanpungClimate.dcore == null
                && !DanpungClimate.controlsOn(flag));
            check("kill switch file removed", new File(tmp, "DClimate.off").delete());
            check("one-way: the authority is back but the rail stays off in this process",
                ClimateAuthority.enabled(tmp, boot) && ClimateAuthority.OFF.equals(DanpungClimate.selectRail(tmp, boot))
                && !DanpungClimate.dcoreStillAuthorized() && !DanpungClimate.controlsOn(flag));
            DanpungClimate.revoke();
            check("revoke on an off rail is a no-op", DanpungClimate.railOff());
            DanpungClimate.rail = null;
            DanpungClimate.climateOverride = 0;
            check("unbound libDCarPlay.so climate rail: off, never legacy",
                ClimateAuthority.OFF.equals(DanpungClimate.selectRail(tmp, boot)) && DanpungClimate.railOff());
        } finally {
            DanpungClimate.rail = null;
            android.os.SystemProperties.set("sys.danpung.d.climate", "");
            DanpungClimate.climateOverride = savedOverride;
            DanpungClimate.dir = savedDir;
            DanpungClimate.activeClimateFlag = savedFlag;
            DanpungClimate.activeControl = null;
            DanpungClimate.activeBootId = null;
            DanpungClimate.dcore = null;
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, savedOn);
            File[] left = tmp.listFiles();
            if (left != null) for (File f : left) f.delete();
            tmp.delete();
        }
    }

    static void stepAndParity() {
        int[] status3 = unknown();
        status3[AaClimateMap.WHY] = AaClimateMap.WHY_TIMEOUT;
        int[] bogus = unknown();
        bogus[AaClimateMap.WHY] = 99;
        check("AaClimateMap.step: status 0..2 answered, status 3 carries its reason, anything else is WHY_OTHER",
            AaClimateMap.step(BASE) == AaClimateMap.ANSWERED && AaClimateMap.step(with(BASE, 0, 2)) == AaClimateMap.ANSWERED
            && AaClimateMap.step(status3) == AaClimateMap.WHY_TIMEOUT && AaClimateMap.step(bogus) == AaClimateMap.WHY_OTHER
            && AaClimateMap.step(new int[24]) == AaClimateMap.WHY_OTHER && AaClimateMap.step(null) == AaClimateMap.WHY_OTHER);
        final int R6C=0x44434331, DCC2=0x44434332, DCC3=0x44434333, DCC4=0x44434334;
        check("DCC4 numbering is distinct from DCC1..DCC3 (only the numbering survives; the socket magic is gone)",
            DCC4!=R6C && DCC4!=DCC2 && DCC4!=DCC3);
        check("the two sides (owner DEX and lanes DEX) carry the same numbers: reply length, last operation, drive policy bits, words 11..25, ops 13..32",
            AaClimateMap.REPLY_WORDS==DanpungAaClimateClient.REPLY_WORDS && AaClimateMap.LAST_OP==DanpungAaClimateClient.LAST_OP
            && AaClimateMap.MOVING_OPS==DanpungAaClimateClient.MOVING_OPS && AaClimateMap.OPERABLE==DanpungAaClimateClient.OPERABLE
            && AaClimateMap.field(0)==-1 && AaClimateMap.field(DanpungAaClimateClient.LAST_OP+1)==-1
            && AaClimateMap.FRONT_DEFROST==DanpungAaClimateClient.FRONT_DEFROST && AaClimateMap.RECIRCULATION==DanpungAaClimateClient.RECIRCULATION
            && AaClimateMap.VENT_MODE==DanpungAaClimateClient.VENT_MODE && AaClimateMap.SYNC==DanpungAaClimateClient.SYNC
            && AaClimateMap.DRIVER_ONLY==DanpungAaClimateClient.DRIVER_ONLY && AaClimateMap.REAR_DEFROST==DanpungAaClimateClient.REAR_DEFROST
            && AaClimateMap.DRIVER_VENT==DanpungAaClimateClient.DRIVER_VENT && AaClimateMap.PASSENGER_VENT==DanpungAaClimateClient.PASSENGER_VENT
            && AaClimateMap.REAR_LEFT_VENT==DanpungAaClimateClient.REAR_LEFT_VENT && AaClimateMap.REAR_RIGHT_VENT==DanpungAaClimateClient.REAR_RIGHT_VENT
            && AaClimateMap.AMBIENT_HALF_C==DanpungAaClimateClient.AMBIENT_HALF_C && AaClimateMap.AMBIENT_UNKNOWN==DanpungAaClimateClient.AMBIENT_UNKNOWN
            && AaClimateMap.SEAT_CAPS==DanpungAaClimateClient.SEAT_CAPS
            && AaClimateMap.STEER_HEAT==DanpungAaClimateClient.STEER_HEAT && AaClimateMap.STEER_MAX==DanpungAaClimateClient.STEER_MAX
            && AaClimateMap.FRONT_DEFROST_TOGGLE==DanpungAaClimateClient.FRONT_DEFROST_TOGGLE
            && AaClimateMap.RECIRCULATION_TOGGLE==DanpungAaClimateClient.RECIRCULATION_TOGGLE
            && AaClimateMap.VENT_NEXT==DanpungAaClimateClient.VENT_NEXT && AaClimateMap.SYNC_TOGGLE==DanpungAaClimateClient.SYNC_TOGGLE
            && AaClimateMap.DRIVER_ONLY_TOGGLE==DanpungAaClimateClient.DRIVER_ONLY_TOGGLE
            && AaClimateMap.REAR_DEFROST_TOGGLE==DanpungAaClimateClient.REAR_DEFROST_TOGGLE
            && AaClimateMap.SET_DRIVER_HEAT==DanpungAaClimateClient.SET_DRIVER_HEAT
            && AaClimateMap.SET_PASS_HEAT==DanpungAaClimateClient.SET_PASS_HEAT
            && AaClimateMap.SET_REAR_LEFT_HEAT==DanpungAaClimateClient.SET_REAR_LEFT_HEAT
            && AaClimateMap.SET_REAR_RIGHT_HEAT==DanpungAaClimateClient.SET_REAR_RIGHT_HEAT
            && AaClimateMap.SET_VENT_MODE==DanpungAaClimateClient.SET_VENT_MODE
            && AaClimateMap.SET_DRIVER_VENT==DanpungAaClimateClient.SET_DRIVER_VENT
            && AaClimateMap.SET_PASS_VENT==DanpungAaClimateClient.SET_PASS_VENT
            && AaClimateMap.SET_REAR_LEFT_VENT==DanpungAaClimateClient.SET_REAR_LEFT_VENT
            && AaClimateMap.SET_REAR_RIGHT_VENT==DanpungAaClimateClient.SET_REAR_RIGHT_VENT
            && AaClimateMap.SET_STEER_HEAT==DanpungAaClimateClient.SET_STEER_HEAT
            && AaClimateMap.field(DanpungAaClimateClient.AUTO_TOGGLE)==DanpungAaClimateClient.AUTO
            && AaClimateMap.field(DanpungAaClimateClient.REAR_DEFROST_TOGGLE)==DanpungAaClimateClient.REAR_DEFROST
            && AaClimateMap.field(DanpungAaClimateClient.SET_DRIVER_HEAT)==DanpungAaClimateClient.DRIVER_HEAT
            && AaClimateMap.field(DanpungAaClimateClient.SET_VENT_MODE)==DanpungAaClimateClient.VENT_MODE
            && AaClimateMap.field(DanpungAaClimateClient.SET_DRIVER_VENT)==DanpungAaClimateClient.DRIVER_VENT
            && AaClimateMap.field(DanpungAaClimateClient.SET_PASS_VENT)==DanpungAaClimateClient.PASSENGER_VENT
            && AaClimateMap.field(DanpungAaClimateClient.SET_REAR_LEFT_VENT)==DanpungAaClimateClient.REAR_LEFT_VENT
            && AaClimateMap.field(DanpungAaClimateClient.SET_REAR_RIGHT_VENT)==DanpungAaClimateClient.REAR_RIGHT_VENT
            && AaClimateMap.field(DanpungAaClimateClient.SET_STEER_HEAT)==DanpungAaClimateClient.STEER_HEAT);
    }

    /** GPM Car Control 표: DCC4 워드에서 단계·직접 연산을 고르는 쪽(DCore가 같은 연산을 OEM 명령으로 바꾼다). */
    static void ccProto() {
        int[] o = new int[3];
        check("AUTO-on-fan property, state and op12 require an actual known value and write permission",
                DanpungCcProto.ALL == 0x3ffff && Arrays.equals(AaCodecProbe.property(5), AUTO_PROPERTY)
                && AaCodecProbe.level(5, BASE) == 0 && AaCodecProbe.level(5, with(BASE,10,1)) == 1
                && AaCodecProbe.target(5, DanpungCcProto.VALUE_BOOL, 1) == 1
                && AaCodecProbe.target(5, DanpungCcProto.VALUE_BOOL, 2) == DanpungCcProto.T_OUT_OF_RANGE
                && AaCodecProbe.step(5, 1, BASE, o) == 0 && Arrays.equals(o, new int[]{12,0,1})
                && AaCodecProbe.step(5, 0, with(BASE,10,1), o) == 0 && Arrays.equals(o, new int[]{12,1,0})
                && AaCodecProbe.step(5, 1, with(BASE,7,0), o) == DanpungCcProto.NO_POLICY
                && AaCodecProbe.step(5, 1, with(BASE,10,-1), o) == DanpungCcProto.NO_VALUE
                && (AaCodecProbe.allowed(1, 0, with(BASE,10,-1)) & 1 << 5) == 0);
        presetWireSizes();
        boolean seats = true;
        for (int level = 0; level <= 3; level++) {
            int[] s = with(SEATS4, 3, level, 4, level);
            for (int pair = 10; pair <= 11; pair++) {
                seats &= kr.danpung.AaCodecProbe.level(pair, s) == level;
                for (int goal = 0; goal <= 3; goal++) {
                    if (goal == level) continue;
                    seats &= kr.danpung.AaCodecProbe.step(pair, goal, s, o) == 0
                        && o[0] == 23 + pair - 10 && o[1] == kr.danpung.AaCodecProbe.packDirect(level, goal) && o[2] == goal;
                }
            }
        }
        check("Car Control, front seats (three levels): direct ops 23..24 jump to any target in one request", seats);
        seats = true;
        for (int level = 0; level <= 2; level++) {
            int curWord = level == 2 ? 3 : level;
            int[] s = with(SEATS4, 5, curWord, 6, curWord);
            for (int pair = 12; pair <= 13; pair++) {
                seats &= kr.danpung.AaCodecProbe.level(pair, s) == level;
                for (int goal = 0; goal <= 2; goal++) {
                    if (goal == level) continue;
                    int carGoal = goal == 2 ? 3 : goal;
                    seats &= kr.danpung.AaCodecProbe.step(pair, goal, s, o) == 0 && o[0] == 25 + pair - 12
                        && o[1] == kr.danpung.AaCodecProbe.packDirect(curWord, carGoal) && o[2] == goal;
                }
            }
        }
        check("Car Control, rear seats (two levels, DCC4 words 0/1/3): direct ops 25..26 jump to any target", seats);
        check("Car Control, two-stage front seat: op 23 jumps directly to high",
            kr.danpung.AaCodecProbe.step(10, 3, TWO_STAGE, o) == 0 && o[0] == 23 && o[2] == 3);
        int ventMask = 0xf, vent2Mask = 0x5;
        boolean seatVent = VENT4[AaClimateMap.SEAT_CAPS] == 0xafaf
            && kr.danpung.AaCodecProbe.allowed(1, ventMask) == kr.danpung.DanpungCcProto.ALL
            && kr.danpung.AaCodecProbe.allowed(2, ventMask) == kr.danpung.DanpungCcProto.ALL
            && kr.danpung.AaCodecProbe.allowed(0, ventMask) == 0;
        for (int lv = 0; lv <= 3; lv++) {
            int lv2 = lv <= 2 ? lv : 2;
            int[] sPark = with(VENT4, 18, lv2, 19, lv, 20, lv2, 21, lv), sMove = with(sPark, 7, 2);
            for (int pair : new int[] {11, 13}) {
                seatVent &= kr.danpung.AaCodecProbe.raw(pair, kr.danpung.AaCodecProbe.level(pair, sPark, ventMask, vent2Mask)) == -lv;
                for (int goal = 0; goal <= 3; goal++) {
                    if (goal == lv) continue;
                    int requested = kr.danpung.AaCodecProbe.target(pair, 1, -goal, ventMask, vent2Mask);
                    seatVent &= kr.danpung.AaCodecProbe.step(pair, requested, sMove, o, ventMask, vent2Mask) == 0
                        && o[0] == 28 + (pair - 10) && o[1] == kr.danpung.AaCodecProbe.packDirect(lv, goal)
                        && kr.danpung.AaCodecProbe.raw(pair, o[2]) == -goal;
                }
            }
            for (int pair : new int[] {10, 12}) {
                seatVent &= kr.danpung.AaCodecProbe.raw(pair, kr.danpung.AaCodecProbe.level(pair, sPark, ventMask, vent2Mask)) == -lv2;
                for (int goal = 0; goal <= 2; goal++) {
                    if (goal == lv2) continue;
                    int requested = kr.danpung.AaCodecProbe.target(pair, 1, -goal, ventMask, vent2Mask);
                    seatVent &= kr.danpung.AaCodecProbe.step(pair, requested, sMove, o, ventMask, vent2Mask) == 0
                        && o[0] == 28 + (pair - 10) && o[1] == kr.danpung.AaCodecProbe.packDirect(lv2, goal)
                        && kr.danpung.AaCodecProbe.raw(pair, o[2]) == -goal;
                }
                seatVent &= kr.danpung.AaCodecProbe.target(pair, 1, -3, ventMask, vent2Mask) == kr.danpung.DanpungCcProto.T_OUT_OF_RANGE;
            }
        }
        check("Car Control SEAT_VENT: ops 28..31 (3-step 0..3, 2-step 0..2, level 3 refused on 2-step) including KR motion", seatVent);
        boolean vent = true;
        for (int mode = 1; mode <= 3; mode++) {
            int[] s = with(BASE, AaClimateMap.VENT_MODE, mode);
            int level = kr.danpung.AaCodecProbe.level(3, s);
            vent &= level == (mode == 1 ? 1 : mode == 2 ? 3 : 2);
            for (int goal = 1; goal <= 3; goal++) {
                if (goal == level) continue;
                int carGoal = goal == 1 ? 1 : goal == 3 ? 2 : 3;
                vent &= kr.danpung.AaCodecProbe.step(3, goal, s, o) == 0 && o[0] == 27
                    && o[1] == kr.danpung.AaCodecProbe.packDirect(mode, carGoal) && o[2] == goal;
            }
        }
        check("Car Control, direct vent op 27 jumps between face/face+feet/feet in one request", vent);
        int[] auto = with(BASE, 10, 1, 13, 3, 17, 1 << 27);
        check("AUTO allows an explicit direction with a live direct permission, no synthetic AUTO toggle",
                AaCodecProbe.step(3, 3, auto, o) == 0 && o[0] == 27 && o[1] == 0x302 && o[2] == 3
                && AaCodecProbe.step(3, 1, with(auto, 7, 0), o) == DanpungCcProto.NO_POLICY
                && AaCodecProbe.step(3, 1, with(auto, 17, 0), o) == DanpungCcProto.NO_POLICY
                && AaCodecProbe.step(3, 1, with(auto, 17, -1), o) == DanpungCcProto.NO_POLICY
                && AaCodecProbe.step(3, 1, with(auto, 13, 4), o) == DanpungCcProto.NO_POLICY
                && AaCodecProbe.step(3, 1, with(auto, 13, 10), o) == DanpungCcProto.NO_POLICY
                && AaCodecProbe.step(3, 1, with(auto, 13, -1), o) == DanpungCcProto.NO_VALUE);
        boolean steps = true;
        for (int pair = 0; pair <= 1; pair++) for (int dir = -1; dir <= 1; dir += 2) {
            int level = kr.danpung.AaCodecProbe.level(pair, BASE), goal = level + 3 * dir;
            steps &= level == BASE[pair == 0 ? 1 : 8] && kr.danpung.AaCodecProbe.step(pair, goal, BASE, o) == 0
                && o[0] == (pair == 0 ? 20 : 21) && o[1] == kr.danpung.AaCodecProbe.packDirect(level, goal) && o[2] == goal;
        }
        for (int dir = -1; dir <= 1; dir += 2) {
            int level = kr.danpung.AaCodecProbe.level(2, BASE), goal = level + 2 * dir;
            steps &= kr.danpung.AaCodecProbe.step(2, goal, BASE, o) == 0
                && o[0] == 22 && o[1] == kr.danpung.AaCodecProbe.packDirect(level, goal) && o[2] == goal;
        }
        check("Car Control, temperatures and fan: direct ops 20..22 jump straight to target", steps);
        boolean off = kr.danpung.AaCodecProbe.level(2, OFF) == 0 && kr.danpung.AaCodecProbe.step(2, 1, OFF, o) == 0
            && o[0] == 22 && o[1] == 1 && o[2] == 1;
        int[] one = with(BASE, 2, 1);
        check("Car Control, fan 0: blower off reads 0 and steps to 1; from 1 one step down is off (0)",
            off && kr.danpung.AaCodecProbe.level(2, one) == 1 && kr.danpung.AaCodecProbe.step(2, 0, one, o) == 0
            && o[0] == 22 && o[1] == 256 && o[2] == 0);
        int[] krLo = with(KR_HI, 1, 33, 8, 33);
        check("Korean isNewTempRange LO=16.5 C (33) and HI=27.5 C (55) readable and plannable, 28.0 C refused",
            (KR_HI[AaClimateMap.OPERABLE] & AaClimateMap.NEW_TEMP_BIT) != 0
            && kr.danpung.AaCodecProbe.level(0, krLo) == 33 && kr.danpung.AaCodecProbe.level(1, krLo) == 33
            && kr.danpung.AaCodecProbe.level(0, KR_HI) == 55 && kr.danpung.AaCodecProbe.step(0, 33, KR_HI, o) == 0
            && kr.danpung.AaCodecProbe.step(0, 56, KR_HI, o) == kr.danpung.DanpungCcProto.NO_POLICY);
        check("AA POWER unknown stays unavailable and cannot toggle",
            POWER_UNKNOWN[2] < 0 && (POWER_UNKNOWN[AaClimateMap.OPERABLE] >> AaClimateMap.POWER_TOGGLE & 1) == 0
            && (kr.danpung.AaCodecProbe.allowed(1, 0, POWER_UNKNOWN) & (1 << 14)) == 0
            && (kr.danpung.AaCodecProbe.allowed(1, 0, with(OFF, 2, 0)) & (1 << 14)) != 0);
        int allowedAx1 = kr.danpung.AaCodecProbe.allowed(1, 0, AX1);
        check("AX1 single-zone words (passenger/SYNC/Driver Only -1) keep TEMP_DRV/HEAT and disable TEMP_PASS/DUAL/REAR/STEER",
            (allowedAx1 & (1 << 0)) != 0 && (allowedAx1 & (1 << 1)) == 0 && (allowedAx1 & (1 << 7)) == 0
            && (allowedAx1 & (1 << 10)) != 0 && (allowedAx1 & (1 << 11)) != 0 && (allowedAx1 & (1 << 12)) == 0
            && (allowedAx1 & (1 << 13)) == 0 && (allowedAx1 & (1 << 17)) == 0);
        check("Car Control: AA write gap ("+kr.danpung.DanpungCcProto.WRITE_GAP_MS+" ms), CarPlay hold "+VehicleState.HOLD_MS+" ms",
            kr.danpung.DanpungCcProto.WRITE_GAP_MS == 100 && VehicleState.HOLD_MS == 2500);
    }

    static void steeringWheelHeat() {
        int[] o = new int[3];
        int[] s0Move = with(STEER1, 7, 2);
        check("V039 1-step steer heat off: STEER_MAX=1, STEER_HEAT=0, pair 17 level=0",
            STEER1[AaClimateMap.STEER_MAX] == 1 && STEER1[AaClimateMap.STEER_HEAT] == 0
            && kr.danpung.AaCodecProbe.level(17, STEER1) == 0);
        check("pair 17 step 0->1 in KR motion produces SET_STEER_HEAT(32) and refuses target 2 on 1-step trim",
            kr.danpung.AaCodecProbe.step(17, 1, s0Move, o) == 0 && o[0] == 32
            && o[1] == kr.danpung.AaCodecProbe.packDirect(0, 1) && o[2] == 1
            && kr.danpung.AaCodecProbe.step(17, 2, STEER1, o) == kr.danpung.DanpungCcProto.NO_POLICY);
        int steer2Mask = 1 << kr.danpung.DanpungCcProto.STEP_STEER2_SHIFT;
        check("2-step steer trim: STEER_MAX=2, step 0->2 succeeds and target 3 refused",
            STEER2[AaClimateMap.STEER_MAX] == 2 && STEER2[AaClimateMap.STEER_HEAT] == 0
            && kr.danpung.AaCodecProbe.step(17, 2, STEER2, o, 0, steer2Mask) == 0 && o[0] == 32 && o[2] == 2
            && kr.danpung.AaCodecProbe.step(17, 3, STEER2, o, 0, steer2Mask) == kr.danpung.DanpungCcProto.NO_POLICY);
        check("unsupported steer trim: STEER_MAX=0, STEER_HEAT=-1, step returns NO_VALUE",
            STEER0[AaClimateMap.STEER_MAX] == 0 && STEER0[AaClimateMap.STEER_HEAT] == -1
            && kr.danpung.AaCodecProbe.level(17, STEER0) == -1
            && kr.danpung.AaCodecProbe.step(17, 1, STEER0, o) == kr.danpung.DanpungCcProto.NO_VALUE);
        int[] p6Steer = kr.danpung.DanpungCcProto.presetSpec(6);
        int noSteerEnabled = kr.danpung.DanpungCcProto.ALL & ~(1 << 17);
        check("C1-16 unequipped STEER_MAX=0 clears bit 17 in allowed(mode,ventMask,s) and initial SDP descriptor",
            (kr.danpung.AaCodecProbe.allowed(1, 0, STEER0) & (1 << 17)) == 0
            && (kr.danpung.AaCodecProbe.allowed(2, 0, STEER0) & (1 << 17)) == 0
            && (kr.danpung.AaCodecProbe.allowed(1, 0, STEER1) & (1 << 17)) != 0
            && (kr.danpung.AaCodecProbe.allowed(2, 0, STEER1) & (1 << 17)) != 0
            && kr.danpung.AaCodecProbe.nameOk(kr.danpung.AaCodecProbe.name(p6Steer, 0, 0, noSteerEnabled))
            && !Arrays.equals(kr.danpung.AaCodecProbe.entry(p6Steer, 0, 0, noSteerEnabled),
                kr.danpung.AaCodecProbe.entry(p6Steer, 0, 0, kr.danpung.DanpungCcProto.ALL)));
    }

    static void customLayouts() {
        // Presets 1..6 + Preset 3 STEER_HEAT + Preset 6 compact fan (exact 12-control parity with ClimateLayoutSpec.PRESETS[5])
        int[] p3=kr.danpung.DanpungCcProto.presetSpec(3);
        int[] p6=kr.danpung.DanpungCcProto.presetSpec(6);
        int[] p6ExpectedControls={0, 10, 17, 2, 6, 8, 9, 1, 11, 4, 3, 7};
        int[] p6ExpectedDeclared={0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 14, 17};
        int[] p6Left={0, 10, 17, 2, 6, 8, 9}, p6Right={1, 11, 4, 3, 7};
        boolean p6SidesOk=true;
        for (int p : p6Left) p6SidesOk&=kr.danpung.AaCodecProbe.side(p6,p)==kr.danpung.DanpungCcProto.SIDE_DRIVER;
        for (int p : p6Right) p6SidesOk&=kr.danpung.AaCodecProbe.side(p6,p)==kr.danpung.DanpungCcProto.SIDE_PASSENGER;
        check("Preset 3 keeps driver STEER_HEAT; Preset 6 has 12 controls and 14 declared pairs, compact fan, smartSeatMask=0x3, and both rails",
            kr.danpung.AaCodecProbe.hasPair(p3,17) && kr.danpung.DanpungCcProto.layoutId(p3)==3
            && kr.danpung.AaCodecProbe.side(p3,17)==kr.danpung.DanpungCcProto.SIDE_DRIVER
            && kr.danpung.AaCodecProbe.hasPair(p6,17) && kr.danpung.DanpungCcProto.isCompactFan(p6)
            && kr.danpung.DanpungCcProto.layoutId(p6)==6 && kr.danpung.AaCodecProbe.smartSeatMask(p6)==0x3
            && !kr.danpung.AaCodecProbe.hasPair(p6,5)
            && Arrays.equals(kr.danpung.AaCodecProbe.controls(p6),p6ExpectedControls)
            && Arrays.equals(kr.danpung.AaCodecProbe.declared(p6),p6ExpectedDeclared)
            && p6SidesOk);
        int[] autoDecoded=new int[7];
        check("Preset 6 accepts HVAC_AUTO_ON from compact fan, stepper does not",
            AaCodecProbe.property(AUTO_PROPERTY,0,AUTO_PROPERTY.length,autoDecoded)
            && autoDecoded[0] == AUTO_ID
            && AaCodecProbe.pair(p6,autoDecoded,0)==5 && AaCodecProbe.pairsMask(p6,autoDecoded,0)==(1<<5)
            && AaCodecProbe.pair(p3,autoDecoded,0)==-1 && AaCodecProbe.pairsMask(p3,autoDecoded,0)==0
            && kr.danpung.AaCodecProbe.nameOk(kr.danpung.AaCodecProbe.name(p6,0,0)));
        int[] steerDecoded=new int[7];
        byte[] steerProp=kr.danpung.DanpungCcProto.property(17,0);
        // Consensus #4: independent literal 0x1140050d (289408269, AREA_GLOBAL), rejecting old 0x1540050d (356517133)
        final int EXPECTED_STEER_ID = 0x1140050d;
        final int OLD_BROKEN_STEER_ID = 0x1540050d;
        int[] oldSteerDecoded = { OLD_BROKEN_STEER_ID, 0, 0, 0, 0, 0, 0 };
        byte[] p3Entry = kr.danpung.AaCodecProbe.entry(p3, 0, 0);
        byte[] p6Entry = kr.danpung.AaCodecProbe.entry(p6, 0, 0);
        // Encoded CarProperty {1: 0x1140050d (289408269), 2: {1: 0}} inside SDP entry descriptor
        byte[] steerIdTag = kr.danpung.DanpungCcProto.property(17, 0);
        check("#4 STEER_HEAT wire property uses independent literal 0x1140050d (289408269, AREA_GLOBAL=0) in Preset 3/6 descriptors, LISTEN/SET, and rejects old 0x1540050d",
            EXPECTED_STEER_ID == 289408269
            && kr.danpung.DanpungCcProto.STEERING_WHEEL_HEAT == EXPECTED_STEER_ID
            && kr.danpung.DanpungCcProto.STEERING_WHEEL_HEAT != OLD_BROKEN_STEER_ID
            && kr.danpung.AaCodecProbe.property(steerProp,0,steerProp.length,steerDecoded)
            && steerDecoded[0]==EXPECTED_STEER_ID
            && steerDecoded[1]==0 && steerDecoded[2]==0
            && kr.danpung.AaCodecProbe.pair(p3,steerDecoded,0)==17
            && kr.danpung.AaCodecProbe.pairsMask(p3,steerDecoded,0)==(1<<17)
            && kr.danpung.AaCodecProbe.pair(p6,steerDecoded,0)==17
            && kr.danpung.AaCodecProbe.pairsMask(p6,steerDecoded,0)==(1<<17)
            && kr.danpung.AaCodecProbe.pair(p3,oldSteerDecoded,0)<0
            && kr.danpung.AaCodecProbe.pair(p6,oldSteerDecoded,0)<0
            && containsBytes(p3Entry, steerIdTag)
            && containsBytes(p6Entry, steerIdTag));
        // Custom v2:... specs
        int[] coexist=kr.danpung.AaCodecProbe.parseLayout("v2:compact:TEMP_DRV,HEAT_DRV,VENT_DRV,STEER_HEAT:TEMP_PASS,FAN_SPEED,AC");
        byte[] v2Entry = kr.danpung.AaCodecProbe.entry(coexist, 0, 0);
        check("custom v2 allows fixed HEAT_DRV + VENT_DRV coexistence, reports layoutId=0, smartSeatMask=0, valid descriptor, and maps 0x1140050d to pair 17",
            coexist!=null && kr.danpung.DanpungCcProto.layoutId(coexist)==0
            && kr.danpung.AaCodecProbe.smartSeatMask(coexist)==0
            && kr.danpung.DanpungCcProto.isCompactFan(coexist)
            && kr.danpung.AaCodecProbe.hasPair(coexist,10)
            && kr.danpung.AaCodecProbe.hasPair(coexist,15)
            && kr.danpung.AaCodecProbe.hasPair(coexist,17)
            && kr.danpung.AaCodecProbe.pair(coexist,steerDecoded,0)==17
            && kr.danpung.AaCodecProbe.pair(coexist,oldSteerDecoded,0)<0
            && containsBytes(v2Entry, steerIdTag)
            && kr.danpung.AaCodecProbe.nameOk(kr.danpung.AaCodecProbe.name(coexist,0,0)));
        int[] hDec=new int[7], vDec=new int[7];
        byte[] hProp=kr.danpung.DanpungCcProto.property(10,0), vProp=kr.danpung.DanpungCcProto.property(15,0);
        check("coexisting fixed controls route to one signed seat property",
            kr.danpung.AaCodecProbe.property(hProp,0,hProp.length,hDec)
            && kr.danpung.AaCodecProbe.property(vProp,0,vProp.length,vDec)
            && kr.danpung.AaCodecProbe.pair(coexist,hDec,0)==10
            && kr.danpung.AaCodecProbe.pair(coexist,vDec,0)==10);
        int[] leftOnly=kr.danpung.AaCodecProbe.parseLayout("v2:stepper:TEMP_DRV,FAN_SPEED:-");
        int[] rightOnly=kr.danpung.AaCodecProbe.parseLayout("v2:stepper:-:TEMP_PASS,POWER");
        check("custom v2 accepts single empty rail '-' and needsSeed is false when no seat/steer present",
            leftOnly!=null && rightOnly!=null && !kr.danpung.AaCodecProbe.needsSeed(leftOnly));
        String[][] migrated = {
            {"v2:compact:STEER_HEAT,AUTO,FAN_SPEED:REAR_DEF", "v2:compact:STEER_HEAT,FAN_SPEED:REAR_DEF"},
            {"v2:stepper:AUTO:RECIRC", "v2:stepper:-:RECIRC"},
            {"v2:stepper:FRONT_DEF:AUTO", "v2:stepper:FRONT_DEF:-"},
            {"v2:stepper:AUTO:-", "v3:stepper:-:-"},
            {"v2:compact:AUTO:POWER", "v3:compact:-:POWER"},
            {"v2:compact:POWER,AUTO:-", "v3:compact:POWER:-"}
        };
        for (String[] migration : migrated) {
            int[] legacy = AaCodecProbe.parseLayout(migration[0]);
            int[] normal = AaCodecProbe.parseLayout(migration[1]);
            check("legacy v2 resolves to " + migration[1], legacy != null && Arrays.equals(legacy, normal)
                    && DanpungCcProto.layoutId(legacy) == 0);
        }
        for (int i = 3; i < migrated.length; i++) {
            int[] empty = AaCodecProbe.resolveLayout(migrated[i][1]);
            check("empty layout has no slots and no service " + migrated[i][1],
                    DanpungCcProto.isEmptyLayout(empty) && AaCodecProbe.configs(empty, 0) == 0
                    && AaCodecProbe.name(empty, 0, 0) == null && AaCodecProbe.entry(empty, 0, 0) == null
                    && DanpungCcProto.groupUpdate(empty, DanpungCcProto.ALL, 0) == null
                    && AaCodecProbe.leftCount(empty) == 0
                    && AaCodecProbe.rightCount(empty) == 0);
        }
        int[] powerOnly = AaCodecProbe.parseLayout("v2:compact:POWER:-");
        check("legacy POWER-only normalizes to empty, without implicit companions", powerOnly != null
                && Arrays.equals(powerOnly, AaCodecProbe.parseLayout("v3:compact:-:-"))
                && AaCodecProbe.declared(powerOnly).length == 0 && AaCodecProbe.entry(powerOnly, 0, 0) == null);
        int[] noFan = AaCodecProbe.parseLayout("v2:compact:AC:POWER");
        int[] power = {354419984, 3, 5, 0};
        check("POWER listen only outside fan layouts, AUTO absent without fan",
                Arrays.equals(noFan, AaCodecProbe.parseLayout("v2:compact:AC:-"))
                && Arrays.equals(AaCodecProbe.declared(noFan), new int[]{4,14})
                && AaCodecProbe.pairsMask(noFan, power, 0)==(1<<14)
                && AaCodecProbe.pair(noFan, power, 0)==-1
                && AaCodecProbe.pairsMask(noFan, autoDecoded, 0)==0
                && AaCodecProbe.pair(noFan, autoDecoded, 0)==-1);
        String[] badSpecs={
            "", "0", "8", "v1:stepper:TEMP_DRV:TEMP_PASS", "v2:turbo:TEMP_DRV:TEMP_PASS",
            "v2:stepper:-:-", "v2:stepper:TEMP_DRV,TEMP_DRV:TEMP_PASS",
            "v2:stepper:TEMP_DRV:TEMP_DRV", "v2:stepper:UNKNOWN:TEMP_PASS",
            "v2:stepper:SMART_SEAT_DRV,HEAT_DRV:TEMP_PASS",
            "v2:stepper:SMART_SEAT_DRV,VENT_DRV:TEMP_PASS",
            "v2:stepper:TEMP_DRV:SMART_SEAT_PASS,HEAT_PASS",
            "v2:stepper:TEMP_DRV:SMART_SEAT_PASS,VENT_PASS",
            "v2:stepper:TEMP_DRV,:TEMP_PASS", "v2:stepper:,TEMP_DRV:TEMP_PASS",
            "v2:stepper:TEMP_DRV:TEMP_PASS:EXTRA", "v2:stepper:TEMP_DRV:TEMP_PASS\n",
            "v2:stepper:AUTO:", "v2:stepper:AUTO:AUTO", "v2:stepper:AUTO_FAN:AC", "v2:stepper:auto:AC",
            "v3:stepper:POWER:POWER", "v3:compact:AUTO:-", "v3:stepper:-:AC"
        };
        boolean allRejected=true;
        for (String bad : badSpecs) {
            allRejected&=!kr.danpung.AaCodecProbe.isValidLayoutSpec(bad)
                && kr.danpung.DanpungCcProto.layoutId(kr.danpung.AaCodecProbe.resolveLayout(bad))==1;
        }
        check("invalid/conflicting v2 specs (including preset 8) are rejected and resolveLayout falls back safely to Preset 1",allRejected);
        preset7AndTempFreeProtocolTests();
    }

    private static int wireInt(ByteBuffer input) {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int b = input.get() & 255;
            value |= (long) (b & 127) << shift;
            if (b < 128) return (int) value;
        }
        throw new AssertionError("invalid wire varint");
    }

    private static Map<Integer, List<Object>> wireFields(byte[] raw) {
        Map<Integer, List<Object>> fields = new HashMap<Integer, List<Object>>();
        ByteBuffer input = ByteBuffer.wrap(raw);
        while (input.hasRemaining()) {
            int tag = wireInt(input), number = tag >>> 3;
            Object value;
            switch (tag & 7) {
                case 0: value = wireInt(input); break;
                case 1: value = input.getLong(); break;
                case 2:
                    byte[] data = new byte[wireInt(input)];
                    input.get(data);
                    value = data;
                    break;
                case 5: value = input.getInt(); break;
                default: throw new AssertionError("invalid wire tag " + tag);
            }
            if (!fields.containsKey(number)) fields.put(number, new ArrayList<Object>());
            fields.get(number).add(value);
        }
        return fields;
    }

    private static List<Object> values(byte[] body, int field) {
        List<Object> fields = wireFields(body).get(field);
        return fields == null ? Collections.emptyList() : fields;
    }

    private static byte[] messageField(byte[] body, int field) {
        return (byte[]) values(body, field).get(0);
    }

    private static int intField(byte[] body, int field) {
        return (Integer) values(body, field).get(0);
    }

    static int[] inspectDescriptorConfigs(byte[] desc) {
        List<Object> configs = values(desc, 1);
        int hasTemp = 0, hasUnits = 0, hasIgn = 0;
        for (Object cfg : configs) {
            int propId = intField((byte[]) cfg, 1);
            if (propId == DanpungCcProto.TEMPERATURE) hasTemp = 1;
            if (propId == DanpungCcProto.TEMPERATURE_DISPLAY_UNITS) hasUnits = 1;
            if (propId == DanpungCcProto.IGNITION_STATE) hasIgn = 1;
        }
        return new int[]{configs.size(), hasTemp, hasUnits, hasIgn, values(desc, 2).size()};
    }

    private static void verifyGroup(byte[] group, int count, boolean compact) {
        List<Object> controls = values(group, 2);
        if (controls.size() != count) throw new AssertionError("unexpected PRIMARY control count " + controls.size());
        for (Object control : controls) {
            byte[] definition = messageField((byte[]) control, 1);
            int property = intField(messageField(definition, 1), 1);
            List<Object> associated = values(definition, 3);
            if (property == AUTO_ID || property == 354419984) throw new AssertionError("hidden PRIMARY control");
            if (property == DanpungCcProto.TEMPERATURE) {
                if (associated.size() != 1 || intField((byte[]) associated.get(0), 1) != DanpungCcProto.TEMPERATURE_DISPLAY_UNITS)
                    throw new AssertionError("temperature must reference display units");
            } else if (property == DanpungCcProto.FAN_SPEED && compact) {
                if (associated.size() != 1 || !Arrays.equals((byte[]) associated.get(0), AUTO_PROPERTY))
                    throw new AssertionError("compact fan must reference HVAC_AUTO_ON");
            } else if (property == 356517121) {
                if (associated.size() != 1 || intField((byte[]) associated.get(0), 1) != 356582673
                        || !Arrays.equals(messageField((byte[]) associated.get(0), 2), messageField(messageField(definition, 1), 2)))
                    throw new AssertionError("direction must reference available directions at its own seat area");
            } else if (!associated.isEmpty()) throw new AssertionError("unexpected association for " + property);
        }
    }

    private static void verifyWireLayout(String label, int[] spec, int descLength, int entryLength,
            int updateLength, int configCount, int controlCount, int left, int right) {
        int all = DanpungCcProto.ALL;
        byte[] desc = AaCodecProbe.descriptor(spec, all, 0, 0);
        byte[] entry = AaCodecProbe.entry(spec, 0, 0);
        byte[] update = DanpungCcProto.groupUpdate(spec, all, 0);
        List<Object> configs = values(desc, 1);
        int nAuto = 0, nPower = 0, nDirections = 0;
        boolean fan = AaCodecProbe.hasPair(spec, 2);
        for (Object config : configs) {
            byte[] cfg = (byte[]) config;
            int id = intField(cfg, 1);
            if (id == 356582673) {
                nDirections++;
                check(label + " read-only int32 direction array, front seats, no scalar bounds",
                        intField(cfg, 2) == 7 && intField(cfg, 3) == 1 && intField(cfg, 5) == 3
                        && values(cfg, 4).size() == 1 && Arrays.equals(messageField(cfg, 4), new byte[]{18,2,1,4})
                        && values(cfg, 7).size() == 1 && Arrays.equals(messageField(cfg, 7), new byte[]{10,4,18,2,1,4}));
            }
            if (id != AUTO_ID && id != 354419984) continue;
            if (id == AUTO_ID) nAuto++; else nPower++;
            check(label + " fan property " + id, intField(cfg, 2) == 2 && intField(cfg, 3) == (fan ? 3 : 1)
                    && intField(cfg, 5) == 3 && Arrays.equals(messageField(cfg, 4), new byte[]{18,2,1,4}));
        }
        check(label + " implicit AUTO and POWER count", nPower == 1
                && nAuto == (DanpungCcProto.isCompactFan(spec) && fan ? 1 : 0));
        int[] list = {356582673, 3, 5, 0};
        check(label + " available directions only where FAN_DIR is shown, LISTEN only",
                nDirections == (AaCodecProbe.hasPair(spec, 3) ? 1 : 0)
                && AaCodecProbe.pairsMask(spec, list, 0) == (nDirections << 20)
                && AaCodecProbe.pairsMask(spec, new int[]{356582673, 0, 0, 0}, 0) == (nDirections << 20)
                && AaCodecProbe.pairsMask(spec, new int[]{356582673, 3, 16, 0}, 0) == 0
                && AaCodecProbe.pairsMask(spec, new int[]{356582673, 2, 5, 0}, 0) == 0
                && AaCodecProbe.pair(spec, list, 0) == -1);
        byte[] group = messageField(messageField(desc, 2), 3);
        verifyGroup(group, controlCount, DanpungCcProto.isCompactFan(spec));
        byte[] service = messageField(entry, 1);
        int[] meta = inspectDescriptorConfigs(desc);
        check(label + " descriptor/entry/0x8007 " + desc.length + "/" + entry.length + "/" + update.length
                + " B, configs/controls " + configs.size() + "/" + controlCount,
                desc.length == descLength && entry.length == entryLength && update.length == updateLength
                && configs.size() == configCount && meta[2] == 1 && meta[3] == 1
                && AaCodecProbe.configs(spec, 0) == configCount && AaCodecProbe.controls(spec).length == controlCount
                && intField(service, 1) == 13 && Arrays.equals(messageField(service, 15), desc)
                && wireType(update) == 0x8007 && Arrays.equals(messageField(payload(update), 1), group)
                && AaCodecProbe.leftCount(spec) == left && AaCodecProbe.rightCount(spec) == right);
    }

    private static void presetWireSizes() {
        int[][] expected = {
            {815, 823, 331, 12, 13, 6, 7}, {815, 823, 331, 12, 13, 4, 9},
            {867, 875, 351, 13, 14, 6, 8}, {629, 637, 239, 11, 9, 4, 5},
            {305, 313, 94, 5, 3, 1, 2}, {823, 831, 319, 14, 12, 7, 5},
            {761, 769, 295, 13, 12, 6, 6}
        };
        for (int i = 0; i < expected.length; i++) {
            int[] e = expected[i];
            verifyWireLayout("Preset " + (i + 1), DanpungCcProto.presetSpec(i + 1),
                    e[0], e[1], e[2], e[3], e[4], e[5], e[6]);
        }
        int[] reference = AaCodecProbe.parseLayout("v2:compact:SMART_SEAT_DRV,STEER_HEAT,FAN_SPEED,RECIRC,FRONT_DEF:"
                + "SMART_SEAT_PASS,FAN_DIR,HEAT_RL,HEAT_RR,REAR_DEF");
        verifyWireLayout("Compact user layout", reference, 661, 669, 251, 11, 10, 5, 5);
        check("compact user layout keeps fingerprint 131616 and has a 246 B PRIMARY group",
                AaCodecProbe.specFingerprint(reference) == 131616
                && AaCodecProbe.group(reference, DanpungCcProto.ALL, 0).length == 246);
    }

    private static int wireType(byte[] packet) {
        return (packet[0] & 255) << 8 | packet[1] & 255;
    }

    private static byte[] payload(byte[] packet) {
        return Arrays.copyOfRange(packet, 2, packet.length);
    }

    private static byte[] smallPacket(int type, int[] fields, byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(type >> 8);
        out.write(type);
        for (int i = 0; i < fields.length; i++) {
            out.write(fields[i] << 3 | 2);
            out.write(parts[i].length);
            out.write(parts[i], 0, parts[i].length);
        }
        return out.toByteArray();
    }

    private static byte[] awaitPayload(VendorExtensionBase service, int type) throws InterruptedException {
        long deadline = System.nanoTime() + 4000000000L;
        do {
            synchronized (service.sent) {
                for (byte[] frame : service.sent) if (wireType(frame) == type) return payload(frame);
            }
            Thread.sleep(10L);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("missing message " + Integer.toHexString(type));
    }

    private static void linkedAutoSession() throws Exception {
        final File root = Files.createTempDirectory("aa-linked-auto-").toFile();
        File layout = new File(root, "cc.layout");
        Constructor<GalReceiver> constructor = GalReceiver.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        GalReceiver receiver = constructor.newInstance();
        Activity activity = new Activity() {
            @Override public File getFilesDir() { return root; }
        };
        Field layoutFile = DanpungCarControl.class.getDeclaredField("layoutFile");
        layoutFile.setAccessible(true);
        Object oldLayout = layoutFile.get(null);
        String old = SystemProperties.get("persist.danpung.aa.climate");
        Method opened = DanpungCarControl.class.getDeclaredMethod("onChannelOpened");
        Method message = DanpungCarControl.class.getDeclaredMethod("onMessage", byte[].class);
        opened.setAccessible(true);
        message.setAccessible(true);
        final List<Integer> ops = Collections.synchronizedList(new ArrayList<Integer>());
        try {
            layoutFile.set(null, layout);
            SystemProperties.set("persist.danpung.aa.climate", "1");
            VendorExtensionBase.registered = null;
            DanpungCarControl.resumed(activity, new SmartSeatSessionTest.Focus(), new View());
            AaClimateBridgeFixture.install(new AaClimateBridgeFixture.Daemon() {
                public int[] reply(int op, int expected) {
                    ops.add(op);
                    return BASE.clone();
                }
            });
            Files.write(layout.toPath(), "v2:stepper:AUTO:-\r\n".getBytes(StandardCharsets.US_ASCII));
            DanpungCarControl.start(receiver, 1, activity);
            check("legacy AUTO-only file declares no endpoint and sends no DCL1 read",
                    VendorExtensionBase.registered == null && AaClimateBridgeFixture.calls == 0
                    && SystemProperties.get("sys.danpung.aaclimate").endsWith(";0;0;0;0;432"));
            Files.write(layout.toPath(), "v3:compact:-:POWER\n".getBytes(StandardCharsets.US_ASCII));
            DanpungCarControl.start(receiver, 2, activity);
            check("migrated v3 layout with right POWER declares no endpoint and sends no DCL1 read",
                    VendorExtensionBase.registered == null && AaClimateBridgeFixture.calls == 0);
            Files.write(layout.toPath(), "v2:stepper:AUTO,FAN_SPEED:-".getBytes(StandardCharsets.US_ASCII));
            DanpungCarControl.start(receiver, 3, activity);
            VendorExtensionBase service = VendorExtensionBase.registered;
            check("adding a visible FAN_SPEED allows a new AA endpoint", service != null);
            opened.invoke(service);
            byte[] fan = AaCodecProbe.property(2);
            message.invoke(service, smallPacket(0x8003, new int[]{1, 1}, AUTO_PROPERTY, fan));
            List<Object> results = values(awaitPayload(service, 0x8004), 1);
            byte[] autoResult = (byte[]) results.get(0), fanResult = (byte[]) results.get(1);
            check("stepper LISTEN rejects unassociated AUTO (-27) and accepts FAN_SPEED (0)", results.size() == 2
                    && intField(autoResult, 2) == -27 && Arrays.equals(messageField(autoResult, 1), AUTO_PROPERTY)
                    && intField(fanResult, 2) == 0 && Arrays.equals(messageField(fanResult, 1), fan));
            byte[] initial = awaitPayload(service, 0x8005);
            check("only FAN_SPEED sends an initial change", Arrays.equals(messageField(initial, 1), fan));

            byte[] id = {8, (byte) 0xb4, 2};
            byte[] setting = AaCodecProbe.value(DanpungCcProto.VALUE_BOOL, 1);
            message.invoke(service, smallPacket(0x8001, new int[]{1, 2, 3}, AUTO_PROPERTY, setting, id));
            byte[] refusal = awaitPayload(service, 0x8002);
            Field pending = DanpungCarControl.class.getDeclaredField("sets");
            pending.setAccessible(true);
            check("stale AUTO SET returns -26 with request ID and property, never entering the write queue",
                    intField(refusal, 2) == -26 && Arrays.equals(messageField(refusal, 3), id)
                    && Arrays.equals(messageField(refusal, 1), AUTO_PROPERTY) && ((int[])pending.get(service))[1] == 0);
            synchronized (service.sent) {
                for (byte[] frame : service.sent) {
                    if (wireType(frame) == 0x8005 && intField(messageField(payload(frame), 1), 1) == AUTO_ID)
                        throw new AssertionError("AUTO emitted a change event");
                }
            }
            synchronized (ops) {
                check("stale AUTO traffic leaves DCL1 with read operations only",
                        !ops.isEmpty() && Collections.frequency(ops, 0) == ops.size());
            }
            Files.write(layout.toPath(), "v3:compact:POWER:-\n".getBytes(StandardCharsets.US_ASCII));
            VendorExtensionBase.registered = null;
            DanpungCarControl.start(receiver, 4, activity);
            int sentBefore = service.sent.size();
            message.invoke(service, smallPacket(0x8003, new int[]{1}, fan));
            check("starting an empty session discards the previous receiver subscriptions and queue",
                    VendorExtensionBase.registered == null && service.sent.size() == sentBefore);
        } finally {
            DanpungCarControl.stop(receiver);
            DanpungCarControl.paused(activity);
            SystemProperties.set("persist.danpung.aa.climate", old);
            layoutFile.set(null, oldLayout);
            AaClimateBridgeFixture.uninstall();
            VendorExtensionBase.registered = null;
            for (File file : root.listFiles()) Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(root.toPath());
        }
    }

    static void preset7AndTempFreeProtocolTests() {
        // Preset 7: temperature-free seat/fan/defrost preset (12 controls, 14 declared, compact fan)
        int[] p7 = kr.danpung.DanpungCcProto.presetSpec(7);
        int[] p7Parsed = kr.danpung.AaCodecProbe.parseLayout("7");
        int[] p7V2 = kr.danpung.AaCodecProbe.parseLayout(
                "v2:compact:SMART_SEAT_DRV,STEER_HEAT,FAN_SPEED,RECIRC,FRONT_DEF,REAR_DEF:SMART_SEAT_PASS,FAN_DIR,AC,DUAL,HEAT_RL,HEAT_RR,POWER");
        int[] p7ExpectedControls = {10, 17, 2, 6, 8, 9, 11, 3, 4, 7, 12, 13};
        int[] p7ExpectedDeclared = {2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 17};
        int[] p7Left = {10, 17, 2, 6, 8, 9}, p7Right = {11, 3, 4, 7, 12, 13};
        boolean p7SidesOk = true;
        for (int p : p7Left) p7SidesOk &= kr.danpung.AaCodecProbe.side(p7, p) == kr.danpung.DanpungCcProto.SIDE_DRIVER;
        for (int p : p7Right) p7SidesOk &= kr.danpung.AaCodecProbe.side(p7, p) == kr.danpung.DanpungCcProto.SIDE_PASSENGER;
        check("Preset 7 matches 12 controls (6 left / 6 right), 14 declared, compact fan, smartSeatMask=0x3, and v2 parity",
                p7Parsed != null && p7V2 != null
                && Arrays.equals(p7, p7Parsed)
                && kr.danpung.DanpungCcProto.layoutId(p7) == 7
                && kr.danpung.DanpungCcProto.isCompactFan(p7)
                && kr.danpung.AaCodecProbe.smartSeatMask(p7) == 0x3
                && !kr.danpung.AaCodecProbe.hasTemperature(p7)
                && kr.danpung.AaCodecProbe.needsSeed(p7)
                && kr.danpung.AaCodecProbe.leftCount(p7) == 6
                && kr.danpung.AaCodecProbe.rightCount(p7) == 6
                && Arrays.equals(kr.danpung.AaCodecProbe.controls(p7), p7ExpectedControls)
                && Arrays.equals(kr.danpung.AaCodecProbe.declared(p7), p7ExpectedDeclared)
                && Arrays.equals(kr.danpung.AaCodecProbe.controls(p7V2), p7ExpectedControls)
                && Arrays.equals(kr.danpung.AaCodecProbe.declared(p7V2), p7ExpectedDeclared)
                && kr.danpung.AaCodecProbe.smartSeatMask(p7V2) == 0x3
                && kr.danpung.AaCodecProbe.specFingerprint(p7) == kr.danpung.AaCodecProbe.specFingerprint(p7V2)
                && p7SidesOk);

        // Descriptor <-> configs() exact parity for Preset 7 with heat and ventilation seat ranges.
        byte[] d7Heat = kr.danpung.AaCodecProbe.descriptor(p7, kr.danpung.DanpungCcProto.ALL, 0, 0);
        byte[] d7Vent = kr.danpung.AaCodecProbe.descriptor(p7, kr.danpung.DanpungCcProto.ALL, 0x3, 0);
        int[] i7Heat = inspectDescriptorConfigs(d7Heat);
        int[] i7Vent = inspectDescriptorConfigs(d7Vent);
        check("Preset 7 descriptor count is 13 for either signed range, keeps UNITS+IGNITION, and passes nameOk/groupUpdate",
                i7Heat[0] == kr.danpung.AaCodecProbe.configs(p7, 0) && i7Heat[0] == 13
                && i7Heat[1] == 0 && i7Heat[2] == 1 && i7Heat[3] == 1 && i7Heat[4] == 1
                && i7Vent[0] == kr.danpung.AaCodecProbe.configs(p7, 0x3) && i7Vent[0] == 13
                && i7Vent[1] == 0 && i7Vent[2] == 1 && i7Vent[3] == 1 && i7Vent[4] == 1
                && kr.danpung.AaCodecProbe.nameOk(kr.danpung.AaCodecProbe.name(p7, 0, 0))
                && kr.danpung.AaCodecProbe.nameOk(kr.danpung.AaCodecProbe.name(p7, 0x3, 0))
                && kr.danpung.AaCodecProbe.groupUpdate(7, kr.danpung.DanpungCcProto.ALL, 0) != null
                && kr.danpung.DanpungCcProto.groupUpdate(p7, kr.danpung.DanpungCcProto.ALL, 0x3) != null);

        // LISTEN/SET routing on temperature-free Preset 7: reject TEMP_DRV/TEMP_PASS, keep UNITS/IGNITION listen-only.
        int[] dec = new int[7];
        byte[] tempDrvProp = kr.danpung.DanpungCcProto.property(0, 0);
        byte[] tempPassProp = kr.danpung.DanpungCcProto.property(1, 0);
        byte[] unitsProp = kr.danpung.AaCodecProbe.unitsProperty();
        byte[] ignProp = kr.danpung.AaCodecProbe.ignitionProperty();
        boolean tempRejected = kr.danpung.AaCodecProbe.property(tempDrvProp, 0, tempDrvProp.length, dec)
                && kr.danpung.AaCodecProbe.pair(p7, dec, 0) < 0
                && kr.danpung.AaCodecProbe.pairsMask(p7, dec, 0) == 0
                && kr.danpung.AaCodecProbe.property(tempPassProp, 0, tempPassProp.length, dec)
                && kr.danpung.AaCodecProbe.pair(p7, dec, 0) < 0
                && kr.danpung.AaCodecProbe.pairsMask(p7, dec, 0) == 0;
        boolean metaListenOnly = kr.danpung.AaCodecProbe.property(unitsProp, 0, unitsProp.length, dec)
                && kr.danpung.AaCodecProbe.pair(p7, dec, 0) < 0
                && kr.danpung.AaCodecProbe.pairsMask(p7, dec, 0) == (1 << kr.danpung.DanpungCcProto.PAIR_UNITS)
                && kr.danpung.AaCodecProbe.property(ignProp, 0, ignProp.length, dec)
                && kr.danpung.AaCodecProbe.pair(p7, dec, 0) < 0
                && kr.danpung.AaCodecProbe.pairsMask(p7, dec, 0) == (1 << kr.danpung.DanpungCcProto.PAIR_IGNITION);
        int[] sNoTemp = NO_TEMP.clone(); // 온도 단위 미상(-1), 열선 {6,6,1,1}, 1단 핸들 열선
        boolean declaredAllOk = true;
        for (int p : p7ExpectedDeclared) {
            byte[] pb = kr.danpung.DanpungCcProto.property(p, 0);
            declaredAllOk &= kr.danpung.AaCodecProbe.property(pb, 0, pb.length, dec)
                    && kr.danpung.AaCodecProbe.pair(p7, dec, 0) == p
                    && kr.danpung.AaCodecProbe.pairsMask(p7, dec, 0) == (1 << p)
                    && kr.danpung.AaCodecProbe.displayLevel(p, sNoTemp, -1, 0, 0) >= 0;
        }
        check("Preset 7 rejects TEMP_DRV/TEMP_PASS listen and set, keeps UNITS/IGNITION listen-only, and displays all 14 declared pairs without temperature readings",
                tempRejected && metaListenOnly && declaredAllOk
                && kr.danpung.AaCodecProbe.displayLevel(kr.danpung.DanpungCcProto.PAIR_UNITS, sNoTemp, -1) == kr.danpung.DanpungCcProto.UNIT_CELSIUS
                && kr.danpung.AaCodecProbe.displayLevel(kr.danpung.DanpungCcProto.PAIR_IGNITION, sNoTemp, -1) == kr.danpung.DanpungCcProto.IGNITION_ON);

        // Custom temp-free minimal v2 spec (no seats, no temp): configs() == descriptor count, needsSeed == false
        int[] minNoTemp = kr.danpung.AaCodecProbe.parseLayout("v2:stepper:FAN_SPEED,AC:POWER");
        byte[] dMin = kr.danpung.AaCodecProbe.descriptor(minNoTemp, kr.danpung.DanpungCcProto.ALL, 0, 0);
        int[] iMin = inspectDescriptorConfigs(dMin);
        check("Custom temp-free v2 layout matches descriptor/configs count (5 = FAN+AC+POWER+UNITS+IGNITION) and needsSeed=false",
                minNoTemp != null && !kr.danpung.AaCodecProbe.hasTemperature(minNoTemp)
                && !kr.danpung.AaCodecProbe.needsSeed(minNoTemp)
                && iMin[0] == kr.danpung.AaCodecProbe.configs(minNoTemp, 0) && iMin[0] == 5
                && iMin[1] == 0 && iMin[2] == 1 && iMin[3] == 1
                && kr.danpung.AaCodecProbe.nameOk(kr.danpung.AaCodecProbe.name(minNoTemp, 0, 0)));
    }

    static void reviewClimateFixes() throws Exception {
        // #9: VehicleState monotonic hold boundary (2499ms holds, 2500ms releases)
        final long[] fakeMono={10000L};
        VehicleState.Clock savedClock=VehicleState.clock;
        try {
            VehicleState.clock=new VehicleState.Clock() { public long nowMs() { return fakeMono[0]; } };
            VsChannel.Log quiet=new VsChannel.Log() { public void log(String m) {} };
            VehicleState vs=new VehicleState(quiet,false,false);
            vs.car=new VehicleState.Car() { public void phoneWrote(VehicleState s,Map<Long,Object> w,Map<Long,Object> n) {} };
            vs.followed.add(ClimateMap.COMPRESSOR);
            vs.values.put(ClimateMap.COMPRESSOR,Boolean.FALSE);
            byte[] wr=VehicleState.wrap(VehicleState.dict("command","writeRequest","transactionID",1L,
                "values",VehicleState.dict(ClimateMap.COMPRESSOR,Boolean.TRUE)));
            vs.handle(0,wr);
            fakeMono[0]=12499L;
            List<VehicleState.Out> held=vs.fromCar(Collections.<Long,Object>singletonMap(ClimateMap.COMPRESSOR,Boolean.FALSE));
            boolean heldAt2499=held.isEmpty() && Boolean.TRUE.equals(vs.values.get(ClimateMap.COMPRESSOR));
            fakeMono[0]=12500L;
            List<VehicleState.Out> rel=vs.fromCar(Collections.<Long,Object>singletonMap(ClimateMap.COMPRESSOR,Boolean.FALSE));
            boolean relAt2500=!rel.isEmpty() && Boolean.FALSE.equals(vs.values.get(ClimateMap.COMPRESSOR));
            check("#9 VehicleState monotonic clock holds at 2499ms and releases at 2500ms",heldAt2499 && relAt2500);

            // 관찰 C: VsChannel session pairing independent of 5s delay + cross-session isolation
            VehicleState[] shared=new VehicleState[1];
            VsChannel[] pair=new VsChannel[2];
            pair[0]=new VsChannel(0,new File("."),quiet,shared,pair);
            pair[1]=new VsChannel(1,new File("."),quiet,shared,pair);
            fakeMono[0]=50000L;
            VehicleState sA0=pair[0].openSession();
            sA0.followed.add(ClimateMap.COMPRESSOR);
            fakeMono[0]=55100L; // 5.1s later in the same session!
            VehicleState sA1=pair[1].openSession();
            boolean sameSessionLate=sA0==sA1 && sA1.followed.contains(ClimateMap.COMPRESSOR);
            // Reconnecting lane 0 starts a brand new isolated session
            VehicleState sB0=pair[0].openSession();
            boolean newSessionOnRebind=sB0!=sA0 && sB0.followed.isEmpty();
            // Explicit endSession also isolates next session even if lane 1 connects first
            VsChannel.endSession(shared,pair);
            VehicleState sC1=pair[1].openSession();
            boolean newSessionAfterEnd=sC1!=sB0 && shared[0]==sC1 && sC1.followed.isEmpty();
            check("Obs-C VsChannel pairs streams 5.1s apart in same session and isolates across rebind/endSession",
                sameSessionLate && newSessionOnRebind && newSessionAfterEnd);

            // C1-18: VsChannel.openSession(Socket) rejects stale/ended sockets so zombie serve() cannot poison state[0]
            java.net.Socket sockA=new java.net.Socket(), sockNew=new java.net.Socket(),
                    sockB1=new java.net.Socket(), sockB0=new java.net.Socket();
            try {
                pair[0].current=sockA;
                VsChannel.endSession(shared,pair);
                VehicleState zombieAfterEnd=pair[0].openSession(sockA);
                boolean noZombieAfterEnd=zombieAfterEnd==null && shared[0]==null;
                pair[0].current=sockNew;
                java.net.Socket sockStale=new java.net.Socket();
                VehicleState zombieStale=pair[0].openSession(sockStale);
                boolean noZombieWhenReplaced=zombieStale==null && shared[0]==null;
                try { sockStale.close(); } catch (Exception ignored) {}
                VsChannel.endSession(shared,pair);
                pair[1].current=sockB1;
                VehicleState vsB1=pair[1].openSession(sockB1);
                pair[0].current=sockB0;
                VehicleState vsB0=pair[0].openSession(sockB0);
                check("C1-18 VsChannel.openSession(Socket) refuses ended/replaced sockets and pairs Session B lane 1+0",
                    noZombieAfterEnd && noZombieWhenReplaced && vsB1!=null && vsB0==vsB1 && shared[0]==vsB1);
            } finally {
                for (java.net.Socket sk : new java.net.Socket[]{sockA,sockNew,sockB1,sockB0}) {
                    try { sk.close(); } catch (Exception ignored) {}
                }
            }
        } finally {
            VehicleState.clock=savedClock;
        }
    }

    static boolean containsBytes(byte[] haystack, byte[] needle) {
        if (haystack == null || needle == null || needle.length == 0 || needle.length > haystack.length) return false;
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static int goalExpected(int[] plan,int current) {
        return DCarPlayBridge.vehicle(7,plan[2],plan[3],current,null,0,0);
    }

    private static void cpGoal(int[] words, int steps, long iid, Object value, int op, int target) {
        Map<Long,Object> write = Collections.singletonMap(iid, value);
        int[] goals = DCoreCpMap.goals(write, write, steps, words);
        check("CP→DCL1 iid=" + iid + " 값=" + value + " op=" + op,
                goals[0] == 1 && goals[2] == op && goals[3] == target
                && goalExpected(goals,target) == -1 && goalExpected(goals,-1) == -1);
    }

    private static final class CpAutoWire extends DCoreClimateClient.Wire {
        final List<String> requests = new ArrayList<String>();
        final int[] words;
        byte[] reply;

        Runnable afterRead;
        CpAutoWire(int auto) { words = with(BASE, AaClimateMap.field(DCoreCpMap.AUTO_OP), auto, 1, 46); }

        @Override int send(int fd, byte[] frame, int timeoutMs) {
            ByteBuffer request = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
            int op = request.get(12) & 255;
            int expected = request.getInt(13);
            requests.add(op + ":" + expected);
            words[0] = op == 0 ? 0 : 1;
            if (op == DCoreCpMap.AUTO_OP) words[AaClimateMap.field(op)] = 1 - expected;
            if (op >= AaClimateMap.SET_DRIVER_TEMP) words[AaClimateMap.field(op)] = expected & 255;
            ByteBuffer response = ByteBuffer.allocate(16 + 4 * words.length).order(ByteOrder.LITTLE_ENDIAN);
            response.put(new byte[]{'D', 'C', 'L', '1', 2, 0x11});
            response.putShort((short)(response.capacity() - 8));
            response.putInt(request.getInt(8)).putInt(AaClimateMap.ANSWERED);
            for (int word : words) response.putInt(word);
            reply = response.array();
            return frame.length;
        }

        @Override int recv(int fd, byte[] destination, int timeoutMs) {
            System.arraycopy(reply, 0, destination, 0, reply.length);
            if(afterRead!=null) afterRead.run();
            return reply.length;
        }
    }

    private static void cpAutoGoal(int refreshedAuto, long companionIid, Object companionValue,
            String... expectedRequests) throws Exception {
        CpAutoWire wire = new CpAutoWire(refreshedAuto);
        VehicleState session = new VehicleState(message -> {});
        DCoreClimateClient client = new DCoreClimateClient(new VehicleState[]{session}, wire);
        Object connection = new Object();
        Field latest = DCoreClimateClient.class.getDeclaredField("latest");
        latest.setAccessible(true);
        Class<?> snapshotType = latest.getType();
        Constructor<?> seed = snapshotType.getDeclaredConstructor(Object.class, int.class, int[].class);
        seed.setAccessible(true);
        int[] old = with(BASE, AaClimateMap.field(DCoreCpMap.AUTO_OP), refreshedAuto == 0 ? 1 : 0);
        Object snapshot = seed.newInstance(connection, 0, old);
        latest.set(client, snapshot);
        Map<Long,Object> write = new LinkedHashMap<Long,Object>();
        write.put(ClimateMap.AUTO_CLIMATE, true);
        if (companionValue != null) write.put(companionIid, companionValue);
        client.phoneWrote(session, write, write);

        // Age the queued command's snapshot deterministically without waiting on the worker's periodic READ.
        Field received = snapshotType.getDeclaredField("received");
        received.setAccessible(true);
        received.setLong(snapshot, System.nanoTime() / 1000000L - 1001L);
        check("CP AUTO queued snapshot expired", !client.stateFresh());
        Field writes = DCoreClimateClient.class.getDeclaredField("writes");
        writes.setAccessible(true);
        Object batch = ((Queue<?>)writes.get(client)).remove();
        Method execute = DCoreClimateClient.class.getDeclaredMethod("execute", int.class, Object.class, batch.getClass());
        execute.setAccessible(true);
        execute.invoke(client, 1, connection, batch);
        check("Expired CP AUTO: refreshed=" + refreshedAuto + " companion=" + companionIid
                + " requests=" + wire.requests, wire.requests.equals(Arrays.asList(expectedRequests)));
    }

    private static void cpLateRead() throws Exception {
        VehicleState.Clock saved = VehicleState.clock;
        final long[] now = {4000};
        try {
            VehicleState.clock = () -> now[0];
            CpAutoWire wire = new CpAutoWire(0);
            wire.afterRead = () -> now[0] += 601;
            DCoreClimateClient client = new DCoreClimateClient(new VehicleState[1], wire);
            Method read = DCoreClimateClient.class.getDeclaredMethod("request", int.class, Object.class,
                    int.class, int.class, long.class);
            read.setAccessible(true);
            Field latest = DCoreClimateClient.class.getDeclaredField("latest");
            latest.setAccessible(true);
            boolean rejected = false;
            try { read.invoke(client, 1, new Object(), 0, -1, 4600L); }
            catch (java.lang.reflect.InvocationTargetException timeout) {
                if (!(timeout.getCause() instanceof IOException)) throw timeout;
                rejected = true;
            }
            check("CP late READ cannot publish a fresh snapshot", rejected && latest.get(client)==null);
        } finally { VehicleState.clock = saved; }
    }

    private static void cpClientFrames() throws Exception {
        Field hash = DCoreClimateClient.class.getDeclaredField("BUILD_HASH");
        hash.setAccessible(true);
        long id = hash.getLong(null);
        byte[] hello = new byte[21];
        byte[] expected = ByteBuffer.allocate(21).order(ByteOrder.LITTLE_ENDIAN)
                .put(new byte[]{'D','C','L','1',2,1,13,0,2}).putInt(2).putLong(id).array();
        check("CP DCL1 HELLO independent wire bytes",
                DCarPlayBridge.climateFrame(1,new int[0],hello,id) == 21 && Arrays.equals(hello,expected));
        Arrays.fill(hello,(byte)0);
        check("CP DCL1 mismatched Java build rejected before transmit",
                DCarPlayBridge.climateFrame(1,new int[0],hello,id ^ 1) < 0 && Arrays.equals(hello,new byte[21]));
        byte[] req = new byte[19];
        int[] args = {Integer.MIN_VALUE,32,0x102,600};
        check("CP DCL1 request limit and full id",
                DCarPlayBridge.climateFrame(16,args,req,0)==19 && Arrays.equals(req,
                    ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).put(new byte[]{'D','C','L','1',2,16,11,0})
                    .putInt(args[0]).put((byte)32).putInt(0x102).putShort((short)600).array()));
        for (int op : new int[]{-1,33,256}) {
            args[1]=op;
            check("invalid CP operation " + op,DCarPlayBridge.climateFrame(16,args,req,0)<0);
        }
        args[1]=0;
        for (int limit : new int[]{-1,0,601,65537}) {
            args[3]=limit;
            check("invalid CP deadline " + limit,DCarPlayBridge.climateFrame(16,args,req,0)<0);
        }
        ByteBuffer event = ByteBuffer.allocate(2056).order(ByteOrder.LITTLE_ENDIAN);
        event.put(new byte[]{'D','C','L','1',2,0x21,116,0}).putInt(-1).putLong(-1L);
        for (int w : BASE) event.putInt(w);
        int[] fields = new int[2 + BASE.length];
        int length = event.position();
        check("CP DCL1 sequence and capability mask", DCarPlayBridge.climateFrame(0,fields,event.array(),length)==33
                && fields[0]==-1 && fields[1]==0x1fffffff
                && Arrays.equals(BASE,Arrays.copyOfRange(fields,2,fields.length)));
        Arrays.fill(fields,-27);
        int[] untouched=fields.clone();
        for(int n=0;n<length;n++) {
            if (DCarPlayBridge.climateFrame(0,fields,event.array(),n)>=0 || !Arrays.equals(fields,untouched))
                throw new AssertionError("truncated CP frame published at " + n);
        }
        check("CP DCL1 trailing byte, wrong size and wrong direction rejected",
                DCarPlayBridge.climateFrame(0,fields,event.array(),length+1)<0
                && DCarPlayBridge.climateFrame(0,new int[27],event.array(),length)<0
                && DCarPlayBridge.climateFrame(0,fields,req,req.length)<0 && Arrays.equals(fields,untouched));
    }

    private static void cpAmbientSnapshot() throws Exception {
        DCoreClimateClient client = new DCoreClimateClient(new VehicleState[1]);
        Field latest = DCoreClimateClient.class.getDeclaredField("latest");
        latest.setAccessible(true);
        Constructor<?> make = latest.getType().getDeclaredConstructor(Object.class, int.class, int[].class);
        make.setAccessible(true);
        Field received = latest.getType().getDeclaredField("received");
        received.setAccessible(true);
        Object conn = new Object();
        for (int halfC : new int[] {-101, -100, -1, 0, 40, 140, 141, U}) {
            int[] wire = with(BASE, AaClimateMap.AMBIENT_HALF_C, halfC);
            Object value = make.newInstance(conn, 0, wire.clone());
            latest.set(client, value);
            int expected = halfC >= -100 && halfC <= 140 ? halfC : U;
            check("ambient raw " + halfC, client.ambientHalfC() == expected);
            received.setLong(value, System.nanoTime()/1000000L - 2500);
            check("read-only window", client.ambientHalfC() == expected && !client.stateFresh());
            received.setLong(value, System.nanoTime()/1000000L - 6000);
            check("stale reading", client.ambientHalfC() == U);
            received.setLong(value, System.nanoTime()/1000000L + 2000);
            check("future reading", client.ambientHalfC() == U);
            latest.set(client, make.newInstance(conn, -1, wire.clone()));
            check("caps revoked", client.ambientHalfC() == U);
        }
    }

    @SuppressWarnings("unchecked")
    private static void cpDecodedSnapshot() throws Exception {
        Class<?> type = DCoreClimateClient.class.getDeclaredField("latest").getType();
        Constructor<?> make = type.getDeclaredConstructor(Object.class, int.class, int[].class);
        Method reuse = type.getDeclaredMethod("reuse", type);
        Method readings = type.getDeclaredMethod("readings");
        make.setAccessible(true); reuse.setAccessible(true); readings.setAccessible(true);
        Object connection = new Object();
        int[] wire = BASE.clone();
        // Two zones outside the narrower first-generation session interval.
        wire[1] = 64;
        wire[8] = 60;
        Object first = make.newInstance(connection, 0, wire.clone());
        Map<Long,Object> data = (Map<Long,Object>)readings.invoke(first);
        Object fresh = make.newInstance(connection, 0, wire.clone());
        reuse.invoke(fresh, first);
        check("identical incoming state reuses only decoded values", readings.invoke(fresh) == data);
        try {
            data.clear();
            throw new AssertionError("mutable snapshot");
        } catch (UnsupportedOperationException expected) { }
        VehicleState narrow = new VehicleState(msg -> {}, true, false, CpClimateCatalog.ALL, 127 | (1 << 7));
        VehicleState wide = new VehicleState(msg -> {}, true, false, CpClimateCatalog.ALL, 127 | (2 << 7));
        narrow.fromDcore(data);
        wide.fromDcore(data);
        check("session clamp cannot modify another session",
                Double.valueOf(27.5).equals(narrow.values.get(ClimateMap.DRIVER_TARGET))
                && Double.valueOf(27.5).equals(narrow.values.get(ClimateMap.PASSENGER_TARGET))
                && Double.valueOf(32).equals(wide.values.get(ClimateMap.DRIVER_TARGET))
                && Double.valueOf(30).equals(wide.values.get(ClimateMap.PASSENGER_TARGET)));
        Object changedCaps = make.newInstance(connection, 1, wire.clone());
        Object reconnect = make.newInstance(new Object(), 0, wire.clone());
        wire[1] = 43;
        Object changedWords = make.newInstance(connection, 0, wire.clone());
        for (Object other : new Object[]{changedCaps, reconnect, changedWords}) {
            reuse.invoke(other, first);
            check("connection, capabilities and every state word belong to the snapshot",
                    readings.invoke(other) != data);
        }
        check("updated temperature visible without mutating earlier values",
                Double.valueOf(21.5).equals(((Map<?,?>)readings.invoke(changedWords)).get(ClimateMap.DRIVER_TARGET))
                && Double.valueOf(32).equals(data.get(ClimateMap.DRIVER_TARGET)));
    }

    // The old VS handler can finish parsing after a new channel starts. Its
    // tap must not remove the current session's waiting command. A health
    // epoch change during planning cannot lend that old tap a new ticket.
    private static void cpQueueIsolation() throws Exception {
        VehicleState active = new VehicleState(message -> {});
        VehicleState retired = new VehicleState(message -> {});
        DCoreClimateClient client = new DCoreClimateClient(new VehicleState[]{active}, new CpAutoWire(0));
        active.car=client; retired.car=client;
        Object connection = new Object();
        Field latest = DCoreClimateClient.class.getDeclaredField("latest");
        latest.setAccessible(true);
        Constructor<?> seed = latest.getType().getDeclaredConstructor(Object.class, int.class, int[].class);
        seed.setAccessible(true);
        int[] old = with(BASE, AaClimateMap.field(DCoreCpMap.AUTO_OP), 0);
        latest.set(client,seed.newInstance(connection,0,old));
        Map<Long,Object> write=new LinkedHashMap<Long,Object>();
        write.put(ClimateMap.AUTO_CLIMATE,true);
        Field f=DCoreClimateClient.class.getDeclaredField("writes");
        f.setAccessible(true);
        Queue<?> q=(Queue<?>)f.get(client);
        client.phoneWrote(active,write,write);
        Object accepted=q.peek();
        check("active tap queued",accepted!=null);
        client.phoneWrote(retired,write,write);
        boolean kept=q.size()==1 && q.poll()==accepted;
        int saved=DanpungClimate.healthyTicket;
        boolean denied;
        try {
            Map<Long,Object> changing=new LinkedHashMap<Long,Object>() {
                @Override public int size() { DanpungClimate.healthyTicket++; return super.size(); }
            };
            changing.putAll(write);
            client.phoneWrote(active,changing,write);
            denied=DanpungClimate.healthyTicket!=saved && q.isEmpty();
        } finally { DanpungClimate.healthyTicket=saved; }
        check("CP queue preserved current="+kept+" rejected rotated ticket="+denied,kept && denied);
    }

    private static void cpAutoExpiredSnapshot() throws Exception {
        File flag = File.createTempFile("danpung-climate-", ".on");
        File previousFlag = DanpungClimate.activeClimateFlag;
        String previousOn = SystemProperties.get(DanpungClimate.PROP_ON);
        String previousRail = DanpungClimate.rail;
        try {
            SystemProperties.set(DanpungClimate.PROP_ON, "1");
            DanpungClimate.activeClimateFlag = flag;
            DanpungClimate.rail = ClimateAuthority.DCORE;
            check("CP AUTO rail enabled", DanpungClimate.controlsOn());
            cpQueueIsolation();
            cpAutoGoal(0, 0, null, "0:-1", "12:0");
            cpAutoGoal(1, 0, null, "0:-1");
            cpAutoGoal(-1, 0, null, "0:-1");
            // Temperature goals run first. Fan goals also test a companion that follows AUTO in the queue.
            cpAutoGoal(0, ClimateMap.DRIVER_TARGET, 24.0, "0:-1", "20:11824", "12:0");
            cpAutoGoal(1, ClimateMap.DRIVER_TARGET, 24.0, "0:-1", "20:11824");
            cpAutoGoal(0, ClimateMap.FAN_LEVEL, 4L, "0:-1", "12:0", "22:772");
            cpAutoGoal(1, ClimateMap.FAN_LEVEL, 4L, "0:-1", "22:772");
        } finally {
            DanpungClimate.activeClimateFlag = previousFlag;
            DanpungClimate.rail = previousRail;
            SystemProperties.set(DanpungClimate.PROP_ON, previousOn);
            Files.delete(flag.toPath());
        }
    }

    static void cpMapVectors() {
        int[] words = unknown();
        words[0] = 0;
        long[] heat = {1026, 1030, 1034, 1038};
        for (int steps : new int[] {0, 127}) {
            int max = steps == 0 ? 2 : 3;
            for (int i = 0; i < heat.length; i++) {
                for (int level = 0; level <= max; level++) {
                    int wire = level == 2 && max == 2 ? 3 : level;
                    cpGoal(words, steps, heat[i], (long)level, AaClimateMap.SET_DRIVER_HEAT + i, wire);
                    words[3 + i] = wire;
                    Map<Long,Object> read = DCoreCpMap.readings(words, steps << 22);
                    check("DCL1→CP 열선 단계·스위치", Long.valueOf(level).equals(read.get(heat[i]))
                            && Boolean.valueOf(level > 0).equals(read.get(heat[i] + 1)));
                }
            }
            for (int i = 0; i < 2; i++) {
                for (int level = 0; level <= max; level++) {
                    long iid = i == 0 ? ClimateMap.DRIVER_VENT_LEVEL : ClimateMap.PASSENGER_VENT_LEVEL;
                    cpGoal(words, steps, iid, (long)level, AaClimateMap.SET_DRIVER_VENT + i, level);
                    words[AaClimateMap.DRIVER_VENT + i] = level;
                    check("DCL1→CP 통풍 단계", Long.valueOf(level).equals(DCoreCpMap.readings(words, steps << 22).get(iid)));
                }
            }
        }
        for (int i = 0; i <= 2; i++) cpGoal(words, 127, 571, (long)i, 32, i);
        cpGoal(words, 0, 520, 99.0, 20, 64);
        cpGoal(words, 0, 534, 0.0, 21, 34);
        words[17] = AaClimateMap.NEW_TEMP_BIT;
        cpGoal(words, 0, 520, 99.0, 20, 55);
        cpGoal(words, 0, 534, 0.0, 21, 33);
        cpGoal(words, 0, 515, true, 11, 1);
        for (long iid : new long[] {526L, 530L}) {
            for (boolean enabled : new boolean[] {false, true}) {
                int goal = enabled ? 1 : 0;
                cpGoal(words, 0, iid, enabled, 12, goal);
                Map<Long,Object> write = Collections.<Long,Object>singletonMap(iid, enabled);
                ClimateMap.Command command = ClimateMap.commands(write, write, ClimateMap.CELSIUS, false, 0, false).get(0);
                int[] mapped = DCoreCpMap.goals(write, write, 0, words);
                check("CP AUTO IID " + iid + " uses VR8 and compares binary word 10 against goal " + goal,
                        command.kind == ClimateMap.VR && command.a == 8 && command.b == goal
                        && goalExpected(mapped,1 - goal) == 1 - goal && goalExpected(mapped,goal) == -1
                        && goalExpected(mapped,-1) == -1 && goalExpected(mapped,2) == -1);
            }
        }
        for (int word : new int[] {-1, 0, 1, 2}) {
            int[] auto = with(words, 10, word);
            Map<Long,Object> values = DCoreCpMap.readings(auto, 0);
            Object expected = word == 0 ? Boolean.FALSE : word == 1 ? Boolean.TRUE : null;
            check("CP AUTO reports both IIDs from word 10=" + word + " only for a readable reply",
                    Objects.equals(expected, values.get(526L)) && Objects.equals(expected, values.get(530L))
                    && DCoreCpMap.readings(with(auto, 0, 3), 0).isEmpty());
        }
        cpGoal(words, 0, 517, true, 13, 1);
        cpGoal(words, 0, 528, false, 14, 0);
        cpGoal(words, 0, 538, true, 16, 1);
        cpGoal(words, 0, 533, false, 17, 1);
        cpGoal(words, 0, 545, 1L, 18, 1);
        cpGoal(words, 0, 525, 6L, 22, 6);
        Map<Long,Object> both = new LinkedHashMap<Long,Object>();
        both.put(549L, true);
        both.put(559L, true);
        int[] goals = DCoreCpMap.goals(both, both, 0, words);
        check("상하 동시 송풍은 절대 선택 한 건", goals[0] == 1 && goals[2] == 27
                && goals[3] == 2 && goalExpected(goals,1) == 258);
        Map<Long,Object> maxAc = Collections.<Long,Object>singletonMap(516L, true);
        goals = DCoreCpMap.goals(maxAc, maxAc, 0, words);
        check("MAX AC 세 요청 순서", goals[0] == 3 && goals[2] == 11
                && goals[6] == 14 && goals[10] == 22);
        check("delete only matching unzoned pending actions, preserving MAX order",
                goals.length == 14 && goals[1] == ((1<<10)|(1<<13)|(1<<21))
                && DCarPlayBridge.vehicle(133,1<<13,0,0,goals,0,0)==2
                && goals[0]==2 && goals[2]==11 && goals[6]==22 && goals[10]==0
                && DCarPlayBridge.vehicle(134,22,0,goals[1],null,0,0)==1
                && DCarPlayBridge.vehicle(134,22,1,goals[1],null,0,0)==0);
        words[15] = 0; words[17] = -1;
        check("허용 마스크 단독으로 Driver Only 미검출", !DCoreCpMap.driverOnlyOperable(words));
        words[17] = 0;
        check("실제 비활성 Driver Only", !DCoreCpMap.driverOnlyOperable(words));
        words[17] = 1 << 17;
        check("실제 사용 가능 Driver Only", DCoreCpMap.driverOnlyOperable(words));
        words[15] = -1;
        check("Driver Only 미측정", !DCoreCpMap.driverOnlyOperable(words));
        words[2] = 0;
        Map<Long,Object> zero = DCoreCpMap.readings(words, 0);
        check("송풍 0으로 전원 OFF를 추정하지 않음", !zero.containsKey(514L) && Boolean.FALSE.equals(zero.get(524L)));
        words[2] = 4;
        check("실측 송풍 시 HVAC ON", Boolean.TRUE.equals(DCoreCpMap.readings(words, 0).get(514L)));
    }

    static void railModesAndCrashGuard() throws Exception {
        // S0/S1/S2 판정과 레일 폐쇄(fail-closed)
        File savedClimateFlag = DanpungClimate.activeClimateFlag;
        File savedThemeFlag = DanpungClimate.activeThemeFlag;
        String savedCpProp = android.os.SystemProperties.VALUES.get(DanpungClimate.PROP_ON);
        String savedThemeProp = android.os.SystemProperties.VALUES.get("persist.danpung.cp.theme");
        File flagFile = File.createTempFile("danpung-cp-flag-", ".on");
        try {
            android.os.SystemProperties.VALUES.put(DanpungClimate.PROP_ON, "1");
            DanpungClimate.activeClimateFlag = flagFile;
            DanpungClimate.activeThemeFlag = flagFile;
            android.os.SystemProperties.VALUES.put("persist.danpung.cp.theme", "0");
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.carplayOverride = 1;
            check("S1: cp_climate=on with cp_theme=off admits CarPlay climate without the theme",
                DanpungClimate.controlsOn() && !DanpungClimate.themeOn());
            android.os.SystemProperties.VALUES.put("persist.danpung.cp.theme", "1");
            check("S2: both settings admit controls and theme", DanpungClimate.controlsOn() && DanpungClimate.themeOn());
            DanpungClimate.carplayOverride = 0;
            check("S0: an unbound CarPlay rail admits neither", !DanpungClimate.controlsOn() && !DanpungClimate.themeOn());
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.carplayOverride = 1;
            // 공조 레일이 닫히면(킬스위치·충돌 퓨즈·DSO 미결속) 설정과 무관하게 S1/S2 공조가 없다. 대체 엔진도 없다.
            DanpungClimate.rail = ClimateAuthority.OFF;
            check("rail off: no CarPlay climate even with cp_climate=on (fail-closed, stock CarPlay)",
                !DanpungClimate.controlsOn() && DanpungClimate.railOff());
            DanpungClimate.rail = ClimateAuthority.DCORE;
            check("dcore rail: climate controls stay on", DanpungClimate.controlsOn());
            DanpungClimate.rail = null;
        } finally {
            DanpungClimate.rail = null;
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.carplayOverride = 1;
            DanpungClimate.activeClimateFlag = savedClimateFlag;
            DanpungClimate.activeThemeFlag = savedThemeFlag;
            if (savedThemeProp == null) android.os.SystemProperties.VALUES.remove("persist.danpung.cp.theme");
            else android.os.SystemProperties.VALUES.put("persist.danpung.cp.theme", savedThemeProp);
            if (savedCpProp == null) android.os.SystemProperties.VALUES.remove(DanpungClimate.PROP_ON);
            else android.os.SystemProperties.VALUES.put(DanpungClimate.PROP_ON, savedCpProp);
            flagFile.delete();
        }

        // Contract 4b: DanpungClimate CrashGuard log-spam dedup (entry=1, repeats=0, reason change & recovery with suppressed=<N>)
        DanpungClimate.LogSink savedSink = DanpungClimate.testLog;
        CrashGuard savedGuard = DanpungClimate.guard;
        int[] savedBlock = DanpungClimate.block.clone();
        int savedTicket2 = DanpungClimate.healthyTicket;
        File guardFile = File.createTempFile("danpung-cg-", ".guard");
        try {
            final List<String> logs = new ArrayList<String>();
            DanpungClimate.testLog = new DanpungClimate.LogSink() { public void log(String m) { logs.add(m); } };
            Arrays.fill(DanpungClimate.block, 0);
            guardFile.delete();
            CrashGuard g = new CrashGuard(guardFile);
            DanpungClimate.guard = g;

            // Pre-trip CrashGuard with 2 recent starts
            long t0 = 5_000_000L;
            g.admit(t0);
            g.admit(t0 + 1000L);
            // 1st blocked call logs 1 entry; 2nd & 3rd identical repeats produce 0 logs
            String w1 = DanpungClimate.evaluateGate("attach", "1", true, null, t0 + 2000L);
            String w2 = DanpungClimate.evaluateGate("session start", "1", true, null, t0 + 3000L);
            String w3 = DanpungClimate.evaluateGate("session end", "1", true, null, t0 + 4000L);
            boolean dedupTripped = w1 != null && w1.equals(w2) && w1.equals(w3)
                    && logs.size() == 1 && logs.get(0).contains("climate off (attach): crash guard")
                    && DanpungClimate.block[1] == 2;
            // Recovery via 60s wireless healthy_session logs 1 recovery with suppressed=2
            DanpungClimate.healthyTicket = 7;
            boolean clearedHealthy = g.watch() && DanpungClimate.completeHealthySession(7, g);
            boolean healthyLogOk = clearedHealthy && logs.size() == 2
                    && logs.get(1).contains("healthy_session") && logs.get(1).contains("suppressed=2");
            // Next evaluateGate succeeds with 0 extra recovery logs
            String afterHealthy = DanpungClimate.evaluateGate("session start", "1", true, null, t0 + 65000L);
            boolean noDupAfterHealthy = afterHealthy == null && logs.size() == 2;

            // Re-trip and test 10m window expiry recovery
            logs.clear();
            g.admit(t0 + 70000L); // 2nd stamp -> now at 2 starts
            DanpungClimate.evaluateGate("attach", "1", true, null, t0 + 71000L);
            DanpungClimate.evaluateGate("session start", "1", true, null, t0 + 72000L);
            DanpungClimate.evaluateGate("session end", "1", true, null, t0 + 73000L);
            DanpungClimate.evaluateGate("session start", "1", true, null, t0 + 74000L);
            boolean expiredPrep = logs.size() == 1 && DanpungClimate.block[1] == 3;
            String afterExpire = DanpungClimate.evaluateGate("session start", "1", true, null, t0 + 70000L + 600000L + 1000L);
            boolean expiredLogOk = afterExpire == null && logs.size() == 2
                    && logs.get(1).contains("reason=expired") && logs.get(1).contains("suppressed=3");

            // Corrupt guard file (count < 0 -> file_error): entry=1, repeats suppressed, reason change & recovery
            logs.clear();
            FileWriter badW = new FileWriter(guardFile);
            try { badW.write("corrupted-stamp\n"); } finally { badW.close(); }
            String fe1 = DanpungClimate.evaluateGate("attach", "1", true, null, t0 + 900000L);
            DanpungClimate.evaluateGate("session start", "1", true, null, t0 + 901000L);
            DanpungClimate.evaluateGate("session end", "1", true, null, t0 + 902000L);
            boolean feEntry = fe1 != null && fe1.contains("file_error")
                    && logs.size() == 1 && logs.get(0).contains("file_error")
                    && DanpungClimate.block[1] == 2;
            // Reason change to cp_climate off logs 1 time with suppressed=2
            String rc = DanpungClimate.evaluateGate("session start", "0", true, null, t0 + 903000L);
            boolean reasonChangeOk = "cp_climate off".equals(rc) && logs.size() == 2
                    && logs.get(1).contains("cp_climate off") && logs.get(1).contains("suppressed=2");
            // Re-enter file_error, suppress 1 repeat, then delete corrupt file -> recovery with reason=file_error & suppressed=1
            logs.clear();
            Arrays.fill(DanpungClimate.block, 0);
            DanpungClimate.evaluateGate("attach", "1", true, null, t0 + 904000L);
            DanpungClimate.evaluateGate("session start", "1", true, null, t0 + 905000L);
            guardFile.delete();
            String feRec = DanpungClimate.evaluateGate("session start", "1", true, null, t0 + 906000L);
            boolean feRecOk = feRec == null && logs.size() == 2
                    && logs.get(1).contains("reason=file_error") && logs.get(1).contains("suppressed=1");

            check("DanpungClimate CrashGuard log-spam dedup: 1 entry, 0 repeats, 1 reason-change, 1 recovery (healthy_session / expired / file_error) with suppressed=<N>",
                dedupTripped && healthyLogOk && noDupAfterHealthy && expiredPrep && expiredLogOk
                && feEntry && reasonChangeOk && feRecOk);
        } finally {
            DanpungClimate.testLog = savedSink;
            DanpungClimate.guard = savedGuard;
            System.arraycopy(savedBlock, 0, DanpungClimate.block, 0, savedBlock.length);
            DanpungClimate.healthyTicket = savedTicket2;
            guardFile.delete();
            new File(guardFile.getPath() + ".lock").delete();
        }
    }

    // Keep the real attach, SETUP diagnostics, counters, session end and destroy callbacks.
    // The host supplies listening sockets, marker publication and the UI-sync acknowledgement.
    private static void serviceReleaseGuard() throws Exception {
        final File dir = Files.createTempDirectory("dp-cpc-owner-").toFile();
        File flag = new File(dir, "enabled");
        File stamps = new File(dir, DanpungClimate.GUARD);
        Field field = DanpungTheme.class.getDeclaredField("worker");
        field.setAccessible(true);
        DanpungClimate.LogSink prior = DanpungClimate.testLog;
        List<String> events = new ArrayList<String>();
        DanpungClimate.testLog = m -> { if (m.startsWith("cpcguard ")) events.add(m); };
        try {
            check("service fixture flag", flag.createNewFile());
            SystemProperties.set(DanpungClimate.PROP_ON, "1");
            SystemProperties.set(DanpungClimate.PROP_THEME, "1");
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.carplayOverride = 1;
            DanpungClimate.rail = ClimateAuthority.OFF;
            long t = System.currentTimeMillis() - 10000;
            for (int i = 0; i < 4; i++) {
                android.content.Context owner = new android.content.Context() {
                    public File getFilesDir() { return dir; }
                };
                DanpungClimate.attach(owner, dir, null);
                CrashGuard g = DanpungClimate.guard;
                DanpungClimate.attach(owner, dir, null);
                check("duplicate attach preserves the service guard", DanpungClimate.guard == g);
                DanpungClimate.rail = null;
                check("new climate admission " + i,
                        DanpungClimate.evaluateGate("attach", "1", true, dir, t + i) == null);
                VsChannel[] channels = new VsChannel[2];
                DanpungClimate.lanes = channels;
                DanpungClimate.state = new VehicleState[1];
                for (int n = 0; n < channels.length; n++) {
                    channels[n] = new VsChannel(n, dir, m -> {}, DanpungClimate.state, channels, null);
                    channels[n].server = new java.net.ServerSocket();
                }
                DanpungClimate.up = true;
                check("ready before SETUP", DanpungClimate.writeReady(dir, 4242));
                DanpungTheme.Worker w = new DanpungTheme.Worker(owner, dir, flag, flag);
                field.set(null, w);
                CpLayoutDiag.attached(dir, false);
                DanpungTheme.created();
                Files.write(new File(dir, CpLayoutDiag.REC_SETUP).toPath(),
                        "2 15 15 1 1 2 1 1 1 1 1 4 3 1\n".getBytes(StandardCharsets.US_ASCII));
                w.channels = new ThemeChannels(dir);
                w.channels.sync.count.ready = 1;
                check("S2 session starts", DanpungTheme.started(1));
                int ticket = DanpungClimate.healthyTicket;
                if (i == 2) DanpungTheme.noteSessionFailed();
                if (i != 3) {
                    check("explicit end", DanpungTheme.finishCurrent(1, 1));
                    DanpungClimate.finalized(1, flag, flag);
                    check("expired healthy ticket", !DanpungClimate.completeHealthySession(ticket, g));
                    check("still ready until detach", DanpungClimate.writeReady(dir, 4242));
                }
                DanpungTheme.detach(new android.content.Context());
                check("stale destroy preserves service and history", DanpungClimate.lanes == channels
                        && DanpungTheme.currentWorker() == w && g.count(t + i) == (i == 3 ? 2 : 1));
                DanpungTheme.detach(owner);
                DanpungTheme.detach(owner);
                check("destroy retains failed or incomplete sessions " + i,
                        DanpungClimate.lanes == null && g.count(t + i) == (i < 2 ? 0 : i - 1));
                check("one admission event", events.size() == 2 && events.get(0).matches("cpcguard v=1 gen=[0-9]+ ev=1"));
                check("same service release event", events.get(1).equals(events.get(0).replace("ev=1", "ev=2")
                        + (i < 2 ? " clean=1 retired=1" : " clean=0 retired=0")));
                events.clear();
                DanpungClimate.rail = ClimateAuthority.OFF;
            }
            check("two unresolved starts still block S2", !new CrashGuard(stamps).admit(t + 10));
        } finally {
            DanpungClimate.testLog = prior;
            DanpungTheme.reset();
            DanpungClimate.detach();
            CpLayoutDiag.reset();
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }

    /**
     * One DiPO service at a time on the real start gate, lanes, session callbacks and guard file. The monotonic clock is
     * the test's own. The wall clock cannot be moved, so time between two processes passes by ageing the stamps instead.
     */
    private static final class Starts implements Closeable {
        final File dir = Files.createTempDirectory("dp-cpc-stamp-").toFile();
        final File flag = new File(dir, "enabled"), stamps = new File(dir, DanpungClimate.GUARD);
        final List<String> events = new ArrayList<String>();
        final DanpungClimate.LogSink priorLog = DanpungClimate.testLog;
        final VehicleState.Clock priorClock = VehicleState.clock;
        long mono = 40_000;

        Starts() throws Exception {
            VehicleState.clock = () -> mono;
            DanpungClimate.testLog = m -> { if (m.startsWith("cpcguard ")) events.add(m.replaceAll(" gen=[0-9]+", "")); };
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.carplayOverride = 1;
            SystemProperties.set(DanpungClimate.PROP_ON, "1");
            SystemProperties.set(DanpungClimate.PROP_THEME, "1");
            ignition("0");
            check("stamp fixture flag", flag.createNewFile());
        }
        static void ignition(String stop) { SystemProperties.set("sys.danpung.accstop", stop); }
        String file() throws IOException {
            return stamps.exists() ? new String(Files.readAllBytes(stamps.toPath()), StandardCharsets.US_ASCII) : "";
        }
        int counted() { return new CrashGuard(stamps).count(System.currentTimeMillis()); }
        /** false: the gate refused this start */
        boolean start() {
            DanpungClimate.rail = ClimateAuthority.OFF;
            DanpungClimate.attach(new android.content.Context() {
                public File getFilesDir() { return dir; }
            }, dir, null);
            DanpungClimate.rail = null;
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.evaluate("attach", flag, flag);
            return DanpungClimate.lanes != null;
        }
        /** The worker looks once a second. */
        void run(long ms) {
            for (long end = mono + ms; mono < end; ) {
                mono = Math.min(end, mono + 1000);
                DanpungClimate.guardTick();
            }
        }
        void session(long ms) {
            DanpungTheme.projectionSelected(1920);
            DanpungClimate.started(1);
            run(ms);
            DanpungClimate.finalized(1, flag, flag);
        }
        /** The process is gone without a clean end. What it left in the file is all the next start sees. */
        void crash(long ranMs) throws IOException {
            DanpungClimate.detach();
            String old = file();
            StringBuilder aged = new StringBuilder();
            for (String line : old.split("\n")) if (line.length() > 0) aged.append(Long.parseLong(line) - ranMs).append("\n");
            Files.write(stamps.toPath(), aged.toString().getBytes(StandardCharsets.US_ASCII));
        }
        @Override public void close() {
            DanpungClimate.detach();
            DanpungTheme.reset();
            CpLayoutDiag.reset();
            VehicleState.clock = priorClock;
            DanpungClimate.testLog = priorLog;
            DanpungClimate.rail = null;
            DanpungClimate.activeControl = DanpungClimate.activeBootId = null;
            DanpungClimate.projectionWidthPx = 1920;
            ignition("");
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }

    /** The number of the first refused start, 0 when every start was admitted. Each entry is how long one start runs. */
    private static int firstRefused(long sessionMs, long... periods) throws Exception {
        try (Starts s = new Starts()) {
            for (int i = 0; i < periods.length; i++) {
                if (!s.start()) return i + 1;
                long before = Math.min(1000, periods[i]);
                s.run(before);
                if (sessionMs > 0) s.session(Math.min(sessionMs, periods[i] - before));
                s.run(periods[i] - before - (sessionMs > 0 ? Math.min(sessionMs, periods[i] - before) : 0));
                s.crash(periods[i]);
            }
            return 0;
        }
    }

    private static void startLoops() throws Exception {
        for (long period : new long[] {5_000, 61_000, 120_000, 299_000})
            for (long session : new long[] {0, 20_000})
                check("restart every " + period / 1000 + " s, session " + session / 1000 + " s: the third start stays off",
                        firstRefused(session, period, period, period, period) == 3);
        check("restart every 5 minutes or slower never trips", firstRefused(0, 300_000, 300_000, 300_000, 300_000) == 0
                && firstRefused(20_000, 660_000, 660_000, 660_000, 660_000) == 0);
        check("a calm start inside a fast loop delays the refusal by one start",
                firstRefused(0, 360_000, 5_000, 5_000, 5_000) == 4 && firstRefused(0, 5_000, 360_000, 5_000, 5_000) == 4
                && firstRefused(20_000, 5_000, 5_000, 360_000) == 3);
        check("a start that ran 8 calm minutes is not counted when the car is started again",
                firstRefused(25_000, 504_000, 33_000, 60_000) == 0);
    }

    private static void startStampRules() throws Exception {
        try (Starts s = new Starts()) {
            check("first start", s.start() && s.counted() == 1);
            s.run(299_999);
            check("one stamp until five calm minutes are over", s.counted() == 1 && s.events.equals(Arrays.asList("cpcguard v=1 ev=1")));
            s.run(1);
            s.run(60_000);
            check("the stamp leaves once", s.counted() == 0 && s.events.equals(Arrays.asList("cpcguard v=1 ev=1", "cpcguard v=1 ev=3 why=2")));
        }
        try (Starts s = new Starts()) {
            check("an older start crashed", s.start());
            s.crash(100_000);
            check("this start", s.start() && s.counted() == 2);
            String both = s.file();
            s.run(300_000);
            check("only this start's stamp leaves", s.counted() == 1 && both.startsWith(s.file()));
            DanpungTheme.projectionSelected(1920);
            check("a new receiver puts it back byte for byte", s.file().equals(both)
                    && s.events.get(s.events.size() - 1).equals("cpcguard v=1 ev=4"));
            s.crash(1_000);
            check("a crash with a receiver counts", !s.start());
        }
        try (Starts s = new Starts()) {
            check("start, phone after six minutes", s.start());
            s.run(360_000);
            check("out while nobody uses CarPlay", s.counted() == 0);
            s.session(20_000);
            check("the session put it back", s.counted() == 1);
            s.run(70_000);
            s.crash(450_000);
            check("second start after 7.5 minutes counts the first", s.start() && s.counted() == 2);
            s.crash(210_000);
            check("third start after 11 minutes counts only the second", s.start() && s.counted() == 2);
        }
        try (Starts s = new Starts()) {
            check("start before a long drive", s.start());
            s.run(360_000);
            DanpungClimate.started(1);
            check("a session alone also puts it back", s.counted() == 1);
            s.run(360_000);
            check("a session with the ignition on keeps it", s.counted() == 1);
            check("and sixty healthy seconds still remove it",
                    DanpungClimate.completeHealthySession(DanpungClimate.healthyTicket, DanpungClimate.guard)
                    && s.counted() == 0);
            int seen = s.events.size();
            DanpungClimate.finalized(1, s.flag, s.flag);
            s.run(400_000);
            s.session(20_000);
            check("nothing is left to move after a healthy session", s.counted() == 0 && s.events.size() == seen);
        }
        try (Starts s = new Starts()) {
            check("start, then the ignition goes off", s.start());
            String stamp = s.file();
            s.run(10_000);
            Starts.ignition("1");
            s.run(1_000);
            check("the next look takes it out", s.counted() == 0 && s.events.get(1).equals("cpcguard v=1 ev=3 why=1"));
            s.run(60_000);
            Starts.ignition("0");
            s.run(1_000);
            check("ignition on again puts it back", s.file().equals(stamp) && s.events.get(2).equals("cpcguard v=1 ev=4"));
        }
        try (Starts s = new Starts()) {
            Starts.ignition("1");
            check("started with the ignition off", s.start());
            s.run(10_000);
            check("that is no end of this start", s.counted() == 1);
            Starts.ignition("0");
            s.run(1_000);
            Starts.ignition("1");
            s.run(1_000);
            check("only an ignition that was on can go off", s.counted() == 0);
        }
        try (Starts s = new Starts()) {
            check("start with a long session", s.start());
            DanpungTheme.projectionSelected(1920);
            DanpungClimate.started(1);
            s.run(20_000);
            Starts.ignition("1");
            s.run(1_000);
            check("out in the middle of the session", s.counted() == 0);
            Starts.ignition("0");
            s.run(1_000);
            check("back in the same session", s.counted() == 1);
            check("the healthy check still knows the file",
                    DanpungClimate.completeHealthySession(DanpungClimate.healthyTicket, DanpungClimate.guard)
                    && s.counted() == 0);
        }
        try (Starts s = new Starts()) {
            check("start for the worker", s.start());
            s.mono += 300_000;
            DanpungTheme.Worker w = new DanpungTheme.Worker(new android.content.Context() {
                public File getFilesDir() { return s.dir; }
            }, s.dir, s.flag, s.flag);
            w.start();
            for (int i = 0; i < 100 && s.counted() != 0; i++) Thread.sleep(50);
            w.close();
            w.join(3000);
            check("the theme worker looks by itself", s.counted() == 0);
        }
    }

    /** Every doubt leaves the stamp in the file. */
    private static void startStampDoubts() throws Exception {
        try (Starts s = new Starts()) {
            check("start for the lock", s.start());
            s.run(299_000);
            String stamp = s.file();
            try (RandomAccessFile lock = new RandomAccessFile(new File(s.stamps.getPath() + ".lock"), "rw");
                 java.nio.channels.FileLock held = lock.getChannel().lock()) {
                s.run(5_000);
                check("a held lock keeps it", held.isValid() && s.file().equals(stamp));
            }
            s.run(400_000);
            check("and it is not tried again", s.file().equals(stamp) && s.events.size() == 1);
        }
        try (Starts s = new Starts()) {
            check("start for a late return", s.start());
            String stamp = s.file();
            s.run(300_000);
            try (RandomAccessFile lock = new RandomAccessFile(new File(s.stamps.getPath() + ".lock"), "rw");
                 java.nio.channels.FileLock held = lock.getChannel().lock()) {
                DanpungTheme.projectionSelected(1920);
                DanpungClimate.started(1);
                check("not back while the lock is held", held.isValid() && s.counted() == 0);
            }
            s.run(1_000);
            check("back at the next look", s.file().equals(stamp));
            check("and the healthy check follows it",
                    DanpungClimate.completeHealthySession(DanpungClimate.healthyTicket, DanpungClimate.guard)
                    && s.counted() == 0);
        }
        try (Starts s = new Starts()) {
            check("start for a damaged file", s.start());
            Files.write(s.stamps.toPath(), "bad-stamp\n".getBytes(StandardCharsets.US_ASCII));
            s.run(400_000);
            check("a damaged file is not touched", s.file().equals("bad-stamp\n") && s.events.size() == 1);
        }
        try (Starts s = new Starts()) {
            check("start for the wall clock", s.start());
            Field admitted = CrashGuard.class.getDeclaredField("admittedAt");
            admitted.setAccessible(true);
            admitted.setLong(DanpungClimate.guard, System.currentTimeMillis() + 3_600_000);
            s.run(400_000);
            check("a wall clock that went back keeps it", s.counted() == 1 && s.events.size() == 1);
        }
        try (Starts s = new Starts()) {
            for (int i = 0; i < 2; i++) {
                check("start " + i, s.start());
                s.crash(5_000);
            }
            String two = s.file();
            check("the third is refused", !s.start());
            s.events.clear();
            s.run(400_000);
            DanpungTheme.projectionSelected(1920);
            Starts.ignition("1");
            s.run(5_000);
            check("a refused start moves nothing", s.file().equals(two) && s.events.isEmpty());
        }
        try (Starts s = new Starts()) {
            check("start before a new service", s.start());
            s.run(300_000);
            check("its stamp is out", s.counted() == 0);
            DanpungClimate.detach();
            check("the next service of the same process", s.start() && s.counted() == 1);
            s.run(299_000);
            check("counts from its own start", s.counted() == 1);
            s.run(1_000);
            check("and leaves after its own five minutes", s.counted() == 0);
        }
    }

    private static void shortClimateStarts() throws Exception {
        File dir = Files.createTempDirectory("dp-cpc-start-").toFile();
        File file = new File(dir, DanpungClimate.GUARD);
        long now = 5_000_000L;
        try {
            CrashGuard first = new CrashGuard(file), second = new CrashGuard(file), third = new CrashGuard(file);
            check("two confirmed releases allow another start",
                    first.admit(now) && first.release(now + 10) && !first.release(now + 11)
                    && second.admit(now + 100) && second.release(now + 110) && third.admit(now + 200));
            byte[] orphan = Files.readAllBytes(file.toPath());
            check("one normal release preserves a prior interrupted start byte for byte",
                    first.admit(now + 300) && first.release(now + 310)
                    && Arrays.equals(orphan, Files.readAllBytes(file.toPath())));
            check("two interrupted starts still block the third until the exact ten-minute boundary",
                    second.admit(now + 400) && !first.admit(now + 599999 + 200)
                    && first.admit(now + 600000L + 200));
            check("a stale release cannot change the replacement", !second.release(now + 600300)
                    && first.count(now + 600300) == 2);
            now += 2 * 600000L + 1000;
            check("equal or rolled-back wall stamps never retire a startup",
                    first.admit(now) && second.admit(now) && !second.release(now + 1) && !first.release(now + 1)
                    && first.count(now - 1) == 2);
            now += 600000L;
            check("clock reversal after admission consumes no history",
                    first.admit(now) && !first.release(now - 1) && !first.release(now) && first.count(now) == 1);
            check("a newer admission invalidates a pending healthy clear",
                    first.watch() && second.admit(now + 1) && !first.clear() && first.count(now + 2) == 2);
            now += 600000L + 100;
            check("same-byte replacement still invalidates an old receipt",
                    first.admit(now) && second.watch() && second.clear() && second.admit(now)
                    && !first.release(now) && first.count(now) == 1);
            try (RandomAccessFile lock = new RandomAccessFile(new File(file.getPath() + ".lock"), "rw");
                 java.nio.channels.FileLock held = lock.getChannel().lock()) {
                check("lock contention preserves all stamps", held.isValid() && !second.release(now + 1)
                        && !third.admit(now + 1) && third.count(now) == 1);
            }
            check("another admission after contention", third.admit(now + 1) && third.watch());
            byte[] oversized=new byte[2049];
            Arrays.fill(oversized,(byte)' ');
            Files.write(file.toPath(),oversized);
            check("oversized history cannot be accepted then silently truncated",
                    first.count(now)==-1 && !first.watch() && !first.admit(now)
                    && Arrays.equals(oversized,Files.readAllBytes(file.toPath())));
            byte[] malformed = "bad-stamp\n".getBytes(StandardCharsets.US_ASCII);
            Files.write(file.toPath(), malformed);
            check("corrupt file is not cleared by a session, release or admission",
                    !third.clear() && !third.release(now + 2) && !first.admit(now + 2)
                    && Arrays.equals(malformed, Files.readAllBytes(file.toPath())));

            // The previous increment produced the one revision the reader always rejects.
            File ticket = new File(file.getPath() + ".lock");
            byte[] empty = new byte[0];
            Files.write(file.toPath(), empty);
            for (long bad : new long[]{-1, 0, Long.MAX_VALUE, Long.MAX_VALUE-1}) {
                byte[] revision = java.nio.ByteBuffer.allocate(8).putLong(bad).array();
                Files.write(ticket.toPath(),revision);
                check("no invalid guard revision can be issued " + bad, !first.admit(now)
                        && Arrays.equals(revision,Files.readAllBytes(ticket.toPath()))
                        && file.length()==0);
            }
            Files.write(ticket.toPath(),new byte[]{1,2,3});
            check("short guard revision cannot take a receipt", !first.admit(now) && !first.watch());
            Files.write(ticket.toPath(),empty);
            check("empty guard revision can start and release",first.admit(now) && first.release(now+1));
        } finally {
            for (File f : dir.listFiles()) f.delete();
            dir.delete();
        }
    }
}
