"""Track C (0.9.7-r3): 선제적 실차 진단 6종·3계층 레이트 리밋·log=off 실제 생산자 사후 스냅샷·netlink-ap·Zero-PII 회귀."""
import gzip
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
FORWARD_ENV = ("DANPUNG_DCORE_BIN", "DANPUNG_TEST_QEMU", "QEMU_ARM")


def resolve_arm_dcore():
    candidates = [
        os.getenv("DANPUNG_TEST_QEMU"),
        os.getenv("QEMU_ARM"),
        shutil.which("qemu-arm-static"),
        Path.home() / "leafia-dev/toolchain/qemu-root/usr/bin/qemu-arm-static",
        Path.home() / ".cache/danpung/qemu-root/usr/bin/qemu-arm-static",
    ]
    qemu = next((str(p) for p in candidates if p and Path(p).is_file()), None)
    if not qemu:
        raise RuntimeError("qemu-arm-static 경로가 필요합니다 (DANPUNG_TEST_QEMU)")
    products = sorted((ROOT / "build/d-native").glob("*/bin/DCore"), key=lambda p: p.stat().st_mtime)
    exe = os.environ.get("DANPUNG_DCORE_BIN") or (products and str(products[-1]))
    if not exe or not Path(exe).is_file():
        raise RuntimeError("build-d-native.py 산출물 또는 DANPUNG_DCORE_BIN이 필요합니다")
    header = Path(exe).read_bytes()[:20]
    if header[:6] != b"\x7fELF\x01\x01" or struct.unpack_from("<H", header, 18)[0] != 40:
        raise AssertionError("시험 대상 DCore가 ARMv7 ELF32가 아닙니다")
    return qemu, str(Path(exe).resolve())


def resolve_jdk_tool(name: str) -> str:
    suffix = ".exe" if os.name == "nt" else ""
    candidates = []
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidates.append(Path(java_home) / "bin" / (name + suffix))
    found = shutil.which(name)
    if found:
        candidates.append(Path(found))
    candidates.append(Path.home() / "bin" / (name + suffix))
    for folder in sorted((Path.home() / ".cache/danpung").glob("*java*")) if (Path.home() / ".cache/danpung").is_dir() else ():
        candidates.extend(folder.rglob(name + suffix))
    for cand in candidates:
        if cand.is_file() and os.access(cand, os.X_OK):
            return str(cand)
    raise RuntimeError(f"JDK 도구({name})를 찾을 수 없습니다")


