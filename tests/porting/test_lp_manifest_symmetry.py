# SPDX-License-Identifier: GPL-3.0-or-later
"""lp_manifest.rs 단위 시험 벡터를 tools/package_format.py에 그대로 넣고, 같은 벡터의 Rust 시험도 호스트에서 돌려
슬롯·외부 표 판정 대칭을 양쪽에서 확인한다."""
import hashlib
import os
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import package_format as fmt  # noqa: E402

NATIVE = ROOT / "src/kr-livepatch/native"
SOURCE = NATIVE / "lp_manifest.rs"
RUST_TESTS = ("slot_vectors_match_host_validator", "table_vectors_match_host_validator",
              "carriage_return_and_signed_row_count_are_rejected_with_reason")
ESCAPE = re.compile(r"\\(?:x([0-9a-fA-F]{2})|u\{([0-9a-fA-F]{1,6})\}|(.))", re.S)
SIMPLE = {"n": "\n", "r": "\r", "t": "\t", "0": "\0", "\\": "\\", '"': '"', "'": "'"}
PLACEHOLDERS = (("@D", "0123456789abcdef" * 4), ("@U", "0123456789ABCDEF" * 4), ("@L", "x" * 96))


def rust_literal(body):
    def unescape(match):
        if match[1]:
            return chr(int(match[1], 16))
        if match[2]:
            return chr(int(match[2], 16))
        return SIMPLE[match[3]]
    return ESCAPE.sub(unescape, body)


def vectors(name):
    source = SOURCE.read_text(encoding="utf-8")
    block = re.search(rf"const {name}: &\[\(bool, &str\)\] = &\[(.*?)\n    \];", source, re.S)
    if block is None:
        raise AssertionError(f"{name} 벡터 표 없음")
    rows = re.findall(r'\((true|false), "((?:[^"\\]|\\.)*)"\),', block[1])
    if len(rows) != block[1].count("(true, ") + block[1].count("(false, "):
        raise AssertionError(f"{name} 벡터 해석 누락")
    return [(flag == "true", rust_literal(body)) for flag, body in rows]


def expand(text):
    for token, value in PLACEHOLDERS:
        text = text.replace(token, value)
    return text


def stamped(text):
    payload = fmt.LP_MANIFEST_SENTINEL + text.encode("utf-8")
    return payload + b"\0" * (fmt.LP_MANIFEST_SLOT_SIZE - len(payload))


def host_accepts(check, *args):
    """호스트 거부는 오직 fail()의 SystemExit만 허용한다(미처리 ValueError 등은 즉시 실패)."""
    try:
        check(*args)
    except SystemExit:
        return False
    return True


def find_cargo():
    """PATH에서 먼저 찾고, 없으면 ~/.cargo/bin과 ~/.cache/danpung/rust-*/bin에서 호스트 cargo를 탐색한다."""
    found = shutil.which("cargo")
    if found:
        return Path(found)
    exe = "cargo.exe" if os.name == "nt" else "cargo"
    home = Path.home()
    candidates = [home / ".cargo" / "bin" / exe]
    cache_root = home / ".cache" / "danpung"
    if cache_root.is_dir():
        candidates.extend(sorted((p / "bin" / exe for p in cache_root.glob("rust-*")), reverse=True))
    for path in candidates:
        if path.is_file() and os.access(path, os.X_OK):
            return path
    return None


def rust_host_crate(directory, native=NATIVE):
    """lp-danpung·lp-native-porter와 같은 #[path] 방식으로 두 모듈만 담은 의존성 없는 호스트 라이브러리."""
    root = Path(directory)
    (root / "src").mkdir()
    manifest = ['[package]', 'name = "lp-manifest-host-test"', 'version = "0.0.0"', 'edition = "2021"',
                'publish = false', '', '[workspace]', '']
    (root / "Cargo.toml").write_text("\n".join(manifest), encoding="utf-8", newline="\n")
    lib = []
    for name in ("assembly_slots", "lp_manifest"):
        path = (native / f"{name}.rs").resolve().as_posix()
        lib += [f'#[path = "{path}"]', "#[allow(dead_code)]", f"mod {name};"]
    (root / "src/lib.rs").write_text("\n".join(lib + [""]), encoding="utf-8", newline="\n")
    return root


def find_zig():
    """Linux 호스트에 시스템 cc가 없을 때 링크에 쓸 zig 실행 파일을 PATH 및 ~/.cache/danpung/zig에서 찾는다."""
    found = shutil.which("zig")
    if found:
        return Path(found)
    zig_root = Path.home() / ".cache" / "danpung" / "zig"
    if zig_root.is_dir():
        for path in sorted(zig_root.glob("*/zig"), reverse=True):
            if path.is_file() and os.access(path, os.X_OK):
                return path
    return None


