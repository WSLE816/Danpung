"""호스트 JAR과 API 18 릴리스 체인의 Java 생성 smali를 빌드한다."""
import argparse
from contextlib import closing
import functools
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from uuid import uuid4
import zipfile


ROOT = Path(__file__).resolve().parents[1]
SRC = ROOT / "src"
SMALI_STAGES = {
    "kr-lanes": "java-lanes/compile",
    "kr-projection-owner": "java-owner",
    "kr-projection-delete": "java-delete",
}


@functools.lru_cache(maxsize=None)
def host_library(package, name):
    """호스트에서 직접 빌드한 JNI 라이브러리의 절대 경로만 JVM에 넘긴다."""
    target = ROOT / "build" / "wireless-host"
    env = None
    if sys.platform == "linux" and not shutil.which("cargo"):
        # WSL --exec can omit the interactive Cargo path. Only the subprocess
        # running the host build should inherit the project's cached toolchain.
        import runpy
        tools = runpy.run_path(str(ROOT / "toolchain/chain/fetch_tools.py"))
        binaries = tools["DEFAULT_CACHE"] / "bin"
        if (binaries / "cargo").is_file() and (binaries / "rustc").is_file():
            tools["check_rustc"](binaries / "rustc")
            env = dict(os.environ, PATH=os.pathsep.join((str(binaries), os.environ.get("PATH", os.defpath))))
    subprocess.run(["cargo", "build", "--locked", "--offline", "--manifest-path",
                    SRC / "d-native/Cargo.toml", "-p", package, "--target-dir", target],
                   cwd=ROOT, env=env, check=True)
    filename = {"win32": name + ".dll", "darwin": "lib" + name + ".dylib"}.get(sys.platform, "lib" + name + ".so")
    return (target / "debug" / filename).resolve(strict=True)


@functools.lru_cache(maxsize=1)
def ensure_wireless_host():
    """Build the same JNI policy for host JVMs. Never put the ARM install directory on this path."""
    library = host_library("d-wireless", "DWireless")
    key = {"win32": "PATH", "darwin": "DYLD_LIBRARY_PATH"}.get(sys.platform, "LD_LIBRARY_PATH")
    directory = str(library.parent)
    prior = os.environ.get(key, "")
    if directory not in prior.split(os.pathsep):
        os.environ[key] = directory + (os.pathsep + prior if prior else "")


def smali_sources(module, repo=ROOT):
    sources = sorted((repo / "src" / module).glob("*.java"))
    if module == "kr-projection-owner":
        for component in ("kr-cpclimate", "kr-cptheme"):
            sources.extend(sorted((repo / "src" / component / "java/kr/danpung/cpc").glob("*.java")))
        sources.extend(sorted((repo / "src/kr-cpclimate/java/kr/danpung/dnative").glob("*.java")))
        sources.append(repo / "src/kr-lanes/NativeFiles.java")
    return sources


def smali_receipts(tree):
    return {module: json.loads((tree / stage / "compile-receipt.json").read_bytes())
            for module, stage in SMALI_STAGES.items()}


# libDCarPlay.so 등록표의 소유자 분리: DiPO 단계에는 DCarPlayBridge만, kr-lanes(Iap2ServerApp 공급) 단계에는
# DIap2Bridge만 있다. dex_stages.run_lanes가 앱별로 한 번 더 확인한다.
BRIDGE_OWNERS = {"kr-projection-owner": "Lkr/danpung/dnative/DCarPlayBridge", "kr-lanes": "Lkr/danpung/dnative/DIap2Bridge"}


def check_bridge_isolation(receipts):
    for module, own in BRIDGE_OWNERS.items():
        classes = receipts[module]["program_classes"]
        foreign = [c for c in classes if c.startswith(tuple(o for o in BRIDGE_OWNERS.values() if o != own))]
        if foreign or own + ";" not in classes:
            raise ValueError(f"{module}: CarPlay JNI 브리지 분리 위반 foreign={foreign} own={own + ';' in classes}")


def receipt_digest(receipts):
    return hashlib.sha256(json.dumps({"format": 1, "receipts": receipts}, sort_keys=True).encode()).hexdigest()


def published_smali_tree(repo, *, verify=True):
    base = repo / "build/generated-smali"
    pointer = base / "CURRENT"
    if not pointer.is_file():
        raise FileNotFoundError("API 18 생성 smali가 없습니다. python -B tools/build.py --stubs-dir <체인 stubs>를 실행하세요")
    current = pointer.read_text(encoding="ascii").strip()
    if not re.fullmatch(r"[0-9a-f]{64}(?:-[0-9a-f]{32})?", current):
        raise ValueError("생성 smali CURRENT 지문이 잘못되었습니다")
    tree = base / current
    if verify and receipt_digest(smali_receipts(tree)) != current[:64]:
        raise ValueError("생성 smali CURRENT와 컴파일 영수증 지문이 일치하지 않습니다")
    return tree