REAL_PRODUCER_SEED_JAVA = """\
package kr.danpung.cpc;

import android.content.res.Resources;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import kr.danpung.DanpungAaSide;
import kr.danpung.DanpungLane;
import kr.danpung.DanpungLog;
import kr.danpung.DanpungMediaPopup;

public final class RealProducerSeed {
    private static final class FakeSurfaceFrame {
        public final int left, top, right, bottom;
        FakeSurfaceFrame(int l, int t, int r, int b) { left = l; top = t; right = r; bottom = b; }
    }
    private static final class FakeSurfaceHolder {
        private final FakeSurfaceFrame frame;
        FakeSurfaceHolder(int w, int h) { frame = new FakeSurfaceFrame(0, 0, w, h); }
        public Object getSurfaceFrame() { return frame; }
    }
    private static final class FakeSurfaceView extends View {
        private final FakeSurfaceHolder holder;
        FakeSurfaceView(int w, int h) { holder = new FakeSurfaceHolder(w, h); }
        public Object getHolder() { return holder; }
    }

    private static boolean invokeOptionalStatic(Class<?> cls, String name) throws Exception {
        try {
            Method m = cls.getDeclaredMethod(name);
            m.setAccessible(true);
            m.invoke(null);
            return true;
        } catch (NoSuchMethodException ignored) {
            return false;
        }
    }

    private static void invokeOptionalInstance(Object target, String name) throws Exception {
        try {
            Method m = target.getClass().getDeclaredMethod(name);
            m.setAccessible(true);
            m.invoke(target);
        } catch (NoSuchMethodException ignored) {
        }
    }

    public static void main(String[] args) throws Exception {
        String dataRoot = args[0];
        File dipoDir = new File(args[1]);
        File sinkDir = new File(args[2]);

        // 1) Real VsChannel.writeVsSummary -> danpung-cpc.vs.prev (gen 1) & danpung-cpc.vs (gen 2)
        VehicleState vs1 = new VehicleState(null, false, false, 0x3fffff, 7);
        vs1.sessionGen = 1;
        vs1.boundLanes = 3;
        vs1.rxMsgs = 24;
        vs1.txMsgs = 8;
        vs1.regCount = 3;
        vs1.readCount = 5;
        vs1.writeCount = 2;
        vs1.ctrlCount = 1;
        VsChannel.writeVsSummary(dipoDir, vs1, true);

        VehicleState vs2 = new VehicleState(null, false, false, 0x3fffff, 7);
        vs2.sessionGen = 2;
        vs2.boundLanes = 3;
        vs2.rxMsgs = 61;
        vs2.txMsgs = 19;
        vs2.regCount = 4;
        vs2.readCount = 11;
        vs2.writeCount = 6;
        vs2.ctrlCount = 2;
        VsChannel.writeVsSummary(dipoDir, vs2, true);

        // 2) Real DanpungAaSide (log=off) -> 2 compact sessions -> danpung-aa.snap.prev & danpung-aa.snap
        Field laneRootField = DanpungLane.class.getDeclaredField("root");
        laneRootField.setAccessible(true);
        laneRootField.set(null, dataRoot + File.separator);
        invokeOptionalStatic(DanpungAaSide.class, "simulateProcessRestartForTest");
        SystemProperties.P.clear();
        SystemProperties.S.clear();
        SystemProperties.P.put("persist.danpung.log", 0);
        SystemProperties.S.put("persist.danpung.log", "0");
        SystemProperties.P.put("persist.danpung.aa.climate", 1);
        SystemProperties.P.put("persist.danpung.aa.dpi", 240);
        invokeOptionalStatic(DanpungLog.class, "reset");
        Log.LINES.clear();
        SystemClock.T = 100_000L;

        Resources casperRes = new Resources();
        DisplayMetrics dm = casperRes.getDisplayMetrics();
        dm.widthPixels = 1280;
        dm.heightPixels = 720;
        dm.densityDpi = 240;

        ViewGroup p3 = new ViewGroup(); p3.setSizeForTest(1280, 720);
        ViewGroup p2 = new ViewGroup(); p2.setParentForTest(p3); p2.setSizeForTest(1280, 720);
        ViewGroup p1 = new ViewGroup(); p1.setParentForTest(p2); p1.setSizeForTest(1280, 720);
        ViewGroup p0 = new ViewGroup(); p0.setParentForTest(p1);
        p0.setLayoutParams(new ViewGroup.LayoutParams(1200, -1));
        p0.setSizeForTest(1280, 720);
        FakeSurfaceView sv1 = new FakeSurfaceView(1920, 1080);
        sv1.setParentForTest(p0);
        sv1.setResourcesForTest(casperRes);
        sv1.setLocationOnScreenForTest(0, 0);
        sv1.setLayoutParams(new ViewGroup.LayoutParams(1200, 720));

        MotionEvent.PointerProperties[] pp = { new MotionEvent.PointerProperties() };
        pp[0].id = 0;
        MotionEvent.PointerCoords[] pc = { new MotionEvent.PointerCoords() };

        DanpungAaSide.fixCompactSurfaceLayout(sv1, false);
        sv1.setSizeForTest(1280, 720);
        DanpungAaSide.begin();
        DanpungAaSide.width(800, 465, 160, 129, 30, 3);
        DanpungAaSide.consumeCompactFallbackReal();
        DanpungAaSide.compactTouchWidth(800, false);
        DanpungAaSide.compactTouchHeight(465, false);
        DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 0, false);
        pc[0].x = 100f; pc[0].y = 200f;
        MotionEvent downEv = MotionEvent.obtain(100L, 100L, MotionEvent.ACTION_DOWN, 1, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
        DanpungAaSide.scaleCompactMotion(downEv, 1280, 720, false);
        pc[0].x = 1270f; pc[0].y = 700f;
        MotionEvent upRailEv = MotionEvent.obtain(100L, 150L, MotionEvent.ACTION_UP, 1, pp, pc, 0, 0, 1f, 1f, 5, 0, 4098, 0);
        DanpungAaSide.scaleCompactMotion(upRailEv, 1280, 720, false);
        invokeOptionalStatic(DanpungAaSide.class, "flushSnapForTest");

        invokeOptionalStatic(DanpungAaSide.class, "simulateProcessRestartForTest");
        ViewGroup q1 = new ViewGroup(); q1.setSizeForTest(1280, 720);
        ViewGroup q0 = new ViewGroup(); q0.setParentForTest(q1); q0.setSizeForTest(1280, 720);
        FakeSurfaceView sv2 = new FakeSurfaceView(1280, 720);
        sv2.setParentForTest(q0);
        sv2.setResourcesForTest(casperRes);
        sv2.setLayoutParams(new ViewGroup.LayoutParams(-1, -1));
        sv2.setSizeForTest(1280, 720);
        DanpungAaSide.fixCompactSurfaceLayout(sv2, false);
        DanpungAaSide.begin();
        DanpungAaSide.width(800, 465, 160, 129, 30, 3);
        DanpungAaSide.consumeCompactFallbackReal();
        DanpungAaSide.compactTouchWidth(800, false);
        DanpungAaSide.compactTouchHeight(465, false);
        DanpungAaSide.onCompactVideoConfig(800, 480, 0, 15, false);
        DanpungAaSide.scaleCompactMotion(downEv, 1280, 720, false);
        DanpungAaSide.scaleCompactMotion(upRailEv, 1280, 720, false);
        invokeOptionalStatic(DanpungAaSide.class, "flushSnapForTest");

        // 3) Real DanpungMediaPopup (log=off) -> 2 boots -> danpung-media.ring.prev & danpung-media.ring (CP & AA)
        Field dataRootField = DanpungMediaPopup.class.getDeclaredField("dataRoot");
        dataRootField.setAccessible(true);
        dataRootField.set(null, dataRoot + File.separator);
        Field cpField = DanpungMediaPopup.class.getDeclaredField("CP");
        cpField.setAccessible(true);
        Object cpInst = cpField.get(null);
        Field aaField = DanpungMediaPopup.class.getDeclaredField("AA");
        aaField.setAccessible(true);
        Object aaInst = aaField.get(null);

        Field ringIoField = DanpungMediaPopup.class.getDeclaredField("RING_IO");
        ringIoField.setAccessible(true);
        Object ringIoLock = ringIoField.get(null);
        Field rotField = DanpungMediaPopup.class.getDeclaredField("rotatedRoots");
        rotField.setAccessible(true);
        synchronized (ringIoLock) {
            ((java.util.Set<?>) rotField.get(cpInst)).clear();
            ((java.util.Set<?>) rotField.get(aaInst)).clear();
        }
        invokeOptionalInstance(cpInst, "clearRingForTest");
        invokeOptionalInstance(aaInst, "clearRingForTest");
        DanpungMediaPopup.cpReset();
        DanpungMediaPopup.cpTitle("SECRET_CP_BOOT1_BASE", 2, false, true, 1);
        SystemClock.T += 1000L;
        DanpungMediaPopup.cpPhysicalKey(false);
        SystemClock.T += 50L;
        DanpungMediaPopup.cpTitle("SECRET_CP_BOOT1_NEXT", 2, false, true, 1);

        DanpungMediaPopup.aaReset();
        DanpungMediaPopup.aaStatus(2, "spotify", 10);
        DanpungMediaPopup.aaTitle("SECRET_AA_BOOT1_BASE", 180, false, true);
        SystemClock.T += 1000L;
        DanpungMediaPopup.aaKey(87, true, 0);
        SystemClock.T += 50L;
        DanpungMediaPopup.aaTitle("SECRET_AA_BOOT1_NEXT", 200, false, true);
        invokeOptionalStatic(DanpungMediaPopup.class, "flushPersistForTest");

        // Simulate process restart so DanpungMediaPopup's real first-write .prev rotation runs.
        synchronized (ringIoLock) {
            ((java.util.Set<?>) rotField.get(cpInst)).clear();
            ((java.util.Set<?>) rotField.get(aaInst)).clear();
        }
        invokeOptionalInstance(cpInst, "clearRingForTest");
        invokeOptionalInstance(aaInst, "clearRingForTest");
        DanpungMediaPopup.cpReset();
        DanpungMediaPopup.cpTitle("SECRET_CP_BOOT2_BASE", 2, false, true, 1);
        SystemClock.T += 1000L;
        DanpungMediaPopup.cpPhysicalKey(false);
        SystemClock.T += 50L;
        DanpungMediaPopup.cpTitle("SECRET_CP_BOOT2_TRACK_LONGER", 2, false, true, 1);

        DanpungMediaPopup.aaReset();
        DanpungMediaPopup.aaStatus(2, "spotify", 10);
        DanpungMediaPopup.aaTitle("SECRET_AA_BOOT2_BASE", 180, false, true);
        SystemClock.T += 1000L;
        DanpungMediaPopup.aaKey(87, true, 0);
        SystemClock.T += 50L;
        DanpungMediaPopup.aaTitle("SECRET_AA_BOOT2_TRACK_LONGER", 215, false, true);
        invokeOptionalStatic(DanpungMediaPopup.class, "flushPersistForTest");

        if (!new File(sinkDir, "danpung-aa.snap").isFile() || !new File(sinkDir, "danpung-aa.snap.prev").isFile()) {
            throw new AssertionError("DanpungAaSide did not produce danpung-aa.snap/.prev");
        }
        if (!new File(dipoDir, "danpung-cpc.vs").isFile() || !new File(dipoDir, "danpung-cpc.vs.prev").isFile()) {
            throw new AssertionError("VsChannel did not produce danpung-cpc.vs/.prev");
        }
        if (!new File(dipoDir, "danpung-media.ring").isFile() || !new File(dipoDir, "danpung-media.ring.prev").isFile()
                || !new File(sinkDir, "danpung-media.ring").isFile() || !new File(sinkDir, "danpung-media.ring.prev").isFile()) {
            throw new AssertionError("DanpungMediaPopup did not produce danpung-media.ring/.prev");
        }
    }
}
"""


