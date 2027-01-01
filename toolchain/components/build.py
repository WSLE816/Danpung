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
    "ev-binder": "dp-manager/DEvBinder.jar",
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


def verify_bridge(data, classes):
    """All entry classes, all static targets and the three JNI registrations must still exist."""
    sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]
    try:
        import dalvik_verify as dv
        from d_native.elf import JNI_ROWS
    finally:
        del sys.path[:2]

    image = dv.DexImage(data, verify_header=True)
    expected = {"L" + path.removesuffix(".class") + ";" for path in classes}
    if set(image.classes) != expected or not data.startswith(b"dex\n035\0"):
        raise ValueError("보조 DEX 클래스 또는 Dalvik 형식 불일치")
    owner = "Lkr/danpung/usbexisting/WirelessPolicy;"
    bridge = image.classes[owner]
    rows = JNI_ROWS["libDWireless.so"]
    dv.verify_jni_bindings(data, {"libDWireless.so": {"RegisterNatives": rows}})
    for names, declarations in ((image.method_ids, bridge.methods), (image.field_ids, bridge.fields)):
        for ref, name, desc in names:
            if ref == owner and (name, desc) not in declarations:
                raise ValueError(f"보조 DEX 무선 브리지 참조 누락 {name} {desc}")


def dex_component(name, args, work, target):
    dst = work / "dex"
    dst.mkdir(parents=True)
    javac_opts, d8_opts = [], []
    if name == "pattern":
        base = SRC / "kr-cluster-pattern-r2"
        src = base / "kr"
        stubs = work / "signatures.jar"
        pack(stubs, compile_classes(args, base / "stubs", work / "stub"), (2026, 11, 7))
        javac_opts = ["-classpath", stubs, SRC / "kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"]
        d8_opts = ["--classpath", stubs]
        prefix = ("kr/danpung/clupat2/", "kr/danpung/usbexisting/WirelessPolicy.class")
        stamp = (2026, 11, 7)
    elif name == "climate-binder":
        src = SRC / "dp-climate-binder/kr"
        prefix = "kr/danpung/dclimate/"
        stamp = (2026, 12, 11)
    elif name == "ev-binder":
        # Compile against the common safety and service adapters. The optional
        # DEX only owns the EV endpoint, never a second copy of climate classes.
        src = SRC / "dp-ev-binder/kr"
        shared = work / "climate-api.jar"
        stamp = (2026, 12, 27)
        pack(shared, compile_classes(args, SRC / "dp-climate-binder/kr", work / "api"), stamp)
        javac_opts = ["-classpath", shared]
        d8_opts = ["--classpath", shared]
        prefix = "kr/danpung/dclimate/DEvBinderMain"
    elif name == "tbt-binder":
        src = SRC / "dp-tbt-binder/kr"
        javac_opts = [SRC / "kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"]
        prefix = ("kr/danpung/dtbt/", "kr/danpung/usbexisting/WirelessPolicy.class")
        stamp = (2026, 12, 12)
    else:
        src = SRC / "dp-usbwifi/kr"
        javac_opts = [SRC / "kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"]
        prefix = ("kr/danpung/grt/", "kr/danpung/usbexisting/WirelessPolicy.class")
        stamp = (2026, 11, 5)
    classes = compile_classes(args, src, work, javac_opts)
    if not classes or any(not n.startswith(prefix) for n in classes):
        raise ValueError(f"{name} 빌드에서 패키지 밖의 클래스가 생성되었습니다.")
    program = work / "program.jar"
    pack(program, classes, stamp)
    compiler = "D8"
    if name in {"tbt-binder", "provider", "pattern"}:
        # Reuse the pinned R8 distribution. These are separate Dalvik VMs:
        # root the entire entry package, the bridge and its exact native ABI.
        # Drop only unreachable Java helpers. Never rename classes or methods.
        compiler = "R8"
        keep = work / "component.pro"
        keep.write_text(
            "-dontobfuscate\n-dontoptimize\n"
            "-keepattributes *Annotation*,Signature,Exceptions,InnerClasses,EnclosingMethod\n"
            f"-keep class {prefix[0].replace('/', '.')}** {{ *; }}\n"
            "-keep class kr.danpung.usbexisting.WirelessPolicy {\n"
            "    private <init>();\n    private static native <methods>;\n}\n",
            encoding="ascii", newline="\n",
        )
        d8_opts.extend(["--pg-conf", keep])
    run([args.java, *JAVA_FAST_OPTS, "-cp", args.r8, "com.android.tools.r8." + compiler,
         "--release", "--min-api", "18", "--no-desugaring", "--lib", args.android_jar,
         *d8_opts, "--output", dst, program])
    if set(dst.glob("*.dex")) != {dst / "classes.dex"}:
        raise ValueError(f"{name} 보조 프로그램은 단일 DEX여야 합니다.")
    entries = {"classes.dex": (dst / "classes.dex").read_bytes()}
    if compiler == "R8":
        verify_bridge(entries["classes.dex"], classes)
    if name == "pattern":
        # A closed, data-only catalogue. No commands or APK input are read on the car.
        catalog = SRC / "d-native/crates/d-core/src/ctl/pattern/catalog.hex"
        entries["kr/danpung/clupat2/cases.bin"] = bytes.fromhex(catalog.read_text(encoding="ascii"))
    pack(target, entries, stamp)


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
