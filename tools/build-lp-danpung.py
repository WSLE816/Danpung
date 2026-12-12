#!/usr/bin/env python3
"""Build the release Rust-only Linux/musl LivePatch executable and verify it on ARM and i686."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile


REPO = Path(__file__).resolve().parents[1]
CRATE = REPO / "src/kr-livepatch/rust"
RUST_SOURCE = REPO / "src/kr-livepatch/native/assembly_slots.rs"
AUDIO_SOURCE = REPO / "src/kr-livepatch/native/carplay_audio_formats.rs"
PCM_SOURCE = REPO / "src/kr-livepatch/native/pcm_write.rs"
AUDIO_FORMATS = REPO / "src/kr-livepatch/audio-formats/formats.bin"
EV6_SOURCE = REPO / "src/kr-livepatch/native/ev6_codec.rs"
AUDIO_PROVIDER_SOURCE = REPO / "src/kr-livepatch/native/audio_provider.rs"
CONVERTER_BINARY = REPO / "src/ev6aac/prebuilt/converter.bin"
THUMB_SOURCE = REPO / "src/kr-livepatch/native/thumb_branch.rs"
LP_MANIFEST_SOURCE = REPO / "src/kr-livepatch/native/lp_manifest.rs"
NATIVE_SOURCES = (CRATE / "Cargo.toml", CRATE / "Cargo.lock", *sorted((CRATE / "src").rglob("*.rs")), RUST_SOURCE, AUDIO_SOURCE, PCM_SOURCE, AUDIO_FORMATS, EV6_SOURCE, AUDIO_PROVIDER_SOURCE, THUMB_SOURCE, LP_MANIFEST_SOURCE, CONVERTER_BINARY)
PREBUILT_DIR = REPO / "src/kr-livepatch/prebuilt"
TEMPLATE_PATH = PREBUILT_DIR / "lp-danpung.tpl"
MANIFEST_PATH = PREBUILT_DIR / "lp-danpung-manifest.json"
RUST_VERSION = "1.98.1"
RUST_COMMIT = "48a229ceaefd4985c50990b14116b6d856af0985"
ARM_RUST_TARGET = "armv7-unknown-linux-musleabi"
HOST32_RUST_TARGET = "i686-unknown-linux-musl"
SENTINEL = b"DANPUNG_LP_MANIFEST_V2\x00"
UNSTAMPED_MARK = b"__DANPUNG_UNSTAMPED_TEMPLATE__"
SLOT_SIZE = 4096
# DANPUNG_LP_MANIFEST_V2 role split: each executable is compiled for exactly one role and table.
ROLE_DEX = "danpung"
ROLE_NATIVE = "native-porter"
ROLE_TABLES = {ROLE_DEX: "files/lp/manifest-dex.txt", ROLE_NATIVE: "files/lp/manifest-native.txt"}
ROLE_ROW_KINDS = {ROLE_DEX: ("odex", "so", "asmso"), ROLE_NATIVE: ("asmfrag",)}
TABLE_MAX = 64 * 1024


def default_rustc() -> Path:
    cached = Path.home() / ".cache/danpung" / ("rust-" + RUST_VERSION) / "bin/rustc"
    if cached.is_file():
        return cached
    return Path(shutil.which("rustc") or "rustc")


def rust_identity(rustc: Path, cargo: Path) -> dict:
    if not rustc.is_file() or not cargo.is_file():
        fail(f"Rust and Cargo {RUST_VERSION} are required; pass --rustc and --cargo")
    text = subprocess.check_output([rustc, "-Vv"], text=True, timeout=30)
    fields = dict(line.split(": ", 1) for line in text.splitlines() if ": " in line)
    cargo_version = subprocess.check_output([cargo, "-V"], text=True, timeout=30).strip()
    if fields.get("release") != RUST_VERSION or fields.get("commit-hash") != RUST_COMMIT:
        fail(f"unexpected rustc release/commit; need {RUST_VERSION} ({RUST_COMMIT})")
    if not cargo_version.startswith("cargo " + RUST_VERSION + " "):
        fail(f"unexpected Cargo release: {cargo_version}")
    for target in (ARM_RUST_TARGET, HOST32_RUST_TARGET):
        lib = subprocess.check_output([rustc, "--target", target, "--print", "target-libdir"],
                                     text=True, timeout=30).strip()
        if not list(Path(lib).glob("libstd-*.rlib")) or not (Path(lib) / "self-contained/libc.a").is_file():
            fail(f"Rust target {target} and its static musl CRT must be installed")
    return {"version": RUST_VERSION, "commit": RUST_COMMIT, "cargo": cargo_version,
            "llvm_version": fields["LLVM version"], "arm_target": ARM_RUST_TARGET,
            "host_test_target": HOST32_RUST_TARGET, "panic": "abort"}


def fail(message: str) -> None:
    raise SystemExit("build-lp-danpung: " + message)


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def source_hashes() -> dict[str, str]:
    hashes = {}
    for path in NATIVE_SOURCES:
        data = path.read_bytes()
        if path not in (AUDIO_FORMATS, CONVERTER_BINARY) and (b"\r" in data or data.startswith(b"\xef\xbb\xbf") or not data.endswith(b"\n")):
            fail(f"{path.name} must be LF UTF-8 without BOM")
        hashes[path.relative_to(REPO).as_posix()] = sha256(data)
    return hashes


def audit_template_elf(raw: bytes) -> dict:
    """Verify ARMv7 EABI5 static ELF32, non-executable stack, and exact 4 KiB unstamped manifest slot."""
    if len(raw) < 52 or raw[:7] != b"\x7fELF\x01\x01\x01":
        fail("template is not ELF32 little-endian")
    e_type, e_machine = struct.unpack_from("<HH", raw, 16)
    if (e_type, e_machine) != (2, 40):
        fail(f"expected ARM ELF32 executable (2, 40), got {(e_type, e_machine)}")
    e_flags = struct.unpack_from("<I", raw, 36)[0]
    if (e_flags >> 24) != 5 or e_flags & 0x400:
        fail(f"ARM soft-float EABI5 required, got flags=0x{e_flags:08x}")
    phoff = struct.unpack_from("<I", raw, 28)[0]
    phsize, phcount = struct.unpack_from("<HH", raw, 42)
    if phsize != 32 or not phcount or phoff + phsize * phcount > len(raw):
        fail("program header table out of bounds")
    headers = [struct.unpack_from("<8I", raw, phoff + i * phsize) for i in range(phcount)]
    if any(row[0] in (2, 3) for row in headers):
        fail("dynamic segment or PT_INTERP forbidden")
    stacks = [row for row in headers if row[0] == 0x6474E551]
    if len(stacks) != 1 or stacks[0][6] & 1:
        fail("non-executable PT_GNU_STACK required")

    count = raw.count(SENTINEL)
    if count != 1:
        fail(f"expected exactly 1 manifest sentinel, found {count}")
    slot_off = raw.index(SENTINEL)
    if slot_off + SLOT_SIZE > len(raw):
        fail("manifest slot extends past end of template ELF")
    expected_tail = UNSTAMPED_MARK + b"\x00" * (SLOT_SIZE - len(SENTINEL) - len(UNSTAMPED_MARK))
    if raw[slot_off + len(SENTINEL):slot_off + SLOT_SIZE] != expected_tail:
        fail("manifest slot body does not match exact unstamped template padding")

    # Verify the slot lies inside a read-only PT_LOAD segment (never writable .data).
    in_ro_load = False
    for p_type, p_offset, _p_vaddr, _p_paddr, p_filesz, _p_memsz, p_flags, _p_align in headers:
        if p_type == 1 and p_offset <= slot_off and slot_off + SLOT_SIZE <= p_offset + p_filesz:
            if p_flags & 2:
                fail("manifest slot must be in read-only .rodata, not writable segment")
            in_ro_load = True
    if not in_ro_load:
        fail("manifest slot not covered by a PT_LOAD segment")
    return {"slot_offset": slot_off, "slot_size": SLOT_SIZE, "bytes": len(raw)}


def stamp_slot(raw: bytes, payload: bytes) -> bytes:
    """Stamp payload into an ELF's 4 KiB DANPUNG_LP_MANIFEST_V1 slot (host or ARM)."""
    if raw.count(SENTINEL) != 1:
        fail("expected exactly 1 manifest sentinel")
    slot_off = raw.index(SENTINEL)
    expected_tail = UNSTAMPED_MARK + b"\x00" * (SLOT_SIZE - len(SENTINEL) - len(UNSTAMPED_MARK))
    if raw[slot_off + len(SENTINEL):slot_off + SLOT_SIZE] != expected_tail:
        fail("manifest slot body does not match exact unstamped template padding")
    body_cap = SLOT_SIZE - len(SENTINEL)
    if len(payload) >= body_cap or b"\x00" in payload:
        fail(f"stamped manifest payload invalid ({len(payload)} B, cap {body_cap - 1} B)")
    off = slot_off + len(SENTINEL)
    padded = payload + b"\x00" * (body_cap - len(payload))
    return raw[:off] + padded + raw[off + body_cap:]


