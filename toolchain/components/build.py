#!/usr/bin/env python3
"""단풍의 Android DEX 도우미를 빌드한다."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "src"
PINS = json.loads((ROOT / "packaging/binary-pins.json").read_text(encoding="utf-8"))
ANDROID_PINS = json.loads((ROOT / "toolchain/manager/release.json").read_text(encoding="utf-8"))["tools_sha256"]
CACHE = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "danpung" / "android"
MEMBERS = {
    "climate-binder": "dp-manager/DClimateBinder.jar",
    "tbt-binder": "dp-manager/DTbtBinder.jar",
    "provider": "dp-usbwifi/provider.jar",
    "pattern": "dp-manager/pattern.jar",
}


def digest(path):
    with path.open("rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def run(argv):
    subprocess.run([str(a) for a in argv], check=True)


def pack(path, content, date):
    with zipfile.ZipFile(path, "x") as jar:
        for name, data in sorted(content.items()):
            info = zipfile.ZipInfo(name, (*date, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            jar.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)


JAVA_FAST_OPTS = ["-XX:TieredStopAtLevel=1", "-XX:+UseParallelGC", "-XX:ActiveProcessorCount=8"] if os.name == "nt" else []


def compile_classes(args, src, work, extra=()):
    out = work / "classes"
    out.mkdir(parents=True)
    run([args.java, *JAVA_FAST_OPTS, "com.sun.tools.javac.Main", "-encoding", "UTF-8", "-source", "7",
         "-target", "7", "-g:none", "-Xlint:-options", "-bootclasspath", args.android_jar,
         *extra, "-d", out, *sorted(src.rglob("*.java"))])
    return {p.relative_to(out).as_posix(): p.read_bytes() for p in out.rglob("*.class")}


def dex_component(name, args, work, target):
    dst = work / "dex"
    dst.mkdir(parents=True)
    javac_opts, d8_opts = [], []
    if name == "pattern":
        base = SRC / "kr-cluster-pattern-r2"
        src = base / "kr"
        stubs = work / "signatures.jar"
        pack(stubs, compile_classes(args, base / "stubs", work / "stub"), (2026, 11, 7))
        javac_opts = ["-classpath", stubs]
        d8_opts = ["--classpath", stubs]
        prefix = "kr/danpung/clupat2/"
        stamp = (2026, 11, 7)
    elif name == "climate-binder":
        src = SRC / "dp-climate-binder/kr"
        prefix = "kr/danpung/dclimate/"
        stamp = (2026, 12, 11)
    elif name == "tbt-binder":
        src = SRC / "dp-tbt-binder/kr"
        prefix = "kr/danpung/dtbt/"
        stamp = (2026, 12, 12)
    else:
        src = SRC / "dp-usbwifi/kr"
        prefix = "kr/danpung/grt/"
        stamp = (2026, 11, 5)
    classes = compile_classes(args, src, work, javac_opts)
    if not classes or any(not n.startswith(prefix) for n in classes):
        raise ValueError(f"{name} 빌드에서 패키지 밖의 클래스가 생성되었습니다.")
    program = work / "program.jar"
    pack(program, classes, stamp)
    run([args.java, *JAVA_FAST_OPTS, "-cp", args.r8, "com.android.tools.r8.D8", "--release", "--min-api", "18",
         "--no-desugaring", "--lib", args.android_jar, *d8_opts, "--output", dst, program])
    pack(target, {"classes.dex": (dst / "classes.dex").read_bytes()}, stamp)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("component", choices=["all", *MEMBERS])
    p.add_argument("--output", type=Path, required=True, help="새 출력 디렉터리")
    p.add_argument("--check-release", action="store_true")
    p.add_argument("--java", default="java")
    p.add_argument("--android-jar", type=Path)
    p.add_argument("--r8", type=Path, default=CACHE / "r8.jar")
    args = p.parse_args()
    todo = tuple(MEMBERS) if args.component == "all" else (args.component,)
    if args.android_jar is None and os.environ.get("ANDROID_HOME"):
        args.android_jar = Path(os.environ["ANDROID_HOME"]) / "platforms/android-18/android.jar"
    if args.android_jar is None:
        p.error("--android-jar 또는 ANDROID_HOME이 필요합니다.")
    for path, key in ((args.r8, "d8_jar"), (args.android_jar, "android_api18_jar")):
        if digest(path) != ANDROID_PINS[key]:
            raise ValueError(f"빌드 입력 SHA-256 불일치: {path}")
    if args.output.exists():
        raise ValueError(f"새 출력 디렉터리를 지정하세요: {args.output}")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as tmp:
        temp = Path(tmp)
        dest = temp / "output"
        for name in todo:
            work = temp / name
            work.mkdir()
            target = dest / MEMBERS[name]
            target.parent.mkdir(parents=True, exist_ok=True)
            dex_component(name, args, work, target)
            actual = digest(target)
            if args.check_release and actual != PINS[MEMBERS[name]]:
                raise ValueError(f"{MEMBERS[name]} SHA-256 불일치: {actual}")
            print(f"{actual}  {MEMBERS[name]}")
        dest.rename(args.output)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
