"""Run the Manager UI contract on the host JVM using the shared KitKat view stubs."""
import json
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


def main():
    manager = ROOT / "toolchain/manager"
    version = json.loads((manager / "release.json").read_text(encoding="utf-8"))
    manifest = ET.parse(manager / "app/AndroidManifest.xml").getroot()
    resources = ET.parse(manager / "app/res/values/strings.xml").getroot()
    android = "{http://schemas.android.com/apk/res/android}"
    assert manifest.get(android + "versionName") == resources.findtext("string[@name='version_name']") == version["versionName"]
    assert manifest.get(android + "versionCode") == resources.findtext("integer[@name='version_code']") == str(version["versionCode"])
    with tempfile.TemporaryDirectory(prefix="r4_mgr_ui_") as temp:
        subprocess.run(command(jdk("java"), compile_app(Path(temp)), *sys.argv[1:]), check=True)


if __name__ == "__main__":
    main()