def built_smali_dir(module, repo=ROOT, *, chain_out=None):
    """현재 Java와 일치하는 컴파일 영수증을 검사하고 완전한 클래스 디렉터리를 반환한다."""
    chain_out = chain_out or os.environ.get("DANPUNG_HISTORY_CHAIN_OUT")
    tree = Path(chain_out) if chain_out else published_smali_tree(repo)
    stage = tree / SMALI_STAGES[module]
    receipt = json.loads((stage / "compile-receipt.json").read_bytes())
    if hashlib.sha256((stage / "dex/classes.dex").read_bytes()).hexdigest() != receipt["dex_sha256"]:
        raise ValueError(f"{module} 생성 DEX SHA-256 불일치")
    sources = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in smali_sources(module, repo)}
    directory = stage / "smali"
    files = {p.relative_to(directory).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
             for p in directory.rglob("*.smali")}
    if not receipt["pass"] or receipt["source_sha256"] != sources:
        raise ValueError(f"{module} 생성 smali가 현재 Java와 일치하지 않습니다")
    classes = {"L" + name[:-6] + ";" for name in files}
    if not files or files != receipt["smali_sha256"] or classes != set(receipt["program_classes"]):
        raise ValueError(f"{module} 생성 smali 클래스 또는 SHA-256 불일치")
    return directory


def compile_smali(work, stubs_dir):
    """실제 DEX 조립에 사용되는 세 개 체인 단계와 동일한 컴파일러·스텁을 사용한다."""
    sys.path.insert(0, str(ROOT / "toolchain/chain"))
    from common import (
        SPECS_DIR, ToolEnv, default_cache_dir, ensure_case_sensitive_dir,
        read_json, sha256_file,
    )
    from dex_stages import run_java_delete, run_java_lanes, run_java_owner

    stubs_dir = stubs_dir or os.environ.get("DANPUNG_STUBS_DIR")
    if not stubs_dir and os.environ.get("DANPUNG_HISTORY_CHAIN_OUT"):
        stubs_dir = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"]) / "stubs"
    if not stubs_dir:
        base = ROOT / "build/generated-smali"
        if (base / "CURRENT").is_file():
            stubs_dir = published_smali_tree(ROOT, verify=False) / "stubs"
        else:
            stubs_dir = ROOT / "build/stubs"
    stubs_dir = Path(stubs_dir)
    jar = stubs_dir / "oem-signatures.jar"
    if not jar.is_file():
        raise FileNotFoundError("체인의 --stages stubs 출력(stubs/)을 --stubs-dir 또는 DANPUNG_STUBS_DIR로 지정하세요")
    if sha256_file(jar) != read_json(SPECS_DIR / "chain.json")["stubs"]["stub_jar_sha256"]:
        raise ValueError("OEM 컴파일 전용 서명 JAR SHA-256 불일치")
    if os.name == "nt":
        ensure_case_sensitive_dir(work)
    # --stubs-dir를 한 번 지정하면 독립 재컴파일도 동일한 컴파일 전용 입력을 사용한다.
    inputs = work / "stubs"
    inputs.mkdir()
    for name in ("oem-signatures.jar", "oem-signatures-provenance.json"):
        shutil.copyfile(stubs_dir / name, inputs / name)
    # The Java worker can keep the stub JAR open. Close it before Windows
    # publishes the generation or removes the scratch directory after a failure.
    with closing(ToolEnv(default_cache_dir())) as tools:
        tools.require_java_dex_tools()
        return {
            "kr-lanes": run_java_lanes(tools, work / "java-lanes"),
            "kr-projection-owner": run_java_owner(tools, inputs, work / "java-owner"),
            "kr-projection-delete": run_java_delete(tools, inputs, work / "java-delete"),
        }


def publish_smali(work, receipts, repo):
    # 완결된 세대만 원자적으로 선택한다. 검사 중인 이전 세대는 그대로 읽을 수 있다.
    base = repo / "build/generated-smali"
    digest = receipt_digest(receipts)
    try:
        existing = published_smali_tree(repo)
        if (existing.name[:64] == digest and
                all((existing / "stubs" / name).read_bytes() == (work / "stubs" / name).read_bytes()
                    for name in ("oem-signatures.jar", "oem-signatures-provenance.json"))):
            for module in SMALI_STAGES:
                built_smali_dir(module, repo, chain_out=existing)
            return existing
    except (OSError, ValueError, KeyError, TypeError):
        pass  # 손상된 세대를 다른 독자가 열고 있어도 새 세대로 복구할 수 있다.
    ready = work / "ready"
    ready.mkdir()
    (work / "stubs").rename(ready / "stubs")
    for module, stage in SMALI_STAGES.items():
        target = ready / stage
        target.mkdir(parents=True)
        for entry in ("smali", "compile-receipt.json", "dex"):
            (work / stage / entry).rename(target / entry)
        built_smali_dir(module, repo, chain_out=ready)
    generation = base / (digest + "-" + uuid4().hex)
    ready.rename(generation)
    current = work / "CURRENT"
    current.write_bytes((generation.name + "\n").encode("ascii"))
    current.replace(base / "CURRENT")
    return generation