def run_rust_tests(native=NATIVE):
    """cargo test 결과 (returncode, 출력). cargo나 호스트 링커가 없으면 None."""
    cargo = find_cargo()
    if cargo is None:
        return None
    with tempfile.TemporaryDirectory(prefix="dp-lp-manifest-") as directory:
        crate = rust_host_crate(directory, native)
        path_entries = [str(cargo.parent)]
        env = dict(
            os.environ,
            CARGO_TARGET_DIR=str(Path(tempfile.gettempdir()) / "dp-lp-manifest-host-target"),
        )
        if platform.system() == "Linux" and not shutil.which("cc"):
            zig = find_zig()
            if zig is not None:
                host_bin = Path(directory) / "host-bin"
                host_bin.mkdir()
                linker = host_bin / "cc"
                linker.write_text(
                    '#!/bin/sh\nexec "$DANPUNG_HOST_ZIG" cc -target "$DANPUNG_HOST_TARGET" "$@"\n',
                    encoding="ascii",
                    newline="\n",
                )
                linker.chmod(0o755)
                path_entries.append(str(host_bin))
                env["DANPUNG_HOST_ZIG"] = str(zig)
                env["DANPUNG_HOST_TARGET"] = platform.machine() + "-linux-gnu.2.31"
                zig_global = Path.home() / ".cache" / "danpung" / "zig" / "global"
                if zig_global.is_dir():
                    env.setdefault("ZIG_GLOBAL_CACHE_DIR", str(zig_global))
                env.setdefault("ZIG_LOCAL_CACHE_DIR", str(Path(directory) / "zig-local"))
        old_path = os.environ.get("PATH", "")
        if old_path:
            path_entries.append(old_path)
        env["PATH"] = os.pathsep.join(path_entries)
        rustc = cargo.with_name("rustc.exe" if os.name == "nt" else "rustc")
        if rustc.is_file() and os.access(rustc, os.X_OK):
            env.setdefault("RUSTC", str(rustc))
        proc = subprocess.run([str(cargo), "test", "--offline", "--manifest-path", str(crate / "Cargo.toml"),
                               "--", "--test-threads=1"], capture_output=True, text=True, encoding="utf-8",
                              errors="replace", env=env, timeout=600)
    output = proc.stdout + proc.stderr
    if proc.returncode and re.search(r"linker `[^`]+` not found", output):
        return None
    return proc.returncode, output


class LpManifestSymmetry(unittest.TestCase):
    def test_slot_vectors(self):
        cases = vectors("SLOT_VECTORS")
        self.assertGreaterEqual(len(cases), 20)
        self.assertTrue(any("\r" in text for _, text in cases))
        for accepted, text in cases:
            with self.subTest(text=text):
                raw = stamped(expand(text))
                self.assertEqual(host_accepts(fmt.parse_lp_slot, raw, "danpung"), accepted)

    def test_keyless_and_malformed_slot_lines_raise_system_exit_not_value_error(self):
        """'='가 없는 손상 슬롯 줄과 초대형 행 수는 미처리 ValueError가 아니라 fail()의 SystemExit로 거부한다."""
        digest = "0123456789abcdef" * 4
        malformed_slots = [
            f"build=b1\nversion\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256={digest}\n",
            f"build=b1\nversion=v1\nrole\ntable=files/lp/manifest-dex.txt\ntable_sha256={digest}\n",
            f"build=b1\nversion=v1\nrole=danpung\ntable\ntable_sha256={digest}\n",
            "build=b1\nversion=v1\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256\n",
            f"build=b1\n\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256={digest}\n",
            f"build=b1\nbroken\nrole=danpung\ntable=files/lp/manifest-dex.txt\ntable_sha256={digest}\n",
        ]
        for text in malformed_slots:
            with self.subTest(text=text):
                with self.assertRaises(SystemExit) as cm:
                    fmt.parse_lp_slot(stamped(text), "danpung")
                self.assertIn("package_format:", str(cm.exception))
        tool, table = fmt.LP_ROLES["danpung"]
        huge_rows = f"lp-table=2\nrole=danpung\nbuild=b1\nversion=v1\nrows={'9' * 5000}\n".encode("utf-8")
        slot = ("build=b1\nversion=v1\nrole=danpung\ntable=" + table +
                "\ntable_sha256=" + hashlib.sha256(huge_rows).hexdigest() + "\n")
        with self.assertRaises(SystemExit) as cm:
            fmt.lp_table({tool: stamped(slot), table: huge_rows}, "danpung")
        self.assertIn("package_format:", str(cm.exception))

    def test_table_vectors(self):
        cases = vectors("TABLE_VECTORS")
        self.assertGreaterEqual(len(cases), 15)
        self.assertTrue(any("rows=+" in text for _, text in cases))
        tool, table = fmt.LP_ROLES["danpung"]
        for accepted, text in cases:
            with self.subTest(text=text):
                data = expand(text).encode("utf-8")
                slot = ("build=b1\nversion=v1\nrole=danpung\ntable=" + table +
                        "\ntable_sha256=" + hashlib.sha256(data).hexdigest() + "\n")
                members = {tool: stamped(slot), table: data}
                self.assertEqual(host_accepts(fmt.lp_table, members, "danpung"), accepted)

    def test_rust_rules_name_the_host_alphabet(self):
        source = SOURCE.read_text(encoding="utf-8")
        self.assertIn("b == b'\\n' || b.is_ascii_graphic()", source)
        self.assertIn(".split('\\n')", source)
        self.assertNotIn(".lines()", source)
        # 도우미 본문뿐 아니라 load()가 실제로 부르는지까지 고정한다.
        body = source.split("pub fn load(", 1)[1].split("#[cfg(test)]", 1)[0]
        self.assertIn("if !slot_text.bytes().all(slot_byte_ok) {", body)
        self.assertIn('let count = row_count(field(lines.next(), "rows")?)?;', body)

    def test_rust_vectors_pass_on_host(self):
        """같은 벡터를 Rust load()에도 넣는다. Python 쪽만으로는 Rust 규칙 회귀를 잡지 못한다."""
        result = run_rust_tests()
        if result is None:
            self.skipTest("호스트 cargo 또는 링커가 없어 lp_manifest.rs Rust 시험을 건너뜁니다")
        code, output = result
        self.assertEqual(code, 0, output[-4000:])
        for name in RUST_TESTS:
            self.assertRegex(output, rf"test lp_manifest::tests::{name} \.\.\. ok", output[-4000:])


if __name__ == "__main__":
    unittest.main()
