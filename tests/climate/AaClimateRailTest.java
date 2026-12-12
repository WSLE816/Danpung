// Danpung shared climate host regression, 2026-11-12. 0.9.7-r3: D-native single rail, fail-closed.
package kr.danpung.cpc;

import java.io.*;
import java.util.*;
import kr.danpung.DanpungAaClimateClient;
import kr.danpung.dnative.AaClimateBridgeFixture;

/**
 * 공조 레일 호스트 회귀. 공조 판독·명령 변환은 DCore(dp-climate)가 소유하므로 여기서는 DiPO·GPM 쪽 계약만 본다:
 * DCL1 워드 ↔ CarPlay 값(DCoreCpMap), DCB1(DipoBinderPort·DipoOem·DipoListeners), CarPlay 카탈로그·VS 세션,
 * DCC4 번호의 양쪽 일치, GPM Car Control 표(DanpungCcProto), 그리고 레일 폐쇄 시 아무것도 보내지 않는 fail-closed.
 */
public final class AaClimateRailTest {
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

    public static void main(String[] args) throws Exception {
        // The rail tests stand in for a bound libCarPlayCore (S1/S2 possible); the S0 case is checked explicitly.
        DanpungClimate.carplayOverride = 1;
        if (args.length == 2 && args[0].equals("authority")) {
            ClimateOwnerFixture.exercise(args[1]);
            return;
        }
        ClimateOwnerFixture.run();
        DipoBinderPortTest.main(new String[0]);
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
        stepAndParity();
        ccProto();
        steeringWheelHeat();
        customLayouts();
        reviewClimateFixes();
        railModesAndCrashGuard();
        kr.danpung.SmartSeatSessionTest.run(SMART_SEED);
        int[][] physicalVent = new int[3][];
        for (int i = 0; i < physicalVent.length; i++) physicalVent[i] = with(IDLE, AaClimateMap.PASSENGER_VENT, i + 1);
        kr.danpung.SmartSeatSessionTest.exerciseWorker(IDLE, physicalVent);
        kr.danpung.SmartSeatSessionTest.tempPassDual(DUAL, CASPER);
        kr.danpung.PowerRailSessionTest.run(IDLE);
        check("no code path opened a local climate socket", android.net.LocalSocket.connects == 0);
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
            check("op past the table and READ with an expected value are refused before the rail",
                DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.LAST_OP+1,0,why)==null
                && DanpungAaClimateClient.exchange(null,DanpungAaClimateClient.READ,0,why)==null
                && AaClimateBridgeFixture.calls==2);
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
        if (File.separatorChar == '\\') CpClimateCatalog.hostReplace = (from, to) -> {
            java.nio.file.Files.move(from.toPath(), to.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        };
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
                && CpClimateCatalog.publish(tmp, 4242, 321) && DanpungClimate.dcoreStillAuthorized());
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
            && AaClimateMap.FIELD.length==DanpungAaClimateClient.LAST_OP+1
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
            && AaClimateMap.FIELD[DanpungAaClimateClient.AUTO_TOGGLE]==DanpungAaClimateClient.AUTO
            && AaClimateMap.FIELD[DanpungAaClimateClient.REAR_DEFROST_TOGGLE]==DanpungAaClimateClient.REAR_DEFROST
            && AaClimateMap.FIELD[DanpungAaClimateClient.SET_DRIVER_HEAT]==DanpungAaClimateClient.DRIVER_HEAT
            && AaClimateMap.FIELD[DanpungAaClimateClient.SET_VENT_MODE]==DanpungAaClimateClient.VENT_MODE
            && AaClimateMap.FIELD[DanpungAaClimateClient.SET_DRIVER_VENT]==DanpungAaClimateClient.DRIVER_VENT
            && AaClimateMap.FIELD[DanpungAaClimateClient.SET_PASS_VENT]==DanpungAaClimateClient.PASSENGER_VENT
            && AaClimateMap.FIELD[DanpungAaClimateClient.SET_REAR_LEFT_VENT]==DanpungAaClimateClient.REAR_LEFT_VENT
            && AaClimateMap.FIELD[DanpungAaClimateClient.SET_REAR_RIGHT_VENT]==DanpungAaClimateClient.REAR_RIGHT_VENT
            && AaClimateMap.FIELD[DanpungAaClimateClient.SET_STEER_HEAT]==DanpungAaClimateClient.STEER_HEAT);
    }

    /** GPM Car Control 표: DCC4 워드에서 단계·직접 연산을 고르는 쪽(DCore가 같은 연산을 OEM 명령으로 바꾼다). */
    static void ccProto() {
        int[] o = new int[3];
        boolean seats = true;
        for (int level = 0; level <= 3; level++) {
            int[] s = with(SEATS4, 3, level, 4, level);
            for (int pair = 10; pair <= 11; pair++) {
                seats &= kr.danpung.DanpungCcProto.level(pair, s) == level;
                for (int goal = 0; goal <= 3; goal++) {
                    if (goal == level) continue;
                    seats &= kr.danpung.DanpungCcProto.step(pair, goal, s, o) == 0
                        && o[0] == 23 + pair - 10 && o[1] == kr.danpung.DanpungCcProto.packDirect(level, goal) && o[2] == goal;
                }
            }
        }
        check("Car Control, front seats (three levels): direct ops 23..24 jump to any target in one request", seats);
        seats = true;
        for (int level = 0; level <= 2; level++) {
            int curWord = level == 2 ? 3 : level;
            int[] s = with(SEATS4, 5, curWord, 6, curWord);
            for (int pair = 12; pair <= 13; pair++) {
                seats &= kr.danpung.DanpungCcProto.level(pair, s) == level;
                for (int goal = 0; goal <= 2; goal++) {
                    if (goal == level) continue;
                    int carGoal = goal == 2 ? 3 : goal;
                    seats &= kr.danpung.DanpungCcProto.step(pair, goal, s, o) == 0 && o[0] == 25 + pair - 12
                        && o[1] == kr.danpung.DanpungCcProto.packDirect(curWord, carGoal) && o[2] == goal;
                }
            }
        }
        check("Car Control, rear seats (two levels, DCC4 words 0/1/3): direct ops 25..26 jump to any target", seats);
        check("Car Control, two-stage front seat: op 23 jumps directly to high",
            kr.danpung.DanpungCcProto.step(10, 3, TWO_STAGE, o) == 0 && o[0] == 23 && o[2] == 3);
        int ventMask = 0xf, vent2Mask = 0x5;
        boolean seatVent = VENT4[AaClimateMap.SEAT_CAPS] == 0xafaf
            && kr.danpung.DanpungCcProto.allowed(1, ventMask) == kr.danpung.DanpungCcProto.ALL
            && kr.danpung.DanpungCcProto.allowed(2, ventMask) == kr.danpung.DanpungCcProto.ALL
            && kr.danpung.DanpungCcProto.allowed(0, ventMask) == 0;
        for (int lv = 0; lv <= 3; lv++) {
            int lv2 = lv <= 2 ? lv : 2;
            int[] sPark = with(VENT4, 18, lv2, 19, lv, 20, lv2, 21, lv), sMove = with(sPark, 7, 2);
            for (int pair : new int[] {11, 13}) {
                seatVent &= kr.danpung.DanpungCcProto.raw(pair, kr.danpung.DanpungCcProto.level(pair, sPark, ventMask, vent2Mask)) == -lv;
                for (int goal = 0; goal <= 3; goal++) {
                    if (goal == lv) continue;
                    int requested = kr.danpung.DanpungCcProto.target(pair, 1, -goal, ventMask, vent2Mask);
                    seatVent &= kr.danpung.DanpungCcProto.step(pair, requested, sMove, o, ventMask, vent2Mask) == 0
                        && o[0] == 28 + (pair - 10) && o[1] == kr.danpung.DanpungCcProto.packDirect(lv, goal)
                        && kr.danpung.DanpungCcProto.raw(pair, o[2]) == -goal;
                }
            }
            for (int pair : new int[] {10, 12}) {
                seatVent &= kr.danpung.DanpungCcProto.raw(pair, kr.danpung.DanpungCcProto.level(pair, sPark, ventMask, vent2Mask)) == -lv2;
                for (int goal = 0; goal <= 2; goal++) {
                    if (goal == lv2) continue;
                    int requested = kr.danpung.DanpungCcProto.target(pair, 1, -goal, ventMask, vent2Mask);
                    seatVent &= kr.danpung.DanpungCcProto.step(pair, requested, sMove, o, ventMask, vent2Mask) == 0
                        && o[0] == 28 + (pair - 10) && o[1] == kr.danpung.DanpungCcProto.packDirect(lv2, goal)
                        && kr.danpung.DanpungCcProto.raw(pair, o[2]) == -goal;
                }
                seatVent &= kr.danpung.DanpungCcProto.target(pair, 1, -3, ventMask, vent2Mask) == kr.danpung.DanpungCcProto.T_OUT_OF_RANGE;
            }
        }
        check("Car Control SEAT_VENT: ops 28..31 (3-step 0..3, 2-step 0..2, level 3 refused on 2-step) including KR motion", seatVent);
        boolean vent = true;
        for (int mode = 1; mode <= 3; mode++) {
            int[] s = with(BASE, AaClimateMap.VENT_MODE, mode);
            int level = kr.danpung.DanpungCcProto.level(3, s);
            vent &= level == (mode == 1 ? 1 : mode == 2 ? 3 : 2);
            for (int goal = 1; goal <= 3; goal++) {
                if (goal == level) continue;
                int carGoal = goal == 1 ? 1 : goal == 3 ? 2 : 3;
                vent &= kr.danpung.DanpungCcProto.step(3, goal, s, o) == 0 && o[0] == 27
                    && o[1] == kr.danpung.DanpungCcProto.packDirect(mode, carGoal) && o[2] == goal;
            }
        }
        check("Car Control, direct vent op 27 jumps between face/face+feet/feet in one request", vent);
        boolean steps = true;
        for (int pair = 0; pair <= 1; pair++) for (int dir = -1; dir <= 1; dir += 2) {
            int level = kr.danpung.DanpungCcProto.level(pair, BASE), goal = level + 3 * dir;
            steps &= level == BASE[pair == 0 ? 1 : 8] && kr.danpung.DanpungCcProto.step(pair, goal, BASE, o) == 0
                && o[0] == (pair == 0 ? 20 : 21) && o[1] == kr.danpung.DanpungCcProto.packDirect(level, goal) && o[2] == goal;
        }
        for (int dir = -1; dir <= 1; dir += 2) {
            int level = kr.danpung.DanpungCcProto.level(2, BASE), goal = level + 2 * dir;
            steps &= kr.danpung.DanpungCcProto.step(2, goal, BASE, o) == 0
                && o[0] == 22 && o[1] == kr.danpung.DanpungCcProto.packDirect(level, goal) && o[2] == goal;
        }
        check("Car Control, temperatures and fan: direct ops 20..22 jump straight to target", steps);
        boolean off = kr.danpung.DanpungCcProto.level(2, OFF) == 0 && kr.danpung.DanpungCcProto.step(2, 1, OFF, o) == 0
            && o[0] == 22 && o[1] == 1 && o[2] == 1;
        int[] one = with(BASE, 2, 1);
        check("Car Control, fan 0: blower off reads 0 and steps to 1; from 1 one step down is off (0)",
            off && kr.danpung.DanpungCcProto.level(2, one) == 1 && kr.danpung.DanpungCcProto.step(2, 0, one, o) == 0
            && o[0] == 22 && o[1] == 256 && o[2] == 0);
        int[] krLo = with(KR_HI, 1, 33, 8, 33);
        check("Korean isNewTempRange LO=16.5 C (33) and HI=27.5 C (55) readable and plannable, 28.0 C refused",
            (KR_HI[AaClimateMap.OPERABLE] & AaClimateMap.NEW_TEMP_BIT) != 0
            && kr.danpung.DanpungCcProto.level(0, krLo) == 33 && kr.danpung.DanpungCcProto.level(1, krLo) == 33
            && kr.danpung.DanpungCcProto.level(0, KR_HI) == 55 && kr.danpung.DanpungCcProto.step(0, 33, KR_HI, o) == 0
            && kr.danpung.DanpungCcProto.step(0, 56, KR_HI, o) == kr.danpung.DanpungCcProto.NO_POLICY);
        check("AA POWER unknown stays unavailable and cannot toggle",
            POWER_UNKNOWN[2] < 0 && (POWER_UNKNOWN[AaClimateMap.OPERABLE] >> AaClimateMap.POWER_TOGGLE & 1) == 0
            && (kr.danpung.DanpungCcProto.allowed(1, 0, POWER_UNKNOWN) & (1 << 14)) == 0
            && (kr.danpung.DanpungCcProto.allowed(1, 0, with(OFF, 2, 0)) & (1 << 14)) != 0);
        int allowedAx1 = kr.danpung.DanpungCcProto.allowed(1, 0, AX1);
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
            && kr.danpung.DanpungCcProto.level(17, STEER1) == 0);
        check("pair 17 step 0->1 in KR motion produces SET_STEER_HEAT(32) and refuses target 2 on 1-step trim",
            kr.danpung.DanpungCcProto.step(17, 1, s0Move, o) == 0 && o[0] == 32
            && o[1] == kr.danpung.DanpungCcProto.packDirect(0, 1) && o[2] == 1
            && kr.danpung.DanpungCcProto.step(17, 2, STEER1, o) == kr.danpung.DanpungCcProto.NO_POLICY);
        int steer2Mask = 1 << kr.danpung.DanpungCcProto.STEP_STEER2_SHIFT;
        check("2-step steer trim: STEER_MAX=2, step 0->2 succeeds and target 3 refused",
            STEER2[AaClimateMap.STEER_MAX] == 2 && STEER2[AaClimateMap.STEER_HEAT] == 0
            && kr.danpung.DanpungCcProto.step(17, 2, STEER2, o, 0, steer2Mask) == 0 && o[0] == 32 && o[2] == 2
            && kr.danpung.DanpungCcProto.step(17, 3, STEER2, o, 0, steer2Mask) == kr.danpung.DanpungCcProto.NO_POLICY);
        check("unsupported steer trim: STEER_MAX=0, STEER_HEAT=-1, step returns NO_VALUE",
            STEER0[AaClimateMap.STEER_MAX] == 0 && STEER0[AaClimateMap.STEER_HEAT] == -1
            && kr.danpung.DanpungCcProto.level(17, STEER0) == -1
            && kr.danpung.DanpungCcProto.step(17, 1, STEER0, o) == kr.danpung.DanpungCcProto.NO_VALUE);
        int[] p6Steer = kr.danpung.DanpungCcProto.presetSpec(6);
        int noSteerEnabled = kr.danpung.DanpungCcProto.ALL & ~(1 << 17);
        check("C1-16 unequipped STEER_MAX=0 clears bit 17 in allowed(mode,ventMask,s) and initial SDP descriptor",
            (kr.danpung.DanpungCcProto.allowed(1, 0, STEER0) & (1 << 17)) == 0
            && (kr.danpung.DanpungCcProto.allowed(2, 0, STEER0) & (1 << 17)) == 0
            && (kr.danpung.DanpungCcProto.allowed(1, 0, STEER1) & (1 << 17)) != 0
            && (kr.danpung.DanpungCcProto.allowed(2, 0, STEER1) & (1 << 17)) != 0
            && kr.danpung.DanpungCcProto.nameOk(kr.danpung.DanpungCcProto.name(p6Steer, 0, 0, noSteerEnabled))
            && !Arrays.equals(kr.danpung.DanpungCcProto.entry(p6Steer, 0, 0, noSteerEnabled),
                kr.danpung.DanpungCcProto.entry(p6Steer, 0, 0, kr.danpung.DanpungCcProto.ALL)));
    }

    static void customLayouts() {
        // Presets 1..6 + Preset 3 STEER_HEAT + Preset 6 compact fan (exact 13-control parity with ClimateLayoutSpec.PRESETS[5])
        int[] p3=kr.danpung.DanpungCcProto.presetSpec(3);
        int[] p6=kr.danpung.DanpungCcProto.presetSpec(6);
        int[] p6ExpectedControls={0, 10, 17, 2, 6, 8, 9, 1, 11, 4, 3, 7, 14};
        int[] p6ExpectedDeclared={0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 14, 17};
        int[] p6Left={0, 10, 17, 2, 6, 8, 9}, p6Right={1, 11, 4, 3, 7, 14};
        boolean p6SidesOk=true;
        for (int p : p6Left) p6SidesOk&=kr.danpung.DanpungCcProto.side(p6,p)==kr.danpung.DanpungCcProto.SIDE_DRIVER;
        for (int p : p6Right) p6SidesOk&=kr.danpung.DanpungCcProto.side(p6,p)==kr.danpung.DanpungCcProto.SIDE_PASSENGER;
        check("Preset 3 includes STEER_HEAT (pair 17) on driver side; Preset 6 matches exact 13 controls, 14 declared (implicit AUTO=5), compact fan, smartSeatMask=0x3, and per-pair driver/passenger rails",
            kr.danpung.DanpungCcProto.hasPair(p3,17) && kr.danpung.DanpungCcProto.layoutId(p3)==3
            && kr.danpung.DanpungCcProto.side(p3,17)==kr.danpung.DanpungCcProto.SIDE_DRIVER
            && kr.danpung.DanpungCcProto.hasPair(p6,17) && kr.danpung.DanpungCcProto.isCompactFan(p6)
            && kr.danpung.DanpungCcProto.layoutId(p6)==6 && kr.danpung.DanpungCcProto.smartSeatMask(p6)==0x3
            && !kr.danpung.DanpungCcProto.hasPair(p6,5)
            && Arrays.equals(kr.danpung.DanpungCcProto.controls(p6),p6ExpectedControls)
            && Arrays.equals(kr.danpung.DanpungCcProto.declared(p6),p6ExpectedDeclared)
            && p6SidesOk);
        int[] autoDecoded=new int[7];
        byte[] autoProp=kr.danpung.DanpungCcProto.property(5,0);
        check("Preset 6 compact fan implicitly declares & accepts HVAC_AUTO_ON for listen/set while omitting standalone AUTO button",
            kr.danpung.DanpungCcProto.property(autoProp,0,autoProp.length,autoDecoded)
            && kr.danpung.DanpungCcProto.pair(p6,autoDecoded,0)==5
            && kr.danpung.DanpungCcProto.pairsMask(p6,autoDecoded,0)==(1<<5)
            && kr.danpung.DanpungCcProto.nameOk(kr.danpung.DanpungCcProto.name(p6,0,0)));
        int[] steerDecoded=new int[7];
        byte[] steerProp=kr.danpung.DanpungCcProto.property(17,0);
        // Consensus #4: independent literal 0x1140050d (289408269, AREA_GLOBAL), rejecting old 0x1540050d (356517133)
        final int EXPECTED_STEER_ID = 0x1140050d;
        final int OLD_BROKEN_STEER_ID = 0x1540050d;
        int[] oldSteerDecoded = { OLD_BROKEN_STEER_ID, 0, 0, 0, 0, 0, 0 };
        byte[] p3Entry = kr.danpung.DanpungCcProto.entry(p3, 0, 0);
        byte[] p6Entry = kr.danpung.DanpungCcProto.entry(p6, 0, 0);
        // Encoded CarProperty {1: 0x1140050d (289408269), 2: {1: 0}} inside SDP entry descriptor
        byte[] steerIdTag = kr.danpung.DanpungCcProto.property(17, 0);
        check("#4 STEER_HEAT wire property uses independent literal 0x1140050d (289408269, AREA_GLOBAL=0) in Preset 3/6 descriptors, LISTEN/SET, and rejects old 0x1540050d",
            EXPECTED_STEER_ID == 289408269
            && kr.danpung.DanpungCcProto.STEERING_WHEEL_HEAT == EXPECTED_STEER_ID
            && kr.danpung.DanpungCcProto.STEERING_WHEEL_HEAT != OLD_BROKEN_STEER_ID
            && kr.danpung.DanpungCcProto.property(steerProp,0,steerProp.length,steerDecoded)
            && steerDecoded[0]==EXPECTED_STEER_ID
            && steerDecoded[1]==0 && steerDecoded[2]==0
            && kr.danpung.DanpungCcProto.pair(p3,steerDecoded,0)==17
            && kr.danpung.DanpungCcProto.pairsMask(p3,steerDecoded,0)==(1<<17)
            && kr.danpung.DanpungCcProto.pair(p6,steerDecoded,0)==17
            && kr.danpung.DanpungCcProto.pairsMask(p6,steerDecoded,0)==(1<<17)
            && kr.danpung.DanpungCcProto.pair(p3,oldSteerDecoded,0)<0
            && kr.danpung.DanpungCcProto.pair(p6,oldSteerDecoded,0)<0
            && containsBytes(p3Entry, steerIdTag)
            && containsBytes(p6Entry, steerIdTag));
        // Custom v2:... specs
        int[] coexist=kr.danpung.DanpungCcProto.parseLayout("v2:compact:TEMP_DRV,HEAT_DRV,VENT_DRV,STEER_HEAT:TEMP_PASS,FAN_SPEED,AC");
        byte[] v2Entry = kr.danpung.DanpungCcProto.entry(coexist, 0, 0);
        check("custom v2 allows fixed HEAT_DRV + VENT_DRV coexistence, reports layoutId=0, smartSeatMask=0, valid descriptor, and maps 0x1140050d to pair 17",
            coexist!=null && kr.danpung.DanpungCcProto.layoutId(coexist)==0
            && kr.danpung.DanpungCcProto.smartSeatMask(coexist)==0
            && kr.danpung.DanpungCcProto.isCompactFan(coexist)
            && kr.danpung.DanpungCcProto.hasPair(coexist,10)
            && kr.danpung.DanpungCcProto.hasPair(coexist,15)
            && kr.danpung.DanpungCcProto.hasPair(coexist,17)
            && kr.danpung.DanpungCcProto.pair(coexist,steerDecoded,0)==17
            && kr.danpung.DanpungCcProto.pair(coexist,oldSteerDecoded,0)<0
            && containsBytes(v2Entry, steerIdTag)
            && kr.danpung.DanpungCcProto.nameOk(kr.danpung.DanpungCcProto.name(coexist,0,0)));
        int[] hDec=new int[7], vDec=new int[7];
        byte[] hProp=kr.danpung.DanpungCcProto.property(10,0), vProp=kr.danpung.DanpungCcProto.property(15,0);
        check("coexisting fixed controls route to one signed seat property",
            kr.danpung.DanpungCcProto.property(hProp,0,hProp.length,hDec)
            && kr.danpung.DanpungCcProto.property(vProp,0,vProp.length,vDec)
            && kr.danpung.DanpungCcProto.pair(coexist,hDec,0)==10
            && kr.danpung.DanpungCcProto.pair(coexist,vDec,0)==10);
        int[] leftOnly=kr.danpung.DanpungCcProto.parseLayout("v2:stepper:TEMP_DRV,FAN_SPEED:-");
        int[] rightOnly=kr.danpung.DanpungCcProto.parseLayout("v2:stepper:-:TEMP_PASS,POWER");
        check("custom v2 accepts single empty rail '-' and needsSeed is false when no seat/steer present",
            leftOnly!=null && rightOnly!=null && !kr.danpung.DanpungCcProto.needsSeed(leftOnly));
        String[] badSpecs={
            "", "0", "8", "v1:stepper:TEMP_DRV:TEMP_PASS", "v2:turbo:TEMP_DRV:TEMP_PASS",
            "v2:stepper:-:-", "v2:stepper:TEMP_DRV,TEMP_DRV:TEMP_PASS",
            "v2:stepper:TEMP_DRV:TEMP_DRV", "v2:stepper:UNKNOWN:TEMP_PASS",
            "v2:stepper:SMART_SEAT_DRV,HEAT_DRV:TEMP_PASS",
            "v2:stepper:SMART_SEAT_DRV,VENT_DRV:TEMP_PASS",
            "v2:stepper:TEMP_DRV:SMART_SEAT_PASS,HEAT_PASS",
            "v2:stepper:TEMP_DRV:SMART_SEAT_PASS,VENT_PASS",
            "v2:stepper:TEMP_DRV,:TEMP_PASS", "v2:stepper:,TEMP_DRV:TEMP_PASS",
            "v2:stepper:TEMP_DRV:TEMP_PASS:EXTRA", "v2:stepper:TEMP_DRV:TEMP_PASS\n"
        };
        boolean allRejected=true;
        for (String bad : badSpecs) {
            allRejected&=!kr.danpung.DanpungCcProto.isValidLayoutSpec(bad)
                && kr.danpung.DanpungCcProto.layoutId(kr.danpung.DanpungCcProto.resolveLayout(bad))==1;
        }
        check("invalid/conflicting v2 specs (including preset 8) are rejected and resolveLayout falls back safely to Preset 1",allRejected);
        preset7AndTempFreeProtocolTests();
    }

    static int[] inspectDescriptorConfigs(byte[] desc) {
        int pos = 0, cfgCount = 0, hasTemp = 0, hasUnits = 0, hasIgn = 0, grpCount = 0;
        while (pos < desc.length) {
            long key = 0; int sh = 0;
            while (true) { int b = desc[pos++]; key |= (long)(b & 127) << sh; if ((b & 128) == 0) break; sh += 7; }
            int field = (int)(key >>> 3), wt = (int)(key & 7);
            if (wt == 0) {
                while ((desc[pos++] & 128) != 0) {}
            } else if (wt == 2) {
                int len = 0; sh = 0;
                while (true) { int b = desc[pos++]; len |= (b & 127) << sh; if ((b & 128) == 0) break; sh += 7; }
                int end = pos + len;
                if (field == 1) {
                    cfgCount++;
                    int p2 = pos;
                    while (p2 < end) {
                        long k2 = 0; int s2 = 0;
                        while (true) { int b = desc[p2++]; k2 |= (long)(b & 127) << s2; if ((b & 128) == 0) break; s2 += 7; }
                        int f2 = (int)(k2 >>> 3), w2 = (int)(k2 & 7);
                        if (w2 == 0) {
                            long v2 = 0; int sv = 0;
                            while (true) { int b = desc[p2++]; v2 |= (long)(b & 127) << sv; if ((b & 128) == 0) break; sv += 7; }
                            if (f2 == 1) {
                                int propId = (int) v2;
                                if (propId == kr.danpung.DanpungCcProto.TEMPERATURE) hasTemp = 1;
                                if (propId == kr.danpung.DanpungCcProto.TEMPERATURE_DISPLAY_UNITS) hasUnits = 1;
                                if (propId == kr.danpung.DanpungCcProto.IGNITION_STATE) hasIgn = 1;
                            }
                        } else if (w2 == 2) {
                            int l2 = 0; int sl = 0;
                            while (true) { int b = desc[p2++]; l2 |= (b & 127) << sl; if ((b & 128) == 0) break; sl += 7; }
                            p2 += l2;
                        } else if (w2 == 5) { p2 += 4; } else if (w2 == 1) { p2 += 8; }
                    }
                } else if (field == 2) {
                    grpCount++;
                }
                pos = end;
            } else if (wt == 5) { pos += 4; } else if (wt == 1) { pos += 8; }
        }
        return new int[]{cfgCount, hasTemp, hasUnits, hasIgn, grpCount};
    }

    static void preset7AndTempFreeProtocolTests() {
        // Preset 7: temperature-free seat/fan/defrost preset (13 controls, 14 declared with implicit AUTO, compact fan)
        int[] p7 = kr.danpung.DanpungCcProto.presetSpec(7);
        int[] p7Parsed = kr.danpung.DanpungCcProto.parseLayout("7");
        int[] p7V2 = kr.danpung.DanpungCcProto.parseLayout(
                "v2:compact:SMART_SEAT_DRV,STEER_HEAT,FAN_SPEED,RECIRC,FRONT_DEF,REAR_DEF:SMART_SEAT_PASS,FAN_DIR,AC,DUAL,HEAT_RL,HEAT_RR,POWER");
        int[] p7ExpectedControls = {10, 17, 2, 6, 8, 9, 11, 3, 4, 7, 12, 13, 14};
        int[] p7ExpectedDeclared = {2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 17};
        int[] p7Left = {10, 17, 2, 6, 8, 9}, p7Right = {11, 3, 4, 7, 12, 13, 14};
        boolean p7SidesOk = true;
        for (int p : p7Left) p7SidesOk &= kr.danpung.DanpungCcProto.side(p7, p) == kr.danpung.DanpungCcProto.SIDE_DRIVER;
        for (int p : p7Right) p7SidesOk &= kr.danpung.DanpungCcProto.side(p7, p) == kr.danpung.DanpungCcProto.SIDE_PASSENGER;
        check("Preset 7 matches exact 13 controls (6 left / 7 right), 14 declared (implicit AUTO=5, no TEMP), compact fan, smartSeatMask=0x3, and v2 parity",
                p7Parsed != null && p7V2 != null
                && Arrays.equals(p7, p7Parsed)
                && kr.danpung.DanpungCcProto.layoutId(p7) == 7
                && kr.danpung.DanpungCcProto.isCompactFan(p7)
                && kr.danpung.DanpungCcProto.smartSeatMask(p7) == 0x3
                && !kr.danpung.DanpungCcProto.hasTemperature(p7)
                && kr.danpung.DanpungCcProto.needsSeed(p7)
                && kr.danpung.DanpungCcProto.leftCount(p7) == 6
                && kr.danpung.DanpungCcProto.rightCount(p7) == 7
                && Arrays.equals(kr.danpung.DanpungCcProto.controls(p7), p7ExpectedControls)
                && Arrays.equals(kr.danpung.DanpungCcProto.declared(p7), p7ExpectedDeclared)
                && Arrays.equals(kr.danpung.DanpungCcProto.controls(p7V2), p7ExpectedControls)
                && Arrays.equals(kr.danpung.DanpungCcProto.declared(p7V2), p7ExpectedDeclared)
                && kr.danpung.DanpungCcProto.smartSeatMask(p7V2) == 0x3
                && kr.danpung.DanpungCcProto.specFingerprint(p7) == kr.danpung.DanpungCcProto.specFingerprint(p7V2)
                && p7SidesOk);

        // Descriptor <-> configs() exact parity for Preset 7 (ventMask=0 -> 12 configs; ventMask=0x3 -> 12 configs)
        byte[] d7Heat = kr.danpung.DanpungCcProto.descriptor(p7, kr.danpung.DanpungCcProto.ALL, 0, 0);
        byte[] d7Vent = kr.danpung.DanpungCcProto.descriptor(p7, kr.danpung.DanpungCcProto.ALL, 0x3, 0);
        int[] i7Heat = inspectDescriptorConfigs(d7Heat);
        int[] i7Vent = inspectDescriptorConfigs(d7Vent);
        check("Preset 7 descriptor config count equals configs() (12 for either signed range), omits TEMPERATURE, keeps UNITS+IGNITION, and passes nameOk/groupUpdate",
                i7Heat[0] == kr.danpung.DanpungCcProto.configs(p7, 0) && i7Heat[0] == 12
                && i7Heat[1] == 0 && i7Heat[2] == 1 && i7Heat[3] == 1 && i7Heat[4] == 1
                && i7Vent[0] == kr.danpung.DanpungCcProto.configs(p7, 0x3) && i7Vent[0] == 12
                && i7Vent[1] == 0 && i7Vent[2] == 1 && i7Vent[3] == 1 && i7Vent[4] == 1
                && kr.danpung.DanpungCcProto.nameOk(kr.danpung.DanpungCcProto.name(p7, 0, 0))
                && kr.danpung.DanpungCcProto.nameOk(kr.danpung.DanpungCcProto.name(p7, 0x3, 0))
                && kr.danpung.DanpungCcProto.groupUpdate(7, kr.danpung.DanpungCcProto.ALL, 0) != null
                && kr.danpung.DanpungCcProto.groupUpdate(p7, kr.danpung.DanpungCcProto.ALL, 0x3) != null);

        // LISTEN/SET routing on temperature-free Preset 7: reject TEMP_DRV/TEMP_PASS, accept UNITS/IGNITION for listen only, accept all 14 declared pairs
        int[] dec = new int[7];
        byte[] tempDrvProp = kr.danpung.DanpungCcProto.property(0, 0);
        byte[] tempPassProp = kr.danpung.DanpungCcProto.property(1, 0);
        byte[] unitsProp = kr.danpung.DanpungCcProto.unitsProperty();
        byte[] ignProp = kr.danpung.DanpungCcProto.ignitionProperty();
        boolean tempRejected = kr.danpung.DanpungCcProto.property(tempDrvProp, 0, tempDrvProp.length, dec)
                && kr.danpung.DanpungCcProto.pair(p7, dec, 0) < 0
                && kr.danpung.DanpungCcProto.pairsMask(p7, dec, 0) == 0
                && kr.danpung.DanpungCcProto.property(tempPassProp, 0, tempPassProp.length, dec)
                && kr.danpung.DanpungCcProto.pair(p7, dec, 0) < 0
                && kr.danpung.DanpungCcProto.pairsMask(p7, dec, 0) == 0;
        boolean metaListenOnly = kr.danpung.DanpungCcProto.property(unitsProp, 0, unitsProp.length, dec)
                && kr.danpung.DanpungCcProto.pair(p7, dec, 0) < 0
                && kr.danpung.DanpungCcProto.pairsMask(p7, dec, 0) == (1 << kr.danpung.DanpungCcProto.PAIR_UNITS)
                && kr.danpung.DanpungCcProto.property(ignProp, 0, ignProp.length, dec)
                && kr.danpung.DanpungCcProto.pair(p7, dec, 0) < 0
                && kr.danpung.DanpungCcProto.pairsMask(p7, dec, 0) == (1 << kr.danpung.DanpungCcProto.PAIR_IGNITION);
        int[] sNoTemp = NO_TEMP.clone(); // 온도 단위 미상(-1), 열선 {6,6,1,1}, 1단 핸들 열선
        boolean declaredAllOk = true;
        for (int p : p7ExpectedDeclared) {
            byte[] pb = kr.danpung.DanpungCcProto.property(p, 0);
            declaredAllOk &= kr.danpung.DanpungCcProto.property(pb, 0, pb.length, dec)
                    && kr.danpung.DanpungCcProto.pair(p7, dec, 0) == p
                    && kr.danpung.DanpungCcProto.pairsMask(p7, dec, 0) == (1 << p)
                    && kr.danpung.DanpungCcProto.displayLevel(p, sNoTemp, -1, 0, 0) >= 0;
        }
        check("Preset 7 rejects TEMP_DRV/TEMP_PASS listen & set, keeps UNITS/IGNITION read-only listen, and routes/displays all 14 declared pairs even without temperature readings",
                tempRejected && metaListenOnly && declaredAllOk
                && kr.danpung.DanpungCcProto.displayLevel(kr.danpung.DanpungCcProto.PAIR_UNITS, sNoTemp, -1) == kr.danpung.DanpungCcProto.UNIT_CELSIUS
                && kr.danpung.DanpungCcProto.displayLevel(kr.danpung.DanpungCcProto.PAIR_IGNITION, sNoTemp, -1) == kr.danpung.DanpungCcProto.IGNITION_ON);

        // Custom temp-free minimal v2 spec (no seats, no temp): configs() == descriptor count, needsSeed == false
        int[] minNoTemp = kr.danpung.DanpungCcProto.parseLayout("v2:stepper:FAN_SPEED,AC:POWER");
        byte[] dMin = kr.danpung.DanpungCcProto.descriptor(minNoTemp, kr.danpung.DanpungCcProto.ALL, 0, 0);
        int[] iMin = inspectDescriptorConfigs(dMin);
        check("Custom temp-free v2 layout matches descriptor/configs count (5 = FAN+AC+POWER+UNITS+IGNITION) and needsSeed=false",
                minNoTemp != null && !kr.danpung.DanpungCcProto.hasTemperature(minNoTemp)
                && !kr.danpung.DanpungCcProto.needsSeed(minNoTemp)
                && iMin[0] == kr.danpung.DanpungCcProto.configs(minNoTemp, 0) && iMin[0] == 5
                && iMin[1] == 0 && iMin[2] == 1 && iMin[3] == 1
                && kr.danpung.DanpungCcProto.nameOk(kr.danpung.DanpungCcProto.name(minNoTemp, 0, 0)));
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

    private static void cpGoal(int[] words, int steps, long iid, Object value, int op, int target) {
        Map<Long,Object> write = Collections.singletonMap(iid, value);
        List<DCoreCpMap.Goal> goals = DCoreCpMap.goals(write, write, steps, words);
        check("CP→DCL1 iid=" + iid + " 값=" + value + " op=" + op,
                goals.size() == 1 && goals.get(0).op == op && goals.get(0).value == target
                && goals.get(0).expected(target) == -1 && goals.get(0).expected(-1) == -1);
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
        cpGoal(words, 0, 530, false, 12, 0);
        cpGoal(words, 0, 517, true, 13, 1);
        cpGoal(words, 0, 528, false, 14, 0);
        cpGoal(words, 0, 538, true, 16, 1);
        cpGoal(words, 0, 533, false, 17, 1);
        cpGoal(words, 0, 545, 1L, 18, 1);
        cpGoal(words, 0, 525, 6L, 22, 6);
        Map<Long,Object> both = new LinkedHashMap<Long,Object>();
        both.put(549L, true);
        both.put(559L, true);
        List<DCoreCpMap.Goal> goals = DCoreCpMap.goals(both, both, 0, words);
        check("상하 동시 송풍은 절대 선택 한 건", goals.size() == 1 && goals.get(0).op == 27
                && goals.get(0).value == 2 && goals.get(0).expected(1) == 258);
        Map<Long,Object> maxAc = Collections.<Long,Object>singletonMap(516L, true);
        goals = DCoreCpMap.goals(maxAc, maxAc, 0, words);
        check("MAX AC 세 요청 순서", goals.size() == 3 && goals.get(0).op == 11
                && goals.get(1).op == 14 && goals.get(2).op == 22);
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
            DanpungClimate.carplayOverride = 1;
            check("S1: cp_climate=on with cp_theme=off admits CarPlay climate without the theme",
                DanpungClimate.controlsOn() && !DanpungClimate.themeOn());
            android.os.SystemProperties.VALUES.put("persist.danpung.cp.theme", "1");
            check("S2: both settings admit controls and theme", DanpungClimate.controlsOn() && DanpungClimate.themeOn());
            DanpungClimate.carplayOverride = 0;
            check("S0: an unbound CarPlay rail admits neither", !DanpungClimate.controlsOn() && !DanpungClimate.themeOn());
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
        String savedOffWhy = DanpungClimate.lastOffWhy;
        int savedSup = DanpungClimate.suppressedOffLogs;
        boolean savedWasCg = DanpungClimate.lastOffWasCrashGuard;
        boolean savedWasFe = DanpungClimate.lastOffWasFileError;
        int savedTicket2 = DanpungClimate.healthyTicket;
        File guardFile = File.createTempFile("danpung-cg-", ".guard");
        try {
            final List<String> logs = new ArrayList<String>();
            DanpungClimate.testLog = new DanpungClimate.LogSink() { public void log(String m) { logs.add(m); } };
            DanpungClimate.lastOffWhy = null;
            DanpungClimate.suppressedOffLogs = 0;
            DanpungClimate.lastOffWasCrashGuard = false;
            DanpungClimate.lastOffWasFileError = false;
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
                    && DanpungClimate.suppressedOffLogs == 2;
            // Recovery via 60s wireless healthy_session logs 1 recovery with suppressed=2
            DanpungClimate.healthyTicket = 7;
            boolean clearedHealthy = DanpungClimate.completeHealthySession(7, g);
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
            boolean expiredPrep = logs.size() == 1 && DanpungClimate.suppressedOffLogs == 3;
            String afterExpire = DanpungClimate.evaluateGate("session start", "1", true, null, t0 + 70000L + CrashGuard.WINDOW_MS + 1000L);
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
                    && DanpungClimate.suppressedOffLogs == 2;
            // Reason change to cp_climate off logs 1 time with suppressed=2
            String rc = DanpungClimate.evaluateGate("session start", "0", true, null, t0 + 903000L);
            boolean reasonChangeOk = "cp_climate off".equals(rc) && logs.size() == 2
                    && logs.get(1).contains("cp_climate off") && logs.get(1).contains("suppressed=2");
            // Re-enter file_error, suppress 1 repeat, then delete corrupt file -> recovery with reason=file_error & suppressed=1
            logs.clear();
            DanpungClimate.lastOffWhy = null;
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
            DanpungClimate.lastOffWhy = savedOffWhy;
            DanpungClimate.suppressedOffLogs = savedSup;
            DanpungClimate.lastOffWasCrashGuard = savedWasCg;
            DanpungClimate.lastOffWasFileError = savedWasFe;
            DanpungClimate.healthyTicket = savedTicket2;
            guardFile.delete();
        }
    }
}
