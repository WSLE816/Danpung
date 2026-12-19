# SPDX-License-Identifier: GPL-3.0-or-later
"""Compare the offline checker to the exact Rust parser compiled into DCore."""
from pathlib import Path
import importlib.util
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("guidance_filter", ROOT / "tools/guidance_filter.py")
tool = importlib.util.module_from_spec(spec)
spec.loader.exec_module(tool)
RUST = ROOT / "src/d-native/crates/d-core/src/ctl/settings/nav/preset.rs"
A, B = [(tool.PRESETS / f"preset-{i}.toml").read_bytes() for i in (1, 2)]


def cases():
    yield from [A, B, A.replace(b"\n", b"\r\n"), B.rstrip(), b"", b"\xff",
                b"\xef\xbb\xbf" + A, B + b"\0", B + b"\r", B + b"\x7f", B + b"[]\n"]
    for n in (8192, 8193):
        yield B + b"#" + b"z" * (n - 1 - len(B))
    for old, new in [
        ("[gap]", "[gap]\n[gap]"), ("[gap]", "[missing]"), ("[gap]", "[ gap ]"),
        ("[gap]", "[gap]\ncommand = 1"), ("schema = 1", "schema = 2"),
        ("schema = 1", "schema = 1\nschema=1"), ('"aa"', '"cp"'), ('"aa"', '"both"'),
        ("[icons]", "[icons]\nroundabout = 1"), ("max_s = 30", "max_s=31\nmax_s=30"),
        ("[lanes]\nmin_delta_m = -120\nmax_delta_m = 80", ""),
        ("min_delta_m = -120", ""), ("max_delta_m = 80", ""),
        ("max_s = 30", "max_s=61"), ("pair_ms = 1500", "pair_ms=3000\nhold_ms=2999"),
        ("hold_ms = 12000", "hold_ms = 1499"),
        ("pair_ms = 1500", "pair_ms = 1500 # x"),
        ("mode = \"bounded\"", "mode = 'bounded'"),
    ]:
        assert old.encode() in B
        yield B.replace(old.encode(), new.encode())
    legacy = b'[arrival]\nmode = "on_end"\nwithin_m = 30\nshow_ms = 15000\nblock_ms = 15500\n'
    for data in [legacy, legacy[:-8], legacy.replace(b"15500", b"14999"), legacy.replace(b"15000",b"12000")]:
        yield B + data
    # DCore accepts keys inside explicit tables only. Top-level dotted keys
    # must not be mistaken for an omitted optional [lanes] section.
    no_lanes = B.replace(b"[lanes]\nmin_delta_m = -120\nmax_delta_m = 80", b"")
    yield b"lanes.min_delta_m = -31\nlanes.max_delta_m = 61\n" + no_lanes
    yield b"lanes.min_delta_m = -31\n" + B
    yield b"name_change.mode = \"off\"\n" + B
    yield no_lanes.replace(b"[gap]\n", b"[gap]\nlanes.max_delta_m = 18\n")
    for token in ["true", "nan", "1_0", "+1", "-0", "1.0", "0x2", "01", "1e2",
                  "99999999999999999999", "[1]", '"45"', "", "30\r", "\t60", "1\t# xx"]:
        yield B.replace(b"max_s = 30", b"max_s = " + token.encode())
    for name in ["", "A", "글" * 40, "글" * 41, 'A # test', r'Q\"u\\ote', r'\u0041',
                 " Leading", "Tail ", "a\u200b", "a\u2028", "\u202e", "😀" * 40, "a\tb"]:
        yield B.replace(b'name = "' + tool.parse(B)["name"].encode() + b'"', ('name = "' + name + '"').encode())
    tunnel = b"\n[tunnel]\nmax_s = 120\nexit_s = 5\n"
    yield B + tunnel
    yield B + tunnel + tunnel
    for value in (b"0", b"1", b"530", b"600", b"601", b"-1"):
        yield B + tunnel.replace(b"120", value)
    for value in (b"0", b"1", b"10", b"11", b"-1"):
        yield B + tunnel.replace(b"= 5", b"= " + value)
    yield B + b"\n[tunnel]\nexit_s = 1\n"
    yield B + b"\n[tunnel]\nmax_s = 160\n"
    yield b"tunnel.exit_s = 0\n" + B
    # Mutate precisely one occurrence in its own section, including repeated 'mode' keys.
    for full, bounds in tool.FIELDS.items():
        table, key = full.split(".")
        base = B + tunnel if table == "tunnel" else B
        prefix, remainder = base.split(f"[{table}]\n".encode())
        body = remainder.splitlines(keepends=True)
        idx = next(i for i, line in enumerate(body) if line.startswith(key.encode() + b" ="))
        tokens = (list(map(str, [bounds[0]-1, bounds[0], bounds[1], bounds[1]+1]))
                  if isinstance(bounds[0], int) else [json.dumps(x) for x in (*bounds, "invalid")])
        for value in tokens:
            body[idx] = f"{key} = {value}\n".encode()
            yield prefix + f"[{table}]\n".encode() + b"".join(body)


