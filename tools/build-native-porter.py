#!/usr/bin/env python3
"""독립 NEMESIS 네이티브 포터를 고정 Rust 도구로 빌드하고 ARM·i686에서 검증한다."""
from __future__ import annotations

import argparse
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile


TOOLS = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS))
import native_asm

ROOT = TOOLS.parent
CRATE = ROOT / "src/kr-livepatch/native-porter"
NAME = "lp-native-porter"
PREBUILT = ROOT / "src/kr-livepatch/prebuilt/native-porter"
TEMPLATE = PREBUILT / (NAME + ".tpl")
RECEIPT = PREBUILT / "manifest.json"
REFERENCE = TOOLS / "build-lp-danpung.py"

# A private module instance reuses the r4 compiler/ELF checks with this crate's
# source list. Its globals are never shared with the vehicle-package builder.
spec = importlib.util.spec_from_file_location("_native_porter_toolchain", REFERENCE)
toolchain = importlib.util.module_from_spec(spec)
spec.loader.exec_module(toolchain)
toolchain.CRATE = CRATE
toolchain.NATIVE_SOURCES = (CRATE / "Cargo.toml", CRATE / "Cargo.lock",
                            *sorted((CRATE / "src").rglob("*.rs")), toolchain.RUST_SOURCE, toolchain.AUDIO_SOURCE, toolchain.PCM_SOURCE, toolchain.EV6_SOURCE, toolchain.AUDIO_PROVIDER_SOURCE, toolchain.THUMB_SOURCE, toolchain.LP_MANIFEST_SOURCE, toolchain.CONVERTER_BINARY)


def build_target(rustc, cargo, directory, target):
    # build_target runs Cargo using CRATE and returns the old product name.
    return toolchain.build_target(rustc, cargo, directory, target).with_name(NAME)


def source_pins():
    return {**toolchain.source_hashes(), **{
        path.relative_to(ROOT).as_posix(): toolchain.sha256(path.read_bytes())
        for path in (Path(__file__).resolve(), REFERENCE, TOOLS / "native_asm.py",
                     TOOLS / "build_cp_fingerprints.py", TOOLS / "build_aa_fingerprints.py",
                     TOOLS / "aa_pic.py", ROOT / "toolchain/native-recipes/aa-receiver/helper-abi.json")
    }}


def checked_template():
    """Return the current ARM template only if its entire build input set matches its receipt."""
    raw = TEMPLATE.read_bytes()
    bounds = toolchain.audit_template_elf(raw)
    receipt = json.loads(RECEIPT.read_bytes())
    if (receipt.get("kind") != "danpung-native-fingerprint-porter"
            or receipt.get("template_sha256") != toolchain.sha256(raw)
            or receipt.get("source_sha256") != source_pins()
            or receipt.get("elf") != bounds
            or receipt.get("rust", {}).get("commit") != toolchain.RUST_COMMIT):
        raise ValueError("네이티브 포터 템플릿과 빌드 지문 불일치")
    return raw