def _check_value(name: str, value: str) -> None:
    if not value or len(value) > 96 or any(c in value for c in "|=") or not all(33 <= ord(c) < 127 for c in value):
        fail(f"invalid manifest {name}: {value!r}")


def dex_rows(so_rows: list[dict]) -> list[str]:
    """Deterministic lp-danpung table rows (odex/so) with duplicate stock-fingerprint rejection."""
    lines = []
    seen_inputs: set[tuple[str, str, str]] = set()
    for row in so_rows:
        key_tuple = (row["kind"], row["key"], row["stock_md5"])
        if key_tuple in seen_inputs:
            fail(f"duplicate manifest stock fingerprint: {key_tuple}")
        seen_inputs.add(key_tuple)
        lines.append("|".join(row[k] for k in ("kind", "key", "stock_md5", "out_md5", "pkg_delta", "delta_sha256")))
    return lines


def porter_pack_digest(porter_hashes: dict[str, str]) -> str:
    """One SHA-256 over the per-app files/porter/ digests (Universal header, never a table row)."""
    return sha256("".join(f"porter|{k}|{v}\n" for k, v in sorted(porter_hashes.items())).encode("ascii"))


def format_table(role: str, build_label: str, version: str, rows: list[str], *, porter_pack: str | None = None) -> bytes:
    """External V2 table: fixed header (lp-table/role/build/version/rows[/porter-pack]) + data rows."""
    if role not in ROLE_TABLES:
        fail(f"unknown manifest role {role!r}")
    _check_value("build", build_label)
    _check_value("version", version)
    lines = ["lp-table=2", f"role={role}", f"build={build_label}", f"version={version}", f"rows={len(rows)}"]
    if porter_pack is not None:
        if role != ROLE_DEX or len(porter_pack) != 64 or any(c not in "0123456789abcdef" for c in porter_pack):
            fail("porter-pack header is only valid as a lowercase SHA-256 in the danpung table")
        lines.append(f"porter-pack={porter_pack}")
    for row in rows:
        if "|" not in row or "\n" in row or row.split("|", 1)[0] not in ROLE_ROW_KINDS[role]:
            fail(f"invalid {role} manifest row: {row[:60]!r}")
        lines.append(row)
    data = ("\n".join(lines) + "\n").encode("ascii")
    if len(data) > TABLE_MAX:
        fail(f"{role} manifest table exceeds {TABLE_MAX} B")
    return data


