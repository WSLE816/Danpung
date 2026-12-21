#!/usr/bin/env python3
"""합성 계기판을 두 가지 차로 제한으로 빌드하고 DEX에서 얻은 코드의 표시 결과를 비교한다."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import zipfile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
LANES = ROOT / "src/kr-lanes"
EXAMPLE = HERE / "example"


def run(argv):
    subprocess.run([str(x) for x in argv], check=True)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--java", default="java")
    p.add_argument("--android-jar", type=Path)
    p.add_argument("--r8", type=Path)
    p.add_argument("--smali-classpath")
    p.add_argument("--output", type=Path, required=True, help="새 결과 디렉터리")
    args = p.parse_args()
    if args.android_jar is None and os.environ.get("ANDROID_HOME"):
        args.android_jar = Path(os.environ["ANDROID_HOME"]) / "platforms/android-18/android.jar"
    if args.android_jar is None:
        p.error("--android-jar 또는 ANDROID_HOME이 필요합니다.")
    if args.output.exists():
        p.error("새 출력 경로를 지정하세요.")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as tmp:
        work = Path(tmp)
        result = work / "result"
        result.mkdir()
        stub_classes = work / "stub-classes"
        stub_classes.mkdir()
        run([args.java, "com.sun.tools.javac.Main", "-source", "7", "-target", "7", "-g:none",
             "-Xlint:-options", "-bootclasspath", args.android_jar, "-d", stub_classes,
             EXAMPLE / "api/LaneOutput.java"])
        signatures = work / "display-api.jar"
        with zipfile.ZipFile(signatures, "x") as jar:
            jar.write(stub_classes / "sample/dashboard/LaneOutput.class", "sample/dashboard/LaneOutput.class")
        java_src = LANES / "DanpungLegacyLanes.java"
        original = java_src.read_text(encoding="utf-8")
        limit = "MAX_LANES = 8,"
        if original.count(limit) != 1:
            raise ValueError("차로 상한 상수 확인 필요")
        modified = work / java_src.name
        modified.write_text(original.replace(limit, "MAX_LANES = 4,"), encoding="utf-8")
        results = {}
        for name, parser, expected in (("panel8", java_src, [1, 6]), ("panel4", modified, [1, 0])):
            dex = result / (name + ".dex")
            cmd = [sys.executable, HERE / "build.py", "--java", args.java, "--android-jar", args.android_jar,
                   "--api-jar", signatures, "--smali-dir", EXAMPLE / "smali", "--output", dex,
                   "--java-source", parser, "--java-source", LANES / "DanpungPhoneFrame.java",
                   "--java-source", LANES / "DLanesBridge.java", "--java-source", LANES / "DLanesCodec.java",
                   "--java-source", LANES / "NativeFiles.java",
                   "--java-source", EXAMPLE / "LanePanel.java"]
            if args.smali_classpath:
                cmd += ["--smali-classpath", args.smali_classpath]
            if args.r8:
                cmd += ["--r8", args.r8]
            run(cmd)
            jvm = work / (name + ".jar")
            run([sys.executable, "-m", "enjarify.main", dex, "-o", jvm])
            counts = []
            for count in (1, 6):
                frame = f"{count:02x}" + "01010000" * count
                printed = subprocess.check_output([args.java, "-cp", str(jvm), "sample.dashboard.LanePanel", frame],
                                                  text=True)
                counts.append(int(printed.strip()))
            if counts != expected:
                raise ValueError(f"{name} 표시 결과 불일치: {counts}")
            results[name] = {"sha256": hashlib.sha256(dex.read_bytes()).hexdigest(), "displayed_lanes": counts}
        before, after = result / "panel8.dex", result / "panel4.dex"
        delta = result / "lane-panel.lpd"
        run([sys.executable, ROOT / "tools/mkdelta.py", before, after, delta])
        rebuild = runpy.run_path(str(ROOT / "tools/vehicle_port.py"))["delta_result"]
        if rebuild(before.read_bytes(), delta.read_bytes()) != after.read_bytes():
            raise ValueError("델타 재구성 불일치")
        (result / "result.json").write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")
        result.rename(args.output)
        print(json.dumps(results), flush=True)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