class GuidanceFilterTest(unittest.TestCase):
    def test_optional_table_is_not_a_dotted_key_alias(self):
        no_lanes = B.replace(b"[lanes]\nmin_delta_m = -120\nmax_delta_m = 80", b"")
        self.assertEqual(tool.parse(no_lanes), tool.parse(B))
        explicit = no_lanes + b"\n[lanes]\nmin_delta_m = -31\nmax_delta_m = 61\n"
        self.assertEqual(tool.parse(explicit)["lanes.min_delta_m"], -31)
        with self.assertRaisesRegex(ValueError, "^unknown$"):
            tool.parse(b"lanes.min_delta_m = -31\nlanes.max_delta_m = 61\n" + no_lanes)

    def test_legacy_tunnel_is_validated_but_not_published(self):
        base = tool.vector(tool.parse(B))
        for limit, grace in [(0, 0), (120, 5), (180, 8), (600, 10)]:
            data = B + f"\n[tunnel]\nmax_s = {limit}\nexit_s = {grace}\n".encode()
            self.assertEqual(tool.vector(tool.parse(data)), base)
            self.assertNotIn("tunnel.max_s", tool.parse(data))

    def test_presets_and_cli(self):
        self.assertEqual(tool.vector(tool.parse(A)), "1,8,40,1000,100,2500,12000,2,600,1,-120,80,1")
        self.assertEqual(tool.vector(tool.parse(B)), "1,8,40,1000,100,1500,12000,1,30,1,-120,80,0")
        command = [sys.executable, "-X", "utf8", "-I", "-B", tool.__file__, "--json"]
        check = subprocess.run(command + ["--compare", str(tool.PRESETS / "preset-2.toml")],
                               capture_output=True, check=True)
        first, second = [json.loads(row) for row in check.stdout.splitlines()]
        self.assertEqual(second["changes"], {})
        self.assertEqual(set(first["changes"]), {"name_change.pair_ms", "gap.mode", "gap.max_s",
                                                "icons.fork"})
        result = subprocess.run(command + [str(ROOT / "AGENTS.md")], capture_output=True)
        self.assertEqual(result.returncode, 1)
        self.assertFalse(json.loads(result.stdout)["valid"])

    @unittest.skipUnless(shutil.which("rustc"), "rustc is required to compare DCore behavior")
    def test_dcore_agreement(self):
        with tempfile.TemporaryDirectory(prefix="nav-parity-") as d:
            work = Path(d)
            source = work / "check.rs"
            exe = work / ("check.exe" if os.name == "nt" else "check")
            source.write_text(f'#[path = r#"{RUST}"#] mod preset;\n' + r'''
fn main() {
    for path in std::env::args_os().skip(1) {
        let b = std::fs::read(path).unwrap();
        match std::str::from_utf8(&b).map_err(|_| "file").and_then(preset::Preset::parse) {
            Ok(p) => {
                let n = p.name.as_bytes().iter().map(|b| format!("{b:02x}")).collect::<String>();
                println!("ok {n} {}", p.vector());
                assert_eq!(preset::Preset::parse(&p.encode().unwrap()).unwrap(), p);
            }
            Err(field) => println!("bad {field}"),
        }
    }
}
''', encoding="utf-8")
            subprocess.run(["rustc", "--edition=2021", "-A", "dead_code", str(source), "-o", str(exe)],
                           cwd=work, check=True)
            files, expected = [], []
            for i, data in enumerate(cases()):
                path = work / str(i)
                path.write_bytes(data)
                files.append(path.name)
                try:
                    v = tool.parse(data)
                    expected.append(f"ok {v['name'].encode().hex()} {tool.vector(v)}")
                except ValueError as error:
                    expected.append(f"bad {error}")
            actual = subprocess.check_output([str(exe), *files], cwd=work).decode("ascii").splitlines()
            self.assertEqual(len(expected), len(actual))
            self.assertGreater(len(actual), 115)
            for i, (host, target) in enumerate(zip(expected, actual)):
                with self.subTest(case=i):
                    self.assertEqual(host, target)


if __name__ == "__main__":
    unittest.main()
