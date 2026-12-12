"""Run the Manager UI contract on the host JVM using the shared KitKat view stubs."""
import json
import runpy
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path


ROOT = Path(__file__).resolve().parents[2]


def main():
    manager = ROOT / "toolchain/manager"
    version = json.loads((manager / "release.json").read_text(encoding="utf-8"))
    manifest = ET.parse(manager / "app/AndroidManifest.xml").getroot()
    resources = ET.parse(manager / "app/res/values/strings.xml").getroot()
    android = "{http://schemas.android.com/apk/res/android}"
    assert manifest.get(android + "versionName") == resources.findtext("string[@name='version_name']") == version["versionName"]
    assert manifest.get(android + "versionCode") == resources.findtext("integer[@name='version_code']") == str(version["versionCode"])
    kitkat = runpy.run_path(str(ROOT / "tests/climate/test_manager_kitkat_drawables.py"))
    with tempfile.TemporaryDirectory(prefix="r4_mgr_ui_") as temp:
        work = Path(temp)
        sources = []
        for name, code in kitkat["KITKAT_STUBS"].items():
            if name == "android/widget/TextView.java":
                # Retain the colour supplied through the real TextView API for badge assertions.
                stub = "public void setTextColor(int color) {}"
                assert code.count(stub) == 1
                code = code.replace(stub, "private int color;\n"
                                    "public void setTextColor(int color) { this.color = color; }\n"
                                    "public int getCurrentTextColor() { return color; }")
            path = work / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(code, encoding="utf-8", newline="\n")
            sources.append(path)
        sources.extend(kitkat["MANAGER_SRC"].glob("*.java"))
        sources.append(ROOT / "tests/core/ManagerUiContractTest.java")
        classes = work / "classes"
        kitkat["compile_java"](sources, classes)
        subprocess.run([kitkat["jdk"]("java"), "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                        "-Dstderr.encoding=UTF-8", "-cp", str(classes),
                        "kr.danpung.manager.ManagerUiContractTest", *sys.argv[1:]], check=True)


if __name__ == "__main__":
    main()