def smoke(arm, host, qemu, work):
    # Link a local test library with a real SONAME. The test changes its
    # constant return value on disk. No target library is executed.
    assembler = native_asm.assembler_path(None)
    env = os.environ.copy()
    libs = assembler.parent.parent / "lib/x86_64-linux-gnu"
    if libs.is_dir():
        env["LD_LIBRARY_PATH"] = str(libs) + os.pathsep + env.get("LD_LIBRARY_PATH", "")
    soname = "libProjectionProbe.so"
    source = work / "sample.S"
    obj = work / "sample.o"
    lib = work / "input"
    source.write_text(".syntax unified\n.thumb\n.text\n.global sample\n.thumb_func\n"
                      "sample:\n nop\n movs r0,#1\n bx lr\n nop\n", encoding="ascii")
    subprocess.run([assembler, "-EL", "-march=armv7-a", "-o", obj, source], env=env, check=True)
    subprocess.run([assembler.with_name("arm-linux-gnueabi-ld"), "-shared", "-soname", soname,
                    "-o", lib, obj], env=env, check=True)
    stock = lib.read_bytes()
    elf = native_asm.Elf(stock, 3)
    before = bytes(elf.code)
    if len(before) != 8 or before[2:4] != b"\x01\x20":
        raise ValueError("어셈블러 시험 함수가 기대 명령과 다릅니다.")
    after = before[:2] + b"\x02\x20" + before[4:]
    expected = bytearray(stock)
    expected[elf.text.offset:elf.text.offset + len(after)] = after
    fp = work / "files/native-porter/projection-probe/fragment.fp"
    fp.parent.mkdir(parents=True)
    fp.write_bytes(f"2:8:2:{toolchain.sha256(before)}:{toolchain.sha256(after)}:0220\n".encode("ascii"))
    rows = [f"asmfrag|{soname}|projection-probe|{toolchain.sha256(fp.read_bytes())}"]
    table = toolchain.format_table(toolchain.ROLE_NATIVE, "projection-probe", "0.9.7.2", rows)
    payload = toolchain.format_slot(toolchain.ROLE_NATIVE, "projection-probe", "0.9.7.2", table)
    table_path = work / toolchain.ROLE_TABLES[toolchain.ROLE_NATIVE]
    table_path.parent.mkdir(parents=True, exist_ok=True)
    for label, template, prefix in (("arm", arm, [qemu]), ("i686", host, [])):
        exe = work / ("probe-" + label)
        output = work / ("output-" + label)
        args = [*prefix, exe, "fragment", "projection-probe", lib, output]
        exe.write_bytes(template)
        exe.chmod(0o755)
        table_path.write_bytes(table)
        refused = subprocess.run(args, cwd=work, capture_output=True, timeout=30)
        if refused.returncode != 2 or output.exists():
            raise ValueError(f"{label} 미각인 실행기 거부 실패")
        stamped = toolchain.stamp_slot(template, payload)
        exe.write_bytes(stamped)
        # V2 외부 표 누락·1바이트 변조·역할 교차 각인은 출력 생성 전에 거부한다.
        for case, data in (("missing", None), ("tampered", table[:-2] + bytes([table[-2] ^ 1]) + table[-1:])):
            if data is None:
                table_path.unlink()
            else:
                table_path.write_bytes(data)
            refused = subprocess.run(args, cwd=work, capture_output=True, timeout=30)
            if refused.returncode != 2 or output.exists():
                raise ValueError(f"{label} {case} 외부 표 거부 실패")
        dex_table = toolchain.format_table(toolchain.ROLE_DEX, "projection-probe", "0.9.7.2", [])
        exe.write_bytes(toolchain.stamp_slot(template, toolchain.format_slot(
            toolchain.ROLE_DEX, "projection-probe", "0.9.7.2", dex_table)))
        (work / toolchain.ROLE_TABLES[toolchain.ROLE_DEX]).write_bytes(dex_table)
        refused = subprocess.run(args, cwd=work, capture_output=True, timeout=30)
        if refused.returncode != 2 or b"role or table mismatch" not in refused.stderr or output.exists():
            raise ValueError(f"{label} 역할 교차 각인 거부 실패")
        exe.write_bytes(stamped)
        table_path.write_bytes(table)
        subprocess.run(args, cwd=work, check=True, timeout=30)
        if output.read_bytes() != expected or lib.read_bytes() != stock:
            raise ValueError(f"{label} 시험 입력/출력 바이트 불일치")
        damaged = bytearray(stamped)
        damaged[damaged.index(toolchain.SENTINEL)] ^= 1
        exe.write_bytes(damaged)
        refused = subprocess.run(args, cwd=work, capture_output=True, timeout=30)
        if refused.returncode != 2 or output.read_bytes() != expected:
            raise ValueError(f"{label} 손상 각인 거부 또는 이전 출력 보존 실패")

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rustc", type=Path, default=toolchain.default_rustc())
    parser.add_argument("--cargo", type=Path)
    parser.add_argument("--toolchain", type=Path, help="qemu-root가 있는 빌드 도구 디렉터리")
    parser.add_argument("--verify", action="store_true", help="현재 템플릿·지문 파일을 독립 재빌드와 비교")
    args = parser.parse_args()
    cargo = args.cargo or args.rustc.with_name("cargo")
    identity = toolchain.rust_identity(args.rustc, cargo)
    with tempfile.TemporaryDirectory(prefix="danpung-native-porter-") as directory:
        work = Path(directory)
        first = build_target(args.rustc, cargo, work / "a", toolchain.ARM_RUST_TARGET).read_bytes()
        second = build_target(args.rustc, cargo, work / "b", toolchain.ARM_RUST_TARGET).read_bytes()
        if first != second:
            raise ValueError("독립 ARM 재빌드 바이트 불일치")
        elf = toolchain.audit_template_elf(first)
        host = build_target(args.rustc, cargo, work / "host", toolchain.HOST32_RUST_TARGET).read_bytes()
        smoke(first, host, toolchain.find_qemu(args.toolchain), work)
    receipt = {"schema": 1, "kind": "danpung-native-fingerprint-porter",
               "template_sha256": toolchain.sha256(first), "elf": elf,
               "rust": identity, "source_sha256": source_pins()}
    data = (json.dumps(receipt, indent=2, sort_keys=True) + "\n").encode("utf-8")
    if args.verify:
        if checked_template() != first or RECEIPT.read_bytes() != data:
            raise ValueError("재빌드와 체크인된 네이티브 포터 템플릿 불일치")
    else:
        PREBUILT.mkdir(exist_ok=True, parents=True)
        TEMPLATE.write_bytes(first)
        TEMPLATE.chmod(0o755)
        RECEIPT.write_bytes(data)
    print(json.dumps({"verify": args.verify, "bytes": len(first), "sha256": receipt["template_sha256"]}))


if __name__ == "__main__":
    main()
