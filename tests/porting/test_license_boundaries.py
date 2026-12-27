# SPDX-License-Identifier: GPL-3.0-or-later
"""단풍의 GPL-3.0-only 번역 경계와 두 상류 고정 리비전을 검사한다."""

import csv
import difflib
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import tomllib
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[2]
DERIVED = ROOT / "third_party" / "diplay-derived"
NATIVE = ROOT / "src" / "d-native"
COLUMNS = (
    "dst_file", "diplay_path", "diplay_blob", "diplay_commit", "xcertplay_commit",
    "xcertplay_path", "diplay_delta_lines", "showcase_check", "date",
)
DIPLAY = "bf1238ee49dde1f23dd0b8ced1f46893107095f8"
XCERTPLAY = "1298fb35e29ee30e7bd849cb0e751b52aa22a13f"
SHOWCASE = "ce9d1d50758f67307deb3f00c901a8e82894930c"
UPSTREAM = "shared/src/{tree}/java/com/shilapi/xcertplay/airplay/{name}.kt"
SOURCES = {
    "crates/dcp-geometry/src/lib.rs": ("AirPlayDisplaySettings", "CarPlayDisplayScale"),
    "crates/dcp-geometry/tests/airplay_display_settings.rs": (
        "AirPlayDisplaySettingsTest", "CarPlayDisplayScaleTest",
    ),
    "crates/dcp-bplist/src/lib.rs": ("BplistCodec",),
    "crates/dcp-info/src/lib.rs": ("AirPlayInfoPlist",),
    "crates/dcp-diag/src/lib.rs": ("Tlv8Codec",),
}
AUTHORS = ("Copyright (C) shilapi (xcertplay)", "Copyright (C) shihabal3amri and DiPlay contributors")


def git(repo, *args):
    return subprocess.check_output(["git", "-C", str(repo), *args])


def carplay_refs():
    if supplied := os.environ.get("DANPUNG_CARPLAY_REFS"):
        return Path(supplied)
    if private := os.environ.get("DANPUNG_PRIVATE"):
        path = Path(private) / "refs" / "carplay"
        if path.is_dir():
            return path
    return None


def git_blob(data):
    return hashlib.sha1(b"blob " + str(len(data)).encode() + b"\0" + data).hexdigest()


def expected_paths():
    return {
        (dest, UPSTREAM.format(tree="test" if name.endswith("Test") else "main", name=name))
        for dest, names in SOURCES.items() for name in names
    }


def ledger():
    with (DERIVED / "PROVENANCE.tsv").open(encoding="utf-8", newline="") as stream:
        reader = csv.DictReader(stream, delimiter="\t")
        if tuple(reader.fieldnames or ()) != COLUMNS:
            raise ValueError("원장의 9개 열 이름 또는 순서가 다릅니다")
        return list(reader)


def delta(old, new):
    matcher = difflib.SequenceMatcher(None, old.splitlines(), new.splitlines(), autojunk=False)
    added = deleted = 0
    for op, a, b, c, d in matcher.get_opcodes():
        if op != "equal":
            added += d - c
            deleted += b - a
    return f"+{added}/-{deleted}"


def upstream_rows(refs):
    # 저장소 바깥의 비공개 원문은 읽기만 한다.
    inventory = git(refs / "showcase", "ls-tree", "-r", "-z", SHOWCASE)
    showcase_blobs = set()
    showcase_paths = set()
    for entry in inventory.split(b"\0"):
        if entry:
            meta, path = entry.split(b"\t", 1)
            showcase_blobs.add(meta.split()[-1].decode())
            showcase_paths.add(path.decode())
    for dest, path in sorted(expected_paths()):
        dp = git(refs / "DiPlay", "show", f"{DIPLAY}:{path}")
        xc = git(refs / "xcertplay", "show", f"{XCERTPLAY}:{path}")
        dp_blob = git_blob(dp)
        if (dp_blob in showcase_blobs or git_blob(xc) in showcase_blobs or path in showcase_paths
                or b"showcase" in dp.lower() or b"showcase" in xc.lower()):
            raise ValueError(f"Showcase 경계 확인 필요: {path}")
        expected_date = "2026-12-10" if dest == "crates/dcp-bplist/src/lib.rs" else "2026-12-06"
        yield dict(zip(COLUMNS, (
            dest, path, dp_blob, DIPLAY, XCERTPLAY, path, delta(xc, dp), "0", expected_date,
        )))


def manifest(path):
    return tomllib.loads(path.read_text(encoding="utf-8"))


def dependency_paths(doc):
    """이름 변경과 타깃별 의존성까지 실제 Cargo의 path 간선을 따른다."""
    sections = [doc, *doc.get("target", {}).values()]
    for section in sections:
        for kind in ("dependencies", "build-dependencies", "dev-dependencies"):
            yield from section.get(kind, {}).items()


