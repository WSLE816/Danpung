# SPDX-License-Identifier: GPL-3.0-or-later
"""Single-owner projection TBT transport and final register/receipt ordering."""
import os
import shlex
import socket
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT)]
from dex_stages import _check_climate_hello, _route_primary_tbt
from tools.d_native import contract
from tools.build import jdk

LEGACY = ROOT / "tests/fixtures/098r8-tbt-java"
HOOKS = ROOT / "src/kr-lanes/hooks"
OEM = "    invoke-virtual/range {v0 .. v9}, Lcom/hkmc/cluster/NavigationCluster;->updateTBTInfo(IIFFIIIII)V\n"
ENTRY = "invoke-static/range {v0 .. v9}, Lkr/danpung/dnative/BRIDGE;->submitTbt(Ljava/lang/Object;IIFFIIIII)I"


def fixture(role):
    def hook(name):
        return (HOOKS / (name + ".smali.inc")).read_text(encoding="utf-8")

    if role == "aa-clear":
        return "    const/4 v5, -0x1\n\n" + hook("gpm-release-tbt") + OEM + "\n    return-void\n"
    if role == "cp":
        return hook("dipo-updateTBTInfo") + OEM + "\n" + hook("dipo-r1-main-sent")
    return hook("gpm-updateTBTInfo") + OEM + "\n" + hook("gpm-main-sent")


