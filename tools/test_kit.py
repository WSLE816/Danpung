# SPDX-License-Identifier: GPL-3.0-or-later
"""WSL 시험이 쓰는 프로그램과 Java 클래스를 Windows에서 한 번 만든다. WSL은 지문을 확인하고 실행만 한다.

    py -3.13 -X utf8 -I -B tools/test_kit.py make --chain <조립 폴더>

rebuild.py가 조립 끝에 이 명령을 부른다. 결과는 <조립 폴더>/test-kit이고 handover.json에도 지문이 적힌다.
시험은 javac, compile_c, program으로 컴파일을 맡긴다. Linux에서는 묶음에 든 결과만 쓴다. 묶음이 없거나, 파일이
빠지거나 바뀌거나 더해졌거나, 다른 소스로 만든 묶음이면 멈춘다. 대신 컴파일하거나 건너뛰지 않는다.
Windows에서 시험을 하나씩 돌릴 때는 그 자리에서 컴파일한다.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import copy
import functools
import hashlib
import importlib
import inspect
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import traceback
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[1]
FOLDER, INDEX = "test-kit", "index.json"
RECORD = "DANPUNG_TEST_KIT_OUT"        # 이 폴더에 컴파일 결과를 모으는 중
REFUSE = "DANPUNG_NO_COMPILERS"        # 시험 단계. 컴파일러를 부르면 이 파일에 적고 막는다
DEVICE_TOOL = "DANPUNG_DEVICE_TOOL"    # 기기 시험 도구의 폴더. 묶음을 만들 때만 쓴다
CHAIN = "DANPUNG_HISTORY_CHAIN_OUT"    # 시험할 체인 폴더. 묶음은 그 안에 있다
EVENT = "danpung.test_kit"             # cp_history_check가 묶음에 든 컴파일도 같은 규칙으로 판정하게 하는 감사 사건
COMPILERS = ("cargo", "rustc", "javac")
MAKE = ("Windows에서 py -3.13 -X utf8 -I -B tools/test_kit.py make --chain <조립 폴더>로 만들고 "
        f"{CHAIN}에 그 폴더를 지정하세요")
_RUN = subprocess.run


def sha(data):
    return hashlib.sha256(data).hexdigest()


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


# ---- 시험 단계의 컴파일러 차단 ----------------------------------------------------------------------

def _refuse(event, args):
    """시험 단계의 모든 Python 과정에서 컴파일러 실행을 막는다. 절대 경로로 불러도 걸린다."""
    if event not in ("subprocess.Popen", "os.exec", "os.posix_spawn") or not os.environ.get(REFUSE):
        return
    program, words = args[:2]
    words = [words] if isinstance(words, (str, bytes)) else list(words)
    if program and os.path.dirname(program) and not os.path.exists(program):
        return  # 없는 프로그램은 어차피 실행되지 않는다. 회귀 검사기의 자체 시험이 이런 경로를 쓴다.
    names = {Path(os.fsdecode(word)).name.removesuffix(".exe") for word in (program, *words[:1]) if word}
    if names.intersection(COMPILERS) or any("com.sun.tools.javac.Main" in str(word) for word in words):
        line = " ".join(map(str, words))[:300]
        with open(os.environ[REFUSE], "a", encoding="utf-8") as log:
            log.write(line + "\n")
        raise SystemExit(f"시험 단계에서 컴파일러를 불렀습니다. tools/test_kit.py의 묶음에 넣으세요: {line}")


@functools.lru_cache(maxsize=None)
def refuse():
    sys.addaudithook(_refuse)


if os.environ.get(REFUSE):
    refuse()


@contextmanager
def no_compilers(chain, log):
    """이 안에서 시작한 모든 과정은 chain의 묶음을 쓰고, cargo, rustc, javac를 부르면 log에 적고 실패한다.

    PATH의 이름은 맨 앞에 둔 대역이 막고, 절대 경로와 java의 컴파일러 클래스는 Python 과정의 감사 훅이 막는다.
    """
    with tempfile.TemporaryDirectory() as folder:
        for name in COMPILERS:
            fake = Path(folder, name)
            fake.write_text(f"#!/bin/sh\necho \"{name} $*\" >> '{log}'\n"
                            f"echo '시험 단계에서는 {name}를 실행하지 않습니다. tools/test_kit.py의 묶음에 넣으세요' >&2\nexit 1\n",
                            encoding="utf-8", newline="\n")
            fake.chmod(0o755)
        given = {"PATH": folder + os.pathsep + os.environ.get("PATH", ""), REFUSE: str(log), CHAIN: str(chain)}
        before = {key: os.environ.get(key) for key in given}
        os.environ.update(given)
        refuse()
        try:
            yield
        finally:
            for key, value in before.items():
                os.environ.pop(key, None) if value is None else os.environ.update({key: value})


# ---- 묶음 확인 --------------------------------------------------------------------------------------

def source_state():
    """묶음을 만든 소스. 커밋하지 않은 변경과 새 파일도 넣어 다른 소스로 만든 묶음을 알아본다."""
    def git(*args):
        return _RUN(["git", "-c", "safe.directory=*", "-C", str(ROOT), *args], capture_output=True, check=True,
                    timeout=300).stdout
    changes = hashlib.sha256(git("diff", "HEAD", "--binary", "--full-index", "--no-ext-diff", "--no-renames"))
    for name in sorted(filter(None, git("ls-files", "--others", "--exclude-standard", "-z").split(b"\0"))):
        changes.update(name + b"\0" + sha((ROOT / os.fsdecode(name)).read_bytes()).encode())
    return {"commit": git("rev-parse", "HEAD").decode().strip(), "changes": changes.hexdigest()}


def check(folder, source, *, contents=True):
    """빠진 파일, 목록에 없는 파일, 바뀐 파일, 다른 소스의 묶음을 거절하고 목록을 돌려준다."""
    folder = Path(folder)
    if not (folder / INDEX).is_file():
        raise ValueError(f"시험 묶음이 없습니다: {folder}. {MAKE}")
    index = json.loads((folder / INDEX).read_bytes())
    if set(index) != {"schema", "source", "tools", "files"} or index["schema"] != 1:
        raise ValueError(f"시험 묶음의 목록 형식이 다릅니다: {folder}")
    if index["source"] != source:
        raise ValueError(f"시험 묶음을 만든 소스({index['source']['commit'][:12]})가 이 체크아웃"
                         f"({source['commit'][:12]})과 다릅니다. {MAKE}")
    files = index["files"]
    found = {path.relative_to(folder).as_posix(): path for path in folder.rglob("*") if not path.is_dir()}
    found.pop(INDEX)
    changed = [name for name in files.keys() & found.keys()
               if found[name].stat().st_size != files[name]["size"]
               or contents and sha(found[name].read_bytes()) != files[name]["sha256"]]
    problems = [f"{label} {len(names)}개({', '.join(sorted(names)[:3])})" for label, names in (
        ("빠진 파일", (files.keys() | set(PROGRAMS)) - found.keys()), ("목록에 없는 파일", found.keys() - files.keys()),
        ("바뀐 파일", changed)) if names]
    if problems:
        raise ValueError(f"시험 묶음이 온전하지 않습니다: {', '.join(problems)}. {MAKE}")
    return index


@functools.lru_cache(maxsize=None)
def opened():
    chain = os.environ.get(CHAIN) or os.environ.get("DANPUNG_CHAIN_OUT")
    if not chain:
        raise SystemExit(f"이 시험에 쓸 프로그램 묶음이 없습니다. {MAKE}.")
    folder = Path(chain).resolve() / FOLDER
    try:
        return folder, check(folder, source_state(), contents=False)["files"]
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error)) from None


@functools.lru_cache(maxsize=None)
def take(name):
    """묶음의 파일을 쓰기 직전에 지문을 다시 대조한다."""
    folder, files = opened()
    if name not in files:
        raise SystemExit(f"시험 묶음에 이 컴파일이 없습니다: {name}. tools/test_kit.py의 RECORDED에 시험을 더하거나 "
                         "make에 --also <모듈>:<클래스>.<시험>을 붙여 Windows에서 다시 만드세요.")
    if sha((folder / name).read_bytes()) != files[name]["sha256"]:
        raise SystemExit(f"시험 묶음의 파일이 바뀌었습니다: {name}. {MAKE}.")
    return folder / name


def recording():
    return bool(os.environ.get(RECORD))


def using():
    return sys.platform == "linux" and not recording()


# ---- 시험이 부르는 함수 ------------------------------------------------------------------------------

def unpack(archive, output):
    with zipfile.ZipFile(archive) as pack:
        pack.extractall(output)


def pack(folder, target):
    """압축하지 않은 ZIP 하나로 담는다. 작은 파일이 많으면 WSL로 옮기는 시간이 길어진다."""
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as stream:
        with zipfile.ZipFile(stream, "w") as out:
            for path in sorted(p for p in folder.rglob("*") if p.is_file()):
                out.writestr(zipfile.ZipInfo(path.relative_to(folder).as_posix()), path.read_bytes())
    os.replace(stream.name, target)


def _text(path):
    return sha(Path(path).read_bytes().replace(b"\r\n", b"\n"))


@functools.lru_cache(maxsize=None)
def _jar(path, size, modified):
    return sha(Path(path).read_bytes())


def _class_path(value, cwd):
    """클래스 경로는 위치가 아니라 내용으로 구별한다. 없는 폴더는 javac도 무시한다."""
    rows = []
    for entry in filter(None, value.split(os.pathsep)):
        path = Path(cwd or ".", entry)
        if path.is_file():
            rows.append(_jar(str(path), path.stat().st_size, path.stat().st_mtime_ns))
        elif path.is_dir():
            # Windows의 Path는 대소문자를 구별하지 않고 정렬한다. 두 운영체제의 이름이 같도록 문자열로 정렬한다.
            rows.append(sorted([p.relative_to(path).as_posix(), _text(p) if p.suffix == ".java" else sha(p.read_bytes())]
                               for p in path.rglob("*") if p.suffix in (".class", ".java", ".jar")))
    return rows


def java_name(args, cwd=None):
    """같은 옵션, 클래스 경로, 소스의 컴파일을 하나로 묶는 이름과 출력 폴더. 임시 폴더의 위치는 넣지 않는다."""
    options, sources, output, words = [], [], None, iter(args)
    for word in words:
        if word == "-d":
            output = Path(cwd or ".", next(words))
        elif word in ("-cp", "-classpath", "-bootclasspath"):
            options.append([word, _class_path(next(words), cwd)])
        elif word.endswith(".java") and not word.startswith("-"):
            sources.append([Path(word).name, _text(Path(cwd or ".", word))])
        else:
            options.append(word)
    return f"java/{sha(json.dumps([options, sorted(sources)]).encode())[:32]}.zip", output


def javac(args, *, cwd=None, **options):
    """subprocess.run([javac, *args], ...)와 같다. Linux에서는 묶음에 든 같은 컴파일의 클래스를 푼다."""
    args = [str(arg) for arg in args]
    if kit := os.environ.get(RECORD):
        return _record_java(Path(kit), args, cwd)
    if not using():
        return subprocess.run([jdk("javac"), *args], cwd=cwd, **options)
    name, output = java_name(args, cwd)
    sys.audit(EVENT, None, ["javac", *args], cwd, None)
    unpack(take(name), output)
    return subprocess.CompletedProcess(["javac", *args], 0, "", "")


def c_name(source, flags, screen):
    return f"c/{sha(json.dumps([list(flags), screen, _text(source)]).encode())[:32]}"


def compile_c(source, output, *, flags=(), screen=False):
    """C 시험 프로그램을 CarPlay 정적 라이브러리와 링크한다. screen은 화면 수신 함수의 입출력을 시험이 대신하게 한다."""
    name = c_name(source, flags, screen)
    if recording():
        return  # make가 harnesses를 따로 만든다.
    if not using():
        raise unittest.SkipTest("INCOMPLETE 64비트 Linux 필요")
    path = take(name)
    sys.audit(EVENT, None, ["cc", *c_arguments(source, "libDCarPlay.a", flags, screen), "-o", str(output)], None, None)
    shutil.copyfile(path, output)
    Path(output).chmod(0o755)


def program(name):
    """묶음에 든 실행 파일이나 라이브러리의 경로."""
    if recording():
        return Path(name)
    path = take(name)
    for command in PROGRAMS[name]:
        sys.audit(EVENT, None, command, str(ROOT), None)
    return path


def porter_classes(tools, work):
    """조립이 컴파일하고 자체 시험을 마친 규칙 포터의 클래스 폴더."""
    if using():
        unpack(take(PORTER_CLASSES), work / "classes")
        return work / "classes"
    import porter_stage
    return porter_stage.compile_porter(tools, work)


def second_smali(output, stubs=None):
    """제품의 Java 세 모듈을 처음부터 다시 컴파일한 결과."""
    if using():
        return unpack(take(SECOND_SMALI), output)
    build_second_smali(output, stubs)


def build_second_smali(output, stubs):
    """조립할 때는 Linux에서도 현재 소스와 스텁으로 새로 컴파일한다."""
    from tools.build import compile_smali
    compile_smali(output, stubs)


# ---- 묶음에 넣는 프로그램 ----------------------------------------------------------------------------

NATIVE = ROOT / "src/d-native"
PORTER = ROOT / "src/kr-livepatch/native-porter"
LINUX, LINUX32 = "x86_64-unknown-linux-gnu", "i686-unknown-linux-musl"
PORTER_CLASSES, SECOND_SMALI = "java/porter-classes.zip", "java/second-smali.zip"
FEATURES = tuple(f"cp-features/{feature}/{name}" for feature in ("carplay-core", "iap2-session")
                 for name in ("feature.bin", "symbols.json"))


def _cargo(action, package, *rest, manifest=NATIVE):
    return ["cargo", action, "--offline", "--locked", "--manifest-path", str(manifest / "Cargo.toml"), "-p", package, *rest]


HOST_LIBRARY = _cargo("rustc", "d-carplay", "--release", "--features", "host-ffi", "--lib", "--crate-type", "staticlib")
C_LIBRARIES = ("-lgcc_s", "-lutil", "-lrt", "-lpthread", "-lm", "-ldl")


def host_check_command(archive, output):
    tests = NATIVE / "crates/d-carplay/tests"
    return ["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-I", str(NATIVE / "include"), str(tests / "host.c"),
            str(tests / "queue_frame.c"), str(archive), *C_LIBRARIES, "-o", str(output)]


# 묶음의 파일과 그것을 만드는 명령. Windows는 여기에 Linux 타깃과 링커만 더한다.
PROGRAMS = {
    **{f"lib/lib{name}.so": [_cargo("build", package)] for package, name in (
        ("d-wireless", "DWireless"), ("d-lanes", "DLanes"), ("d-aa", "DAA"), ("d-carplay", "DCarPlay"))},
    "bin/DCore": [_cargo("build", "d-core")],
    "bin/contract": [_cargo("test", "d-common", "--test", "contract", "--no-run")],
    "bin/d_aa": [_cargo("test", "d-aa", "--no-run")],
    "bin/firmware": [_cargo("test", "lp-native-porter", "--release", "--bins", "--no-run", manifest=PORTER)],
    "bin/host_check": [HOST_LIBRARY, host_check_command("libDCarPlay.a", "host_check")],
    "bin/item_span": [["rustc", "--edition=2021", "--test", str(ROOT / "src/kr-cptheme/native/item_span.rs")]],
    "bin/native_asm": [["rustc", "--edition=2021", "--cfg", "asm_host_cli", "-O", str(ROOT / "tools/native_asm_host.rs")]],
    **{name: [] for name in ("bin/lp-danpung-i686", "bin/lp-native-porter-i686", "bin/lp_manifest", "bin/rustc_metadata", "bin/libDGuest.so", *FEATURES,
                             PORTER_CLASSES, SECOND_SMALI)},
}


def linux_std(root=None, download=False, target=LINUX):
    """Linux용 Rust 표준 라이브러리. rebuild.py fetch-tools가 캐시에 받아 둔다."""
    import fetch_tools
    archive = Path(root or fetch_tools.DEFAULT_CACHE) / f"rust-std-{fetch_tools.VERSION}-{target}.tar.xz"
    if download and not archive.is_file():
        fetch_tools.download_archive(archive)
    if not archive.is_file():
        raise FileNotFoundError(f"{archive} 없음. toolchain/chain/rebuild.py fetch-tools를 한 번 실행하세요")
    if fetch_tools.sha256(archive) != fetch_tools.RUST_ARCHIVES[LINUX]["rust-std", target]:
        raise ValueError(f"SHA-256 불일치 {archive}")
    return archive


def pinned_rust():
    """고정 Rust. Linux의 캐시는 파일 목록 없이 준비된 것도 있어 D-native 빌드처럼 버전만 확인한다."""
    import fetch_tools
    if os.name == "nt":
        return fetch_tools.verify_rust()
    rustc = fetch_tools.DEFAULT_CACHE / "bin/rustc"
    rustc = rustc if rustc.is_file() else Path(shutil.which("rustc") or rustc)
    fetch_tools.check_rustc(rustc)
    return fetch_tools.Rust(rustc.parents[1], rustc, rustc.with_name("cargo"), None)


class Builder:
    """고정 Rust와 zig로 Linux x86-64 프로그램을 만든다. Linux에서 부르면 그 호스트용으로 만든다."""

    def __init__(self, tools, work, jobs):
        sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools"), str(ROOT)]
        import fetch_tools
        self.rust, self.work, self.zig = pinned_rust(), work, str(tools.zig)
        self.base = fetch_tools.rust_environment(self.rust, temp=work)  # native-source/build.py는 PATH의 rustc를 쓴다.
        # 디버그 정보는 시험 결과에 쓰이지 않고 묶음을 두 배로 키운다.
        self.env = dict(self.base, CARGO_INCREMENTAL="0", CARGO_PROFILE_DEV_DEBUG="0", CARGO_BUILD_JOBS=str(jobs),
                        CARGO_TARGET_DIR=str(work / "target"), ZIG_LOCAL_CACHE_DIR=str(work / "zig"))
        self.cc = [self.zig, "cc", "-target", "x86_64-linux-gnu.2.31"]
        script, end = ('@"{}" cc -target x86_64-linux-gnu.2.31 %*\n', "\r\n") if os.name == "nt" else (
            '#!/bin/sh\nexec "{}" cc -target x86_64-linux-gnu.2.31 "$@"\n', "\n")
        linker = work / ("cc.cmd" if os.name == "nt" else "cc")
        linker.write_text(script.format(self.zig), encoding="utf-8", newline=end)
        linker.chmod(0o755)
        self.flags, self.output = ["-Clinker=" + str(linker)], work / "target"
        self.env["CARGO_TARGET_X86_64_UNKNOWN_LINUX_GNU_LINKER"] = str(linker)
        if os.name == "nt":
            sysroot = work / "linux"
            fetch_tools.unpack_rust(linux_std(), sysroot)
            self.flags += ["--target", LINUX, "--sysroot", str(sysroot)]
            self.env.update(CARGO_BUILD_TARGET=LINUX, CARGO_TARGET_X86_64_UNKNOWN_LINUX_GNU_RUSTFLAGS=f"--sysroot {sysroot}")
            self.output /= LINUX

    def apart(self, name):
        """자기 cargo 폴더를 쓰는 사본. 한 폴더를 함께 쓰면 cargo가 서로 기다린다."""
        other, folder = copy.copy(self), self.work / name
        other.env = dict(self.env, CARGO_TARGET_DIR=str(folder))
        other.output = folder / self.output.relative_to(self.work / "target")
        return other

    def run(self, command, **options):
        done = _RUN([str(word) for word in command], env=self.env, cwd=ROOT, capture_output=True, text=True,
                    encoding="utf-8", errors="replace", timeout=900, **options)
        if done.returncode:
            raise RuntimeError(f"시험 묶음 컴파일 실패: {' '.join(map(str, command))[:300]}\n{(done.stdout + done.stderr)[-3000:]}")
        return done.stdout

    def cargo(self, command):
        return self.run([self.rust.cargo, *command[1:]])

    def test_program(self, command):
        """cargo가 만든 시험 실행 파일. 정확히 하나여야 한다."""
        rows = [json.loads(line) for line in self.cargo([*command, "--message-format=json"]).splitlines() if line.startswith("{")]
        found, = {row["executable"] for row in rows if row.get("executable") and row.get("profile", {}).get("test")}
        return Path(found)

    def rustc(self, command, output):
        self.run([self.rust.rustc, *command[1:], *self.flags, "-o", output])

    def c(self, source, flags, screen, output):
        self.run([*self.cc, *c_arguments(source, self.work / "libDCarPlay.a", flags, screen), "-o", output])


def c_arguments(source, archive, flags, screen):
    wraps = ["-Wl,--wrap=" + name for name in ("poll", "recv", "clock_gettime")] if screen else []
    return ["-std=c11", "-D_DEFAULT_SOURCE", "-O2", "-UNDEBUG", "-Wall", "-Wextra", "-Werror", *flags,
            "-I", str(NATIVE / "include"), str(source), str(archive), *wraps, *C_LIBRARIES]


def harnesses(work):
    """시험이 compile_c로 부르는 (소스, 추가 옵션, screen)."""
    from tests.core.cp_history_selfcheck import false_success
    fault = work / "fault_injection.c"
    fault.write_text(false_success(), encoding="utf-8", newline="\n")
    core, climate = ROOT / "tests/core", ROOT / "tests/climate"
    return [
        *((core / (name + ".c"), (), True) for name in (
            "cp_history_trace", "cp_first_frames", "cp_queue_frame", "screen_grace_test")),
        (fault, (), True),
        *((core / "screen_deadline_matrix.c", (f"-DCPC_SCREEN_GRACE_MS={ms}u",), True) for ms in (600, 1200, 1500, 10000)),
        *((core / (name + ".c"), (), False) for name in (
            "first_attached_frame", "notify_start_session", "cp_teardown_history", "carplay_mode_probe")),
        *((climate / (name + ".c"), (), False) for name in (
            "cp_link_native", "cp_pair_native", "cp_appearance_native", "cp_catalog_native")),
    ]


def build_carplay(builder, kit):
    """CarPlay 정적 라이브러리와 그것을 링크하는 C 시험 프로그램."""
    builder.cargo(HOST_LIBRARY)
    shutil.copyfile(builder.output / "release/libDCarPlay.a", builder.work / "libDCarPlay.a")
    builder.run([*builder.cc, *host_check_command(builder.work / "libDCarPlay.a", kit / "bin/host_check")[1:]])
    for source, flags, screen in harnesses(builder.work):
        builder.c(source, flags, screen, kit / c_name(source, flags, screen))


def build_firmware(builder, kit):
    program = kit / "bin/firmware"
    shutil.copyfile(builder.test_program(PROGRAMS["bin/firmware"][0]), program)
    # Standalone G-ELF5 runs this private copy directly, before kit extraction.
    if os.name == "posix":
        program.chmod(0o700)


def build_templates(kit, work):
    """ZIP에 든 두 실행기와 같은 소스의 i686 프로그램. rust_again.run_templates가 ARM 템플릿과 나란히 시험한다."""
    import fetch_tools
    import rust_again
    sysroot = None
    if os.name == "nt":
        sysroot = work / "i686"
        fetch_tools.unpack_rust(linux_std(target=LINUX32), sysroot)

    def compile_one(name):
        shutil.copyfile(rust_again.compile_template(name, work / name, LINUX32, sysroot), kit / f"bin/{name}-i686")
    with ThreadPoolExecutor(2) as pool:
        list(pool.map(compile_one, rust_again.TEMPLATES))


def build_programs(builder, kit):
    """나머지 Rust 프로그램을 차례로 만든다. 같은 cargo 폴더를 쓰므로 나란히 돌려도 서로 기다린다."""
    for name, commands in PROGRAMS.items():
        if name == "bin/firmware":
            continue
        if commands and commands[0][0] == "rustc":
            builder.rustc(commands[0], kit / name)
        elif commands and commands[0][1] == "build":
            builder.cargo(commands[0])
            shutil.copyfile(builder.output / "debug" / Path(name).name, kit / name)
        elif commands and commands[0][1] == "test":
            shutil.copyfile(builder.test_program(commands[0]), kit / name)
    from d_native import rustc_wrapper
    from tests.porting.test_lp_manifest_symmetry import rust_host_crate
    crate = builder.work / "lp-manifest"
    crate.mkdir()
    shutil.copyfile(builder.test_program(["cargo", "test", "--offline", "--no-run", "--manifest-path",
                                          rust_host_crate(crate) / "Cargo.toml"]), kit / "bin/lp_manifest")
    source = builder.work / "rustc-metadata.rs"
    source.write_text(rustc_wrapper.SOURCE, encoding="ascii", newline="\n")
    builder.rustc(["rustc", "--edition=2021", "-O", source], kit / "bin/rustc_metadata")


def build_features(folder, tools):
    import cp_feature
    cp_feature.build(folder / "cp-features", (tools.zig, Path(tools.arm_tool("as")).parent))


def guest_files(folder, work):
    """G-ELF5가 순정 CarPlay를 고칠 때 쓰는 파일만 만든다. D-native를 빌드한 호스트의 build-d-native.py가 부르고 제품과 함께
    시험에 넘긴다."""
    sys.path[:0] = [str(ROOT / "tools/d_native"), str(ROOT / "toolchain/chain"), str(ROOT / "tools")]
    from common import ToolEnv, default_cache_dir
    tools = ToolEnv(default_cache_dir())
    (folder / "bin").mkdir(parents=True)
    work.mkdir()
    build_features(folder, tools)
    build_firmware(Builder(tools, work, 4), folder)


def build_device(kit, work):
    """기기용 시험 라이브러리와 CarPlay 트램펄린. d_native의 build 모듈이 tools/build.py와 이름이 같아 따로 돈다."""
    sys.path[:0] = [str(ROOT / "tools/d_native"), str(ROOT / "toolchain/chain"), str(ROOT / "tools")]
    from common import ToolEnv, default_cache_dir
    from build import DEFAULT_CACHE, TARGET, prepare_kitkat, rust_tools
    from kitkat_fixture import SCHEMA, build_imports
    from kitkat_metadata import metadata_flags
    tools = ToolEnv(default_cache_dir())
    assembler = Path(tools.arm_tool("as"))
    build_features(kit, tools)
    rustc, cargo, lld = rust_tools()
    stubs = build_imports(SCHEMA, work / "imports", assembler, lld)
    # 시험 전용 rt-check만 컴파일한다. 플래그는 tools/d_native/build.py의 Tier A와 같다.
    flags = ["-Clinker-flavor=ld.lld", f"-Clinker={lld}", "-Clto=fat", "-Ccodegen-units=1",
             "--sysroot", str(prepare_kitkat(rustc=rustc)), *metadata_flags(DEFAULT_CACHE, work / "metadata"),
             "-Cdefault-linker-libraries=no", "-Crelocation-model=pic", f"-Lnative={stubs}",
             *(f"-Clink-arg={arg}" for arg in (
                 "--build-id=none", "-z", "noexecstack", "--hash-style=sysv", "--no-rosegment",
                 "--pack-dyn-relocs=none", "-z", "defs", "-z", "now", "-z", "relro", f"-T{NATIVE / 'canonical.ld'}"))]
    env = {k: v for k, v in os.environ.items() if not k.startswith(("CARGO_", "RUSTFLAGS", "RUSTC_"))}
    env.update(CARGO_TARGET_DIR=str(work / "device-target"), CARGO_HOME=str(work / "cargo"), CARGO_NET_OFFLINE="true",
               RUSTC=str(rustc), CARGO_ENCODED_RUSTFLAGS="\x1f".join(flags))
    _RUN([cargo, "rustc", "--release", "--offline", "--locked", "--target", TARGET, "-p", "rt-check",
          "--lib", "--crate-type", "cdylib", "--", "-Clink-arg=-soname", "-Clink-arg=libDGuest.so",
          "-Clink-arg=--as-needed", "-Clink-arg=-lc", "-Clink-arg=-ldl", "-Clink-arg=-llog"],
         cwd=NATIVE, env=env, check=True, timeout=300)
    shutil.copyfile(work / "device-target" / TARGET / "release/libDGuest.so", kit / "bin/libDGuest.so")


# ---- 시험 안의 컴파일 모으기 --------------------------------------------------------------------------

_made = []


def _record_java(kit, args, cwd):
    name, output = java_name(args, cwd)
    with tempfile.TemporaryDirectory() as temp:
        fresh = Path(temp) / "classes"
        fresh.mkdir()
        if not (kit / name).is_file():
            command = [str(fresh) if before == "-d" else word for before, word in zip([None, *args], args)]
            _NoProcess.compiling = True
            done = _RUN([jdk("javac"), *command], cwd=cwd, capture_output=True, text=True, errors="replace", timeout=300)
            _NoProcess.compiling = False
            if done.returncode:
                raise SystemExit(f"javac 실패\n{(done.stdout + done.stderr)[-3000:]}")
            pack(fresh, kit / name)
    unpack(kit / name, output)
    _made.append(name)
    return subprocess.CompletedProcess(args, 0, "", "")


class _NoProcess(subprocess.Popen):
    compiling = False

    def __init__(self, *args, **options):
        if not _NoProcess.compiling:
            raise RuntimeError("컴파일을 모으는 동안에는 다른 프로그램을 실행하지 않습니다")
        super().__init__(*args, **options)


def _pretend(command, **options):
    text = options.get("text") or options.get("encoding") or options.get("universal_newlines")
    return subprocess.CompletedProcess(command, 0, "" if text else b"", "" if text else b"")


def record(targets):
    """시험의 컴파일만 실제로 하고 나머지 프로그램은 실행한 것으로 친다. 그 뒤의 비교가 실패하면 그 시험을 끝낸다.

    대상은 "모듈:함수"나 "모듈:클래스.시험"이고 끝의 "*2"는 컴파일 횟수다. 횟수가 다르면 묶음을 만들지 않는다.
    """
    sys.path[:0] = [str(ROOT), str(ROOT / "tools"), str(ROOT / "toolchain/chain")]
    sys.path.append(os.environ[DEVICE_TOOL])
    sys.modules["test_kit"] = sys.modules["tools.test_kit"] = sys.modules[__name__]
    from tools import build
    sys.modules["build"] = build  # docs의 재현 도구는 tools/를 경로에 넣고 build로 읽는다. 같은 대역을 쓰게 한다.
    build.host_library = lambda package, name: Path(os.environ[RECORD]) / "lib" / f"lib{name}.so"
    subprocess.run, subprocess.Popen = _pretend, _NoProcess
    sdk = Path(os.environ["DANPUNG_ANDROID_JAR"])
    given = {"argv": ["--android-jar", str(sdk)], "android_jar": sdk, "sdk": sdk}
    classes, folders = [], {}
    for target in targets:
        path, _, count = target.partition("*")
        module, _, name = path.partition(":")
        owner, _, method = name.rpartition(".")
        _made.clear()
        reason = ""
        try:
            place = importlib.import_module(module)
            if not owner:
                # 같은 모듈의 함수는 앞 함수가 컴파일한 클래스를 이어서 쓴다.
                temp = folders.setdefault(module, tempfile.TemporaryDirectory()).name
                function = getattr(place, name)
                function(*(given.get(word, Path(temp)) for word in inspect.signature(function).parameters))
            else:
                case = getattr(place, owner)
                classes.append(case)
                function = inspect.unwrap(getattr(case, method))
                if inspect.ismethod(function):
                    function()
                else:
                    test = case(method)
                    try:
                        test.setUp()
                        function(test)
                    finally:
                        test.doCleanups()
        except Exception:
            reason = traceback.format_exc()[-1500:]
        if len(_made) != int(count or 1):
            raise SystemExit(f"{target}: 컴파일 {len(_made)}건, 예상 {count or 1}건\n{reason}")
    for case in classes:
        case.doClassCleanups()


# 시험 단계가 돌리는 시험 가운데 안에서 컴파일하는 곳. 빠진 곳은 WSL의 그 시험이 이름을 들어 실패한다.
RECORDED = (
    "tools.check:host_tests", "tools.check:climate_tests*4", "tools.check:wifi_android_tests",
    "docs.technical.examples.connection_replay:main",
    "tests.wifi.test_map_actions:MapActionTest.test_android_bridge_with_rust_policy",
    "tests.wifi.test_builtin_ap:BuiltInApTest.test_builtin_ap_rules_parity_and_5703_items",
    "tests.climate.test_cp_catalog:CarPlayCatalogTest.test_compact_payloads_restore_the_original_bytes",
    "tests.climate.test_cp_catalog:CarPlayCatalogTest.test_native_info_and_opack_config_share_each_control_and_range",
    "tests.climate.test_manager_kitkat_drawables:ManagerKitKatDrawablesTest.test_kitkat_drawable_contract_and_main_activity_walk",
    "tests.climate.test_manager_kitkat_drawables:ManagerKitKatDrawablesTest.test_compile_against_api18_android_jar_if_present",
    "toolchain.manager.test_ui:main",
    "tests.core.carplay_mode_replay:compile_bridges*4",
    "tests.core.cp_owner_history:OwnerHistory.setUpClass",
    "tests.core.test_aa_audio_guard:AaAudioGuard.test_pcm_interleavings",
    "tests.core.test_cp33_dclimate_rail:compile_binder*5",
    "tests.core.test_cp36_bridge_files_and_dclimate_sysinfo:Cp36BridgeFiles.setUpClass*4",
    "tests.core.test_cp36_bridge_files_and_dclimate_sysinfo:Cp36ThemeGate.test_cp36_unbound_refusal_is_visible_when_cp_theme_on*2",
    "tests.core.test_cp_attach_history:compile_bootstrap*2", "tests.core.test_cp_attach_history:compile_builtin*2",
    *(f"tests.core.test_cp_attach_history:{name}.setUpClass" for name in (
        "TripFloorHistory", "AttachHistory", "OwnerAttachHistory", "SwitchAttachHistory")),
    "tests.core.test_cp_bootstrap_guard:CpBootstrapGuardTests.test_java_start_session_and_pre_setup_guard",
    "tests.core.test_cp_connection_history:ConnectionHistory.test_cp10_cp11_f07_provider",
    "tests.core.test_cp_display_history:DisplayHistory.test_f08_ui_sync_plugin_display_only",
    "tests.core.test_cp_display_history:DisplayHistory.test_f08_phone_appearance_notification_ack_and_numeric_log*2",
    "tests.core.test_cp_display_history:DisplayHistory.test_f08_post_uisync_appearance_resync_and_initial_day_mode",
    *(f"tests.core.test_cp_lifecycle_history:CpLifecycleHistory.{name}" for name in (
        "setUpClass", "test_f05_existing_ap_ready_race_wakeup", "test_f05_existing_ap_service_swap_generation_isolation",
        "test_cp20_comp5_rearm_and_post_loop_call_state_hangup",
        "test_cp20_empty_intermediate_title_preserves_manual_skip_popup",
        "test_cp20_multi_call_uuid_isolation_and_post_drop_end_guard",
        "test_cp20_media_popup_focus_return_and_blank_auto_advance_guard",
        "test_f05_existing_ap_iap2_full_queue_bounded_retry", "test_cp15_live_aa_empty_slot_wireless_cp_switch",
        "test_cp16_aa_version_request_local_spp_write_retry_once",
        "test_cp16_aa_version_stale_selected_peer_and_observability",
        "test_cp16_aa_version_reselection_abort_and_delayed_cleanup",
        "test_cp16_dipo_negative_error_and_null_manager_fail_closed")),
    "tests.core.test_cp_music_panel:MusicPanelTest.test_popup_stays_visible",
    "tests.core.test_cp_music_panel:MusicPanelTest.test_ownership_and_transitions",
    "tests.core.test_cp_package_session_history:compile_sessions*2",
    "tests.core.test_cp_queue_history:CpQueueHistory.setUpClass",
    *(f"tests.core.test_dipo_owner:DipoOwnerRegressionTest.{name}" for name in (
        "test_all_owner_and_delete_regressions", "test_unclassified_turn_owner_dispatch",
        "test_lane_dispatch_lifecycle_and_display_bound")),
    "tests.core.test_first_attach_order:FirstAttachOrder.setUpClass",
    "tests.core.test_manager_update:ManagerUpdateTest.setUpClass",
    "tests.core.test_manager_update:ManagerUpdateTest.test_java7_and_api18",
    "tests.core.test_r3_field_diagnostics_and_pii:run_real_java_producers",
    "tests.core.test_roundtrip_lane_header:lane_rows",
    "tests.core.test_roundtrip_turn_row:rows",
    "tests.core.test_route_silence:RouteSilenceTest.setUpClass",
    "tests.core.test_vehicle_viewer:VehicleViewerTest.test_exit_and_focus_on_restricted_firmware",
    "tests.core.test_vehicle_viewer:VehicleViewerTest.test_origin_session_and_late_replies",
    "tests.core.test_volume_follow:VolumeFollowTest.test_a_lost_screen_event_is_repaired_by_the_next_turn*3",
    "tests.core.test_volume_follow:VolumeFollowTest.test_live_again_after_a_popup_closes*3",
    *(f"tests.core.test_volume_follow:VolumeGateTest.{name}" for name in (
        "test_only_while_the_phone_shows_its_gauge", "test_never_on_an_unregistered_build")),
    "tests.core.test_wireless_hub:compile_client",
    "tests.porting.test_dex_closure:DecouplingContractTest.test_isolated_classloader_latches_absent_and_broken_bridges_once*7",
    "tests.porting.test_dex_closure:MissingClassRuntimeTest.test_missing_and_broken_bridges*2",
    "tests.porting.test_profile:ManagerCarPlayModeTest.test_wireless_preferences_and_observed_mode",
    # 비공개 보관소의 기기 시험 도구. 그 도구가 컴파일할 것을 java_classes.py에 모아 둔다.
    *("java_classes:" + name for name in ("edges", "states", "motion", "load_probe", "panel_probe", "panel_tables")),
)


# ---- 만들기 -----------------------------------------------------------------------------------------

def tool_versions(builder):
    line = lambda *command: _RUN([str(word) for word in command], capture_output=True, text=True, check=True).stdout.strip()  # noqa: E731
    return {"rustc": line(builder.rust.rustc, "-V"), "cargo": line(builder.rust.cargo, "-V"),
            "zig": line(builder.zig, "version"), "javac": line(jdk("javac"), "-version")}


def make(chain, also=(), jobs=None, device_tests=None):
    """조립 폴더의 test-kit을 새로 만든다. 끝까지 성공해야 목록이 생기므로 중간에 멈춘 묶음은 쓰이지 않는다."""
    sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools"), str(ROOT)]
    from common import ToolEnv, default_cache_dir
    import private_vault
    import qualify
    import run_tests
    if device_tests is None and (vault := private_vault.find_private_vault()):
        device_tests = vault / qualify.DEVICE_TOOL
    if device_tests is None or not (Path(device_tests) / "java_classes.py").is_file():
        raise FileNotFoundError(f"기기 시험 도구의 java_classes.py가 없습니다: {device_tests}. DANPUNG_PRIVATE나 --device-tests로 "
                                "Java 컴파일을 묶음에 맡기는 도구를 지정하세요")
    chain, source, jobs = Path(chain).resolve(), source_state(), jobs or max(2, min(8, os.cpu_count() or 1))
    archive, = (chain / "package/candidate").glob("*_Native*_Verification.zip")
    kit = chain / FOLDER
    if kit.exists():
        shutil.rmtree(kit)
    tools = ToolEnv(default_cache_dir())
    try:
        with tempfile.TemporaryDirectory(prefix="dk", ignore_cleanup_errors=True) as temp:
            work = Path(temp)
            stage = work / "kit"
            for folder in ("bin", "lib", "c", "java"):
                (stage / folder).mkdir(parents=True)
            builder = Builder(tools, work, jobs)
            env = dict(builder.base, **run_tests.candidate_env(archive, chain, chain / "d-native"), **{RECORD: str(stage)},
                       DANPUNG_ANDROID_JAR=str(tools.android_jar), CC="cc",
                       **{DEVICE_TOOL: str(Path(device_tests).resolve())})

            def child(*words, env=builder.base):
                done = _RUN([sys.executable, "-X", "utf8", "-I", "-B", __file__, *map(str, words)], env=env,
                            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=1800)
                if done.returncode:
                    raise RuntimeError(f"시험 묶음 만들기 실패: {words[0]}\n{(done.stdout + done.stderr)[-4000:]}")

            def smali():
                second = work / "smali"
                second.mkdir()
                build_second_smali(second, chain / "stubs")
                kept = work / "smali-kept"
                for name in ("java-lanes/compile", "java-owner", "java-delete"):
                    for part in ("smali", "dex"):
                        shutil.copytree(second / name / part, kept / name / part)
                    shutil.copyfile(second / name / "compile-receipt.json", kept / name / "compile-receipt.json")
                pack(kept, stage / SECOND_SMALI)

            modules = {}
            for target in (*RECORDED, *also):
                modules.setdefault(target.partition(":")[0], []).append(target)
            with ThreadPoolExecutor(jobs) as pool:
                tasks = [pool.submit(build_carplay, builder, stage), pool.submit(build_programs, builder.apart("t1"), stage),
                         pool.submit(build_firmware, builder.apart("t2"), stage), pool.submit(child, "device", stage, work),
                         pool.submit(smali), pool.submit(build_templates, stage, work),
                         *(pool.submit(child, "record", *rows, env=env)
                           for rows in sorted(modules.values(), key=len, reverse=True)),
                         pool.submit(pack, chain / "porter-fp/porter-build/classes", stage / PORTER_CLASSES)]
                for task in tasks:
                    task.result()
            files = {path.relative_to(stage).as_posix(): {"size": path.stat().st_size, "sha256": sha(path.read_bytes())}
                     for path in sorted(stage.rglob("*")) if path.is_file()}
            index = {"schema": 1, "source": source, "tools": tool_versions(builder), "files": files}
            (stage / INDEX).write_text(json.dumps(index, ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")
            check(stage, source_state())
            shutil.copytree(stage, kit)
    finally:
        tools.close()
    return index


def main():
    if sys.argv[1:2] == ["record"]:
        return record(sys.argv[2:])
    if sys.argv[1:2] == ["device"]:
        return build_device(*map(Path, sys.argv[2:4]))
    if sys.argv[1:2] == ["guest-files"]:
        return guest_files(*map(Path, sys.argv[2:4]))
    cli = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    cli.add_argument("action", choices=["make"])
    cli.add_argument("--chain", type=Path, required=True, help="rebuild.py가 만든 조립 폴더")
    cli.add_argument("--also", nargs="*", default=(), metavar="모듈:클래스.시험",
                     help="시험 단계에 없는 시험의 컴파일도 넣는다. 두 번 컴파일하면 끝에 *2를 붙인다")
    cli.add_argument("--device-tests", type=Path, help="기기 시험 도구 폴더 (기본값은 비공개 보관소의 도구)")
    cli.add_argument("--jobs", type=int, help="함께 돌릴 과정 수 (기본: CPU 수, 많아도 8)")
    args = cli.parse_args()
    index = make(args.chain, args.also, args.jobs, args.device_tests)
    size = sum(row["size"] for row in index["files"].values())
    print(f"시험 묶음 완료  파일 {len(index['files'])}개  {size >> 20} MiB  {args.chain / FOLDER}")


if __name__ == "__main__":
    sys.modules["test_kit"] = sys.modules["tools.test_kit"] = sys.modules["__main__"]
    sys.exit(main())