class LicenseBoundaries(unittest.TestCase):
    def test_gpl_and_combined_distribution_notices(self):
        license_text = (DERIVED / "LICENSE").read_bytes()
        self.assertEqual(git_blob(license_text), "f288702d2fa16d3cdf0035b15a9fcbc552cd88e7")
        about = ROOT / "toolchain/manager/app/src/kr/danpung/manager/About.java"
        notices = (ROOT / "NOTICE.md", ROOT / "THIRD_PARTY.md", about)
        for path in (*notices, DERIVED / "NOTICE.md"):
            text = path.read_text(encoding="utf-8")
            with self.subTest(path=path):
                self.assertRegex(text, r"libDCarPlay\.so[^\n]+설치 USB ZIP 전체의 실효 배포 조건은 GPL-3\.0-only")
                if path in notices:
                    for credit in ("shilapi", "xcertplay", "shihabal3amri", "DiPlay", "제7조 (b)",
                                   "Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)"):
                        self.assertIn(credit, text)
                    self.assertRegex(text, r"src/d-native/[^\n]+GPL-3\.0-or-later")
                    self.assertIn("third_party/diplay-derived/", text)
        notice = (ROOT / "NOTICE.md").read_text(encoding="utf-8")
        aa = next(line for line in notice.splitlines() if "`[patch.1]`" in line)
        for required in ("Open-HMG", "AGPL-3.0", "projection.tbt", "libautoreceiver_infobank.so",
                         "libDAA.so", "별도 파일", "GPL-3.0-or-later", "Micro-ABI v2", "0바이트"):
            self.assertIn(required, aa)
        self.assertIn("Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)", notice)
        # 0.9.7-r3: 설치 USB ZIP에서 source/ 트리를 배제하고 공개 저장소(동일 버전·커밋)로 대응 소스를 제공한다.
        for path in notices:
            text = path.read_text(encoding="utf-8")
            with self.subTest(r3_notice=path):
                if path == about:
                    release = json.loads((ROOT / "toolchain/manager/release.json").read_bytes())
                    self.assertIn(f'static final String VERSION = "{release["versionName"]}";', text)
                    self.assertIn(f'static final int VERSION_CODE = {release["versionCode"]};', text)
                    self.assertIn('final String LICENCE = t("단풍 ", "Danpung ") + VERSION + ', text)
                    self.assertIn("complete corresponding source", text)
                    self.assertIn("WITHOUT ANY WARRANTY", text)
                    self.assertIn("complete USB installer ZIP are distributed under GPL-3.0-only", text)
                else:
                    # 버전 번호를 적지 않고 받은 ZIP과 같은 버전·커밋을 가리켜야 새 버전마다 낡지 않는다.
                    offer = next(line for line in text.splitlines() if "단풍 공개 저장소(동일 버전·커밋)" in line)
                    self.assertRegex(offer, r"^설치 USB ZIP.+`source/` 트리를 동봉하지 않으며.+전체 대응 소스는 단풍 공개 저장소\(동일 버전·커밋\)에서 제공한다\.")
                    self.assertNotRegex(offer, r"\d+\.\d+\.\d+-r\d")
                self.assertNotIn("0.9.7-r2", text)
                self.assertIn("단풍 공개 저장소(동일 버전·커밋)", text)
                self.assertIn("전체 대응 소스", text)
                for removed in ("source/native-porter/", "source/d-native/", "source/SOURCES.sha256"):
                    self.assertNotIn(removed, text)
        import sys
        if str(ROOT / "tools") not in sys.path:
            sys.path.insert(0, str(ROOT / "tools"))
        import package_format as fmt
        self.assertEqual(fmt.OUTER_INSTALL_MEMBERS, frozenset({"NEMESIS.data", "packages/danpung.zip", "BUILD_RECEIPT.json"}))
        fmt.verify_no_outer_sources({k: b"" for k in fmt.OUTER_INSTALL_MEMBERS})
        with self.assertRaises(SystemExit):
            fmt.verify_no_outer_sources({"NEMESIS.data": b"", "source/SOURCES.sha256": b""})

    def test_all_derived_sources_are_attributed(self):
        actual = {p.relative_to(DERIVED).as_posix() for p in (DERIVED / "crates").rglob("*.rs")}
        self.assertEqual(actual, set(SOURCES))
        rows = ledger()
        self.assertEqual(len(rows), len(expected_paths()))
        self.assertEqual({(r["dst_file"], r["diplay_path"]) for r in rows}, expected_paths())
        for row in rows:
            self.assertEqual(row["xcertplay_path"], row["diplay_path"])
            self.assertEqual((row["diplay_commit"], row["xcertplay_commit"]), (DIPLAY, XCERTPLAY))
            self.assertRegex(row["diplay_blob"], r"^[a-f0-9]{40}$")
            self.assertRegex(row["diplay_delta_lines"], r"^\+\d+/-\d+$")
            self.assertEqual(row["showcase_check"], "0")
            self.assertRegex(row["date"], r"^\d{4}-\d{2}-\d{2}$")
            header = (DERIVED / row["dst_file"]).read_text(encoding="utf-8").splitlines()[:4]
            self.assertEqual(header[:3], [
                "// SPDX-License-Identifier: GPL-3.0-only", *(f"// {author}" for author in AUTHORS),
            ])
            self.assertIn(row["date"], header[3])

    def test_crate_link_boundaries(self):
        workspace_deps = manifest(NATIVE / "Cargo.toml").get("workspace", {}).get("dependencies", {})
        derived = (DERIVED / "crates").resolve()
        paths = list((NATIVE / "crates").glob("*/Cargo.toml"))
        self.assertTrue(paths)
        for cargo in sorted(derived.glob("*/Cargo.toml")):
            data = manifest(cargo)
            self.assertEqual(data["package"]["license"], "GPL-3.0-only")
            self.assertEqual((cargo.parent / data["package"]["workspace"]).resolve(), NATIVE)
            self.assertIn("#![no_std]", (cargo.parent / "src" / "lib.rs").read_text(encoding="utf-8"))
            self.assertEqual((cargo.parent / data["dependencies"]["d-kitkat-rt"]["path"]).resolve(),
                             NATIVE / "crates" / "d-kitkat-rt")
            for name, spec in dependency_paths(data):
                self.assertIsInstance(spec, dict, f"{cargo.parent.name}: {name}")
                self.assertIn("path", spec, f"{cargo.parent.name}: {name}")
                target = (cargo.parent / spec["path"]).resolve()
                self.assertTrue(target.is_relative_to(derived) or target == NATIVE / "crates/d-kitkat-rt",
                                f"{cargo.parent.name}: {name}")
        danpung_cp = NATIVE / "crates/d-danpung-cp"
        for rs in (*derived.rglob("*.rs"), *danpung_cp.rglob("*.rs")):
            code = rs.read_text(encoding="utf-8")
            self.assertIsNone(re.search(r"\bextern\s+crate\s+alloc\b|\balloc\s*::", code), rs)
        carplay = NATIVE / "crates/d-carplay/Cargo.toml"
        combined = {derived / name / "Cargo.toml" for name in
                    ("dcp-bplist", "dcp-info", "dcp-geometry", "dcp-diag")}
        for target in (*combined, danpung_cp / "Cargo.toml"):
            dep = manifest(carplay)["dependencies"][target.parent.name]
            self.assertFalse(dep.get("optional", False))
            self.assertEqual((carplay.parent / dep["path"]).resolve(), target.parent)
        workspace_toml = manifest(NATIVE / "Cargo.toml")
        self.assertIn("crates/d-danpung-cp", workspace_toml["workspace"]["members"])
        cp_pkg_license = manifest(danpung_cp / "Cargo.toml")["package"]["license"]
        if isinstance(cp_pkg_license, dict) and cp_pkg_license.get("workspace"):
            cp_pkg_license = workspace_toml["workspace"]["package"]["license"]
        self.assertEqual(cp_pkg_license, "GPL-3.0-or-later")
        danpung_cp_source = (danpung_cp / "src/lib.rs").read_text(encoding="utf-8").splitlines()
        self.assertIn("// SPDX-License-Identifier: GPL-3.0-or-later", danpung_cp_source)
        self.assertIn("// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)", danpung_cp_source)
        self.assertIn("#![no_std]", danpung_cp_source)
        # 간접 경로까지 따라가 DiPlay 결합을 d-carplay 한 제품에 한정한다.
        for cargo in paths:
            seen, pending = set(), [cargo]
            while pending:
                current = pending.pop()
                if current in seen:
                    continue
                seen.add(current)
                for name, spec in dependency_paths(manifest(current)):
                    if not isinstance(spec, dict):
                        continue
                    base = current.parent
                    if spec.get("workspace"):
                        spec = workspace_deps[name]
                        base = NATIVE
                    if isinstance(spec, dict) and "path" in spec:
                        target = (base / spec["path"] / "Cargo.toml").resolve()
                        pending.append(target)
            self.assertEqual({p for p in seen if p.is_relative_to(derived)},
                             combined if cargo == carplay else set(), cargo.parent.name)

    def test_pinned_sources_when_available(self):
        refs = carplay_refs()
        if refs is None:
            self.skipTest("고정 리비전 재대조에는 DANPUNG_CARPLAY_REFS 또는 DANPUNG_PRIVATE가 필요합니다")
        self.assertEqual(ledger(), list(upstream_rows(refs)))
        self.assertEqual((DERIVED / "LICENSE").read_bytes(), git(refs / "DiPlay", "show", f"{DIPLAY}:LICENSE"))

    def test_explicit_ref_root_overrides_vault(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(os, "environ", {}):
            private = Path(tmp)
            refs = private / "refs" / "carplay"
            refs.mkdir(parents=True)
            os.environ["DANPUNG_PRIVATE"] = str(private)
            self.assertEqual(carplay_refs(), refs)
            example = Path("E:/work/sample-repo/.git/worktrees/wt-alpha")
            os.environ["DANPUNG_CARPLAY_REFS"] = str(example)
            self.assertEqual(carplay_refs(), example)


if __name__ == "__main__":
    unittest.main()
