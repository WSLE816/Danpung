"""합성 프로젝션 이벤트를 시험하고, 선택한 공식 SDK로 앱을 컴파일한다."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from xml.etree import ElementTree
import zipfile


ROOT = Path(__file__).resolve().parent
MOD = ROOT / "projection-observer"
SRC = MOD / "app" / "java" / "kr" / "danpung" / "example" / "projection"
SDK_HASH = "48e362e3ec83d826c384b21c8237eb475d87b4e4c9dbc7bcc7dfcc1178b68368"


def jdk(name):
    home = os.environ.get("JAVA_HOME")
    if home:
        binary = Path(home) / "bin" / (name + ".exe" if os.name == "nt" else name)
        if binary.is_file():
            return str(binary)
    executable = shutil.which(name)
    if executable:
        return executable
    raise SystemExit(f"{name} 실행 파일이 필요합니다. JDK를 설치하고 JAVA_HOME을 지정하세요.")


def check_declarations():
    mod = json.loads((MOD / "mod.json").read_text(encoding="utf-8"))
    manifest = ElementTree.parse(MOD / "app" / "AndroidManifest.xml").getroot()
    package = manifest.get("package")
    if mod["projection"] != {"events": True} or mod["apps"][0]["package"] != package:
        raise ValueError("프로젝션 구독과 Android 패키지 선언이 일치해야 합니다.")
    launcher = mod["provides"]["launcher"][0]
    name = "{http://schemas.android.com/apk/res/android}name"
    activities = [a.get(name) for a in manifest.findall("application/activity")]
    if launcher["package"] != package or launcher["class"] not in activities:
        raise ValueError("런처와 매니페스트의 화면 선언이 일치해야 합니다.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sdk-zip", type=Path, help="HMG-API 공식 모드 SDK 압축 파일")
    parser.add_argument("--android-jar", type=Path, help="Android 플랫폼의 android.jar")
    args = parser.parse_args()
    if bool(args.sdk_zip) != bool(args.android_jar):
        parser.error("SDK 확인에는 --sdk-zip과 --android-jar가 모두 필요합니다.")
    check_declarations()
    with tempfile.TemporaryDirectory() as scratch:
        out = Path(scratch)
        javac = [jdk("javac"), "--release", "8", "-encoding", "UTF-8", "-Xlint:-options"]
        subprocess.run([*javac, "-d", out, SRC / "ProjectionState.java",
                        ROOT / "tests" / "ProjectionStateTest.java"], check=True)
        subprocess.run([jdk("java"), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                        "-cp", out, "kr.danpung.example.projection.ProjectionStateTest"], check=True)
        if args.sdk_zip:
            if hashlib.sha256(args.sdk_zip.read_bytes()).hexdigest() != SDK_HASH:
                raise ValueError("고정한 HMG-API SDK의 SHA-256과 다릅니다.")
            with zipfile.ZipFile(args.sdk_zip) as sdk:
                client = out / "hmgapi-client.jar"
                client.write_bytes(sdk.read("lib/hmgapi-client.jar"))
            if not args.android_jar.is_file():
                raise FileNotFoundError(args.android_jar)
            classpath = os.pathsep.join(map(str, (args.android_jar, client)))
            subprocess.run([*javac, "-cp", classpath, "-d", out, *sorted(SRC.glob("*.java"))], check=True)
            print("공식 HMG-API 클라이언트와 Android 플랫폼을 사용한 컴파일 통과")


if __name__ == "__main__":
    main()
