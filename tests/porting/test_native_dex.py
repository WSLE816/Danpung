# SPDX-License-Identifier: GPL-3.0-or-later
"""Portable Native DEX package contract checks. Private inputs are not required."""
from __future__ import annotations
import io
from pathlib import Path
import tempfile
import unittest
import zipfile

from tools import package_format as fmt
from tools import cp_history_check as cp
from toolchain.dex_porter import patch_source as source


class NativePackageTest(unittest.TestCase):
    def trial(self):
        return dict(package_variant="native", build_tier="fast-test", native_test=True,
                    test_build=True, dex_engine="exec", host_os="linux", qemu_arm_verified=True,
                    native_rule_count=14, fast_delta_count=0, profile=fmt.OFFICIAL_PROFILES["neev"])

    def test_release_requires_full_native_scope_and_no_trial_metadata(self):
        release = self.trial()
        del release["test_build"], release["native_test"]
        release["build_tier"] = "official-release"
        self.assertTrue(fmt.native_receipt(release))
        self.assertFalse(fmt.native_test_receipt(release))
        line = f"{fmt.LABEL} variant=native tier=official-release".encode()
        fmt.validate_native_build(line, release["build_tier"])
        for field, value in (("native_test", False), ("test_build", False), ("native_release", True),
                             ("universal_test", True), ("vehicles", []), ("all_fast_test", False),
                             ("profile", "other"), ("host_os", "windows-native"), ("qemu_arm_verified", 1),
                             ("native_rule_count", 14.0), ("fast_delta_count", False), ("fast_delta_count", 41),
                             ("dex_engine", "dex"), ("package_variant", "universal"), ("build_tier", "fast-test")):
            with self.subTest(field=field), self.assertRaises(ValueError):
                fmt.native_receipt(dict(release, **{field: value}))
        for suffix in (b"native_test=0", b"native_release=1", b"tier=official-release", b"tier=fast-test",
                       b"test_build", b"universal_test=1", b"build_tier=official-release", b"variant=native"):
            for sep in (b" ", b"\n"):
                with self.subTest(suffix=suffix, sep=sep), self.assertRaises(ValueError):
                    fmt.validate_native_build(line + sep + suffix, release["build_tier"])

    def test_requires_explicit_marker_and_matching_receipt(self):
        good = self.trial()
        first = f"{fmt.LABEL} variant=native tier=fast-test native_test=1".encode()
        self.assertTrue(fmt.native_test_receipt(good))
        cp.check_universal_build(good, first)
        for changes in ({"native_test": 1}, {"native_test": False}, {"universal_test": True},
                        {"test_build": False}, {"dex_engine": "dex"}, {"all_fast_test": True},
                        {"vehicles": ["neev"]}, {"fast_delta_count": 7}, {"fast_delta_count": False},
                        {"native_rule_count": 7}, {"package_variant": "fast"}, {"host_os": "windows-native"},
                        {"build_tier": "official-release"}, {"qemu_arm_verified": False}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                cp.check_universal_build({**good, **changes}, first)
        for build in (first.replace(b" native_test", b"\nnative_test"),
                      first + b"\nvariant=fast", first + b" universal_test=1", first + b" native_test=1"):
            with self.subTest(build=build), self.assertRaises(ValueError):
                cp.check_universal_build(good, build)
        with self.assertRaises(ValueError):
            cp.check_universal_build({"package_variant": "fast"}, first)

    def test_elf_and_every_rule_are_bound(self):
        tool = fmt.DEX_NATIVE_TOOL
        elf = b"\x7fELF\x01\x01" + bytes(10) + b"\x02\x00\x28\x00" + bytes(32)
        plan = b"DNP1\x01\x00\x00\x00" + bytes(33)
        rows = "".join(f"{fmt.sha256(plan)}  {n}\n" for n in sorted(fmt.DEX_NATIVE_RULES)).encode()
        elf += f"DANPUNG-DNP1|{fmt.VERSION}|{fmt.sha256(rows)}".encode()
        members = {tool: elf, **{n: plan for n in fmt.DEX_NATIVE_RULES}}
        index = fmt.native_dex_index(members)
        self.assertEqual(len(index.splitlines()), 15)
        self.assertEqual(fmt.native_dex_index(dict(reversed(list(members.items())))), index)
        for name, content in members.items():
            with self.subTest(name=name):
                changed = members.copy()
                del changed[name]
                with self.assertRaises(SystemExit):
                    fmt.native_dex_index(changed)
                changed[name] = b"LPD1" + content
                with self.assertRaises(SystemExit):
                    fmt.native_dex_index(changed)
                changed[name] = content + b"x"
                if name == tool:
                    self.assertNotEqual(fmt.native_dex_index(changed), index)
                else:
                    with self.assertRaises(SystemExit):
                        fmt.native_dex_index(changed)
        members[fmt.DEX_NATIVE_INDEX] = index
        with zipfile.ZipFile(io.BytesIO(fmt.make_zip(members))) as z:
            self.assertEqual((z.getinfo(tool).external_attr >> 16) & 0o777, 0o755)
            for name in fmt.DEX_NATIVE_RULES:
                self.assertEqual((z.getinfo(name).external_attr >> 16) & 0o777, 0o644)
        sections = {f"patch.{i}": {"tool": tool} for i in range(5, 12)}
        self.assertEqual(fmt.check_d_naming(members, sections), [{"member": tool, "exception": "E-4"}])
        del sections["patch.5"]
        with self.assertRaises(SystemExit):
            fmt.check_d_naming(members, sections)

    def test_two_source_sets_and_no_fast_input(self):
        root = Path(__file__).resolve().parents[2]
        self.assertEqual(source.APPS, tuple(fmt.PORTER_APPS))
        for key in ("neev", "neev040"):
            directory = root / "profiles" / fmt.OFFICIAL_PROFILES[key] / "porter" / "delta"
            apps = {app: source.edits(directory / (app + ".delta")) for app in source.APPS}
            self.assertEqual(sum(len(row.get("K", ())) for classes in apps.values()
                                 for row in classes.values()), 210)
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder) / "example.delta"
            for blob in (b"LPD1\n", b"dey\n036\0", b"N Lfoo; 2\n", b"C Lfoo;\nK no()V\nE\n"):
                file.write_bytes(blob)
                with self.assertRaises((ValueError, StopIteration)):
                    source.edits(file)
        with self.assertRaises(ValueError):
            source.compile_rules(None, {"V040": None}, {"V040": None}, None, "", "")

    def test_edit_context_rejects_a_changed_constant(self):
        lines = [".method public example()V", ".registers 1", "#@0", "const/4 v0, 0x1",
                 "#@1", "return-void", ".end method"]
        canonical = [row for row, _ in source.canonical(lines)]
        shaped = source.fingerprint(canonical)
        body = [row for row in canonical if not row.startswith(".registers")]
        context = source.fingerprint(body)
        spec = (shaped, 1, [(2, 2, 0, len(body), context, ["const/4 v1, 0x0"])])
        patched = source.splice(lines, spec, "example")
        self.assertEqual(patched[1], ".registers 2")
        self.assertEqual(patched[2:7], [".line 1", "const/4 v0, 0x1", "const/4 v1, 0x0",
                                       ".line 2", "return-void"])
        with self.assertRaisesRegex(ValueError, "shape mismatch"):
            source.splice([s.replace("0x1", "0x2") for s in lines], spec, "example")
        spec[2][0] = (2, 2, 0, len(body), "00", [])
        with self.assertRaisesRegex(ValueError, "context mismatch"):
            source.splice(lines, spec, "example")


if __name__ == "__main__":
    unittest.main()
