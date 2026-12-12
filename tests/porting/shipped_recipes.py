"""Cargo 빌드 결과에 실제 릴리스 조각을 각인해 다섯 구조 매처의 순정·이동·재적용을 시험한다."""
import hashlib
import json
import os
from pathlib import Path
import runpy
import struct
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "tools"), str(Path(__file__).resolve().parent)]
from asm_package_rows import portable_bundle
from elf_shift import shift_elf
from package_format import NATIVE_TARGETS
from d_native.cp_verify import phdrs, SONAMES


def check_cp_layout(feature, original, installed):
    old = [p for _, p in phdrs(original)]
    new = [p for _, p in phdrs(installed)]
    rw, = [i for i, p in enumerate(old) if p[0] == 1 and p[6] == 6]
    rx, = [i for i, p in enumerate(old) if p[0] == 0x6474e551]
    assert {i for i, p in enumerate(new) if p != old[i]} == {rw, rx}
    anchor = (old[rw][2] + old[rw][5] + 7) & ~7
    assert new[rw][:5] + new[rw][6:] == old[rw][:5] + old[rw][6:]
    assert new[rw][2] + new[rw][5] == anchor + 32
    seg = new[rx]
    assert seg[0] == 1 and seg[6] == 5 and seg[4] == seg[5]
    footer = seg[1] + seg[4] - 32
    magic, abi, target, build, table_rel, anchor_rel = struct.unpack_from("<8sII8sii", installed, footer)
    _, wanted_target, wanted_build = SONAMES[feature]
    assert (magic, abi, target, build) == (b"DPTRMP02", 2, wanted_target, wanted_build)
    assert seg[2] + seg[4] - 32 + anchor_rel == anchor
    assert seg[1] <= footer + table_rel < footer

def main():
    builder = runpy.run_path(str(ROOT / "tools/build-lp-danpung.py"))
    stock = Path(os.environ["DANPUNG_TEST_STOCK"])
    profile = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/profile.json").read_bytes())
    pins = {r["key"]: r.get("output_sha256") for r in profile["patches"]}
    members, rules, _ = portable_bundle([feature for _, feature in NATIVE_TARGETS.values()])
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        for name, data in members.items():
            target = work / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        exe = work / "porter"
        stamped, table = builder["stamp_role"](Path(sys.argv[1]).read_bytes(), builder["ROLE_NATIVE"], "cargo-recipes",
                                               "0.9.7.2", rules.decode("ascii").splitlines(), audit=False)
        exe.write_bytes(stamped)
        (work / "files/lp").mkdir(parents=True, exist_ok=True)
        (work / "files/lp/manifest-native.txt").write_bytes(table)
        exe.chmod(0o700)
        src, dst = work / "source", work / "output"
        for name, feature in NATIVE_TARGETS.values():
            original = (stock / "lib" / name).read_bytes()
            positive = shift_elf(original, 4096)
            for i, data in enumerate((original, shift_elf(original, 24), positive,
                                      shift_elf(positive, -24, reserve=4096))):
                src.write_bytes(data)
                args = [exe, "fragment", feature, src, dst]
                subprocess.run(args, cwd=work, check=True, timeout=45)
                assert src.read_bytes() == data
                installed = dst.read_bytes()
                if feature in SONAMES:
                    check_cp_layout(feature, data, installed)
                if i == 0:
                    assert hashlib.sha256(installed).hexdigest() == pins[name]
                src.write_bytes(installed)
                subprocess.run(args, cwd=work, check=True, timeout=45)
                assert dst.read_bytes() == installed


if __name__ == "__main__":
    main()