def build_smali(stubs_dir=None):
    base = ROOT / "build/generated-smali"
    base.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=base) as tmp:
        work = Path(tmp)
        receipts = compile_smali(work, stubs_dir)
        check_bridge_isolation(receipts)
        generation = publish_smali(work, receipts, ROOT)
    print(f"API 18 생성 smali 완료  {sum(r['program_class_count'] for r in receipts.values())}개  {generation}")


def jdk(name):
    suffix = ".exe" if os.name == "nt" else ""
    if os.name == "nt":
        cache_jdk = Path(os.environ.get("DANPUNG_CACHE") or (Path.home() / ".cache/danpung")) / "jdk-17"
        if cache_jdk.is_dir():
            for cand in sorted(cache_jdk.glob(f"*/bin/{name}{suffix}")):
                if cand.is_file():
                    return str(cand.resolve())
    home = os.environ.get("JAVA_HOME")
    if home:
        binary = Path(home) / "bin" / (name + suffix)
        if binary.is_file():
            return str(binary)
    executable = shutil.which(name)
    if executable:
        return executable
    raise SystemExit(f"{name} 실행 파일이 필요합니다. JDK를 설치하고 JAVA_HOME을 지정하세요.")


def domain_sources():
    components = {
        "kr-lanes": (
            "DanpungNav", "DanpungPhoneKey", "DanpungPhoneFrame", "DanpungLegacyLanes",
            "DLanesBridge", "DLanesCodec", "NativeFiles",
        ),
        "kr-cpclimate/java/kr/danpung/cpc": (
            "ClimateMap", "CpClimateCatalog", "AaClimateMap", "Opack", "OpackCodec", "VsData",
        ),
        "kr-usbwifi-existing/kr/danpung/usbexisting": ("WirelessPolicy", "SwitchCore", "HolderTable", "ApLease"),
        "dp-usbwifi/kr/danpung/grt": ("ProviderCore", "KernelApProbe", "NemesisApps"),
    }
    return [SRC / folder / (name + ".java") for folder, names in components.items() for name in names]


def lane_host_sources(*, stubs_only=False):
    """Sources shared by the packet example and the off-device AA/CP tests."""
    ensure_wireless_host()
    android_only = {"DanpungAaClimateClient", "DanpungAutoProjection", "DanpungCarControl", "DanpungCcProto"}
    fixtures = ROOT / "tests/lanes"
    if stubs_only:
        fixtures = fixtures / "stubs"
    inputs = domain_sources()
    inputs.extend(p for p in (SRC / "kr-lanes").glob("*.java") if p.stem not in android_only)
    inputs.append(SRC / "kr-cpclimate/java/kr/danpung/dnative/DCarPlayBridge.java")
    inputs.extend(fixtures.rglob("*.java"))
    return sorted(set(inputs))


def compile_java(files, output, classpath=None):
    output.mkdir(parents=True, exist_ok=True)
    command = [jdk("javac"), "--release", "8", "-Xlint:-options", "-encoding", "UTF-8", "-g:none", "-d", str(output)]
    if classpath:
        command.extend(["-classpath", os.pathsep.join(str(path) for path in classpath)])
    subprocess.run([*command, *(str(file) for file in sorted(set(files)))], check=True)


def build(destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=destination.parent) as temp:
        classes = Path(temp) / "classes"
        compile_java(domain_sources(), classes)
        # 같은 컴파일러의 출력은 실행 날짜와 파일 시스템의 순회 순서에 의존하지 않는다.
        with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as intermediate:
            temporary = Path(intermediate.name)
        try:
            with zipfile.ZipFile(temporary, "w") as jar:
                entries = {path.relative_to(classes).as_posix(): path for path in classes.rglob("*.class")}
                entries["META-INF/LICENSE"] = SRC / "kr-cpclimate/LICENSE"
                entries["META-INF/NOTICE"] = SRC / "kr-cpclimate/data/NOTICE"
                for name, path in sorted(entries.items()):
                    entry = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
                    entry.create_system = 3
                    entry.external_attr = 0o100644 << 16
                    jar.writestr(entry, path.read_bytes())
            os.replace(temporary, destination)
        finally:
            temporary.unlink(missing_ok=True)
    print(f"핵심 모듈 JAR 생성 완료  {destination}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=ROOT / "build" / "danpung-core.jar", help="생성할 JAR 경로")
    parser.add_argument("--stubs-dir", help="체인 stubs 단계의 검증된 OEM 서명 JAR·영수증 디렉터리")
    parser.add_argument("--jar-only", action="store_true", help="JDK만 사용해 호스트 JAR만 생성")
    parser.add_argument("--smali-stage-out", type=Path, help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.smali_stage_out:
        if not args.smali_stage_out.resolve().is_relative_to((ROOT / "build").resolve()):
            parser.error("--smali-stage-out은 build/ 아래에 있어야 합니다")
        compile_smali(args.smali_stage_out, args.stubs_dir)
    else:
        build(args.out)
        if not args.jar_only:
            build_smali(args.stubs_dir)
