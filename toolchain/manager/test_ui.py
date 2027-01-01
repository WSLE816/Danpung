"""Run the Manager UI contract on the host JVM using the shared KitKat view stubs."""
import hashlib
import json
import os
import zipfile
import runpy
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from build import jdk  # noqa: E402


def compile_app(work):
    """관리 앱 전체와 화면 시험을 컴파일하고 클래스 폴더를 돌려준다. 실제 DCore까지 잇는 시험도 이 클래스를 쓴다."""
    kitkat = runpy.run_path(str(ROOT / "tests/climate/test_manager_kitkat_drawables.py"))
    sources = []
    for name, code in kitkat["KITKAT_STUBS"].items():
        path = work / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(code, encoding="utf-8", newline="\n")
        sources.append(path)
    sources.extend(kitkat["MANAGER_SRC"].glob("*.java"))
    sources.append(ROOT / "tests/core/ManagerUiContractTest.java")
    classes = work / "classes"
    kitkat["compile_java"](sources, classes)
    return classes


def command(java, classes, *args):
    return [java, "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", str(classes),
            "kr.danpung.manager.ManagerUiContractTest", *args]


def restored_app(work, classes, apk):
    """Run the actual DEX with the test runner and API shims only. Never shadow a missing product class."""
    sys.path.insert(0, str(ROOT))
    from tests.core.candidate_artifacts import translate_rail

    test_jar = work / "ui-harness.jar"
    with zipfile.ZipFile(test_jar, "x") as target:
        for path in sorted(classes.rglob("*.class")):
            name = path.relative_to(classes).as_posix()
            if name.startswith(("android/", "kr/danpung/manager/ManagerUiContractTest")):
                target.write(path, name)
    app_jar = work / "ui-from-dex.jar"
    with zipfile.ZipFile(apk) as package:
        if [n for n in package.namelist() if n.endswith(".dex")] != ["classes.dex"]:
            raise ValueError("관리 앱 단일 DEX 필요")
        dex = package.read("classes.dex")
    translate_rail(dex, "manager", app_jar, roots=("kr/danpung/manager/",))
    with zipfile.ZipFile(app_jar) as archive:
        for name in ("MainActivity", "VehicleDemoActivity"):
            archive.getinfo("kr/danpung/manager/" + name + ".class")
    print(f"Manager UI DEX sha256={hashlib.sha256(dex).hexdigest()}", flush=True)
    return os.pathsep.join((str(app_jar), str(test_jar), os.environ["DANPUNG_ANDROID_JAR"]))


def main():
    manager = ROOT / "toolchain/manager"
    version = json.loads((manager / "release.json").read_text(encoding="utf-8"))
    manifest = ET.parse(manager / "app/AndroidManifest.xml").getroot()
    resources = ET.parse(manager / "app/res/values/strings.xml").getroot()
    android = "{http://schemas.android.com/apk/res/android}"
    assert manifest.get(android + "versionName") == resources.findtext("string[@name='version_name']") == version["versionName"]
    assert manifest.get(android + "versionCode") == resources.findtext("integer[@name='version_code']") == str(version["versionCode"])
    with tempfile.TemporaryDirectory(prefix="r4_mgr_ui_") as temp:
        work = Path(temp)
        classes = compile_app(work)
        args = sys.argv[1:]
        if args[:1] == ["--apk"]:
            if len(args) < 2:
                raise ValueError("--apk 뒤에 검사할 APK 경로가 필요합니다.")
            classes = restored_app(work, classes, Path(args[1]))
            args = args[2:]
        cmd = command(jdk("java"), classes, *args)
        subprocess.run([cmd[0], "-Xverify:all", *cmd[1:]], check=True)


if __name__ == "__main__":
    main()
