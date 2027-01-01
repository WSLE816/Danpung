#!/usr/bin/env python3
"""단풍 관리 앱의 APK를 빌드·서명하고 공개 배포본과 대조한다."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
import xml.etree.ElementTree as ET
import zipfile


HERE = Path(__file__).resolve().parent
APP = HERE / "app"
RELEASE = json.loads((HERE / "release.json").read_text(encoding="utf-8"))
MAVEN = "https://dl.google.com/dl/android/maven2/com/android/tools/"
AAPT2_WIN_URL = MAVEN + "build/aapt2/8.3.2-10880808/aapt2-8.3.2-10880808-windows.jar"
AAPT2_WIN_SHA256 = "accc1e00e028708576dd207ffce67425d55779db3b824918d70302b2a2a3664b"
TOOLS = {
    "r8.jar": ("d8_jar", MAVEN + "r8/8.3.37/r8-8.3.37.jar"),
    "aapt2-linux.jar": (
        "aapt2_distribution",
        MAVEN + "build/aapt2/8.3.2-10880808/aapt2-8.3.2-10880808-linux.jar",
    ),
}
CACHE = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "danpung" / "android"
PACKAGE = "kr.danpung.manager"
ACTIVITY = PACKAGE + ".MainActivity"
# 관리 앱이 쓸 수 있는 Android 권한은 GitHub 업데이트에 필요한 이 둘뿐이다.
PERMISSIONS = ("android.permission.ACCESS_NETWORK_STATE", "android.permission.INTERNET")
LEGACY_V1_SECURITY = "jdk.jar.disabledAlgorithms=MD2, MD5, RSA keySize < 1024\n"


def verify_file(path, digest):
    if not path.is_file():
        raise ValueError(f"파일을 찾을 수 없습니다: {path}")
    with path.open("rb") as source:
        actual = hashlib.file_digest(source, "sha256").hexdigest()
    if actual != digest:
        raise ValueError(f"SHA-256 불일치: {path}\n예상 {digest}\n실제 {actual}")


def fetch(cache):
    cache.mkdir(parents=True, exist_ok=True)
    items = [("r8.jar", RELEASE["tools_sha256"]["d8_jar"], TOOLS["r8.jar"][1])]
    if sys.platform == "win32":
        items.append(("aapt2-windows.jar", AAPT2_WIN_SHA256, AAPT2_WIN_URL))
    else:
        items.append(("aapt2-linux.jar", RELEASE["tools_sha256"]["aapt2_distribution"], TOOLS["aapt2-linux.jar"][1]))
    for name, expected, url in items:
        dest = cache / name
        if dest.exists():
            verify_file(dest, expected)
            continue
        with tempfile.TemporaryDirectory(dir=cache) as download:
            temp = Path(download) / name
            with urllib.request.urlopen(url, timeout=90) as src, temp.open("xb") as out:
                shutil.copyfileobj(src, out)
            verify_file(temp, expected)
            os.replace(temp, dest)
        print(f"검증 완료 {name}")


def run(argv, env=None, capture=False):
    if capture:
        result = subprocess.run([str(a) for a in argv], cwd=APP, env=env,
                                text=True, encoding="utf-8", errors="replace",
                                capture_output=True, timeout=300)
        if result.returncode != 0:
            raise ValueError(f"{Path(str(argv[0])).name} 실패:\n{result.stdout}\n{result.stderr}")
        return result.stdout
    subprocess.run([str(a) for a in argv], cwd=APP, env=env, check=True)
    return ""


def check_version(app, release):
    """Check the resource table inputs as well as the installer's manifest."""
    manifest = ET.parse(app / "AndroidManifest.xml").getroot()
    values = ET.parse(app / "res/values/strings.xml").getroot()
    for key, resource in (("versionName", "string[@name='version_name']"),
                          ("versionCode", "integer[@name='version_code']")):
        expected = str(release[key])
        attribute = manifest.get("{http://schemas.android.com/apk/res/android}" + key)
        entries = [item.text for item in values.findall(resource)]
        if attribute != expected or entries != [expected]:
            raise ValueError(f"관리 앱 {key} 불일치 (release={expected}, manifest={attribute}, resources={entries})")


