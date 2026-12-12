#!/usr/bin/env python3
"""고정 EV6 CarPlay 코덱 어댑터·원래 다섯 함수용 조각을 재조립한다."""
import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "src/ev6aac"
OUT = SRC / "prebuilt"
ZIG = Path.home() / ".cache/danpung/zig/zig-x86_64-linux-0.17.1/zig"
AS = Path.home() / ".cache/danpung/arm-binutils-root/usr/bin/arm-linux-gnueabi-as"
FUNCTIONS = ("new", "dispose", "reset", "setprop", "fill")
# Link-only declarations. The vehicle resolves imports from its own Bionic libraries.
IMPORTS = {"libc": ("calloc", "free", "malloc", "memcpy", "memset", "pthread_mutex_lock", "pthread_mutex_unlock"),
           "libdl": ("dlopen", "dlsym"), "liblog": ("__android_log_print",)}


def build(work, zig, assembler):
    work.mkdir()
    env = os.environ.copy()
    libs = assembler.parent.parent / "lib/x86_64-linux-gnu"
    if libs.is_dir():
        env["LD_LIBRARY_PATH"] = str(libs) + os.pathsep + env.get("LD_LIBRARY_PATH", "")

    def run(*args):
        subprocess.run(args, env=env, cwd=work, check=True, timeout=120)

    cc = (zig, "cc", "-target", "arm-freestanding-eabi", "-mcpu=cortex_a8", "-mthumb", "-mfloat-abi=softfp",
          "-Os", "-fPIC", "-ffreestanding", "-fno-stack-protector", "-fno-exceptions", "-fno-unwind-tables",
          "-fno-asynchronous-unwind-tables", "-g0")
    ld = (zig, "ld.lld", "-m", "armelf_linux_eabi", "-shared", "--hash-style=sysv", "--build-id=none")
    for library, names in IMPORTS.items():
        (work / "imports.c").write_text("".join(f"void {name}(void) {{}}\n" for name in names), encoding="ascii")
        run(*cc, "-c", "imports.c", "-o", "imports.o")
        run(*ld, "-soname", library + ".so", "-o", library + ".so", "imports.o")
    (work / "ev6aac.c").write_bytes((SRC / "ev6aac.c").read_bytes())
    run(*cc, "-c", "ev6aac.c", "-o", "codec.o")
    run(*ld, "-z", "now", "--no-rosegment", "--no-undefined", "-soname", "libev6aac.so",
        "-o", "libev6aac.so", "codec.o", *(n + ".so" for n in IMPORTS))

    linker = assembler.with_name("arm-linux-gnueabi-ld")
    objcopy = assembler.with_name("arm-linux-gnueabi-objcopy")
    run(assembler, "-EL", "-march=armv7-a", "--fatal-warnings", "-o", "entry.o", SRC / "converter.S")
    run(linker, "-T", SRC / "utils.ld", "--defsym=dlopen_plt=0x33f0", "--defsym=dlsym_plt=0x33fc",
        "-o", "entry.elf", "entry.o")
    fragments = bytearray()
    for f in FUNCTIONS:
        run(objcopy, "-O", "binary", "-j", ".t_" + f, "entry.elf", f + ".bin")
        fragment = (work / (f + ".bin")).read_bytes()
        if not fragment or len(fragment) > 1024: raise ValueError("codec assembly length")
        fragments += len(fragment).to_bytes(2, "little") + fragment
    return {"libev6aac.so": (work / "libev6aac.so").read_bytes(), "converter.bin": bytes(fragments)}


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--zig", type=Path, default=ZIG)
    cli.add_argument("--assembler", type=Path, default=AS)
    cli.add_argument("--verify", action="store_true")
    args = cli.parse_args()
    with tempfile.TemporaryDirectory() as temp:
        r = Path(temp)
        payload = build(r / "a", args.zig.resolve(), args.assembler.resolve())
        if build(r / "b", args.zig.resolve(), args.assembler.resolve()) != payload:
            raise ValueError("독립 재빌드 결과 불일치")
    names = [SRC / n for n in ("ev6aac.c", "converter.S", "utils.ld", "recipe.json")] + [Path(__file__).resolve()]
    receipt = {"sources": {n.relative_to(ROOT).as_posix(): sha256(n.read_bytes()).hexdigest() for n in names},
               "outputs": {k: sha256(v).hexdigest() for k,v in payload.items()},
               "zig": subprocess.check_output([args.zig, "version"], text=True).strip()}
    payload["manifest.json"] = (json.dumps(receipt, indent=2, sort_keys=True) + "\n").encode("utf-8")
    if args.verify:
        for k,v in payload.items():
            if (OUT/k).read_bytes() != v: raise ValueError(k + " 지문 불일치")
    else:
        OUT.mkdir(exist_ok=True)
        for k,v in payload.items(): (OUT/k).write_bytes(v)
    print(json.dumps(receipt["outputs"]))


if __name__ == "__main__":
    main()
