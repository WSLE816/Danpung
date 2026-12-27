"""TD-057. 터널 보정이 HUD에 보낸 거리와 지운 순간이 USB ZIP에 그대로 남는지 확인한다."""
from pathlib import Path
import subprocess
import tempfile
import unittest

from tests.core.log_roundtrip import LogRoundTrip, ROOT, java_rows, logcat


AA = """package kr.danpung;
public final class TunnelHudAa {
    public static void main(String[] args) throws Exception { HostTunnelMotionTest.shownAgain(); }
}
"""

# CarPlay는 기존 연결 소유자 시험의 실제 표시 경로를 그대로 돌린다. 그 시험의 Log는 줄을 버리므로 모으는 Log를 앞에 둔다.
CP = """package com.ev6.cpwl;
import java.lang.reflect.Method;
public final class TunnelHudCp {
    public static void main(String[] args) throws Exception {
        Method start = RouteSilence.class.getDeclaredMethod("tunnelStart", Boolean.TYPE, Integer.TYPE, Integer.TYPE);
        Method drive = RouteSilence.class.getDeclaredMethod("drive", Integer.TYPE, Integer.TYPE);
        start.setAccessible(true);
        drive.setAccessible(true);
        for (int failures = 0; failures < 2; failures++) {
            start.invoke(null, false, 80, 36);
            android.os.SystemProperties.set("sys.danpung.recent", "1");
            byte[] list = {(byte) 242, 1, 3, 4};
            RouteSilence.c.updateTPTurnListNew(list);
            kr.danpung.DanpungCpTurn.extraSent(RouteSilence.c, list);
            drive.invoke(null, 7, 36);
            RouteSilence.c.failHud = failures; // the HUD list refuses its clear once
            drive.invoke(null, 2, 36);
        }
        Object lines = Class.forName("android.util.Log").getField("LINES").get(null);
        for (Object line : (java.util.List<?>) lines) System.out.println("ROW " + line);
    }
}
"""


def aa_rows():
    from tools.build import SRC, lane_host_sources
    return java_rows("TunnelHudAa", AA, [*lane_host_sources(), SRC / "kr-lanes/DanpungAutoProjection.java",
                                         ROOT / "tests/core/HostAutoProjectionTest.java"], lane_jni=True)


def cp_rows():
    from tests.core.test_route_silence import compile_fixture
    from tools.build import compile_java, jdk, lane_host_main
    import os
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        driver = work / "TunnelHudCp.java"
        driver.write_text(CP, encoding="utf-8", newline="\n")
        compile_java([ROOT / "tests/lanes/stubs/android/util/Log.java"], work / "log")
        classes = compile_fixture(work / "fixture", extra=[driver])
        run = subprocess.run([jdk("java"), "-Xcheck:jni", "-cp", os.pathsep.join((str(work / "log"), str(classes))),
                              *lane_host_main("com.ev6.cpwl.TunnelHudCp", aa=False)],
                             cwd=work, capture_output=True, text=True, timeout=60)
    if run.returncode or "WARNING in native method" in run.stdout + run.stderr:
        raise AssertionError(run.stderr)
    heads = [line[4:].split(": ", 1) for line in run.stdout.splitlines() if line.startswith("ROW ")]
    return [(*head.split("/", 1), text) for head, text in heads]


def hud(rows):
    return [text for level, tag, text in rows if (level, tag) == ("I", "DanpungTheme") and text.startswith("tunnelhud ")]


class TunnelHudRowsTest(unittest.TestCase):
    def test_both_phones_name_the_sent_distance_and_the_clear(self):
        self.assertEqual(hud(aa_rows())[-2:], [
            "tunnelhud v=1 role=1 ev=2 near=0 d=0 raw=75 age=1000 heard=1000 list=1 dist=1 main=1",
            "tunnelhud v=1 role=1 ev=3 near=0 d=60 raw=60 age=1000 heard=0 list=1 dist=0 main=1"])
        rows = hud(cp_rows())
        self.assertIn("tunnelhud v=1 role=2 ev=1 near=0 d=25 raw=80 age=5500 heard=5500 list=0 dist=1 main=1", rows)
        clear = "tunnelhud v=1 role=2 ev=2 near=0 d=0 raw=80 age=8000 heard=8000 list={} dist=1 main=1"
        self.assertEqual([row for row in rows if " ev=2 " in row], [clear.format(1), clear.format(-1)])


class TunnelHudRoundTripTest(LogRoundTrip):
    def test_rows_and_switch_reach_usb(self):
        rows = aa_rows() + cp_rows()
        lines = hud(rows)
        self.assertGreater(len(lines), 6)
        (self.car.props / "persist.danpung.tunnel").write_text("1")
        stored = self.store(logcat(rows))
        files = self.export()
        for line in lines:
            self.assertKept(line, stored, "navlog.txt", "detail.txt")
            self.assertKept(line, files, "s000001/navlog.txt", "s000001/detail.txt")
        info = next(text for name, text in files.items() if name.endswith("sysinfo.txt"))
        self.assertIn("persist.danpung.tunnel=1", info.splitlines())


if __name__ == "__main__":
    unittest.main()