def build(args, work):
    check_version(APP, RELEASE)
    if sys.platform not in ("linux", "win32"):
        raise ValueError("Linux x86-64, WSL2 Linux 또는 Windows x64에서 실행하세요.")
    r8 = args.r8 or (args.cache / "r8.jar")
    if sys.platform == "win32":
        aapt_dist = args.aapt2 or (args.cache / "aapt2-windows.jar")
        aapt_sha = AAPT2_WIN_SHA256
        aapt_member = "aapt2.exe"
    else:
        aapt_dist = args.aapt2 or (args.cache / "aapt2-linux.jar")
        aapt_sha = RELEASE["tools_sha256"]["aapt2_distribution"]
        aapt_member = "aapt2"
    verify_file(r8, RELEASE["tools_sha256"]["d8_jar"])
    verify_file(aapt_dist, aapt_sha)
    verify_file(args.android_jar, RELEASE["tools_sha256"]["android_api18_jar"])
    classes = work / "classes"
    dex = work / "dex"
    classes.mkdir()
    dex.mkdir()
    sources = sorted((APP / "src").rglob("*.java"))
    java_fast = ["-XX:TieredStopAtLevel=1", "-XX:+UseParallelGC", "-XX:ActiveProcessorCount=8"] if os.name == "nt" else []
    run([args.java, *java_fast, "com.sun.tools.javac.Main", "-encoding", "UTF-8", "-source", "7",
         "-target", "7", "-g:none", "-Xlint:-options", "-bootclasspath", args.android_jar,
         "-d", classes, *sources])
    program = work / "program.jar"
    with zipfile.ZipFile(program, "w") as jar:
        for path in sorted(classes.rglob("*.class")):
            info = zipfile.ZipInfo(path.relative_to(classes).as_posix(), (1980, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            jar.writestr(info, path.read_bytes())
    # The management app has no JNI library. Keep Activity entry points,
    # Android callbacks and original names. Do not inline or rewrite bodies.
    keep = work / "manager.pro"
    keep.write_text(
        "-dontobfuscate\n-dontoptimize\n"
        "-keepattributes *Annotation*,InnerClasses,EnclosingMethod,Signature,Exceptions\n"
        "-keep class * extends android.app.Activity { *; }\n"
        "-keepclassmembers class * { public <methods>; protected <methods>; }\n",
        encoding="ascii", newline="\n",
    )
    run([args.java, *java_fast, "-cp", r8, "com.android.tools.r8.R8", "--release", "--min-api", "17",
         "--no-desugaring", "--lib", args.android_jar, "--pg-conf", keep, "--output", dex, program])
    if set(dex.glob("*.dex")) != {dex / "classes.dex"}:
        raise ValueError("관리 앱은 단일 DEX여야 합니다.")
    aapt = work / aapt_member
    with zipfile.ZipFile(aapt_dist) as jar:
        aapt.write_bytes(jar.read(aapt_member))
    if sys.platform != "win32":
        aapt.chmod(0o755)
    resources = work / "res.zip"
    apk = work / "unsigned.apk"
    run([aapt, "compile", "--no-crunch", "--dir", "res", "-o", resources])
    run([aapt, "link", "-I", args.android_jar, "--manifest", APP / "AndroidManifest.xml",
         "--min-sdk-version", "17", "--target-sdk-version", "18", "-o", apk, resources])
    with zipfile.ZipFile(apk, "a") as out:
        dex_info = zipfile.ZipInfo("classes.dex", (1980, 1, 1, 0, 0, 0))
        dex_info.create_system = 3
        dex_info.external_attr = 0o100644 << 16
        out.writestr(dex_info, (dex / "classes.dex").read_bytes(),
                     compress_type=zipfile.ZIP_DEFLATED)
    return apk, aapt


def check_permissions(badging):
    """요청하는 권한이 PERMISSIONS와 정확히 같은지 확인한다. 빠지거나 더 있거나 다른 방식으로 적은 권한을 모두 거절한다."""
    found = sorted(line for line in badging.splitlines() if "permission" in line.split(":", 1)[0])
    if found != [f"uses-permission: name='{name}'" for name in PERMISSIONS]:
        raise ValueError("관리 앱에 허용한 Android 권한과 다릅니다: " + ", ".join(found))


def inspect_signed(apk, aapt, java, work):
    """API 17 호환 v1 서명, 배징, 허용 권한, 인증서 지문을 검사한다."""
    security = work / "legacy-v1.security"
    security.write_text(LEGACY_V1_SECURITY, encoding="ascii")
    with zipfile.ZipFile(apk) as z:
        names = sorted(z.namelist())
        if z.testzip() is not None:
            raise ValueError("서명된 APK CRC 검증 실패")
        if z.read("classes.dex")[:8] != b"dex\n035\0":
            raise ValueError("DEX035 형식이 아닙니다")
        if any(n.startswith("lib/") for n in names):
            raise ValueError("관리 앱에 네이티브 라이브러리가 포함될 수 없습니다")
        certs = [n for n in names if n.startswith("META-INF/") and n.endswith(".RSA")]
        if len(certs) != 1:
            raise ValueError("단일 v1 RSA 서명 블록이 필요합니다")
        cert_block = z.read(certs[0])
    badging = run([aapt, "dump", "badging", apk], capture=True)
    for needle in (
        f"package: name='{PACKAGE}' versionCode='{RELEASE['versionCode']}' versionName='{RELEASE['versionName']}'",
        "minSdkVersion:'17'",
        "targetSdkVersion:'18'",
        f"launchable-activity: name='{ACTIVITY}'",
        "application-icon-160:'res/drawable-mdpi-v4/ic_launcher.png'",
        "application-icon-480:'res/drawable-xxhdpi-v4/ic_launcher.png'",
    ):
        if needle not in badging:
            raise ValueError("APK badging 누락: " + needle)
    check_permissions(badging)
    java_fast = ["-XX:TieredStopAtLevel=1", "-XX:+UseParallelGC", "-XX:ActiveProcessorCount=8"] if os.name == "nt" else []
    verified = run([
        java, *java_fast, "-Djava.security.properties=" + str(security),
        "sun.security.tools.jarsigner.Main", "-verify", "-verbose", "-certs", apk,
    ], capture=True)
    if "jar verified." not in verified:
        raise ValueError("jarsigner v1 서명 검증 실패")
    block_path = work / "block.rsa"
    block_path.write_bytes(cert_block)
    printed = run([java, *java_fast, "sun.security.tools.keytool.Main", "-printcert", "-file", block_path], capture=True)
    found = re.search(r"SHA256:\s*([0-9A-Fa-f:]+)", printed)
    if not found:
        raise ValueError("인증서 SHA-256 지문을 읽을 수 없습니다")
    return names, found.group(1).replace(":", "").lower()


def sign_apk(unsigned_apk, aapt, args, work):
    """API 17 호환 v1 SHA1withRSA/SHA1 서명을 적용하고 결과를 검사한다."""
    if not args.keystore or not args.password_file:
        raise ValueError("서명에는 --keystore와 --password-file이 모두 필요합니다.")
    keystore = args.keystore.resolve()
    pw_file = args.password_file.resolve()
    if not keystore.is_file() or not pw_file.is_file():
        raise ValueError("키스토어 또는 비밀번호 파일을 찾을 수 없습니다.")
    signed = work / "DanpungManager.signed.apk"
    if args.apksigner:
        signer = args.apksigner.resolve()
        verify_file(signer, RELEASE["tools_sha256"]["apksigner_jar"])
        run([
            args.java, "-jar", signer, "sign", "--min-sdk-version", "17",
            "--v1-signing-enabled", "true", "--v2-signing-enabled", "false",
            "--v3-signing-enabled", "false", "--v4-signing-enabled", "false",
            "--ks", keystore, "--ks-key-alias", args.alias,
            "--ks-pass", "file:" + str(pw_file),
            "--out", signed, unsigned_apk,
        ], capture=True)
    else:
        password = pw_file.read_text(encoding="utf-8").strip()
        if not password:
            raise ValueError("비밀번호 파일이 비어 있습니다.")
        security = work / "legacy-v1.security"
        security.write_text(LEGACY_V1_SECURITY, encoding="ascii")
        env = dict(os.environ, DANPUNG_CONTROL_STOREPASS=password)
        run([
            args.java, "-Djava.security.properties=" + str(security),
            "sun.security.tools.jarsigner.Main",
            "-keystore", keystore,
            "-storepass:env", "DANPUNG_CONTROL_STOREPASS",
            "-keypass:env", "DANPUNG_CONTROL_STOREPASS",
            "-sigalg", "SHA1withRSA", "-digestalg", "SHA1",
            "-signedjar", signed, unsigned_apk, args.alias,
        ], env=env, capture=True)
    archive_members, cert_sha256 = inspect_signed(signed, aapt, args.java, work)
    return signed, archive_members, cert_sha256


def members(path):
    with zipfile.ZipFile(path) as apk:
        return {entry.filename: hashlib.sha256(apk.read(entry)).hexdigest()
                for entry in apk.infolist() if not entry.filename.startswith("META-INF/")}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("fetch", "verify", "build", "sign"))
    parser.add_argument("--cache", type=Path, default=CACHE)
    parser.add_argument("--java", default="java", help="JDK 17의 java 실행 파일")
    parser.add_argument("--android-jar", type=Path, help="API 18 플랫폼의 android.jar")
    parser.add_argument("--r8", type=Path, help="R8/D8 JAR 경로 (기본: --cache/r8.jar)")
    parser.add_argument("--aapt2", type=Path, help="AAPT2 Linux JAR 경로 (기본: --cache/aapt2-linux.jar)")
    parser.add_argument("--apksigner", type=Path, help="재현 가능한 v1 서명에 쓸 Android Build Tools 35.0.0의 apksigner.jar")
    parser.add_argument("--output", type=Path, help="build/sign에서 작성할 APK 경로")
    parser.add_argument("--keystore", type=Path, help="v1 서명용 JKS 키스토어 경로")
    parser.add_argument("--password-file", type=Path, help="키스토어 비밀번호 파일 경로")
    parser.add_argument("--alias", default="danpung-control", help="키스토어 키 별칭")
    args = parser.parse_args()
    args.cache = args.cache.resolve()
    if args.r8:
        args.r8 = args.r8.resolve()
    if args.aapt2:
        args.aapt2 = args.aapt2.resolve()
    if os.sep in args.java or "/" in args.java:
        args.java = str(Path(args.java).resolve())
    if args.action == "fetch":
        fetch(args.cache)
        return
    if not args.android_jar:
        sdk = os.environ.get("ANDROID_HOME")
        if not sdk:
            parser.error("--android-jar 또는 ANDROID_HOME이 필요합니다.")
        args.android_jar = Path(sdk) / "platforms/android-18/android.jar"
    args.android_jar = args.android_jar.resolve()
    wants_sign = args.action == "sign" or bool(args.keystore or args.password_file)
    if args.action in ("build", "sign") and not args.output:
        parser.error(f"{args.action}에는 --output 경로가 필요합니다.")
    if wants_sign and (not args.keystore or not args.password_file):
        parser.error("서명에는 --keystore와 --password-file을 함께 지정하세요.")
    with tempfile.TemporaryDirectory(prefix="danpung-manager-") as directory:
        work = Path(directory)
        apk, aapt = build(args, work)
        if args.action == "verify":
            signed = HERE.parents[1] / "artifacts/DanpungManager.apk"
            verify_file(signed, RELEASE["apk_sha256"])
            _, cert_sha256 = inspect_signed(signed, aapt, args.java, work)
            if cert_sha256 != RELEASE["cert_sha256"]:
                raise ValueError("배포 APK 서명 인증서가 release.json과 일치하지 않습니다.")
            expected = RELEASE["compared_members_sha256"]
            actual = members(apk)
            if members(signed) != expected or actual != expected:
                changed = {k for k in actual.keys() | expected.keys() if actual.get(k) != expected.get(k)}
                raise ValueError("배포 APK 본문 불일치: " + ", ".join(sorted(changed)))
            print(f"서명된 배포 APK의 SHA-256 및 본문 {len(expected)}개 일치")
        elif wants_sign:
            signed, archive_members, cert_sha256 = sign_apk(apk, aapt, args, work)
            args.output.parent.mkdir(parents=True, exist_ok=True)
            with args.output.open("xb") as dest, signed.open("rb") as source:
                shutil.copyfileobj(source, dest)
            with args.output.open("rb") as f:
                apk_sha256 = hashlib.file_digest(f, "sha256").hexdigest()
            print(json.dumps({
                "output": str(args.output),
                "apk_sha256": apk_sha256,
                "apk_bytes": args.output.stat().st_size,
                "cert_sha256": cert_sha256,
                "archive_members": archive_members,
                "compared_members_sha256": members(args.output),
            }, ensure_ascii=False, indent=2))
        else:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            with args.output.open("xb") as dest, apk.open("rb") as source:
                shutil.copyfileobj(source, dest)
            print(args.output)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError, zipfile.BadZipFile) as err:
        sys.exit(str(err))
