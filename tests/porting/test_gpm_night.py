"""AA 야간 센서 자동 경로와 수신기 강제값 경로를 구분한다."""
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "toolchain/chain"))
import dalvik_verify as dv
import dex_stages
sys.path.insert(0, str(ROOT))
from tools.build import compile_java, jdk, lane_host_main


SENSOR = "Lcom/google/android/projection/protocol/SensorSource;"
POLICY = "Lkr/danpung/DanpungProjectionNight;"
LIVE = "Lkr/danpung/DanpungAaNight;"
RECEIVER = "Lcom/google/android/projection/protocol/GalReceiver;"
SERVICE = "Lcom/google/android/projection/service/GalReceiverService;"
ACTIVITY = "Lcom/google/android/projection/sink/ui/MainActivity;"
REPORT = ("reportNightModeData", "(Z)V")


class GpmNightTest(unittest.TestCase):
    def test_auto_only_hook_preserves_override_and_registers(self):
        hooks = [h for h in dex_stages.STOCK_RESTORE_HOOKS["HKMC_GPM"]
                 if h["method"] == "".join(REPORT)]
        self.assertEqual(len(hooks), 1)
        hook = hooks[0]
        self.assertEqual(hook["class_path"], SENSOR[1:-1] + ".smali")
        self.assertEqual(hook["body_sha256"],
                         "f81ad38b8525dc0a5d36b4da0ededeaa88cd63df9d0b426209430c9b08ea655f")
        # v0 retains the boxed override at the stock merge point. A non-null
        # override bypasses the helper, including Boolean.FALSE.
        self.assertEqual(hook["at"], "inside:    move-result p1\n\n    :cond_a\n")
        code = dex_stages.STOCK_RESTORE_FRAGMENTS[hook["fragment"]]
        self.assertEqual([s.strip() for s in code.splitlines() if s.strip()], [
            "if-nez v0, :danpung_aa_night_ready",
            f"invoke-static {{p0, p1}}, {LIVE}->sample(Ljava/lang/Object;Z)Z",
            "move-result v2",
            "if-nez v2, :danpung_aa_night_ready",
            f"invoke-static {{p1}}, {POLICY}->forAa(Z)Z",
            "move-result p1",
            ":danpung_aa_night_ready",
        ])

    def check_dex(self, raw):
        image = dv.DexImage(raw, verify_header=True)
        helper = image.classes[POLICY].methods["forAa", "(Z)Z"]
        self.assertEqual(helper.access_flags & 9, 9)  # public static
        offset = image.classes[SENSOR].methods[REPORT].code_off
        fields, calls = dv._iter_method_ops(image, offset)
        policy_pc, = [pc for pc, kind, t in calls if (kind, t) == ("static", (POLICY, "forAa", "(Z)Z"))]
        native_pc, = [pc for pc, _, t in calls if t == (SENSOR, "nativeReportNightModeData", "(Z)I")]
        self.assertTrue(any(t[1] == "mOverrideNightMode" and pc < policy_pc for pc, _, t in fields))
        self.assertLess(policy_pc, native_pc)
        # DEX035 format 21t skips invoke-static + move-result if v0 is non-null.
        registers, inputs = struct.unpack_from("<HH", raw, offset)
        self.assertEqual(inputs, 2)
        p1 = registers - 1
        at = offset + 16
        words = struct.unpack_from("<12H", raw, at + (policy_pc - 8) * 2)
        guard, delta, sample, _, source, flag, branch, skip, invoke, _, arg, result = words
        self.assertEqual((guard, delta, sample, source), (0x0039, 12, 0x2071, (p1 << 4) | (p1 - 1)))
        self.assertEqual((flag, branch, skip), (0x020a, 0x0239, 6))
        self.assertEqual((invoke, arg, result), (0x1071, p1, p1 << 8 | 0x0a))
        self.assertEqual(struct.unpack_from("<H", raw, at + native_pc * 2 + 4)[0] >> 4 & 15, p1)
        for owner, method, signature, target in (
            (RECEIVER, "initDrivingDataSensors", "()V", "start"),
            (ACTIVITY, "onResume", "()V", "resumed"),
            (SERVICE, "onConfigurationChanged", "(Landroid/content/res/Configuration;)V", "changed"),
            (SENSOR, "overrideNightModeData", "(Ljava/lang/Boolean;)V", "suspend"),
            (RECEIVER, "doStop", "(Z)V", "stop"),
            (SENSOR, *REPORT, "sample"),
        ):
            body = image.classes[owner].methods[method, signature]
            _, calls = dv._iter_method_ops(image, body.code_off)
            self.assertEqual([name for _, _, (desc, name, _) in calls if desc == LIVE], [target])
            if method == "onResume":
                self.assertEqual([desc for _, _, (desc, name, _) in calls if name == "resumed"],
                                 [LIVE, "Lkr/danpung/DanpungCarControl;"])
            if method == "doStop":
                prepare, = [pc for pc, _, t in calls if t == (RECEIVER, "nativePrepareShutdown", "()V")]
                cancel, = [pc for pc, _, t in calls if t == (LIVE, "stop", "(Ljava/lang/Object;)V")]
                close, = [pc for pc, _, t in calls if t == (SENSOR, "shutdown", "()V")]
                self.assertLess(prepare, cancel)
                self.assertEqual(cancel + 3, close)
                stop_at = body.code_off + 16 + 2 * cancel
                a, _, first, b, _, second = struct.unpack_from("<6H", raw, stop_at)
                self.assertEqual((a, first, b, second), (0x1071, 1, 0x106e, 1))
        shutdown = image.classes[SENSOR].methods["shutdown", "()V"]
        self.assertEqual(dv._iter_method_ops(image, shutdown.code_off)[1],
                         [(0, "direct", (SENSOR, "nativeShutdown", "()V"))])
        dex_stages.check_gpm_sensor_stop(image)
        # A different argument, a missing callback or an extra shutdown edge must fail.
        for offset, value in ((4, 0), (10, 0), (2, struct.unpack_from("<H", raw, stop_at + 8)[0])):
            damaged = bytearray(raw)
            struct.pack_into("<H", damaged, stop_at + offset, value)
            with self.assertRaisesRegex(RuntimeError, "AA sensor|AA cancellation"):
                dex_stages.check_gpm_sensor_stop(dv.DexImage(bytes(damaged), verify_header=False))

    def test_ui_change_uses_only_a_live_automatic_sensor(self):
        code = """
package kr.danpung;
import android.os.Handler;
class DanpungProjectionNight {
    static void resetAa(Runnable refresh) {}
    static String cycle = "1";
    static String scope(int side) {
        if (side != 1) throw new AssertionError("wrong projection");
        return cycle;
    }
    static final long TEST_INTERVAL_MS = 10000;
    static long age = -1;
    static int testDelay(int choice) {
        return age < 0 ? 1 : ((age / TEST_INTERVAL_MS) & 1) != (choice & 1) ? 1
                : (int)(TEST_INTERVAL_MS-age%TEST_INTERVAL_MS);
    }
    static boolean enabled = true;
    static int mode = 16, raw = 1, calls, reads, selection = -1;
    static int aaSelection() { return age < 0 ? selection : 2 + (int) (age / TEST_INTERVAL_MS & 1); }
    static long sequence;
    static long beginAa() { return ++sequence; }
    static int replayAa(int raw, int choice, long order) {
        if (order <= 0 || order != sequence) throw new AssertionError("stale palette order");
        calls++; return choice < 0 ? raw : choice & 1; }
    static boolean forAa(boolean night) { return replayAa(night ? 1 : 0, aaSelection(), beginAa()) == 1; }
    static Runnable duringRead;
    static boolean enabled() { return enabled; }
    static int uiMode() { return mode; }
    static int vehicleNight() {
        reads++;
        if (duringRead != null) duringRead.run();
        duringRead = null;
        return raw;
    }
}
public class NightProbe extends DanpungProjectionNight {
    static int sends;
    static boolean sent;
    public void reportNightModeData(boolean night) {
        if (!DanpungAaNight.sample(this, night)) night = DanpungProjectionNight.forAa(night);
        sends++; sent = night;
    }
    static void change(int bits, int count) {
        mode = bits & 48;
        DanpungAaNight.changed(bits);
        if (sends != count) throw new AssertionError("wanted " + count + " sent " + sends);
    }
    public static void main(String[] args) {
        final Object owner = new Object();
        final NightProbe a = new NightProbe(), b = new NightProbe();
        DanpungAaNight.start(owner, a);
        change(32, 0); // no live sample
        DanpungAaNight.sample(a, true);
        change(0, 0); change(48, 0); change(33, 0);
        change(17, 1);
        if (!sent || calls != 1 || DanpungAaNight.sample(a, true)) throw new AssertionError("resolve exactly once");
        raw = 0;
        change(16, 1); change(32, 2);
        if (sent) throw new AssertionError("stale vehicle input");
        DanpungAaNight.suspend(a);
        change(16, 2);
        DanpungAaNight.sample(a, true);
        raw = -1;
        change(32, 2);
        raw = 1;
        int oldCalls = calls;
        duringRead = () -> DanpungAaNight.start(owner, b);
        change(16, 2);
        if (calls != oldCalls) throw new AssertionError("replaced sensor reached new palette");
        DanpungAaNight.sample(a, true);
        change(32, 2);
        DanpungAaNight.sample(b, true);
        DanpungAaNight.stop(a);
        change(16, 3);
        duringRead = () -> DanpungAaNight.stop(b);
        change(32, 3); change(16, 3);
        enabled = false;
        DanpungAaNight.start(owner, a);
        DanpungAaNight.sample(a, true);
        change(32, 3);
        enabled = true;
        selection = 0;
        DanpungAaNight.start(owner, a);
        DanpungAaNight.resumed();
        if (sends != 3) throw new AssertionError("no initial sample");
        a.reportNightModeData(true);
        if (sends != 4 || sent) throw new AssertionError("preselected day");
        DanpungAaNight.resumed();
        selection = 1;
        raw = 0;
        DanpungAaNight.resumed();
        DanpungAaNight.resumed();
        if (sends != 5 || !sent) throw new AssertionError("changed once, unchanged UI");
        selection = -1;
        DanpungAaNight.resumed();
        if (sends != 6 || sent) throw new AssertionError("return to live automatic day");
        selection = 1;
        duringRead = () -> selection = 0;
        DanpungAaNight.resumed();
        if (sends != 6) throw new AssertionError("stale selection");
        DanpungAaNight.resumed();
        if (sends != 7 || sent) throw new AssertionError("updated selection");
        DanpungAaNight.suspend(a);
        selection = 1;
        DanpungAaNight.resumed();
        if (sends != 7) throw new AssertionError("receiver override");
        DanpungAaNight.sample(a, true);
        selection = -1;
        duringRead = () -> DanpungAaNight.stop(a);
        DanpungAaNight.resumed();
        DanpungAaNight.resumed();
        if (sends != 7) throw new AssertionError("ended session");
        if (!Handler.Q.isEmpty()) throw new AssertionError("no timer outside test");
        DanpungAaNight.start(owner, a);
        raw = -1;
        selection = 1;
        a.reportNightModeData(false);
        age = 1234;
        DanpungAaNight.resumed();
        DanpungAaNight.resumed();
        if (sends != 9 || sent || Handler.Q.size()!=1 || Handler.delay!=8766)
            throw new AssertionError("test day, one aligned callback even with no current OEM reading");
        age = 9999;
        Handler.runAll();
        if (sends != 9 || Handler.delay!=1) throw new AssertionError("early callback");
        age = 10000;
        Handler.runAll();
        if (sends != 10 || !sent || Handler.delay!=10000) throw new AssertionError("test night");
        age = 43120;
        Handler.runAll();
        if (sends != 11 || sent || Handler.delay!=6880) throw new AssertionError("delayed callback");
        age = -1;
        Handler.runAll();
        if (sends != 12 || !sent || !Handler.Q.isEmpty()) throw new AssertionError("restore fixed");
        age = 10500;
        selection = -1;
        a.reportNightModeData(false);
        if (!sent || Handler.delay!=9500) throw new AssertionError("live test overrides OEM");
        age = -1;
        DanpungAaNight.resumed();
        if (sends != 14 || sent || !Handler.Q.isEmpty()) throw new AssertionError("restore last real sample");
        age = 0;
        DanpungAaNight.start(owner, a);
        a.reportNightModeData(true);
        Runnable old = Handler.Q.get(0);
        DanpungAaNight.start(owner, b);
        b.reportNightModeData(true);
        age = 10000;
        old.run();
        if (sends != 16 || Handler.Q.size()!=1) throw new AssertionError("earlier session");
        DanpungAaNight.suspend(b);
        if (!Handler.Q.isEmpty()) throw new AssertionError("native override stops scheduling");
        b.reportNightModeData(true);
        old = Handler.Q.get(0);
        DanpungAaNight.stop(b);
        age = 20000;
        old.run();
        if (sends != 17 || !Handler.Q.isEmpty()) throw new AssertionError("stopped session");

        // Automatic AA can be backgrounded while the vehicle is changing modes.
        // The Android UI and the user choice can both stay unchanged throughout.
        age = -1;
        selection = -1;
        raw = 0;
        DanpungAaNight.start(owner, a);
        a.reportNightModeData(false);
        int before = reads;
        raw = 1;
        DanpungAaNight.resumed();
        if (!sent || sends != 19 || reads != before + 1)
            throw new AssertionError("same-choice resume missed VideoSetup night");
        DanpungAaNight.resumed();
        if (sends != 19 || reads != before + 2) throw new AssertionError("duplicate replay or no fresh read");
        raw = -1;
        DanpungAaNight.resumed();
        if (sends != 19 || !sent) throw new AssertionError("missing service must not invent light");
        raw = 0;
        DanpungAaNight.resumed();
        if (sends != 20 || sent) throw new AssertionError("day on service recovery");
        duringRead = () -> a.reportNightModeData(true);
        DanpungAaNight.resumed();
        if (sends != 21 || !sent) throw new AssertionError("late read beat a newer sensor report");
        duringRead = () -> cycle = "2";
        DanpungAaNight.resumed();
        DanpungAaNight.resumed();
        if (sends != 21) throw new AssertionError("old ACC generation was replayed");
        a.reportNightModeData(true);
        DanpungAaNight.resumed();
        if (sends != 23 || sent) throw new AssertionError("new live sample did not resume automation");
        age = 0;
        a.reportNightModeData(true);
        cycle = null;
        age = 10000;
        Handler.runAll();
        if (sends != 24 || !Handler.Q.isEmpty()) throw new AssertionError("ACC stop left a test callback");
        cycle = "3";
        age = -1;
        DanpungAaNight.resumed();
        if (sends != 24) throw new AssertionError("old session revived on ACC start");
        raw = -1;
        a.reportNightModeData(false);
        DanpungAaNight.resumed();
        raw = 1;
        a.reportNightModeData(true);
        if (sends != 26 || !sent || !Handler.Q.isEmpty()) throw new AssertionError("live callback after unavailable startup");
        DanpungAaNight.stop(a);
    }
}
"""
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            probe = folder / "NightProbe.java"
            probe.write_text(code, encoding="utf-8", newline="\n")
            handler = folder / "Handler.java"
            handler.write_text("""
package android.os;
public class Handler {
    public static final java.util.List<Runnable> Q = new java.util.ArrayList<Runnable>();
    public static long delay;
    public Handler(Looper looper) {}
    public boolean postDelayed(Runnable r, long ms) { Q.add(r); delay = ms; return true; }
    public void removeCallbacks(Runnable r) { while (Q.remove(r)) {} }
    public static void runAll() {
        java.util.List<Runnable> batch = new java.util.ArrayList<Runnable>(Q);
        Q.clear();
        for (Runnable r : batch) r.run();
    }
}""", encoding="utf-8", newline="\n")
            files = [probe, handler, ROOT / "tests/lanes/stubs/android/os/Looper.java",
                     ROOT / "tests/lanes/stubs/android/os/SystemProperties.java"]
            files.extend(ROOT / "src/kr-lanes" / (name + ".java") for name in
                         ("DanpungAaNight", "DLanesBridge", "DAaBridge", "NativeFiles"))
            files.extend(ROOT / "tests/lanes" / (name + ".java") for name in
                         ("HostNativeRunner", "HostLaneLibrary", "RuntimeFixture"))
            compile_java(files, folder / "classes")
            main = lane_host_main("kr.danpung.NightProbe", aa=False)
            subprocess.run([jdk("java"), "-Xcheck:jni", "-cp", folder / "classes", *main],
                           cwd=folder, check=True, timeout=15)

    @unittest.skipUnless(os.environ.get("DANPUNG_HISTORY_CHAIN_OUT"), "실제 조립 체인 출력 필요")
    def test_final_firmware_dex(self):
        out = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"])
        for relative in ("usbwifi-existing/HKMC_GPM/HKMC_GPM.dex", "neev040-port/dex/HKMC_GPM.dex"):
            with self.subTest(relative=relative):
                self.check_dex((out / relative).read_bytes())