def run_real_java_producers(data_root: Path, dipo: Path, sink: Path) -> None:
    javac = resolve_jdk_tool("javac")
    java = resolve_jdk_tool("java")
    with tempfile.TemporaryDirectory(prefix="dp-r3-producers-") as tmp:
        work = Path(tmp)
        stub_pkg = work / "src/kr/danpung/cpc"
        stub_pkg.mkdir(parents=True)
        (stub_pkg / "DCoreClimateClient.java").write_text(
            "package kr.danpung.cpc;\n"
            "import java.util.Map;\n"
            "final class DCoreClimateClient implements VehicleState.Car {\n"
            "    public void phoneWrote(VehicleState s, Map<Long, Object> w, Map<Long, Object> n) {}\n"
            "    boolean stateFresh() { return true; }\n"
            "    boolean tempUnitKnown() { return true; }\n"
            "    boolean driverOnlyDetected() { return false; }\n"
            "    void seed(VehicleState vs) {}\n"
            "}\n",
            encoding="utf-8",
        )
        (stub_pkg / "DanpungClimate.java").write_text(
            "package kr.danpung.cpc;\n"
            "final class DanpungClimate {\n"
            "    static boolean controlsOn() { return true; }\n"
            "    static boolean themeOn() { return true; }\n"
            "}\n",
            encoding="utf-8",
        )
        (stub_pkg / "CpVehicleTelemetry.java").write_text(
            "package kr.danpung.cpc;\n"
            "final class CpVehicleTelemetry {\n"
            "    static volatile Object testSource;\n"
            "    static void sync(VehicleState vs) {}\n"
            "}\n",
            encoding="utf-8",
        )
        (stub_pkg / "CarPlayPolicy.java").write_text(
            "package kr.danpung.cpc;\n"
            "final class CarPlayPolicy {\n"
            "    static void sessionEnded() {}\n"
            "    static int keyMask() { return 0; }\n"
            "}\n",
            encoding="utf-8",
        )
        (stub_pkg / "RealProducerSeed.java").write_text(REAL_PRODUCER_SEED_JAVA, encoding="utf-8")

        from tools.build import domain_sources
        android_only = {"DanpungAaClimateClient", "DanpungAutoProjection", "DanpungCarControl", "DanpungCcProto"}
        lane_sources = [p for p in sorted((ROOT / "src/kr-lanes").glob("*.java")) if p.stem not in android_only]
        sources = [
            *sorted((ROOT / "tests/lanes/stubs").rglob("*.java")),
            *domain_sources(),
            *lane_sources,
            ROOT / "src/kr-cpclimate/java/kr/danpung/dnative/DCarPlayBridge.java",
            ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/Opack.java",
            ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/OpackCodec.java",
            ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/VsData.java",
            ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/ClimateMap.java",
            ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/CpClimateCatalog.java",
            ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/SeatSnapshot.java",
            ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/VehicleState.java",
            ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/VsChannel.java",
            *sorted(stub_pkg.glob("*.java")),
        ]
        classes = work / "classes"
        classes.mkdir()
        subprocess.run(
            [
                javac,
                "--release",
                "8",
                "-Xlint:-options",
                "-encoding",
                "UTF-8",
                "-g:none",
                "-d",
                str(classes),
                *(str(p) for p in sources),
            ],
            check=True,
            capture_output=True,
            text=True,
            timeout=60,
        )
        subprocess.run(
            [
                java,
                "-Dfile.encoding=UTF-8",
                "-cp",
                str(classes),
                "kr.danpung.cpc.RealProducerSeed",
                str(data_root),
                str(dipo),
                str(sink),
            ],
            check=True,
            capture_output=True,
            text=True,
            timeout=30,
        )


def log_row(tag, body, *, stamp="12-10 09:00:00.100", level="I", pid=410, tid=422):
    return f"{stamp} {pid} {tid} {level} {tag}: {body}\n"


class R3FieldDiagnosticsAndPiiTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if os.name == "nt":
            raise unittest.SkipTest("WSL load_tests 위임 전용")
        cls.qemu, cls.dcore = resolve_arm_dcore()

    def make_world(self):
        from tests.core.test_storage_export import StorageExportTest

        fixture = StorageExportTest()
        fixture.binary = self.dcore
        self.addCleanup(fixture.doCleanups)
        self.addCleanup(fixture.tearDown)
        fixture.setUp()
        os.environ["QEMU_ARM"] = self.qemu
        prefix = ["unshare", "-r"] if os.geteuid() != 0 else []
        fixture.command = [*prefix, self.qemu, fixture.core]
        boot = fixture.root / "proc/sys/kernel/random/boot_id"
        boot.parent.mkdir(parents=True, exist_ok=True)
        boot.write_text("f47ac10b-58cc-4372-a567-0e02b2c3d479\n")
        uptime = fixture.root / "proc/uptime"
        uptime.write_text("4321.98 8765.43\n")
        return fixture

    def test_six_new_diagnostics_and_three_tier_rate_limits_under_oem_flood(self):
        fixture = self.make_world()
        basic_seg = fixture.root / "basic-seg"
        detail_seg = fixture.root / "detail-seg"
        basic_seg.mkdir()
        detail_seg.mkdir()

        # 1) Tier 2 일반 OEM(3,000) 및 iAP2(1,500) 버킷을 단일 초(09:00:00) 안에 완전히 고갈시킨다.
        lines = []
        lines.extend(log_row("Iap2Service", f"ordinary oem state tick={i}") for i in range(3250))
        lines.extend(log_row("iAP2", f"ordinary iap2 packet tick={i}", level="D") for i in range(1650))

        # 2) 버킷 고갈 직후 같은 초에 Track A·B·C 신규 구조화 진단 6종 + climprobe + 3개 태그 구조화 레코드를 주입한다.
        #    9자리 순번(123456789)과 16진 마스크(0x3fffffffffff)가 <NUM>/<HEX>/0x<ID>로 훼손되지 않아야 한다.
        six_diagnostics = [
            ("TccCarPlay", "cpdisp v=1 seq=123456789 scale=108 dock=left fps=60 panel=1920x720@160 out=1778x666 phys=290x109"),
            ("DanpungLane", "aavcfg v=1 seq=123456790 model=ax1_kr climate=on panel=1280x720@240 sv=1200x720 decl=1800x1080 dpi=240"),
            ("DanpungLane", "aadisp v=2 seq=123456791 dm=1280x720@240 sv=1200x720@80,0 vid=1800x1080 margin=0x0 dpi=240 wide=0 fix=1"),
            ("DanpungLane", "aasnap v=1 seq=123456792 status=active mode=compact vid=1800x1080 sv=1200x720 touch_n=42 clamp=0"),
            ("DanpungClimate", "ccbind v=1 seq=123456793 role=2 op=11 target=0 goal=6 m=0x020b rc=0 rb=6 ms=180 fb=1"),
            ("DanpungMedia", "media v=3 src=2 hook=1 changed=1 active=1 state=1 kind=2 rule=6 why=0 input=1 auto=1 tlen=18 pos_ms=179000 dur_ms=180000 rem_ms=1000 rst_ms=-1 key_ms=0 touch_ms=-1 keys=3 titles=12 dir=1"),
        ]
        extra_structured = [
            ("DanpungClimate", "climprobe v=1 abi=0x3fffffffffff backend=bcm_vr usm_opt=-9,-9,-9,-9 usm_st=-9,-9,-9,-9 bcm_opt=2,0,1,1 bcm_st=6,0,0,0 vr_opt=2,2 caps=0x1f last_wr=0,6,0x020b,0,6,180 fb=1"),
            ("DanpungClimate", "bcan_seat v=1 seq=123456794 backend=bcm_vr m=0x020b rc=0"),
            ("DanpungTheme", "theme_gate v=1 seq=123456795 mode=dark status=ready"),
            ("DanpungExistingAp", "ap_lease v=1 seq=123456796 status=active ch=149"),
            (
                "DanpungLane",
                "2026-12-10 09:00:00.100 t=1796860800100 up=12345 src=stocknavi stockrestore v=1 seq=1 why=1 tbt=2 type=8 head=90 n=4 age=12",
            ),
            (
                "DanpungLane",
                "src=stocknavi stockrestore v=1 seq=2 why=2 tbt=3 type=-1 head=0 n=0 age=-1",
            ),
            (
                "DanpungLane",
                "2026-12-10 09:00:00.100 t=1796860800100 up=12345 src=aa aatouch v=1 seq=100 kind=sum count=37 min_x=150 max_x=1905 min_y=300 max_y=1050 rail_hits=1",
            ),
        ]
        for tag, body in six_diagnostics + extra_structured:
            lines.append(log_row(tag, body))
        lines.append(
            log_row(
                "DanpungLane",
                "2026-12-10 09:00:00.100 t=1796860800100 up=12345 src=stocknavi stockrestore v=1 seq=3 why=1 road=CANARY_STOCKRESTORE_SECRET",
            )
        )

        # 3) Tier 1 고빈도 레코드: aatouch kind=ev 20건/초 -> 8건 보존, media v=3 changed=0 15건/분 -> 6건 보존.
        for i in range(1, 21):
            lines.append(
                log_row(
                    "DanpungLane",
                    f"aatouch v=1 seq={i} kind=ev act=0 raw=600,360 out=900,540 den=1200x720 off=80,0",
                )
            )
        lines.append(
            log_row(
                "DanpungLane",
                "aatouch v=1 seq=99 kind=sum n=20 raw_min=10,20 raw_max=600,360 out_min=15,30 out_max=900,540 den=1200x720 clamp=0",
            )
        )
        for i in range(15):
            lines.append(
                log_row(
                    "DanpungMedia",
                    f"media v=3 src=1 hook=1 changed=0 active=1 state=2 kind=0 rule=0 why=3 input=0 auto=1 tlen=12 pos_ms=42000 dur_ms=180000 rem_ms=138000 rst_ms=-1 key_ms=-1 touch_ms=-1 keys={i} titles=4 dir=0",
                )
            )
        # Tier 1 changed=0 상한 도달 뒤에도 같은 분의 changed=1 상태 전이(Tier 0)는 반드시 보존돼야 한다.
        changed1_after_cap = (
            "media v=3 src=1 hook=1 changed=1 active=1 state=2 kind=2 rule=6 why=0 input=1 auto=1 tlen=21 pos_ms=179500 dur_ms=180000 rem_ms=500 rst_ms=-1 key_ms=-1 touch_ms=-1 keys=15 titles=5 dir=1"
        )
        lines.append(log_row("DanpungMedia", changed1_after_cap))

        feed = "".join(lines)
        for mode, seg in (("basic", basic_seg), ("detail", detail_seg)):
            res = subprocess.run(
                [*fixture.command, "logd", mode, str(seg)],
                input=feed,
                text=True,
                env=fixture.env,
                capture_output=True,
                timeout=30,
            )
            self.assertEqual((res.returncode, res.stdout, res.stderr), (0, "", ""))

        events_text = (basic_seg / "events.txt").read_text(encoding="utf-8") if (basic_seg / "events.txt").is_file() else ""
        navlog_text = (basic_seg / "navlog.txt").read_text(encoding="utf-8") if (basic_seg / "navlog.txt").is_file() else ""
        basic_blob = events_text + "\n" + navlog_text
        detail_text = (detail_seg / "detail.txt").read_text(encoding="utf-8")

        def canonical_payload(body: str) -> str:
            for marker in (" src=stocknavi ", " src=aa ", " src=cp "):
                if marker in body:
                    return body.split(marker, 1)[1]
            for prefix in ("src=stocknavi ", "src=aa ", "src=cp "):
                if body.startswith(prefix):
                    return body[len(prefix):]
            return body

        for _, body in six_diagnostics + extra_structured:
            expected = canonical_payload(body)
            self.assertIn(expected, basic_blob, f"BasicFilter 누락/훼손: {expected}")
            self.assertIn(expected, detail_text, f"DetailFilter 누락/훼손: {expected}")
        for stock_payload in (
            "stockrestore v=1 seq=1 why=1 tbt=2 type=8 head=90 n=4 age=12",
            "stockrestore v=1 seq=2 why=2 tbt=3 type=-1 head=0 n=0 age=-1",
            "aatouch v=1 seq=100 kind=sum count=37 min_x=150 max_x=1905 min_y=300 max_y=1050 rail_hits=1",
        ):
            self.assertIn(stock_payload, navlog_text, f"navlog.txt 누락: {stock_payload}")
            self.assertIn(stock_payload, events_text, f"events.txt 누락: {stock_payload}")
            self.assertIn(stock_payload, detail_text, f"detail.txt 누락: {stock_payload}")
        self.assertNotIn("CANARY_STOCKRESTORE_SECRET", basic_blob)
        self.assertNotIn("CANARY_STOCKRESTORE_SECRET", detail_text)
        self.assertIn(changed1_after_cap, basic_blob)
        self.assertIn(changed1_after_cap, detail_text)
        self.assertIn("kind=sum n=20", detail_text)
        for corrupted in ("<NUM>", "<HEX>", "0x<ID>"):
            self.assertNotIn(corrupted, detail_text)

        touch_ev_kept = sum(1 for row in detail_text.splitlines() if "aatouch v=1 " in row and " kind=ev " in row)
        self.assertEqual(touch_ev_kept, 8)
        media_unchanged_detail = sum(
            1 for row in detail_text.splitlines() if "media v=3 " in row and " changed=0 " in row
        )
        media_unchanged_basic = sum(
            1 for row in events_text.splitlines() if "media v=3 " in row and " changed=0 " in row
        )
        self.assertEqual(media_unchanged_detail, 6)
        self.assertEqual(media_unchanged_basic, 6)

        # USB 내보내기 재검사(export_line)에서도 검증된 진단 레코드 숫자가 절대 마스킹되지 않아야 한다.
        archive_seg = fixture.nemesis / "danpung-log/seg/s000001"
        archive_seg.mkdir(parents=True)
        shutil.copyfile(detail_seg / "detail.txt", archive_seg / "detail.txt")
        exported = (fixture.collect(1) / "seg/s000001/detail.txt").read_text(encoding="utf-8")
        for _, body in six_diagnostics + extra_structured:
            expected = canonical_payload(body)
            self.assertIn(expected, exported, f"export_line 훼손: {expected}")
        self.assertNotIn("CANARY_STOCKRESTORE_SECRET", exported)

    def test_log_off_sysinfo_postmortem_snapshot_and_tamper_guards(self):
        fixture = self.make_world()
        for key, val in (
            ("persist.danpung.log", "0"),
            ("persist.danpung.lane.log", "0"),
            ("persist.danpung.cp.scale", "108"),
            ("persist.danpung.cp.dock", "left"),
            ("persist.danpung.cp.fps", "30"),
            ("persist.danpung.cp.vehicle", "off"),
            ("persist.danpung.cp.nav.db", "6"),
            ("ro.boot. hardware", "ignored"),
        ):
            if " " not in key:
                (fixture.props / key).write_text(val)

        control = fixture.nemesis / "danpung-control"
        dipo = fixture.root / "data/data/com.daudio.app.dipo/files"
        sink = fixture.root / "data/data/com.google.android.projection.sink/files"
        seg = fixture.nemesis / "danpung-log/seg/s000007"
        proc = fixture.root / "proc"
        for d in (control, dipo, sink, seg, proc):
            d.mkdir(parents=True, exist_ok=True)

        probe_row = (
            "v=1 abi=0x3fffffffffff backend=bcm_vr usm_opt=-9,-9,-9,-9 usm_st=-9,-9,-9,-9 "
            "bcm_opt=2,0,1,1 bcm_st=6,0,0,0 vr_opt=2,2 caps=0x1f last_wr=0,6,0x020b,0,6,180 fb=1"
        )
        tx1 = "v=1 seq=1 role=2 op=11 target=0 goal=6 m=0x0804 rc=0 rb=0 ms=250 fb=0"
        tx2 = "v=1 seq=2 role=2 op=11 target=0 goal=6 m=0x020b rc=0 rb=6 ms=190 fb=1"
        (control / "d_climate.probe").write_text(probe_row + "\n")
        (control / "d_climate.txring").write_text(tx1 + "\n" + tx2 + "\n")
        (control / "hooks.last").write_text("v=1 hook=post update=0 rc=0 err=-\n")

        # 실제 Java 생산자(VsChannel.writeVsSummary, DanpungAaSide, DanpungMediaPopup)와
        # d-carplay Rust 생산자(diag.rs 10정수 diplay, AdmitLog::format 3-hook admit)의 실제 출력 바이트를 주입한다.
        run_real_java_producers(fixture.root / "data/data", dipo, sink)

        diag_rs = (ROOT / "src/d-native/crates/d-carplay/src/arm/diag.rs").read_text(encoding="utf-8")
        admit_rs = (ROOT / "src/d-native/crates/d-carplay/src/admit.rs").read_text(encoding="utf-8")
        self.assertIn("1 <mode> <wpx> <hpx> <wmm> <hmm> <scale_pct> <edge> <fps> <nav_db>", diag_rs)
        for hook_prefix in ('b"pre="', 'b"setup="', 'b"info="'):
            self.assertIn(hook_prefix, admit_rs)

        (dipo / "danpung-cpc.admit").write_text(
            "1 1 1 0 1 1 2 2 15 15 7\n"
            "pre=1,0,3,0,1,1,0,0,16,16,0\n"
            "setup=1,1,2,0,1,1,2,2,15,15,9\n"
            "info=1,1,1,0,1,1,2,2,15,15,7\n",
            encoding="utf-8",
        )
        (dipo / "danpung-cpc.admit.prev").write_text(
            "1 1 2 0 1 1 1 1 15 5 9\n"
            "pre=1,0,3,0,1,1,0,0,16,16,0\n"
            "setup=1,1,2,0,1,1,1,1,15,5,9\n",
            encoding="utf-8",
        )
        (dipo / "danpung-cpc.diplay").write_text("1 2 1920 720 290 109 108 1 30 6\n", encoding="utf-8")
        (dipo / "danpung-cpc.diplay.prev").write_text("1 1 1920 720 290 109 100 0 60 0\n", encoding="utf-8")
        (dipo / "danpung-cpc.layout.prev").write_text("v1;1;1920;720;160\n", encoding="utf-8")

        (seg / "filter.stats").write_text(
            "hud_budget_dropped_lines=3\naudio_suppressed=11\niap2_suppressed=5\noversized_lines=2\n"
        )
        (seg / "detail.stats").write_text("rate_dropped=44\nrate_dropped_iap2=19\nwithheld_lines=7\n")

        # 감독자(DClimSup)만 살아 있고 워커(DClimate)는 죽은 상태를 구성해 ddaemons 오탐 방지를 검증한다.
        for pid, comm, argv in (
            (501, "DClimSup", [f"{fixture.app}/bin/DCore", "service", "climate"]),
            (502, "DHealthSup", [f"{fixture.app}/bin/DCore", "service", "health"]),
            (503, "DHealth", [f"{fixture.app}/bin/DCore", "health"]),
            (504, "DLogd", [f"{fixture.app}/bin/DCore", "logd", "supervise"]),
        ):
            tdir = proc / str(pid)
            tdir.mkdir()
            (tdir / "stat").write_text(f"{pid} ({comm}) S 1 {pid} {pid} 0 -1\n")
            (tdir / "cmdline").write_bytes(b"".join(a.encode() + b"\0" for a in argv))

        exported = fixture.collect(1)
        info_lines = (exported / "sysinfo.txt").read_text(encoding="utf-8").splitlines()
        rows = dict(line.split("=", 1) for line in info_lines if "=" in line)

        for required_key in (
            "aasnap",
            "aasnap.prev",
            "cpdiplay",
            "cpdiplay.prev",
            "cpvs",
            "cpvs.prev",
            "cpadmit",
            "cpadmit.prev",
            "mediaring.cp",
            "mediaring.cp.prev",
            "mediaring.aa",
            "mediaring.aa.prev",
            "climprobe",
            "climtx",
        ):
            self.assertIn(required_key, rows, f"sysinfo.txt missing {required_key}")

        self.assertEqual(rows.get("persist.danpung.log"), "0")
        self.assertEqual(rows.get("persist.danpung.cp.scale"), "108")
        self.assertEqual(rows.get("persist.danpung.cp.dock"), "left")
        self.assertEqual(rows.get("persist.danpung.cp.fps"), "30")
        self.assertEqual(rows.get("persist.danpung.cp.vehicle"), "off")
        self.assertEqual(rows.get("persist.danpung.cp.nav.db"), "6")
        self.assertEqual(rows.get("climprobe"), probe_row)
        self.assertEqual(rows.get("climtx"), f"{tx1} ; {tx2}")
        self.assertEqual(
            rows.get("cpadmit"),
            "1 1 1 0 1 1 2 2 15 15 7 ; pre=1,0,3,0,1,1,0,0,16,16,0 ; setup=1,1,2,0,1,1,2,2,15,15,9 ; info=1,1,1,0,1,1,2,2,15,15,7",
        )
        self.assertEqual(
            rows.get("cpadmit.prev"),
            "1 1 2 0 1 1 1 1 15 5 9 ; pre=1,0,3,0,1,1,0,0,16,16,0 ; setup=1,1,2,0,1,1,1,1,15,5,9",
        )
        self.assertEqual(rows.get("cpdiplay"), "1 2 1920 720 290 109 108 1 30 6")
        self.assertEqual(rows.get("cpdiplay.prev"), "1 1 1920 720 290 109 100 0 60 0")
        self.assertEqual(rows.get("cpvs"), "1 2 3 61 19 4 11 6 2")
        self.assertEqual(rows.get("cpvs.prev"), "1 1 3 24 8 3 5 2 1")
        self.assertEqual(rows.get("cplayout.prev"), "v1;1;1920;720;160")
        for snap_key, expected_vcfg in (
            ("aasnap", "aavcfg v=1 wide=0 clim=1 w=800 h=480 dpi=160 real=129 wm=0 hm=15"),
            ("aasnap.prev", "aavcfg v=1 wide=0 clim=1 w=1920 h=1080 dpi=338 real=276 wm=0 hm=0"),
        ):
            snap_val = rows[snap_key]
            for tag_prefix in (
                "aaside v=2 ",
                expected_vcfg,
                "aacompact v=2 ",
                "aadisp v=1 ",
                "aadisp v=2 ",
                "aatouch v=1 seq=",
                " kind=sum count=",
                " rail_hits=",
            ):
                self.assertIn(tag_prefix, snap_val, f"{snap_key} missing {tag_prefix}: {snap_val}")
        for ring_key, want_src in (
            ("mediaring.cp", "v=3 src=2 hook=1 "),
            ("mediaring.cp.prev", "v=3 src=2 hook=1 "),
            ("mediaring.aa", "v=3 src=1 hook=1 "),
            ("mediaring.aa.prev", "v=3 src=1 hook=1 "),
        ):
            self.assertIn(want_src, rows[ring_key], f"{ring_key} mismatch: {rows[ring_key]}")
            self.assertNotIn("SECRET_", rows[ring_key])
        self.assertNotEqual(rows["mediaring.cp"], rows["mediaring.cp.prev"])
        self.assertNotEqual(rows["mediaring.aa"], rows["mediaring.aa.prev"])
        self.assertEqual(rows.get("ddaemons"), "climate_sh=0 climate=0 logd_sh=0 logd=1 health=1 dfilter=0")
        self.assertEqual(rows.get("dworkers"), "clim_sup=1 clim_wrk=0 health_sup=1 health_wrk=1 logd=1")
        self.assertEqual(rows.get("hooks.last"), "v=1 hook=post update=0 rc=0 err=-")
        self.assertEqual(
            rows.get("dlogd.drops"),
            "seg=s000007 rate=44 iap2=19 hud=3 audio=11 iap2_basic=5 withheld=7 oversize=2",
        )
        self.assertEqual(rows.get("boot_id"), "ok")

        # 심볼릭 링크로 바꿔치기된 사후 브리지 파일은 즉시 거부되어야 한다.
        target = fixture.root / "outside-target"
        target.write_text("v=1 scale=100 dock=auto fps=60\n")
        for victim in (
            control / "d_climate.txring",
            dipo / "danpung-cpc.diplay",
            sink / "danpung-aa.snap",
            dipo / "danpung-media.ring",
            control / "hooks.last",
        ):
            victim.unlink()
            victim.symlink_to(target)
        tampered_rows = dict(
            line.split("=", 1)
            for line in (fixture.collect(2) / "sysinfo.txt").read_text(encoding="utf-8").splitlines()
            if "=" in line
        )
        for absent in ("climtx", "cpdiplay", "aasnap", "mediaring.cp"):
            self.assertNotIn(absent, tampered_rows)
        self.assertEqual(tampered_rows.get("hooks.last"), "none")

    def test_dcore_netlink_ap_64byte_lnap_binary_contract(self):
        expected_invalid = b"LNAP\x01\x03\x00\x40" + b"\x00" * 56
        for bad_args in (
            [],
            ["0"],
            ["01"],
            ["-1"],
            ["wlan0"],
            ["1234567890"],
            ["1", "2"],
            [b"\xff\xfe"],
        ):
            cmd = [self.qemu, self.dcore, "netlink-ap", *bad_args]
            res = subprocess.run(cmd, capture_output=True, timeout=5)
            self.assertEqual(res.returncode, 0, bad_args)
            self.assertEqual(res.stderr, b"", bad_args)
            self.assertEqual(res.stdout, expected_invalid, bad_args)

        # DNetlinkAp 별칭(argv[0]) 호출 및 유효 ifindex 문법 검사
        with tempfile.TemporaryDirectory() as tmp:
            alias = Path(tmp) / "DNetlinkAp"
            alias.symlink_to(self.dcore)
            res = subprocess.run([self.qemu, str(alias), "999999"], capture_output=True, timeout=5)
            self.assertEqual(res.returncode, 0)
            self.assertEqual(res.stderr, b"")
            self.assertEqual(len(res.stdout), 64)
            self.assertEqual(res.stdout[:5], b"LNAP\x01")
            self.assertIn(res.stdout[5], (0, 1, 2, 3))
            self.assertEqual(res.stdout[6:8], b"\x00\x40")

    def test_eight_pii_canaries_zero_leak_across_basic_detail_export_and_sysinfo(self):
        fixture = self.make_world()

        # 8대 PII 카나리: 곡 제목 · 구분자 MAC · 무구분자 12자리 MAC · SSID · PSK · 대/소문자 17자 VIN · 전화번호 4형식 · pi=/UUID
        canaries = {
            "song_title": ("CANARY_SONG_MIDNIGHT_SEOUL_771",),
            "sep_mac": ("a4:5e:60:c1:d2:e3", "A4-5E-60-C1-D2-E3", "a4_5e_60_c1_d2_e3"),
            "compact_mac": ("A45E60C1D2E3", "b827eb445566"),
            "ssid": ("CANARY_SSID_HANRIVER_5G",),
            "psk": ("CANARY_PSK_MAPLE_9941",),
            "vin": ("KMH8814ANPU987654", "kmh8814anpu987654"),
            "phone": (
                "010-7391-8462",
                "+821073918462",
                "010.7391.8462",
                "010 7391 8462",
                "(202) 555-0100",
                "555-0100",
                "(010) 7391-8462",
                "7391-8462",
                "010-9988-7766",
                "9988-7766",
                "(202) 555-0199",
                "555-0199",
                "010-8877-6655",
                "8877-6655",
                "(202) 555-0144",
                "555-0144",
                "010-5544-3322",
                "5544-3322",
                "(202) 555-0177",
                "555-0177",
            ),
            "pair_uuid": (
                "CANARY_PAIR_8821",
                "CANARY_COL0_8822",
                "f47ac10b-58cc-4372-a567-0e02b2c3d479",
                "d94f3a12-77b1-4c8e-9123-abcdef012345",
            ),
        }
        all_tokens = [tok for group in canaries.values() for tok in group]
        valid_climprobe = (
            "climprobe v=1 abi=0x3fffffffffff backend=bcm_vr usm_opt=-9,-9,-9,-9 usm_st=-9,-9,-9,-9 "
            "bcm_opt=2,0,1,1 bcm_st=6,0,0,0 vr_opt=2,2 caps=0x1f last_wr=0,6,0x020b,0,6,180 fb=1"
        )

        log_lines = [
            log_row("CarPlay_", "[ DipoService ] onMediaReceiveTitle() : CANARY_SONG_MIDNIGHT_SEOUL_771"),
            log_row("ClusterService", "updateClusterWithArtistInfo::mode = DIPO,seconds = 0, title = CANARY_SONG_MIDNIGHT_SEOUL_771, artist = CANARY_SONG_MIDNIGHT_SEOUL_771, user input = true", level="D"),
            log_row("DanpungMedia", "media v=3 src=2 title=CANARY_SONG_MIDNIGHT_SEOUL_771"),
            log_row("DanpungMedia", "media v=3 src=2 titles=CANARY_SONG_MIDNIGHT_SEOUL_771"),
            log_row("TccCarPlay", "peer a4:5e:60:c1:d2:e3 dash A4-5E-60-C1-D2-E3 under a4_5e_60_c1_d2_e3"),
            log_row("TccCarPlay", "compact peer A45E60C1D2E3 mac=b827eb445566"),
            log_row("DanpungExistingAp", "ap_lease v=1 bssid=A45E60C1D2E3"),
            log_row("wpa_supplicant", 'associated with SSID="CANARY_SSID_HANRIVER_5G"'),
            log_row("hostapd", "wpa_passphrase = CANARY_PSK_MAPLE_9941"),
            log_row("TccCarPlay", "vehicleInfo KMH8814ANPU987654 lower kmh8814anpu987654"),
            log_row("DanpungClimate", "bcan v=1 vin=kmh8814anpu987654"),
            log_row("BTCMService", "incoming call 010-7391-8462 intl +821073918462 dot 010.7391.8462 sp 010 7391 8462"),
            # Astra 반례 1: 괄호 지역번호/국번 전화번호
            log_row("BTCMService", "paren us (202) 555-0100 kr (010) 7391-8462"),
            # Astra 반례 3: 구조화 climprobe v=1 바로 앞 logcat 태그에 삽입된 전화번호
            log_row("Call010-8877-6655", valid_climprobe),
            log_row("Tag(202) 555-0144", valid_climprobe),
            log_row("TccCarPlay", "session pi=CANARY_PAIR_8821 uuid=d94f3a12-77b1-4c8e-9123-abcdef012345"),
            log_row("DanpungTheme", "theme_gate v=1 uuid=d94f3a12-77b1-4c8e-9123-abcdef012345"),
        ]
        feed = "".join(log_lines)

        basic_seg = fixture.root / "pii-basic"
        detail_seg = fixture.root / "pii-detail"
        basic_seg.mkdir()
        detail_seg.mkdir()
        for mode, seg in (("basic", basic_seg), ("detail", detail_seg)):
            res = subprocess.run(
                [*fixture.command, "logd", mode, str(seg)],
                input=feed,
                text=True,
                env=fixture.env,
                capture_output=True,
                timeout=20,
            )
            self.assertEqual((res.returncode, res.stdout, res.stderr), (0, "", ""))

        detail_live_out = (detail_seg / "detail.txt").read_text(encoding="utf-8")
        self.assertIn("Call<PHONE>: " + valid_climprobe, detail_live_out)
        self.assertIn("Tag<PHONE>: " + valid_climprobe, detail_live_out)

        # USB 내보내기 경로(Astra 반례 2: 마스킹 전 전화번호가 든 기존 events.txt 및 events.txt.1.gz 포함)
        export_seg = fixture.nemesis / "danpung-log/seg/s000001"
        export_seg.mkdir(parents=True)
        (export_seg / "events.txt").write_text(
            "12-10 09:00:00.100 410 422 I LegacyEvent: raw call 010-9988-7766 and (202) 555-0199\n",
            encoding="utf-8",
        )
        (export_seg / "events.txt.1.gz").write_bytes(
            gzip.compress(
                b"12-10 08:59:59.900 410 422 I LegacyRotatedGz: dial 010-9988-7766 backup (202) 555-0199\n"
            )
        )
        (export_seg / "detail.txt.1").write_text(feed + "pi=CANARY_COL0_8822\n", encoding="utf-8")
        (export_seg / "conn.txt.1").write_text(
            "pi=CANARY_COL0_8822\nup=90 btdump v=1 peer A45E60C1D2E3 010.7391.8462\n",
            encoding="utf-8",
        )

        # Astra 반례 4: persist.danpung.cp.scale 속성에 전화번호가 오염된 경우 invalid로 덤프되어야 한다.
        (fixture.props / "persist.danpung.cp.scale").write_text("(202) 555-0177", encoding="utf-8")
        sysinfo_paren = fixture.action("sysinfo").stdout
        self.assertIn("persist.danpung.cp.scale=invalid", sysinfo_paren.splitlines())
        self.assertNotIn("555-0177", sysinfo_paren)
        (fixture.props / "persist.danpung.cp.scale").write_text("010-5544-3322", encoding="utf-8")

        control = fixture.nemesis / "danpung-control"
        dipo = fixture.root / "data/data/com.daudio.app.dipo/files"
        sink = fixture.root / "data/data/com.google.android.projection.sink/files"
        for d in (control, dipo, sink):
            d.mkdir(parents=True, exist_ok=True)
        (control / "d_climate.probe").write_text("v=1 vin=KMH8814ANPU987654\n")
        (control / "d_climate.txring").write_text("v=1 mac=A45E60C1D2E3\n")
        (control / "hooks.last").write_text("v=1 hook=post update=0 rc=1 err=CANARY_PSK_MAPLE_9941\n")
        (dipo / "danpung-cpc.diplay").write_text("v=1 ssid=CANARY_SSID_HANRIVER_5G\n")
        (dipo / "danpung-cpc.vs").write_text("v=1 pi=CANARY_PAIR_8821\n")
        (dipo / "danpung-media.ring").write_text("media v=3 title=CANARY_SONG_MIDNIGHT_SEOUL_771\n")
        (sink / "danpung-aa.snap").write_text("v=1 phone=010.7391.8462 uuid=d94f3a12-77b1-4c8e-9123-abcdef012345\n")

        usb_out = fixture.collect(1)

        exported_sysinfo = (usb_out / "sysinfo.txt").read_text(encoding="utf-8").splitlines()
        self.assertIn("persist.danpung.cp.scale=invalid", exported_sysinfo)
        exported_events = (usb_out / "seg/s000001/events.txt").read_text(encoding="utf-8")
        self.assertIn("<PHONE>", exported_events)
        exported_events_gz = gzip.decompress((usb_out / "seg/s000001/events.txt.1.gz").read_bytes()).decode("utf-8")
        self.assertIn("<PHONE>", exported_events_gz)
        exported_detail = (usb_out / "seg/s000001/detail.txt.1").read_text(encoding="utf-8")
        self.assertIn("Call<PHONE>: " + valid_climprobe, exported_detail)
        self.assertIn("Tag<PHONE>: " + valid_climprobe, exported_detail)

        scanned_files = 0
        for folder in (basic_seg, detail_seg, usb_out):
            for path in folder.rglob("*"):
                if not path.is_file():
                    continue
                scanned_files += 1
                raw_bytes = path.read_bytes()
                blobs = [raw_bytes.decode("latin-1").lower()]
                if path.name.endswith(".gz"):
                    blobs.append(gzip.decompress(raw_bytes).decode("latin-1").lower())
                for lowered in blobs:
                    for token in all_tokens:
                        self.assertNotIn(
                            token.lower(),
                            lowered,
                            f"PII 카나리 유출 ({token}) in {path.relative_to(fixture.root)}",
                        )
        self.assertGreaterEqual(scanned_files, 7)

    def test_cp_theme_off_preserves_airplay_identity_and_detail_log_keeps_target1_and_pref(self):
        fixture = self.make_world()
        dipo = fixture.root / "data/data/com.daudio.app.dipo/files"
        dipo.mkdir(parents=True, exist_ok=True)
        # Developer mode exercises the S2 -> S1 transition while climate stays enabled.
        self.assertEqual(fixture.action("set", "cp_climate_theme", "on").returncode, 0)
        build = "danpung-0.9.7-r4"
        (fixture.app / "BUILD").write_text(build + "\n")
        (fixture.nemesis / "danpung-control/dev.mode").write_text("v=1 build=" + build + "\n")
        kept = ("cpc-airplay", "cpc-airplay.tmp", "cpc-airplay.keep")
        removed = (
            "danpung-theme.ready",
            "danpung-theme.reply",
            "danpung-theme.gate",
            "cpc-vs-3.key",
        )
        for name in kept + removed:
            (dipo / name).write_text("cached\n", encoding="utf-8")
        self.assertEqual(fixture.action("set", "cp_theme", "off").returncode, 0)
        for name in kept:
            self.assertTrue((dipo / name).is_file(), f"cp_theme=off must preserve {name}")
        for name in removed:
            self.assertFalse((dipo / name).exists(), f"cp_theme=off must remove {name}")

        # Verify ARM QEMU DCore logd detail/basic accept target=1 and cpuisync pref=0|1|2.
        for kind, filename in (("detail", "detail.txt"), ("basic", "events.txt")):
            seg = fixture.root / f"defect4-{kind}"
            seg.mkdir(parents=True)
            feed = (
                "12-10 09:00:00.100 410 422 I TccCarPlay: [AirPlay] ### danpung-appearance target=1 mode=0 setting=2 serial=7 status=0\n"
                "12-10 09:00:00.200 410 422 I DanpungTheme: cpuisync v=1 seq=4 cmd=19 ui=1 map=1 pref=2\n"
                "12-10 09:00:00.300 410 422 I DanpungTheme: cpuisync v=1 seq=5 cmd=19 ui=0 map=0 pref=3\n"
            )
            res = subprocess.run(
                [*fixture.command, "logd", kind, str(seg)],
                input=feed,
                text=True,
                capture_output=True,
                env=fixture.env,
                timeout=30,
            )
            self.assertEqual((res.returncode, res.stderr), (0, ""))
            out = (seg / filename).read_text(encoding="utf-8")
            self.assertIn("### danpung-appearance target=1 mode=0 setting=2 serial=7 status=0", out)
            self.assertIn("cpuisync v=1 seq=4 cmd=19 ui=1 map=1 pref=2", out)
            self.assertNotIn("pref=3", out)


def load_tests(loader, tests, pattern):
    if os.name != "nt":
        return tests

    def wsl_suite():
        env = os.environ.copy()
        forwarding = [v for v in env.get("WSLENV", "").split(":") if v]
        for name in FORWARD_ENV:
            if name in env and not any(v.partition("/")[0] == name for v in forwarding):
                value = env[name]
                forwarding.append(name + ("/p" if (":" in value[1:3] or "\\" in value) else ""))
        env["WSLENV"] = ":".join(forwarding)
        subprocess.run(
            [
                "wsl.exe",
                "--cd",
                str(ROOT),
                "--exec",
                "unshare",
                "-r",
                "env",
                "PYTHONDONTWRITEBYTECODE=1",
                "python3",
                "-I",
                "-B",
                "tests/core/" + Path(__file__).name,
                "-v",
            ],
            check=True,
            timeout=300,
            env=env,
        )

    return unittest.TestSuite([unittest.FunctionTestCase(wsl_suite)])


if __name__ == "__main__":
    unittest.main()
