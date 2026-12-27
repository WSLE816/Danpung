"""Hold the same OEM service through a complete OFF/ON between activation and dispatch."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tests.core import test_dipo_owner as cp
from tools import build


AA = """package kr.danpung;
public class AutoPower {
    public static void main(String[] args) throws Exception {
        for (int projected = 0; projected < 2; projected++) {
            power(1);
            HostAutoProjectionTest.Fake f = new HostAutoProjectionTest.Fake();
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            if (projected == 1) DanpungAutoProjection.onVideoFocusMode(f.a, 1);
            power(2);
            HostAutoProjectionTest.logging = true;
            HostAutoProjectionTest.ROWS.clear();
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            for (long delay : new long[]{0, 350, 800, 1600}) if (f.tasks.containsKey(delay)) f.fire(delay);
            if (f.enters + f.requests + f.cancels + f.handoffs + f.plays != 0)
                throw new AssertionError("stale AA entry=" + f.enters + " focus=" + f.requests + " play=" + f.plays);
            if (HostAutoProjectionTest.ROWS.size() != 1 || !HostAutoProjectionTest.ROWS.get(0).contains(" res=6 step=0 "))
                throw new AssertionError("no record of the ignition change " + HostAutoProjectionTest.ROWS);
            HostAutoProjectionTest.logging = false;
            DanpungAutoProjection.onGpmStatus(f.a, 1);
            DanpungAutoProjection.onGpmStatus(f.a, 6);
            f.fire(350);
            f.fire(1600);
            if (f.enters != 1 || f.plays != 1) throw new AssertionError("fresh AA");
        }
    }
"""
HUB = """package kr.danpung;
import java.nio.file.*;
public class AutoPower {
    public static void main(String[] args) throws Exception {
        power(7);
        HostAutoProjectionTest.logging = true;
        HostAutoProjectionTest.Fake f = new HostAutoProjectionTest.Fake();
        DanpungAutoProjection.onGpmStatus(f.a, 6);
        double up = Double.parseDouble(new String(Files.readAllBytes(Paths.get("/proc/uptime")), "US-ASCII").split(" ")[0]);
        Files.write(Paths.get(System.getenv("DANPUNG_HUB_HOST_MOCK")).resolve("sys.danpung.hub"),
                ("1;1;1;1;1;1;" + ((long) (up * 1000) + 9000)).getBytes("US-ASCII"));
        f.fire(1600);
        if (f.requests + f.cancels + f.handoffs + f.plays != 0) throw new AssertionError("AA played during a CarPlay handover");
        if (HostAutoProjectionTest.ROWS.size() != 1 || !HostAutoProjectionTest.ROWS.get(0).contains(" res=6 step=0 "))
            throw new AssertionError("no record of the handover " + HostAutoProjectionTest.ROWS);
    }
"""
CP = """package com.ev6.cpwl;
import static com.ev6.cpwl.OwnerRegressionSuite.*;
public class AutoPower {
    public static void main(String[] args) throws Exception {
        for (int screen = 0; screen < 2; screen++) {
            power(1);
            reset(false);
            publishSession(A, IDA);
            Object s = new Object();
            FakeAutoOps ops = new FakeAutoOps();
            ops.screen = 0;
            ops.foreground = false;
            DanpungProjectionOwner.AutoCarPlay.useOps(ops);
            DanpungProjectionOwner.cpAutoActivated(s, 1);
            if (screen == 1) DanpungProjectionOwner.cpAutoScreenEnabled(s);
            power(2);
            DanpungProjectionOwner.cpAutoActivated(s, 1);
            DanpungProjectionOwner.cpAutoScreenEnabled(s);
            ops.clock.advance(4000);
            if (ops.enterCalls + ops.focusCalls + ops.mainAudioCalls + ops.playCalls != 0)
                throw new AssertionError("stale CP entry=" + ops.enterCalls + " focus=" + ops.focusCalls + " play=" + ops.playCalls);
            DanpungProjectionOwner.AutoCarPlay.onFinalized();
            DanpungProjectionOwner.cpAutoActivated(s, 1);
            DanpungProjectionOwner.cpAutoScreenEnabled(s);
            ops.clock.advance(600);
            if (ops.playCalls != 1) throw new AssertionError("fresh CP");
        }
    }
"""
POWER = """
    static void power(int cycle) throws Exception {
        java.nio.file.Path root = java.nio.file.Paths.get(System.getenv("DANPUNG_HUB_HOST_MOCK"));
        java.nio.file.Files.write(root.resolve("sys.danpung.accstop"), new byte[]{49});
        java.nio.file.Files.write(root.resolve("sys.danpung.accgen"), Integer.toString(cycle).getBytes("US-ASCII"));
        java.nio.file.Files.write(root.resolve("sys.danpung.accstop"), new byte[]{48});
    }
}
"""


def compile_case(base, role):
    def write(name, text):
        file = base / name
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text, encoding="utf-8", newline="\n")
        return file
    if role in ("aa", "hub"):
        files = build.lane_host_sources(stubs_only=True) + [
            build.SRC / "kr-lanes/DanpungAutoProjection.java", ROOT / "tests/core/HostAutoProjectionTest.java",
            write("AutoPower.java", (AA if role == "aa" else HUB) + POWER)]
        name = "kr.danpung.AutoPower"
    else:
        files = [cp.WIRELESS_SRC, cp.OWNER_SRC, cp.DELETE_SRC, write("OwnerRegressionSuite.java", cp.TEST_MAIN_JAVA),
                 write("AutoPower.java", CP + POWER), *[write(k, v) for k, v in cp.STUBS.items()]]
        name = "com.ev6.cpwl.AutoPower"
    classes = base / "classes"
    build.compile_java(files, classes)
    return name, classes


class AutoSessionPower(unittest.TestCase):
    def test_wireless_work_must_not_cross_power_cycles(self):
        build.ensure_wireless_host()
        # The host stand-in for the hub grant needs CLOCK_BOOTTIME.
        for role in ("aa", "cp", "hub") if sys.platform.startswith("linux") else ("aa", "cp"):
            with self.subTest(role=role), tempfile.TemporaryDirectory() as temp:
                name, classes = compile_case(Path(temp), role)
                subprocess.run([build.jdk("java"), "-Xverify:all", "-cp", str(classes), name],
                               cwd=temp, env=dict(os.environ, DANPUNG_HUB_HOST_MOCK=temp), check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
