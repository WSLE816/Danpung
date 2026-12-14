# SPDX-License-Identifier: GPL-3.0-or-later
"""Porting suite entry point re-exporting Track C 0.9.7-r3 field diagnostics and Zero-PII QEMU regressions."""

from pathlib import Path
import os
import subprocess
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from tests.core import test_r3_field_diagnostics_and_pii as field  # noqa: E402


class R3FieldDiagnosticsAndPiiTest(field.R3FieldDiagnosticsAndPiiTest):
    def test_raw_aa_export_in_release_and_developer_mode(self):
        from tests.core.test_f10_logd_start_dropout_cgroup import raw_capture_lifecycle

        service = raw_capture_lifecycle(self, self.dcore, self.qemu)
        fixture = service.f
        logs = fixture.nemesis / "danpung-log"
        spool = logs / "spool/c000001"
        before = logs / "before"
        seg = logs / "seg/s000001"
        control = fixture.nemesis / "danpung-control"
        for directory in (spool, before, seg, control):
            directory.mkdir(parents=True, exist_ok=True)
        (fixture.app / "BUILD").write_text("fixture\n")
        (fixture.props / "persist.danpung.lane.log").write_text("0")
        (control / "dev.mode").write_text("v=1 build=old\n")
        (control / "aaraw.on").write_text("on\n")
        for directory, name in ((spool, "aa-raw.0.bin"), (before, "aa-raw.1.bin")):
            (directory / name).write_bytes(b"synthetic raw capture")
        for name in ("navlog.txt", "events.txt", "detail.txt"):
            (seg / name).write_text("fixture line\n")
        media = ("media v=2 src=2 raw_src=-1 changed=0 active=1 state=3 has_pos=1 dur_ok=1 "
                 "key_ms=-1 kind=2 why=18 input=0 auto=1 keys=0 titles=12 dir=2 phone_titles=7")
        header = "12-01 09:00:01.001 100 101 I DanpungMedia: "
        (seg / "detail.txt").write_text(header + media + "\n" + header + media.replace("titles=12", "titles=CANARY") + "\n")

        exported = fixture.collect(1)
        self.assertEqual(sorted((p.name, p.read_bytes()) for p in exported.rglob("aa-raw*.bin")),
                         [("aa-raw.0.bin", b"synthetic raw capture"), ("aa-raw.1.bin", b"synthetic raw capture")])
        for name in ("navlog.txt", "events.txt"):
            self.assertEqual((exported / "seg/s000001" / name).read_text(), "fixture line\n")
        lines = (exported / "seg/s000001/detail.txt").read_text().splitlines()
        self.assertEqual(lines, [header + media, "12-01 09:00:01.001 <WITHHELD>"])
        self.assertFalse(spool.exists())
        self.assertEqual(list(logs.rglob("aa-raw*.bin")), [])
        self.assertIn("unsaved=0", fixture.action("ui-state").stdout.splitlines())
        service.start("native")

        (control / "dev.mode").write_text("v=1 build=fixture\n")
        fresh = fixture.root / "data/data/com.google.android.projection.sink/files/danpung-aa-raw.0.bin"
        fresh.parent.mkdir(parents=True)
        fresh.write_bytes(b"fresh developer capture")
        exported = fixture.collect(2)
        self.assertEqual([p.read_bytes() for p in exported.rglob("aa-raw*.bin")], [b"fresh developer capture"])
        self.assertFalse(fresh.exists())
        self.assertEqual(list(logs.rglob("aa-raw*.bin")), [])


def load_tests(loader, tests, pattern):
    if os.name != "nt":
        return tests

    def wsl_suite():
        env = os.environ.copy()
        forwarding = [v for v in env.get("WSLENV", "").split(":") if v]
        for name in field.FORWARD_ENV:
            if name in env and not any(v.partition("/")[0] == name for v in forwarding):
                value = env[name]
                forwarding.append(name + ("/p" if ":" in value[1:3] or "\\" in value else ""))
        env["WSLENV"] = ":".join(forwarding)
        subprocess.run(
            ["wsl.exe", "--cd", str(ROOT), "--exec", "unshare", "-r", "env",
             "PYTHONDONTWRITEBYTECODE=1", "python3", "-I", "-B",
             str(Path(__file__).relative_to(ROOT).as_posix()), "-v"],
            check=True, timeout=300, env=env,
        )

    return unittest.TestSuite([unittest.FunctionTestCase(wsl_suite)])

if __name__ == "__main__":
    unittest.main()
