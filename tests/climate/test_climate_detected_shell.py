#!/usr/bin/env python3
"""Host regression tests for 0.9.7-r3 runtime trampolines and DCore climate/tier/uninstall contracts.

Covers:
  1. Static KitKat mksh hygiene and trampoline delegation contracts on all 9 runtime .sh
     trampolines plus packaging/safemode/NEMESIS.sh, absence of the 5 retired auxiliary .sh
     scripts, and mksh -n syntax verification when mksh is available.
  2. DCore Rust source-level contracts for climate capability cache masking (EQUIPMENT_MASK
     4166736 / 0x3f9450, v=1 bit 4 & bit 10 stripping vs v=2 preservation, openat + NOFOLLOW
     symlink defense and 512-byte upper bound), strict (product, model) tier rules, and
     --update preservation vs full-uninstall removal of danpung-cpc.detected.
  3. Real DCore Rust unit test execution in /tmp (directly on Linux or via wsl.exe on Windows)
     using the pinned Rust 1.98.1 toolchain without creating target/ in the repository.
"""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
DCORE_SRC = ROOT / "src/d-native/crates/d-core/src"

EQUIPMENT_MASK = (1 << 4) | (1 << 6) | (1 << 10) | (1 << 12) | (127 << 15)  # 4166736 (0x3f9450)
V1_EQUIPMENT_MASK = EQUIPMENT_MASK & ~((1 << 4) | (1 << 10))  # 4165696

TRAMPOLINE_SPECS: tuple[tuple[str, str], ...] = (
    ("packaging/runtime/dp-manager/control.sh", 'exec /data/nemesis/apps/danpung/bin/DCore ctl "$@"'),
    ("packaging/runtime/dp-manager/climate.sh", 'exec /data/nemesis/apps/danpung/bin/DCore climate supervise "$@"'),
    ("packaging/runtime/dp-manager/logd.sh", 'exec /data/nemesis/apps/danpung/bin/DCore logd supervise "$@"'),
    ("packaging/runtime/dp-manager/native-health.sh", 'exec /data/nemesis/apps/danpung/bin/DCore health supervise "$@"'),
    ("packaging/runtime/dp-usbwifi/service.sh", 'exec /data/nemesis/apps/danpung/bin/DCore usbwifi "$@"'),
    ("packaging/runtime/scripts/pre.sh", 'exec ./bin/DCore hook pre "$@"'),
    ("packaging/runtime/scripts/post.sh", 'exec /data/nemesis/apps/danpung/bin/DCore hook post "$@"'),
    ("packaging/runtime/scripts/preun.sh", 'exec /data/nemesis/apps/danpung/bin/DCore hook preun "$@"'),
    ("packaging/runtime/scripts/postun.sh", 'exec /data/nemesis/apps/danpung/bin/DCore hook postun "$@"'),
)

SAFEMODE_SH = "packaging/safemode/NEMESIS.sh"

DELETED_AUX_SCRIPTS: tuple[str, ...] = (
    "common.sh",
    "settings.sh",
    "logfilter.sh",
    "detailfilter.sh",
    "pattern.sh",
)

DCORE_UNIT_TESTS: tuple[str, ...] = (
    "climate::domain::tests::scoped_seed_masks_v1_bits_and_keeps_known_steps",
    "hooks::uninstall::tests::queued_uninstall_preserves_only_exact_update",
    "hooks::uninstall::tests::update_preserves_device_state_and_removal_cleans_all_owned_properties",
)


def _to_wsl_path(path: Path) -> str:
    text = str(path.resolve())
    match = re.fullmatch(r"([A-Za-z]):[\\/](.*)", text)
    if match:
        return f"/mnt/{match.group(1).lower()}/" + match.group(2).replace("\\", "/")
    return subprocess.check_output(["wsl.exe", "-e", "wslpath", "-u", text], text=True).strip()


def _find_host_mksh() -> str | None:
    if os.name != "nt":
        candidates = [
            Path.home() / ".cache/danpung/mksh-root/bin/mksh",
            Path("/bin/mksh"),
            Path("/usr/bin/mksh"),
        ]
        for cand in candidates:
            if cand.is_file() and os.access(cand, os.X_OK):
                return str(cand)
    return shutil.which("mksh")