def format_slot(role: str, build_label: str, version: str, table: bytes) -> bytes:
    """Small role-bound slot payload: build/version/role/table/table_sha256."""
    if role not in ROLE_TABLES:
        fail(f"unknown manifest role {role!r}")
    _check_value("build", build_label)
    _check_value("version", version)
    return (f"build={build_label}\nversion={version}\nrole={role}\n"
            f"table={ROLE_TABLES[role]}\ntable_sha256={sha256(table)}\n").encode("ascii")


def stamp_role(raw: bytes, role: str, build_label: str, version: str, rows: list[str], *,
               porter_pack: str | None = None, audit: bool = True) -> tuple[bytes, bytes]:
    """Return (stamped executable, external table bytes) for one role."""
    table = format_table(role, build_label, version, rows, porter_pack=porter_pack)
    payload = format_slot(role, build_label, version, table)
    return (stamp_template(raw, payload) if audit else stamp_slot(raw, payload)), table


def stamp_template(raw: bytes, payload: bytes) -> bytes:
    audit_template_elf(raw)
    return stamp_slot(raw, payload)


def find_qemu(toolchain: Path | None) -> Path:
    candidates = []
    if toolchain:
        candidates.append(toolchain / "qemu-root/usr/bin/qemu-arm-static")
    candidates.extend([
        Path.home() / ".cache/danpung/qemu-root/usr/bin/qemu-arm-static",
        Path.home() / "leafia-dev/toolchain/qemu-root/usr/bin/qemu-arm-static",
    ])
    if found := shutil.which("qemu-arm-static"):
        candidates.append(Path(found))
    for c in candidates:
        if c.is_file():
            return c.resolve()
    fail("qemu-arm-static not found; pass --toolchain")