class TbtPrimaryTest(unittest.TestCase):
    def test_java_and_rust_build_must_agree_before_assembly(self):
        java = (ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java").read_text(encoding="utf8")
        rust = contract.CONTRACT_RUST.read_text(encoding="utf8")
        digest = contract.climate_hash()
        _check_climate_hello(java, rust, digest)
        other = f"{int(digest, 16) ^ 1:016x}"
        for bad in [(java, rust, other),
                    (java.replace(digest, other), rust, digest),
                    (java, rust.replace(digest, other), digest),
                    (java.replace("BUILD_HASH =", "OLD_TAG ="), rust, digest),
                    (java, rust.replace("BUILD_HASH:", "OLD_TAG:"), digest)]:
            with self.assertRaisesRegex(RuntimeError, "climate HELLO"):
                _check_climate_hello(*bad)

    def test_pre_migration_reference_contract(self):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            stubs = sorted((ROOT / "tests/lanes/stubs/android/net").glob("*.java"))
            driver = LEGACY / "HostTbtClientTest.java"
            subprocess.run([jdk("javac"), "-source", "7", "-target", "7", "-Xlint:-options", "-encoding",
                            "UTF-8", "-d", work, LEGACY / "DanpungTbtClient.java", driver, *stubs], check=True, timeout=60)
            subprocess.run([jdk("java"), "-cp", work, "kr.danpung.HostTbtClientTest", work],
                           check=True, timeout=30)

    def test_loaded_bridge_only_and_missing_library_fallback(self):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            sources = (ROOT / "src/kr-lanes/NativeFiles.java",
                       ROOT / "src/kr-lanes/DAaBridge.java",
                       ROOT / "src/kr-cpclimate/java/kr/danpung/dnative/DCarPlayBridge.java",
                       ROOT / "tests/lanes/stubs/android/os/SystemProperties.java",
                       ROOT / "tests/lanes/RuntimeFixture.java", ROOT / "tests/lanes/HostPrimaryBridgeTest.java")
            subprocess.run([jdk("javac"), "-source", "7", "-target", "7", "-Xlint:-options", "-encoding",
                            "UTF-8", "-d", work, *sources], check=True, timeout=60)
            subprocess.run([jdk("java"), "-cp", work, "kr.danpung.dnative.HostPrimaryBridgeTest", work],
                           check=True, timeout=30)

    def test_original_local_fallback_and_primary_receipts(self):
        for role in ("aa", "aa-clear", "cp"):
            with self.subTest(role=role):
                text = _route_primary_tbt(fixture(role), role)
                primary = ENTRY.replace("BRIDGE", "DCarPlayBridge" if role == "cp" else "DAaBridge")
                self.assertNotIn("DanpungTbtClient", text)
                self.assertEqual(text.count("->submitTbt("), 1)
                self.assertEqual(text.count(primary), 1)
                self.assertEqual(text.count(OEM), 1)
                self.assertLess(text.index("->tbt"), text.index(primary))
                self.assertLess(text.index(primary), text.index("move-result v5", text.index(primary)))
                branch = text[text.index(primary):text.index(OEM)]
                restore = "    const/4 v5, " + ("-0x1" if role == "aa-clear" else "0x0")
                self.assertTrue(branch.rstrip().endswith(restore))
                self.assertIn("\n    :danpung_tbt_done\n" + restore, text)
                if role != "cp":
                    self.assertIn("if-gez v5, :danpung_tbt_confirmable", branch)
                    self.assertIn("->unconfirmed(Ljava/lang/Object;)V\n    return-void", branch)
                    self.assertLess(branch.index("->unconfirmed"), branch.index("\n    :danpung_tbt_confirmable"))
                else:
                    self.assertNotIn("->unconfirmed", branch)
                    self.assertIn("if-ltz v5, :danpung_tbt_done", branch)
                if role == "aa-clear":
                    self.assertIn("if-lez v5, :danpung_tbt_done", branch)
                    continue
                self.assertIn("if-eqz v5, :danpung_tbt_sent", branch)
                success = text.split("\n    :danpung_tbt_sent\n", 1)[1].split("\n    :danpung_tbt_done\n")[0]
                if role == "aa":
                    self.assertLess(success.index("->mainSent("), success.index("->barAa(II)V"))
                    self.assertEqual(text.count("->barAa("), 1)
                else:
                    self.assertLess(success.index("->sent("), success.index("->routeWritten("))
                    self.assertLess(success.index("->routeWritten("), success.index("->barCp(II)V"))
                    self.assertEqual(text.count("->barCp("), 1)
                    self.assertLess(text.index("\n    :danpung_tbt_done\n"), text.index("->rawDistance()F"))
                    self.assertLess(text.index("->rawDistance()F"), text.index("->rawUnit()I"))

    def test_drift_cannot_redirect_unknown_or_duplicate_a_call(self):
        for role in ("aa", "aa-clear", "cp"):
            body = fixture(role)
            for broken in (body + OEM, body.replace(OEM, ""), _route_primary_tbt(body, role)):
                with self.assertRaises(RuntimeError):
                    _route_primary_tbt(broken, role)
        for role, token in (("cp", "->routeWritten("), ("cp", "->sent("), ("aa", "->mainSent(")):
            with self.assertRaises(RuntimeError):
                _route_primary_tbt(fixture(role).replace(token, "->missing("), role)


# The socket pair belongs to DCore. This fixture never accesses a vehicle
# service. A split HELLO holds the child in startup until the test releases it.
FAKE_PRIMARY = r"""
import os, struct, sys, time, zlib
from pathlib import Path
root = Path(os.environ["DANPUNG_ROOT"])
mode = os.environ["TBT_SCENARIO"]
def trace(seq, stage):
    with (root / "trace").open("a") as out:
        print(seq, stage, file=out)
hello = struct.pack("<4sBBHII", b"DTB1", 0, 0, 0, 0, 319)
os.write(1, hello[:7])
trace(0, "partial")
while not (root / "release").exists():
    time.sleep(.002)
os.write(1, hello[7:])
trace(0, "ready")
for seq in range(1, 5):
    req = sys.stdin.buffer.read(52)
    if not req:
        break
    assert req[:16] == struct.pack("<4sBBHII", b"DTB1", 1, 0, 36, seq, 0)
    body = req[16:]
    kind = "turn" if any(body[:4]) else "clear"
    trace(seq, "received")
    if seq == 3 and mode == "before":
        time.sleep(1)
    trace(seq, kind)
    if seq == 3 and mode == "calling":
        time.sleep(1)
    trace(seq, "returned")
    if seq == 3 and mode == "reply":
        time.sleep(1)
    if seq == 3 and mode == "close":
        break
    ticket = seq - 1 if seq == 3 and mode == "old" else seq
    reply = struct.pack("<4sBBHIII", b"DTB1", 129, 0, 4, ticket, 319, zlib.crc32(body))
    if seq == 3 and mode == "partial":
        os.write(1, reply[:10])
        break
    os.write(1, reply)
"""


@unittest.skipUnless(sys.platform.startswith("linux"), "DCore uses Linux abstract sockets")
class TbtPrimaryTransportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if os.environ.get("DANPUNG_DCORE_BIN"):
            from tests.core.test_dpctl_parity import binaries
            cls.daemon = list(binaries())
        else:
            build = tempfile.TemporaryDirectory(prefix="primary-host-")
            cls.addClassCleanup(build.cleanup)
            subprocess.run(["cargo", "build", "--offline", "--locked", "-p", "d-core", "--manifest-path",
                            ROOT / "src/d-native/Cargo.toml", "--target-dir", build.name], check=True, timeout=180)
            cls.daemon = [Path(build.name) / "debug/DCore"]

    def exercise(self, mode, ack_bytes, *, resume=False, power_gap=False):
        from tests.climate.test_dcore_climate import CP, ClimateDaemonTest, identity
        from tests.core.test_dtbt_binder import TURN

        fixture = ClimateDaemonTest()
        fixture.setUp()
        try:
            fixture.private_runtime(launch=False)
            fixture.env["TBT_SCENARIO"] = mode
            (fixture.props / "ro.build.product").write_text("NEEV.KOR.0000.V040.001.261103")
            identity(fixture.proc, os.getppid(), "zygote", 1)
            identity(fixture.proc, os.getpid(), CP, os.getppid())
            root = fixture.root
            child = root / "system/bin/app_process"
            primary = shlex.join([sys.executable, "-I", "-B", "-c", FAKE_PRIMARY])
            child.write_text('#!/bin/sh\nif [ "$2" = "--nice-name=DTbtPrimary" ]; then exec '
                             + primary + "; fi\n" + child.read_text())
            (root / "data/nemesis/apps/danpung/dp-manager/DTbtBinder.jar").touch(mode=0o644)
            session = root / "data/nemesis/danpung-log/session"
            session.parent.mkdir(parents=True, exist_ok=True)
            session.write_text("test")
            target = "\0danpung.tbt.primary.v1." + fixture.suffix
            trace = root / "trace"

            def request(body=None, *, next_cycle=None):
                with socket.socket(socket.AF_UNIX) as sock:
                    # The release is causally after this EOF. No timing assertion
                    # depends on a busy host waking a Python process within 25 ms.
                    sock.settimeout(2)
                    if sock.connect_ex(target) != 0:
                        return None
                    hello = sock.recv(4, socket.MSG_WAITALL)
                    if body is None:
                        self.assertEqual(hello, b"")
                        return "local"
                    self.assertEqual(hello, b"DTR1")
                    if next_cycle is not None:
                        # Keep the packet incomplete until the next ACC generation
                        # is visible. No sleep or second writer is involved.
                        sock.sendall(b"DTP1" + body[:8])
                        next_cycle.replace(fixture.props / "sys.danpung.accgen")
                        sock.sendall(body[8:])
                    else:
                        sock.sendall(b"DTP1" + body)
                    return sock.recv(1)

            process = subprocess.Popen([*self.daemon, "climate"], env=fixture.env)
            fixture.addCleanup(fixture.stop_daemon, process)
            fixture.until(request)
            fixture.until(lambda: trace.exists() and "0 partial" in trace.read_text())
            self.assertEqual(request(), "local")
            self.assertEqual(trace.read_text().splitlines(), ["0 partial"])
            (root / "release").touch()
            fixture.until(lambda: "0 ready" in trace.read_text())
            turn = TURN.pack(13, 0, 240.0, 29.0, 0, 0, 0, 10, 0)
            clear = TURN.pack(0, 0, 0, 0, -1, 0, 0, 0, -1)
            if power_gap:
                for generation, payload in enumerate((turn, clear), 1):
                    cycle = fixture.props / "next-cycle"
                    cycle.write_text(str(generation))
                    self.assertEqual(request(payload, next_cycle=cycle), b"\x04")
                self.assertEqual(trace.read_text().splitlines(), ["0 partial", "0 ready"])
            self.assertEqual(request(turn), b"\x00")
            self.assertEqual(request(clear), b"\x00")
            self.assertEqual(request(turn), b"\x03")
            self.assertEqual(request(), "local")
            file = fixture.ctrl / "d_tbt.primary"
            fields = fixture.until(lambda: (v if len(v := file.read_text().split()) == 19 else None))
            self.assertEqual(fields[3], "2" if power_gap else "0")  # refused before submission
            self.assertEqual(fields[8], "1")  # unknown
            self.assertEqual(fields[-3:], ["3", str(ack_bytes), "1"])
            calls = [row for row in trace.read_text().splitlines() if row.endswith((" turn", " clear"))]
            self.assertEqual(calls, ["1 turn", "2 clear"] + ([] if mode == "before" else ["3 turn"]))
            if resume:
                # The primary child/worker may retire while logd keeps the same
                # manual recording. A client must always issue a new request.
                power = fixture.props / "sys.danpung.accstop"

                def park():
                    power.write_text("1")
                    fixture.until(lambda: "@" + target[1:] not in Path("/proc/net/unix").read_text(errors="replace"))

                def next_clear():
                    ready = trace.read_text().count("0 ready")
                    power.write_text("0")
                    fixture.until(request)
                    fixture.until(lambda: trace.read_text().count("0 ready") == ready + 1)
                    self.assertEqual(request(clear), b"\x00")

                park()
                next_clear()
                park()
                fixture.stop_daemon(process)
                resumed = file.read_text().split()
                self.assertEqual(resumed[0], fields[0])
                self.assertEqual((resumed[5], resumed[8]), ("3", "1"))
                self.assertEqual(resumed[11:], fields[11:])

                # A full daemon restart must not lose the receipt either.
                second = subprocess.Popen([*self.daemon, "climate"], env=fixture.env)
                fixture.addCleanup(fixture.stop_daemon, second)
                next_clear()
                park()
                fixture.until(lambda: file.read_text().split()[5] == "4")
                self.assertEqual(file.read_text().split()[11:], fields[11:])
                session.write_text("new manual session")
                next_clear()
                park()
                fixture.stop_daemon(second)
                current = file.read_text().split()
                self.assertNotEqual(current[0], fields[0])
                self.assertEqual((current[5], current[8], len(current)), ("1", "0", 11))
                actual = [row for row in trace.read_text().splitlines() if row.endswith((" turn", " clear"))]
                self.assertEqual(actual, calls + ["1 clear"] * 3)
        finally:
            fixture.doCleanups()

    def test_power_cycle_cancels_only_the_unsubmitted_turn_and_clear(self):
        self.exercise("partial", 10, power_gap=True)

    def test_recording_continues_after_acc_and_worker_restart(self):
        self.exercise("partial", 10, resume=True)

    def test_cold_fallback_and_one_submission_through_child_faults(self):
        for mode, count in (("before", 0), ("calling", 0), ("reply", 0), ("close", 0),
                            ("partial", 10), ("old", 20)):
            with self.subTest(mode=mode):
                self.exercise(mode, count)


if __name__ == "__main__":
    unittest.main()