class ClimateDetectedShellTest(unittest.TestCase):
    def test_static_hygiene_and_trampoline_contracts(self) -> None:
        self.assertEqual(EQUIPMENT_MASK, 4166736)
        self.assertEqual(EQUIPMENT_MASK, 0x3F9450)
        self.assertEqual(V1_EQUIPMENT_MASK, 4165696)

        all_scripts = [ROOT / rel for rel, _ in TRAMPOLINE_SPECS] + [ROOT / SAFEMODE_SH]
        for path in all_scripts:
            self.assertTrue(path.is_file(), f"Missing runtime script: {path}")
            raw = path.read_bytes()
            self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), f"UTF-8 BOM in {path}")
            self.assertNotIn(b"\r", raw, f"CRLF in {path}")
            self.assertTrue(raw.endswith(b"\n"), f"Missing trailing LF in {path}")
            text = raw.decode("utf-8")
            self.assertNotRegex(text, r"<<-?\s*['\"]?[A-Za-z_]", f"Heredoc found in {path}")
            self.assertNotIn("mv -f", text, f"toolbox-incompatible mv -f in {path}")

        for rel, expected_exec in TRAMPOLINE_SPECS:
            path = ROOT / rel
            lines = path.read_text(encoding="utf-8").splitlines()
            self.assertEqual(lines[0], "#!/system/bin/sh", f"Shebang mismatch in {rel}")
            self.assertEqual(lines[-1], expected_exec, f"DCore exec delegation mismatch in {rel}")
            if rel.endswith("/postun.sh"):
                self.assertEqual(
                    lines,
                    [
                        "#!/system/bin/sh",
                        '[ -e "/data/nemesis/apps/danpung/bin/DCore" ] || exit 0',
                        "chmod 0755 /data/nemesis/apps/danpung/bin/DCore 2>/dev/null",
                        expected_exec,
                    ],
                )
            elif rel.endswith("/pre.sh"):
                self.assertEqual(
                    lines,
                    [
                        "#!/system/bin/sh",
                        "chmod 0755 ./bin/DCore 2>/dev/null",
                        expected_exec,
                    ],
                )
            elif rel.endswith(("/post.sh", "/preun.sh")):
                self.assertEqual(
                    lines,
                    [
                        "#!/system/bin/sh",
                        "chmod 0755 /data/nemesis/apps/danpung/bin/DCore 2>/dev/null",
                        expected_exec,
                    ],
                    f"Unexpected install hook body in {rel}",
                )
            else:
                self.assertEqual(
                    lines,
                    [
                        "#!/system/bin/sh",
                        "BIN=/data/nemesis/apps/danpung/bin/DCore",
                        '[ -L /data/nemesis ] || [ -L /data/nemesis/apps ] || [ -L /data/nemesis/apps/danpung ] || [ -L /data/nemesis/apps/danpung/bin ] || [ -L "$BIN" ] && exit 1',
                        'chmod 0755 "$BIN" 2>/dev/null',
                        expected_exec,
                    ],
                    f"Unexpected trampoline body in {rel}",
                )

        dp_manager_dir = ROOT / "packaging/runtime/dp-manager"
        files_map = json.loads((ROOT / "packaging/files.json").read_text(encoding="utf-8"))
        for retired in DELETED_AUX_SCRIPTS:
            self.assertFalse((dp_manager_dir / retired).exists(), f"Retired script still exists: {retired}")
            self.assertNotIn(f"dp-manager/{retired}", files_map)
            self.assertFalse(
                any(v.endswith(f"/{retired}") for v in files_map.values()),
                f"Retired script still referenced in packaging/files.json: {retired}",
            )

        mksh = _find_host_mksh()
        if mksh:
            res = subprocess.run(
                [mksh, "-n", *(str(p) for p in all_scripts)],
                capture_output=True,
                text=True,
                encoding="utf-8",
                check=False,
            )
            self.assertEqual(res.returncode, 0, f"mksh -n failed: {res.stderr}")
        elif os.name == "nt" and shutil.which("wsl.exe"):
            wsl_scripts = [_to_wsl_path(p) for p in all_scripts]
            probe = subprocess.run(
                ["wsl.exe", "-e", "sh", "-c", 'command -v mksh >/dev/null 2>&1 && exec mksh -n "$@" || exit 0', "_", *wsl_scripts],
                capture_output=True,
                text=True,
                encoding="utf-8",
                check=False,
            )
            self.assertEqual(probe.returncode, 0, f"WSL mksh -n failed: {probe.stderr}")

    def test_dcore_rust_climate_tier_and_uninstall_source_contracts(self) -> None:
        cache_rs = (DCORE_SRC / "climate/domain/cache.rs").read_text(encoding="utf-8")
        storage_rs = (DCORE_SRC / "climate/storage.rs").read_text(encoding="utf-8")
        ctl_mod_rs = (DCORE_SRC / "ctl/mod.rs").read_text(encoding="utf-8")
        ctl_state_rs = (DCORE_SRC / "ctl/state.rs").read_text(encoding="utf-8")
        ctl_settings_state_rs = (DCORE_SRC / "ctl/settings/state.rs").read_text(encoding="utf-8")
        platform_rs = (DCORE_SRC / "ctl/platform.rs").read_text(encoding="utf-8")
        uninstall_rs = (DCORE_SRC / "hooks/uninstall.rs").read_text(encoding="utf-8")

        # 1. EQUIPMENT_MASK (4166736 / 0x3f9450), 512-byte upper bound, and v=1 vs v=2 masking
        self.assertIn(
            "const EQUIPMENT: u32 = (1 << 4) | (1 << 6) | (1 << 10) | (1 << 12) | (127 << 15);",
            cache_rs,
        )
        self.assertIn("text.len() > 512", cache_rs)
        self.assertIn('matches!(version, "1" | "2")', cache_rs)
        self.assertIn("& EQUIPMENT;", cache_rs)
        self.assertIn('if version == "1" {\n            detected &= !((1 << 4) | (1 << 10));\n        }', cache_rs)

        # UI state reader mirrors the exact same 512-byte cap and v=1 (4165696) vs v=2 (4166736) masks
        self.assertIn("read_app_record(&file, 512)", ctl_settings_state_rs)
        self.assertIn('Some("1") => 4165696,', ctl_settings_state_rs)
        self.assertIn('Some("2") => 4166736,', ctl_settings_state_rs)
        self.assertIn("cpcc_caps={}\\ncpcc_detected={}", ctl_settings_state_rs)
        self.assertIn("compat_tier={}\\nonebin_model={}", ctl_state_rs)

        # 2. openat + NOFOLLOW symlink defense and 512-byte limit on cache/seed files
        self.assertIn('const SEED: &str = "/data/data/com.daudio.app.dipo/files/danpung-cpc.detected";', storage_rs)
        self.assertIn("fn openat(", storage_rs)
        self.assertIn("crate::ctl::NOFOLLOW", storage_rs)
        self.assertIn(".take(513)", storage_rs)
        self.assertIn("(data.len() <= 512)", storage_rs)
        self.assertIn("pub(crate) const NOFOLLOW: i32", ctl_mod_rs)
        self.assertIn("custom_flags(NOFOLLOW", ctl_mod_rs)

        # 3. Strict (product, model) allowed pairs and ambiguous/unreadable rejection in ctl/platform.rs
        for needle in (
            '"NEEV" => "neev_kr"',
            '"AX1" => "ax1_kr"',
            '"NX4" => "nx4_kr"',
            '"CEEV" => "ceev_kr"',
            '"ECOHMC" => Some(&["neev_kr"][..])',
            '"ECOHMCSE" => Some(&["ceev_kr"][..])',
            '"HYUNDAI" => Some(&["ax1_kr", "nx4_kr"][..])',
            'matches!(*head, "CVEV" | "ECOKMC") && m == "cvev_kr"',
            'd_common::projection_vehicle(product.as_bytes(), m.as_bytes(), b"")',
            '*version == "V040" && *sub == "001" && *date == "261103" && matches!(*var, "0000" | "S5W_M")',
            '"NEEV" | "ECOHMC" => Some(m == "neev_kr")',
            '"AX1" => Some(m == "ax1_kr")',
            '"NX4" => Some(m == "nx4_kr")',
            '"HYUNDAI" => Some(matches!(m, "ax1_kr" | "nx4_kr"))',
            '"ambiguous".into()',
            '"unreadable".into()',
            '!m.ends_with("_kr")',
        ):
            self.assertIn(needle, platform_rs, f"Missing platform tier contract token: {needle}")

        # 4. danpung-cpc.detected preserved on --update (update_cmdline) and removed on full uninstall
        self.assertIn("fn update_cmdline(bytes: &[u8]) -> io::Result<bool>", uninstall_rs)
        self.assertIn('arg == b"--update"', uninstall_rs)
        preun_match = re.search(r"pub\(super\) fn preun\(explicit_update: bool\) -> io::Result<\(\)> \{(.*?)\n\}", uninstall_rs, re.S)
        self.assertIsNotNone(preun_match, "preun() not found in hooks/uninstall.rs")
        preun_body = preun_match.group(1)
        self.assertLess(
            preun_body.index("if update {"),
            preun_body.index("remove_runtime()?"),
            "preun() must return early on --update before calling remove_runtime()",
        )
        for cache_file in (
            '"danpung-cpc.detected"',
            '"danpung-cpc.detected.tmp"',
            '"d_climate.detected"',
            '"d_climate.detected.tmp"',
        ):
            self.assertIn(cache_file, uninstall_rs)

    def test_dcore_rust_unit_tests(self) -> None:
        shell_script = (
            'set -eu\n'
            'REPO="$1"\n'
            'shift\n'
            'CARGO="$HOME/.cache/danpung/rust-1.98.1/bin/cargo"\n'
            'RUSTC="$HOME/.cache/danpung/rust-1.98.1/bin/rustc"\n'
            'if [ ! -x "$CARGO" ] || [ ! -x "$RUSTC" ]; then\n'
            '    for d in "$HOME"/.cache/danpung/rust-*/bin "$HOME/.cargo/bin"; do\n'
            '        if [ -x "$d/cargo" ] && [ -x "$d/rustc" ]; then\n'
            '            CARGO="$d/cargo"\n'
            '            RUSTC="$d/rustc"\n'
            '            break\n'
            '        fi\n'
            '    done\n'
            'fi\n'
            'if [ ! -x "$CARGO" ]; then\n'
            '    CARGO="$(command -v cargo)"\n'
            '    RUSTC="$(command -v rustc)"\n'
            'fi\n'
            '[ -x "$CARGO" ] && [ -x "$RUSTC" ]\n'
            'TMPD="$(mktemp -d /tmp/dp-climate-dcore.XXXXXX)"\n'
            'cleanup() { rm -rf "$TMPD"; }\n'
            'trap cleanup EXIT INT TERM\n'
            'export PATH="$(dirname "$CARGO"):$PATH"\n'
            'if ! command -v cc >/dev/null 2>&1; then\n'
            '    for z in "$HOME"/.cache/danpung/zig/*/zig; do\n'
            '        if [ -x "$z" ]; then\n'
            '            printf "#!/bin/sh\\nexec \\"%s\\" cc -target \\"%s-linux-gnu.2.31\\" \\"\\$@\\"\\n" "$z" "$(uname -m)" > "$TMPD/cc"\n'
            '            chmod 0755 "$TMPD/cc"\n'
            '            export ZIG_LOCAL_CACHE_DIR="$TMPD/zig-local"\n'
            '            export ZIG_GLOBAL_CACHE_DIR="$TMPD/zig-global"\n'
            '            export PATH="$TMPD:$PATH"\n'
            '            break\n'
            '        fi\n'
            '    done\n'
            'fi\n'
            'CARGO_TARGET_DIR="$TMPD/target" \\\n'
            'CARGO_PROFILE_TEST_DEBUG=0 \\\n'
            'CARGO_PROFILE_DEV_DEBUG=0 \\\n'
            'CARGO_INCREMENTAL=0 \\\n'
            'RUSTC="$RUSTC" \\\n'
            '"$CARGO" test --offline --locked --manifest-path "$REPO/src/d-native/Cargo.toml" -p d-core -- "$@"\n'
        )
        if os.name == "nt":
            cmd = ["wsl.exe", "-e", "sh", "-c", shell_script, "_", _to_wsl_path(ROOT), *DCORE_UNIT_TESTS]
        else:
            cmd = ["sh", "-c", shell_script, "_", str(ROOT), *DCORE_UNIT_TESTS]

        proc = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=300,
            check=False,
        )
        output = proc.stdout + proc.stderr
        self.assertEqual(proc.returncode, 0, output[-4000:])
        for test_name in DCORE_UNIT_TESTS:
            self.assertRegex(output, rf"test {re.escape(test_name)} \.\.\. ok", output[-4000:])
        self.assertFalse(
            (ROOT / "src/d-native/target").exists(),
            "Repository src/d-native/target must never be created",
        )


if __name__ == "__main__":
    unittest.main()