def build_target(rustc: Path, cargo: Path, directory: Path, target: str) -> Path:
    """Copy exactly the pinned Rust crate into a clean tree and link against the target's own musl CRT."""
    rustc = rustc.absolute()
    cargo = cargo.absolute()
    for source in NATIVE_SOURCES:
        dest = directory / source.relative_to(REPO)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, dest)
    manifest = directory / CRATE.relative_to(REPO) / "Cargo.toml"
    out = directory / "target"
    sysroot = Path(subprocess.check_output([rustc, "--print", "sysroot"], text=True).strip())
    host = next(row[6:] for row in subprocess.check_output([rustc, "-Vv"], text=True).splitlines()
                if row.startswith("host: "))
    linker = sysroot / "lib/rustlib" / host / "bin/rust-lld"
    if not linker.is_file():
        fail(f"Rust toolchain is missing rust-lld: {linker}")
    cargo_home = Path(os.environ.get("CARGO_HOME", Path.home() / ".cargo")).absolute()
    flags = ["-Clinker-flavor=ld.lld", "-Clink-self-contained=yes", "-Ctarget-feature=+crt-static",
             "-Crelocation-model=static", "-Clink-arg=--build-id=none", "-Clink-arg=-z",
             "-Clink-arg=noexecstack", "--remap-path-prefix", f"{cargo_home}=/cargo"]
    env = dict(os.environ, RUSTC=str(rustc), CARGO_INCREMENTAL="0", CARGO_TARGET_DIR=str(out),
               CARGO_ENCODED_RUSTFLAGS="\x1f".join(flags))
    env["CARGO_TARGET_" + target.replace("-", "_").upper() + "_LINKER"] = str(linker)
    cmd = [cargo, "build", "--release", "--locked", "--offline", "--target", target, "--manifest-path", manifest]
    result = subprocess.run(cmd, cwd=manifest.parent, env=env, capture_output=True, text=True, timeout=300)
    if result.returncode:
        fail(f"Rust-only {target} build failed:\n{result.stdout}{result.stderr}")
    return out / target / "release/lp-danpung"


