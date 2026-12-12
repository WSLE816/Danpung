# SPDX-License-Identifier: GPL-3.0-or-later
"""(시험 보조) 추출한 source/d-native/의 공개 빌드 진입점으로 Rust 산출물 3종을 빌드하고 의존을 기록한다.

  python3 -I -B outer_dnative_build.py <추출한 source/d-native> <새 출력 폴더>

추출 트리의 toolchain/native-source/build_d_native.py(외부 USB에 실리는 빌드 전용 진입점)를 그대로 불러
실행한다. 모든 하위 프로세스의 argv·cwd를 기록하고, cargo 호출이 끝날 때마다 CARGO_TARGET_DIR의 rustc
의존 파일(*.d)을 읽어 의존 경로 전체를 결과 JSON으로 출력한다(빌드 함수는 임시 작업 폴더를 지우므로).
"""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys


def depfile_paths(target_dir, cwd):
    deps = set()
    for depfile in Path(target_dir).rglob("*.d"):
        # Make-style depfile: "\" + newline continues a rule, "\ " is a space inside a path.
        text = depfile.read_text(encoding="utf-8", errors="replace").replace("\\\n", " ")
        for line in text.splitlines():
            if ":" not in line or line.startswith("#"):
                continue
            _, _, tail = line.partition(": ")
            for token in tail.replace("\\ ", "\0").split():
                path = Path(token.replace("\0", " "))
                resolved = path if path.is_absolute() else cwd / path
                deps.add(str(resolved.resolve()))
    return deps


def main():
    tree, out = Path(sys.argv[1]).resolve(), Path(sys.argv[2]).resolve()
    entry = tree / "toolchain/native-source/build_d_native.py"
    spec = importlib.util.spec_from_file_location("danpung_build_d_native", entry)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    calls, deps = [], set()
    original = subprocess.run

    def tracing(args, *a, **kw):
        argv = [os.fsdecode(x) if isinstance(x, (bytes, os.PathLike)) else str(x) for x in
                ([args] if isinstance(args, (str, bytes, os.PathLike)) else args)]
        cwd = Path(os.fsdecode(kw.get("cwd") or os.getcwd()))
        calls.append({"argv": argv, "cwd": str(cwd)})
        # Cargo 밖에서 직접 빌드하는 DCore와 d_common도 같은 rustc 호출에서 의존 파일을 기록한다.
        if Path(argv[0]).name == "rustc" and "--crate-name" in argv and "-o" in argv:
            dep = out / (argv[argv.index("--crate-name") + 1] + ".d")
            args = [*argv, "--emit", f"link,dep-info={dep}"]
        try:
            return original(args, *a, **kw)
        finally:
            target = (kw.get("env") or {}).get("CARGO_TARGET_DIR")
            if target and Path(target).is_dir():
                deps.update(depfile_paths(target, cwd))
            if Path(argv[0]).name == "rustc" and out.is_dir():
                deps.update(depfile_paths(out, cwd))

    subprocess.run = tracing
    report = module.build_products(out, lint=False)
    print(json.dumps({**report, "entry": str(entry), "calls": calls, "deps": sorted(deps)}))


if __name__ == "__main__":
    main()
