#!/usr/bin/env python3
"""명시한 Java 소스와 검토한 smali 소스 트리를 단일 API 18 DEX로 빌드한다."""
from argparse import ArgumentParser
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile


ROOT = Path(__file__).resolve().parents[2]
CACHE = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "danpung/android"


def run(argv):
    subprocess.run([str(x) for x in argv], check=True)


def build(args, work):
    pins = json.loads((ROOT / "toolchain/manager/release.json").read_text(encoding="utf-8"))["tools_sha256"]
    for path, key in ((args.android_jar, "android_api18_jar"), (args.r8, "d8_jar")):
        with path.open("rb") as src:
            if hashlib.file_digest(src, "sha256").hexdigest() != pins[key]:
                raise ValueError(f"빌드 도구 지문 불일치: {path}")
    if not args.java_source or any(not p.is_file() or p.suffix != ".java" for p in args.java_source):
        raise ValueError("--java-source에 컴파일할 .java 파일을 지정하세요.")
    if not args.smali_dir.is_dir() or not next(args.smali_dir.rglob("*.smali"), None):
        raise ValueError("--smali-dir에 컴파일할 smali 소스 트리를 지정하세요.")
    if any(not p.is_file() for p in args.api_jar):
        raise ValueError("--api-jar 파일이 없습니다.")
    classes = work / "classes"
    classes.mkdir()
    javac = [args.java, "com.sun.tools.javac.Main", "-encoding", "UTF-8", "-source", "7", "-target", "7",
             "-Xlint:-options", "-g:none", "-bootclasspath", args.android_jar]
    if args.api_jar:
        javac += ["-classpath", os.pathsep.join(map(str, args.api_jar))]
    run([*javac, "-d", classes, *args.java_source])
    program = work / "program.jar"
    with zipfile.ZipFile(program, "x") as jar:
        for f in sorted(classes.rglob("*.class")):
            info = zipfile.ZipInfo(f.relative_to(classes).as_posix(), (1980, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            jar.writestr(info, f.read_bytes())
    smali = ([args.java, "-cp", args.smali_classpath, "org.jf.smali.Main"]
             if args.smali_classpath else ["smali"])
    base = work / "base.dex"
    run([*smali, "assemble", "--api", "18", "-o", base, args.smali_dir])
    dex = work / "dex"
    dex.mkdir()
    d8 = [args.java, "-cp", args.r8, "com.android.tools.r8.D8", "--release", "--min-api", "18",
          "--no-desugaring", "--lib", args.android_jar]
    for signature in args.api_jar:
        d8 += ["--classpath", signature]
    run([*d8, "--output", dex, program, base])
    result = dex / "classes.dex"
    if set(dex.iterdir()) != {result} or result.read_bytes()[:8] != b"dex\n035\0":
        raise ValueError("단일 DEX035 결과가 필요합니다.")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("xb") as dest, result.open("rb") as src:
        shutil.copyfileobj(src, dest)
    print(args.output)


def main():
    p = ArgumentParser(description=__doc__)
    p.add_argument("--java-source", type=Path, action="append", required=True)
    p.add_argument("--smali-dir", type=Path, required=True)
    p.add_argument("--api-jar", type=Path, action="append", default=[])
    p.add_argument("--android-jar", type=Path)
    p.add_argument("--r8", type=Path, default=CACHE / "r8.jar")
    p.add_argument("--java", default="java")
    p.add_argument("--smali-classpath", help="시스템 smali 명령 대신 사용할 smali 및 의존 JAR 클래스패스")
    p.add_argument("--output", type=Path, required=True, help="새 DEX 파일 경로")
    args = p.parse_args()
    if args.android_jar is None and os.environ.get("ANDROID_HOME"):
        args.android_jar = Path(os.environ["ANDROID_HOME"]) / "platforms/android-18/android.jar"
    if args.android_jar is None:
        p.error("--android-jar 또는 ANDROID_HOME이 필요합니다.")
    if args.output.exists():
        p.error("새 출력 경로를 지정하세요.")
    with tempfile.TemporaryDirectory() as tmp:
        build(args, Path(tmp))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