def compile_twice(rustc: Path, cargo: Path, work: Path) -> tuple[bytes, Path]:
    first = build_target(rustc, cargo, work / "arm-a", ARM_RUST_TARGET).read_bytes()
    second = build_target(rustc, cargo, work / "arm-b", ARM_RUST_TARGET).read_bytes()
    if first != second:
        fail("two independent Rust-only ARM builds are not byte-identical")
    host32 = build_target(rustc, cargo, work / "host32", HOST32_RUST_TARGET)
    return first, host32


def smoke_test(tpl_bytes: bytes, host32_bin: Path, qemu: Path, work: Path) -> None:
    """Smoke-check unstamped refusal and cfg mode on both ARM (qemu) and 32-bit Linux/musl Rust."""
    unstamped = work / "unstamped.elf"
    unstamped.write_bytes(tpl_bytes)
    unstamped.chmod(0o755)
    r_un = subprocess.run(
        [str(qemu), str(unstamped), "cfg", "featurexml", "/dev/null", str(work / "x")],
        capture_output=True, text=True, timeout=30,
    )
    if r_un.returncode != 2 or "unstamped" not in r_un.stderr:
        fail(f"unstamped ARM ELF did not refuse cleanly: rc={r_un.returncode} stderr={r_un.stderr!r}")

    version = "0.9.7.2"
    build = "danpung-0.9.7-r2"
    porter_pack = porter_pack_digest({"HKMC_GPM": "0" * 64})
    stamped_bytes, universal_table = stamp_role(tpl_bytes, ROLE_DEX, build, version, [], porter_pack=porter_pack)
    stamped_arm = work / "stamped.elf"
    stamped_arm.write_bytes(stamped_bytes)
    stamped_arm.chmod(0o755)

    stamped_host32_bytes, _ = stamp_role(host32_bin.read_bytes(), ROLE_DEX, build, version, [],
                                         porter_pack=porter_pack, audit=False)
    stamped_host32 = work / "stamped-host32"
    stamped_host32.write_bytes(stamped_host32_bytes)
    stamped_host32.chmod(0o755)
    table_path = work / ROLE_TABLES[ROLE_DEX]
    table_path.parent.mkdir(parents=True, exist_ok=True)

    sample = work / "featurexml.in"
    sample.write_bytes(
        b"-/system/etc/permissions/com.hkmc.software.sml.xml\n"
        b"  -/system/etc/permissions/com.hkmc.software.other.xml \t\n"
        b"  #-/system/etc/permissions/com.hkmc.software.wifihotspot.xml\n"
        b"   \t \n"
        b"-/system/etc/permissions/com.hkmc.software.wifihotspot.xml\r\n"
        b"  -/system/etc/permissions/com.hkmc.software.wifihotspot.xml\n"
        b"-/system/etc/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml\t\n"
        b" \t-/system/etc/permissions/com.hkmc.software.connectivity.carplay_wireless.xml \t"
    )
    expect = (
        b"-/system/etc/permissions/com.hkmc.software.sml.xml\n"
        b"  -/system/etc/permissions/com.hkmc.software.other.xml \t\n"
        b"  #-/system/etc/permissions/com.hkmc.software.wifihotspot.xml\n"
        b"   \t \n"
        b"#-/system/etc/permissions/com.hkmc.software.wifihotspot.xml\r\n"
        b"#  -/system/etc/permissions/com.hkmc.software.wifihotspot.xml\n"
        b"#-/system/etc/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml\t\n"
        b"# \t-/system/etc/permissions/com.hkmc.software.connectivity.carplay_wireless.xml \t"
    )

    def run(cmd, *args):
        return subprocess.run([*cmd, *map(str, args)], cwd=work, capture_output=True, text=True, timeout=30)

    def refused(cmd, needle, label):
        bad_out = work / "bad-out"
        result = run(cmd, "cfg", "featurexml", sample, bad_out)
        if result.returncode != 2 or needle not in result.stderr or bad_out.exists():
            fail(f"{label}: expected rc=2 '{needle}', got rc={result.returncode} stderr={result.stderr!r}")

    for label, cmd in (
        ("arm", [str(qemu), str(stamped_arm)]),
        ("host32", [str(stamped_host32)]),
    ):
        exe = Path(cmd[-1])
        damaged = work / f"damaged-{label}"
        original = bytearray(exe.read_bytes())
        original[original.index(SENTINEL)] ^= 1
        damaged.write_bytes(original)
        damaged.chmod(0o755)
        table_path.write_bytes(universal_table)
        refused([*cmd[:-1], str(damaged)], "corrupt manifest sentinel", f"damaged sentinel ({label})")
        # V2 external table: missing, one flipped byte, and a swapped role are all refused before any output.
        table_path.unlink()
        refused(cmd, "manifest table unreadable", f"missing table ({label})")
        table_path.write_bytes(universal_table[:-2] + bytes([universal_table[-2] ^ 1]) + universal_table[-1:])
        refused(cmd, "manifest table digest mismatch", f"tampered table ({label})")
        swapped = work / f"swapped-{label}"
        native_table = format_table(ROLE_NATIVE, build, version, [])
        swapped.write_bytes(stamp_slot(tpl_bytes if label == "arm" else host32_bin.read_bytes(),
                                       format_slot(ROLE_NATIVE, build, version, native_table)))
        swapped.chmod(0o755)
        (work / ROLE_TABLES[ROLE_NATIVE]).write_bytes(native_table)
        refused([*cmd[:-1], str(swapped)], "role or table mismatch", f"swapped role ({label})")
        table_path.write_bytes(universal_table)
        out_f = work / f"out-{label}.cfg"
        r = run(cmd, "cfg", "featurexml", sample, out_f)
        if r.returncode != 0 or out_f.read_bytes() != expect:
            fail(f"smoke cfg ({label}) failed: rc={r.returncode} stderr={r.stderr!r}")
        out_noop = work / f"noop-{label}.cfg"
        r2 = run(cmd, "cfg", "featurexml", out_f, out_noop)
        if r2.returncode != 10 or out_noop.exists():
            fail(f"smoke cfg no-op ({label}) expected exit 10 + no output, got rc={r2.returncode}")

    # 20 deduplicated multi-vehicle odex rows move to the external table; the slot stays tiny.
    odex_counts = (
        ("HKMC_GPM", 3), ("HKMC_DiPO", 3), ("HKMC_Navi_ExSL", 3),
        ("Iap2ServerApp", 2), ("PhoneProjection", 3), ("Bluetooth", 3), ("HKMC_BtSettings", 3),
    )
    fast_rows = []
    for app, count in odex_counts:
        for idx in range(count):
            s_md5 = f"{idx:032x}"
            fast_rows.append({
                "kind": "odex",
                "key": app,
                "stock_md5": s_md5,
                "out_md5": f"{(idx + 16):032x}",
                "pkg_delta": f"patches/{app}.{s_md5[:8]}.lpd",
                "delta_sha256": f"{idx:064x}",
            })
    fast_lines = dex_rows(fast_rows)
    fast_table = format_table(ROLE_DEX, build, version, fast_lines)
    fast_slot = format_slot(ROLE_DEX, build, version, fast_table)
    if len(fast_lines) != 20 or len(fast_slot) > 256:
        fail(f"unexpected 20-row V2 slot size: {len(fast_slot)} B")
    fast_arm = work / "fast-arm.elf"
    fast_arm.write_bytes(stamp_template(tpl_bytes, fast_slot))
    fast_arm.chmod(0o755)
    fast_host32 = work / "fast-host32"
    fast_host32.write_bytes(stamp_slot(host32_bin.read_bytes(), fast_slot))
    fast_host32.chmod(0o755)
    table_path.write_bytes(fast_table)
    for label, cmd in (
        ("arm", [str(qemu), str(fast_arm)]),
        ("host32", [str(fast_host32)]),
    ):
        no_odex = work / f"no-odex-{label}"
        r_odex = run(cmd, "odex", "HKMC_BtSettings", sample, no_odex)
        if r_odex.returncode != 1 or "unknown target or incompatible stock fingerprint" not in r_odex.stderr or no_odex.exists():
            fail(f"20-row fast odex manifest smoke ({label}) failed: rc={r_odex.returncode} stderr={r_odex.stderr!r}")
        # A row-count header that disagrees with the rows is refused even when the digest matches.
        short = fast_table.replace(b"rows=20\n", b"rows=19\n", 1)
        short_exe = work / f"short-{label}"
        base = tpl_bytes if label == "arm" else host32_bin.read_bytes()
        short_exe.write_bytes(stamp_slot(base, format_slot(ROLE_DEX, build, version, short)))
        short_exe.chmod(0o755)
        table_path.write_bytes(short)
        refused([*cmd[:-1], str(short_exe)], "row count mismatch", f"row count ({label})")
        table_path.write_bytes(fast_table)


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--zig", type=Path, help=argparse.SUPPRESS)  # accepted by historical build scripts
    ap.add_argument("--rustc", type=Path, default=default_rustc(), help="Rust 1.98.1 compiler with ARMv7 and i686 Linux musl targets")
    ap.add_argument("--toolchain", type=Path)
    ap.add_argument("--cache", type=Path, help=argparse.SUPPRESS)  # former Zig cache option
    ap.add_argument("--cargo", type=Path, help="Cargo executable from the matching Rust toolchain")
    ap.add_argument("--verify", action="store_true", help="verify committed prebuilt template matches fresh rebuild")
    args = ap.parse_args()

    cargo = args.cargo or args.rustc.with_name("cargo")
    rust = rust_identity(args.rustc, cargo)
    qemu = find_qemu(args.toolchain)
    sources = source_hashes()

    with tempfile.TemporaryDirectory(prefix="danpung-lp-elf-") as td:
        work = Path(td)
        tpl_bytes, host32_bin = compile_twice(args.rustc, cargo, work)
        elf_info = audit_template_elf(tpl_bytes)
        smoke_test(tpl_bytes, host32_bin, qemu, work)

    manifest = {
        "schema": 1,
        "kind": "owned-unified-livepatch-exec-template",
        "template_member": "bin/lp-danpung",
        "template_sha256": sha256(tpl_bytes),
        "template_bytes": elf_info["bytes"],
        "slot_offset": elf_info["slot_offset"],
        "slot_size": elf_info["slot_size"],
        "sentinel": SENTINEL[:-1].decode("ascii"),
        "source_sha256": sources,
        "builder_sha256": sha256(Path(__file__).read_bytes()),
        "rust": rust,
        "machine": "ARMv7 Linux musl soft-float EABI5",
        "static_musl": True,
        "project_c_objects": 0,
        "non_executable_stack": True,
        "oem_inputs_used": False,
    }
    manifest_bytes = (json.dumps(manifest, indent=2, sort_keys=True) + "\n").encode("utf-8")

    if args.verify:
        if not TEMPLATE_PATH.is_file() or not MANIFEST_PATH.is_file():
            fail("prebuilt template or manifest missing")
        if TEMPLATE_PATH.read_bytes() != tpl_bytes:
            fail("committed lp-danpung.tpl differs from fresh Rust rebuild")
        if MANIFEST_PATH.read_bytes() != manifest_bytes:
            fail("committed lp-danpung-manifest.json differs from fresh manifest")
    else:
        PREBUILT_DIR.mkdir(parents=True, exist_ok=True)
        TEMPLATE_PATH.write_bytes(tpl_bytes)
        TEMPLATE_PATH.chmod(0o755)
        MANIFEST_PATH.write_bytes(manifest_bytes)

    print(json.dumps({
        "pass": True,
        "mode": "verify" if args.verify else "build",
        "template_sha256": manifest["template_sha256"],
        "template_bytes": manifest["template_bytes"],
        "slot_offset": manifest["slot_offset"],
    }, indent=2))


if __name__ == "__main__":
    main()
