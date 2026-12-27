"""단풍 클린룸 체인 리빌드 공통 유틸리티 (WSL 전환, 도구 탐색, LPD1, DEX035, smali)."""
from __future__ import annotations

import atexit
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import queue
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import weakref
import zipfile
import zlib

CHAIN_DIR = Path(__file__).resolve().parent
ROOT = CHAIN_DIR.parents[1]
TOOLS_DIR = ROOT / "tools"
PROFILE_ID = "hyundai/neev/kor/260902"
PROFILE_DIR = ROOT / "profiles" / PROFILE_ID
SPECS_DIR = PROFILE_DIR / "chain-specs"

if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import vehicle_port as vp  # noqa: E402

RELEASE_TOOLS = json.loads((ROOT / "toolchain/manager/release.json").read_text(encoding="utf-8"))["tools_sha256"]
ANDROID_API18_SHA256 = RELEASE_TOOLS["android_api18_jar"]
R8_JAR_SHA256 = RELEASE_TOOLS["d8_jar"]
AAPT2_JAR_SHA256 = RELEASE_TOOLS["aapt2_distribution"]
AAPT2_WIN_JAR_SHA256 = "accc1e00e028708576dd207ffce67425d55779db3b824918d70302b2a2a3664b"
ZIG_ARCHIVE_SHA256 = json.loads(
    (ROOT / "toolchain/linux-inputs.json").read_text(encoding="utf-8")
)["packages_sha256"]["zig-x86_64-linux-0.17.1.tar.xz"]
ZIG_URL = "https://ziglang.org/download/0.17.1/zig-x86_64-linux-0.17.1.tar.xz"
ZIG_WIN_URL = "https://ziglang.org/download/0.17.1/zig-x86_64-windows-0.17.1.zip"

REFRESH_HINT = "소스를 바꾼 결과라면 --refresh-pins로 새 지문을 만들어 검토한 뒤 커밋하세요."
METHOD_RE = re.compile(r"^\.method [^\n]*\n.*?^\.end method$", re.M | re.S)
_CASE_SENSITIVE_LOCK = threading.Lock()


def java_base_opts() -> list[str]:
    """빌드용 JVM에서 Linux 공유 성능 파일을 끄고 Windows에서는 LF 출력과 단기 기동 옵션을 적용한다."""
    if os.name == "nt":
        return ["-Dline.separator=\n", "-XX:TieredStopAtLevel=1", "-XX:+UseParallelGC", "-XX:ActiveProcessorCount=8"]
    # Concurrent JDK 17 jobs can reuse a PID in different Linux namespaces
    # sharing /tmp. Keep hsperfdata out of these short-lived build tools.
    # All smali/baksmali output still goes through the strict diagnostic check.
    if sys.platform.startswith("linux"):
        return ["-XX:-UsePerfData"]
    return []


def baksmali_jobs() -> int:
    """결정론이 검증된 baksmali d/x 병렬 스레드 수(기본 min(6, CPU))."""
    raw = os.environ.get("DANPUNG_BAKSMALI_JOBS", "").strip()
    if raw:
        val = int(raw)
        require(1 <= val <= 16, f"DANPUNG_BAKSMALI_JOBS must be 1..16, got {raw!r}")
        return val
    return max(1, min(6, os.cpu_count() or 1))


def _keeps_case_variants(target: Path) -> bool:
    """smali 출력 하위 폴더에서 두 클래스가 별도 파일로 공존해야 한다."""
    with tempfile.TemporaryDirectory(dir=target, prefix="dp-case-") as child:
        probe = Path(child)
        (probe / "A.smali").touch(exist_ok=False)
        try:
            (probe / "a.smali").touch(exist_ok=False)
        except FileExistsError:
            return False
        return True


def ensure_case_sensitive_dir(path: Path) -> Path:
    """Windows에서 대소문자만 다른 ODEX 클래스가 합쳐지기 전에 작업 경로를 검증한다."""
    target = Path(path).resolve()
    target.mkdir(parents=True, exist_ok=True)
    if os.name != "nt":
        return target
    # An inherited flag avoids running fsutil. Check the filesystem instead
    # of caching ancestors: temporary paths may be recycled or redirected.
    with _CASE_SENSITIVE_LOCK:
        if _keeps_case_variants(target):
            return target
        fsutil = shutil.which("fsutil.exe") or shutil.which("fsutil") or "fsutil.exe"
        res = subprocess.run(
            [fsutil, "file", "setCaseSensitiveInfo", str(target), "enable"],
            capture_output=True, text=True, errors="replace", timeout=30,
        )
        if res.returncode != 0 or not _keeps_case_variants(target):
            detail = (res.stdout + "\n" + res.stderr).strip()
            raise RuntimeError(
                f"Windows NTFS 대소문자 구분 활성화 실패 ({target}). "
                f"A.smali와 a.smali를 구분할 수 있는 빌드 폴더가 필요합니다. {detail}"
            )
    return target


def default_cache_dir() -> Path:
    env = os.environ.get("DANPUNG_CACHE")
    if env:
        return Path(env)
    return Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "danpung"


def require(condition: bool, message: str) -> None:
    if not condition:
        raise RuntimeError(message)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def smali_tree_hashes(directory: Path) -> dict[str, str]:
    """디렉터리 하위 모든 .smali 파일의 상대 POSIX 경로 -> SHA-256 맵을 병렬 계산한다."""
    root = str(directory)
    items: list[tuple[str, str]] = []
    for dirpath, _, filenames in os.walk(root):
        rel_dir = os.path.relpath(dirpath, root)
        prefix = "" if rel_dir == "." else rel_dir.replace("\\", "/") + "/"
        for fn in filenames:
            if fn.endswith(".smali"):
                items.append((prefix + fn, os.path.join(dirpath, fn)))
    if not items:
        return {}
    if os.name == "nt" and len(items) > 16:
        def _hash_one(pair: tuple[str, str]) -> tuple[str, str]:
            rel, full = pair
            with open(full, "rb") as f:
                return rel, hashlib.sha256(f.read()).hexdigest()
        workers = max(1, min(16, os.cpu_count() or 1))
        with ThreadPoolExecutor(max_workers=workers) as pool:
            return dict(pool.map(_hash_one, items))
    out: dict[str, str] = {}
    for rel, full in items:
        with open(full, "rb") as f:
            out[rel] = hashlib.sha256(f.read()).hexdigest()
    return out


def md5_bytes(data: bytes) -> str:
    return hashlib.md5(data).hexdigest()


def md5_file(path: Path) -> str:
    return hashlib.md5(Path(path).read_bytes()).hexdigest()


def read_json(path: Path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def write_json(path: Path, value) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes((json.dumps(value, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))


def hexint(value: str) -> int:
    require(isinstance(value, str) and value.startswith("0x"), f"expected 0x hex string: {value!r}")
    return int(value, 16)


def to_wsl_path(text: str) -> str:
    m = re.fullmatch(r"([A-Za-z]):[\\/](.*)", text)
    if m:
        return "/mnt/" + m.group(1).lower() + "/" + m.group(2).replace("\\", "/")
    return text


def _convert_arg_for_wsl(val: str) -> str:
    # Already a POSIX/WSL path (e.g. /tmp/..., /home/...): keep as-is instead of expanding on Windows drive.
    if val.startswith("/"):
        return val
    return to_wsl_path(os.path.abspath(val))


def reexec_in_wsl(script_path: Path, argv: list[str], distro: str = "Ubuntu") -> None:
    """Windows Python에서 호출되면 경로를 변환해 WSL Ubuntu에서 -B로 재실행한다."""
    path_flags = {
        "--private-dir", "--out", "--cache", "--java", "--android-jar",
        "--r8", "--aapt2", "--zig", "--cc1", "--mksh", "--bsdiff-path",
        "--refresh-pins", "--stock-dir", "--ax1-stock-dir", "--key-dir",
    }
    converted: list[str] = []
    i = 0
    while i < len(argv):
        arg = argv[i]
        if "=" in arg and arg.startswith("--"):
            key, val = arg.split("=", 1)
            if key in path_flags or re.match(r"^[A-Za-z]:[\\/]", val):
                converted.append(key + "=" + _convert_arg_for_wsl(val))
            else:
                converted.append(arg)
        elif arg in path_flags and i + 1 < len(argv):
            converted.append(arg)
            val = argv[i + 1]
            converted.append(_convert_arg_for_wsl(val))
            i += 1
        elif re.match(r"^[A-Za-z]:[\\/]", arg):
            converted.append(to_wsl_path(os.path.abspath(arg)))
        else:
            converted.append(arg)
        i += 1
    cmd = [
        "wsl.exe", "-d", distro, "--",
        "env", "PYTHONDONTWRITEBYTECODE=1",
        "python3", "-B", to_wsl_path(str(script_path.resolve())), *converted,
    ]
    print("re-executing in WSL:", " ".join(cmd), flush=True)
    raise SystemExit(subprocess.call(cmd))


def parse_methods(text: str) -> dict[str, str]:
    result = {m.group(0).splitlines()[0].split()[-1]: m.group(0) for m in METHOD_RE.finditer(text)}
    require(len(result) == text.count("\n.end method"), "Duplicate or unparsed smali method")
    return result


def dex_classes(data: bytes) -> set[str]:
    """DEX035 헤더·체크섬·SHA-1을 검사하고 정의된 모든 클래스 디스크립터를 반환한다."""
    require(data[:8] == b"dex\n035\0", "DEX035 magic required")
    require(struct.unpack_from("<I", data, 32)[0] == len(data), "DEX file_size mismatch")
    require(hashlib.sha1(data[32:]).digest() == data[12:32], "DEX SHA-1 signature mismatch")
    require((zlib.adler32(data[12:]) & 0xFFFFFFFF) == struct.unpack_from("<I", data, 8)[0], "DEX checksum mismatch")
    strings_count, strings_off = struct.unpack_from("<II", data, 56)

    def uleb(pos: int) -> tuple[int, int]:
        value = shift = 0
        while True:
            b = data[pos]
            pos += 1
            value |= (b & 0x7F) << shift
            if not (b & 0x80):
                return value, pos
            shift += 7

    strings: list[str] = []
    for i in range(strings_count):
        pos = struct.unpack_from("<I", data, strings_off + 4 * i)[0]
        _, pos = uleb(pos)
        end = data.index(b"\0", pos)
        strings.append(data[pos:end].decode("utf-8", errors="replace"))
    type_count, type_off = struct.unpack_from("<II", data, 64)
    types = [strings[struct.unpack_from("<I", data, type_off + 4 * i)[0]] for i in range(type_count)]
    class_count, class_off = struct.unpack_from("<II", data, 96)
    return {types[struct.unpack_from("<I", data, class_off + 32 * i)[0]] for i in range(class_count)}


def apply_lpd(stock_bytes: bytes, delta_bytes: bytes) -> bytes:
    return vp.delta_result(stock_bytes, delta_bytes)


def create_lpd(stock_bytes: bytes, target_bytes: bytes, bsdiff_path: Path | None = None) -> bytes:
    """bsdiff4 1.3.1으로 LPD1 델타를 생성하고 독립 복원 라운드트립을 검증한다."""
    if bsdiff_path and str(bsdiff_path) not in sys.path:
        sys.path.insert(0, str(bsdiff_path))
    import bsdiff4
    import bsdiff4.core
    require(getattr(bsdiff4, "__version__", "") == "1.3.1",
            f"Pinned bsdiff4 1.3.1 required, got {getattr(bsdiff4, '__version__', 'unknown')}")
    ctrl, diff, extra = bsdiff4.core.diff(stock_bytes, target_bytes)
    body = bytearray(struct.pack("<I", len(ctrl)))
    for x, y, z in ctrl:
        require(0 <= x < (1 << 31) and 0 <= y < (1 << 31) and -(1 << 31) <= z < (1 << 31),
                "bsdiff4 control value out of range")
        body.extend(struct.pack("<iii", x, y, z))
    body.extend(struct.pack("<I", len(diff)) + diff + struct.pack("<I", len(extra)) + extra)
    codec = zlib.compressobj(9, zlib.DEFLATED, -15)
    compressed = codec.compress(body) + codec.flush()
    delta = (
        b"LPD1"
        + struct.pack("<I", len(stock_bytes))
        + hashlib.md5(stock_bytes).digest()
        + struct.pack("<I", len(target_bytes))
        + hashlib.md5(target_bytes).digest()
        + struct.pack("<II", 1, len(compressed))
        + compressed
    )
    rebuilt = apply_lpd(stock_bytes, delta)
    require(rebuilt == target_bytes, "LPD1 round-trip reconstruction mismatch")
    return delta


def run_cmd(
    argv: list,
    log_path: Path | None = None,
    env: dict[str, str] | None = None,
    cwd: Path | None = None,
    timeout: int | None = 300,
) -> subprocess.CompletedProcess:
    cmd = [str(x) for x in argv]
    result = subprocess.run(
        cmd, cwd=cwd, env=env, text=True, encoding="utf-8", errors="replace",
        capture_output=True, timeout=timeout,
    )
    out_text = result.stdout or ""
    err_text = result.stderr or ""
    if log_path is not None:
        log_path.parent.mkdir(parents=True, exist_ok=True)
        log_path.write_text(out_text + err_text, encoding="utf-8", newline="\n")
    if result.returncode != 0:
        tail = (out_text[-2500:] + "\n" + err_text[-2500:]).strip()
        raise RuntimeError(f"Command failed (rc={result.returncode}): {' '.join(cmd[:6])}\n{tail}")
    return result


DEFAULT_SMALI_DAEMON_TIMEOUT = 300.0


def _smali_daemon_timeout(timeout: float | None = None) -> float:
    if timeout is not None:
        if timeout <= 0:
            raise ValueError(f"SmaliTool daemon timeout must be positive: {timeout}")
        return float(timeout)
    raw = os.environ.get("DANPUNG_SMALI_DAEMON_TIMEOUT", "").strip()
    if raw:
        try:
            val = float(raw)
            if val > 0:
                return val
        except ValueError:
            pass
    return DEFAULT_SMALI_DAEMON_TIMEOUT


class _SmaliWorker:
    """Persistent SmaliTool daemon JVM process for warm baksmali/smali/javac/d8 execution."""

    def __init__(self, java: str, cp: str, *, timeout: float | None = None):
        self.timeout = _smali_daemon_timeout(timeout)
        self.proc = subprocess.Popen(
            [java, *java_base_opts(), "-Xmx2048m", "-cp", cp, "SmaliTool", "daemon"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
            bufsize=1,
        )
        self.alive = True
        self._closed = False
        self._lines: queue.Queue[str | BaseException] = queue.Queue()
        self._reader = threading.Thread(target=self._read_stdout, daemon=True)
        self._reader.start()

    def _read_stdout(self) -> None:
        stream = self.proc.stdout
        if stream is None:
            self._lines.put("")
            return
        try:
            while True:
                line = stream.readline()
                self._lines.put(line)
                if not line:
                    break
        except BaseException as exc:
            self._lines.put(exc)

    def _drain_stderr_tail(self, limit: int = 2000) -> str:
        stream = self.proc.stderr
        if stream is None:
            return ""
        buf: list[str] = []

        def _read() -> None:
            try:
                buf.append(stream.read()[-limit:])
            except (OSError, ValueError):
                pass

        t = threading.Thread(target=_read, daemon=True)
        t.start()
        t.join(timeout=1.0)
        return buf[0] if buf else ""

    def call(self, op: str, *args, timeout: float | None = None) -> str:
        if not self.alive or self._closed or self.proc.stdin is None or self.proc.stdout is None:
            raise RuntimeError("SmaliTool daemon worker is closed")
        parts = [op, *(str(a) for a in args)]
        if any("\t" in p or "\n" in p or "\r" in p for p in parts):
            raise ValueError(f"SmaliTool daemon argument contains control character: {op}")
        wait_s = self.timeout if timeout is None else _smali_daemon_timeout(timeout)
        try:
            self.proc.stdin.write("\t".join(parts) + "\n")
            self.proc.stdin.flush()
        except OSError as exc:
            self.alive = False
            self.close()
            raise RuntimeError(f"SmaliTool daemon I/O error ({op}): {exc}") from exc
        try:
            item = self._lines.get(timeout=wait_s)
        except queue.Empty as exc:
            self.alive = False
            self.close()
            raise RuntimeError(
                f"SmaliTool daemon timed out after {wait_s:.1f}s during {op}"
            ) from exc
        if isinstance(item, BaseException):
            self.alive = False
            self.close()
            raise RuntimeError(f"SmaliTool daemon stdout error ({op}): {item}") from item
        line = item
        if not line:
            self.alive = False
            err_tail = self._drain_stderr_tail()
            self.close()
            raise RuntimeError(f"SmaliTool daemon exited unexpectedly during {op}\n{err_tail}".strip())
        status, _, b64 = line.rstrip("\r\n").partition(" ")
        diag = base64.b64decode(b64).decode("utf-8", errors="replace") if b64 else ""
        if status != "OK":
            raise RuntimeError(f"SmaliTool daemon {op} failed:\n{diag[-3000:]}".strip())
        return diag

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        was_running = self.proc.poll() is None
        was_alive = self.alive and was_running
        self.alive = False
        try:
            if self.proc.stdin is not None:
                if was_alive:
                    try:
                        self.proc.stdin.write("quit\n")
                        self.proc.stdin.flush()
                    except (OSError, ValueError):
                        pass
                try:
                    self.proc.stdin.close()
                except (OSError, ValueError):
                    pass
            try:
                if self.proc.poll() is None:
                    if was_alive:
                        try:
                            self.proc.wait(timeout=5)
                        except subprocess.TimeoutExpired:
                            self.proc.kill()
                            self.proc.wait(timeout=5)
                    else:
                        self.proc.kill()
                        self.proc.wait(timeout=5)
                else:
                    self.proc.wait(timeout=1)
            except (OSError, subprocess.TimeoutExpired):
                pass
        finally:
            for pipe in (self.proc.stdin, self.proc.stdout, self.proc.stderr):
                if pipe is not None:
                    try:
                        pipe.close()
                    except (OSError, ValueError):
                        pass
            if self._reader.is_alive() and threading.current_thread() is not self._reader:
                self._reader.join(timeout=0.5)


def _close_tool_env_ref(ref: weakref.ReferenceType) -> None:
    obj = ref()
    if obj is not None:
        obj.close()


class ToolEnv:
    """공개 시스템 패키지 및 ~/.cache/danpung 표준 캐시에서 빌드 도구를 해석한다."""

    def __init__(
        self,
        cache: Path,
        *,
        java: str | None = None,
        android_jar: Path | None = None,
        r8_jar: Path | None = None,
        aapt2_jar: Path | None = None,
        smali_cp: str | None = None,
        zig: Path | None = None,
        arm_prefix: str | None = None,
        cc1: Path | None = None,
        mksh: Path | None = None,
        bsdiff_path: Path | None = None,
    ):
        self.cache = cache.resolve()
        self._smali_tool_lock = threading.Lock()
        self._smali_tool_dir: Path | None = None
        self._daemon_lock = threading.Lock()
        self._daemon_idle: list[_SmaliWorker] = []
        self._daemon_all: list[_SmaliWorker] = []
        self._daemon_sem = threading.Semaphore(max(1, min(6, os.cpu_count() or 1)))
        self._daemon_closed = False
        atexit.register(_close_tool_env_ref, weakref.ref(self))
        self.java = self._find_java(java)
        self.smali_cp = self._find_smali_cp(smali_cp)
        self.android_jar = self._find_first(
            android_jar,
            self.cache / "android/android.jar",
            self.cache / "android-api18/android.jar",
            Path(os.environ["ANDROID_HOME"]) / "platforms/android-18/android.jar"
            if os.environ.get("ANDROID_HOME") else None,
        )
        self.r8_jar = self._find_first(
            r8_jar,
            self.cache / "android/r8.jar",
            self.cache / "r8-8.3.37/r8-8.3.37.jar",
        )
        if os.name == "nt":
            self.aapt2_jar = self._find_first(
                aapt2_jar,
                self.cache / "android/aapt2-windows.jar",
                self.cache / "aapt2/aapt2-8.3.2-10880808-windows.jar",
                self.cache / "android/aapt2-linux.jar",
            )
            self.zig = self._find_first(
                zig,
                self.cache / "zig/zig-x86_64-windows-0.17.1/zig.exe",
                self.cache / "zig-0.17.1/zig.exe",
                Path(shutil.which("zig")) if shutil.which("zig") else None,
            )
        else:
            self.aapt2_jar = self._find_first(
                aapt2_jar,
                self.cache / "android/aapt2-linux.jar",
                self.cache / "aapt2/aapt2-8.3.2-10880808-linux.jar",
            )
            self.zig = self._find_first(
                zig,
                self.cache / "zig/zig-x86_64-linux-0.17.1/zig",
                self.cache / "zig-0.17.1/zig",
                Path(shutil.which("zig")) if shutil.which("zig") else None,
            )
        self.arm_bin_dir, self.arm_lib_dir, self.arm_prefix = self._find_arm_binutils(arm_prefix)
        self.cc1, self.cc1_lib_dir = self._find_cc1(cc1)
        self.mksh = self._find_first(
            mksh,
            self.cache / "mksh-root/bin/mksh",
            Path(shutil.which("mksh")) if shutil.which("mksh") else None,
        )
        self.bsdiff_path = self._find_bsdiff(bsdiff_path)

    @staticmethod
    def _find_first(*candidates: Path | None) -> Path | None:
        for cand in candidates:
            if cand is not None and Path(cand).is_file():
                return Path(cand).resolve()
        return None

    def _find_java(self, explicit: str | None) -> str | None:
        if explicit:
            p = Path(explicit)
            return str(p.resolve()) if p.is_file() else shutil.which(explicit)
        if os.name == "nt":
            jdk_root = self.cache / "jdk-17"
            if jdk_root.is_dir():
                for cand in sorted(jdk_root.glob("*/bin/java.exe")):
                    if cand.is_file():
                        return str(cand.resolve())
            win_home = Path(os.environ["JAVA_HOME"]) / "bin/java.exe" if os.environ.get("JAVA_HOME") else None
            if win_home and win_home.is_file():
                return str(win_home.resolve())
            return shutil.which("java")
        for cand in (
            self.cache / "java-root/usr/lib/jvm/java-17-openjdk-amd64/bin/java",
            Path(os.environ["JAVA_HOME"]) / "bin/java" if os.environ.get("JAVA_HOME") else None,
            Path("/usr/lib/jvm/java-17-openjdk-amd64/bin/java"),
        ):
            if cand and cand.is_file():
                return str(cand.resolve())
        return shutil.which("java")

    def _find_smali_cp(self, explicit: str | None) -> str | None:
        if explicit:
            return explicit
        for jar_dir in (self.cache / "java-jars", self.cache / "java-root/usr/share/java", Path("/usr/share/java")):
            if not jar_dir.is_dir():
                continue
            jars = sorted(p for p in jar_dir.glob("*.jar") if p.stat().st_size > 1000)
            names = {p.name for p in jars}
            if any("smali" in n for n in names) and any("baksmali" in n for n in names):
                return os.pathsep.join(str(p.resolve()) for p in jars)
        return None

    def _find_arm_binutils(self, explicit_prefix: str | None) -> tuple[Path | None, Path | None, str]:
        exe = ".exe" if os.name == "nt" else ""
        if explicit_prefix:
            p = Path(explicit_prefix + "as" + exe)
            if p.is_file():
                lib_dir = p.parent.parent / "lib/x86_64-linux-gnu"
                stem = p.name[: -len("as" + exe)]
                return p.parent.resolve(), (lib_dir.resolve() if lib_dir.is_dir() else None), str(p.parent.resolve() / stem)
            return None, None, explicit_prefix
        if os.name == "nt":
            win_bin = self.cache / "arm-binutils-win/bin"
            for stem in ("arm-none-eabi-", "arm-linux-gnueabi-"):
                if (win_bin / f"{stem}as.exe").is_file():
                    return win_bin.resolve(), None, str(win_bin.resolve() / stem)
            for stem in ("arm-none-eabi-", "arm-linux-gnueabi-"):
                sys_as = shutil.which(stem + "as")
                if sys_as:
                    parent = Path(sys_as).parent.resolve()
                    return parent, None, str(parent / stem)
            return None, None, "arm-none-eabi-"
        cached_bin = self.cache / "arm-binutils-root/usr/bin"
        if (cached_bin / "arm-linux-gnueabi-as").is_file():
            lib_dir = self.cache / "arm-binutils-root/usr/lib/x86_64-linux-gnu"
            return cached_bin.resolve(), (lib_dir.resolve() if lib_dir.is_dir() else None), str(cached_bin.resolve()) + "/arm-linux-gnueabi-"
        sys_as = shutil.which("arm-linux-gnueabi-as")
        if sys_as:
            return Path(sys_as).parent.resolve(), None, "arm-linux-gnueabi-"
        return None, None, "arm-linux-gnueabi-"

    def arm_tool(self, tool_name: str) -> Path:
        exe = ".exe" if os.name == "nt" else ""
        cand = Path(f"{self.arm_prefix}{tool_name}{exe}")
        if cand.is_file():
            return cand
        found = shutil.which(f"{self.arm_prefix}{tool_name}")
        if found:
            return Path(found).resolve()
        if self.arm_bin_dir is not None:
            for stem in ("arm-linux-gnueabi-", "arm-none-eabi-"):
                p = self.arm_bin_dir / f"{stem}{tool_name}{exe}"
                if p.is_file():
                    return p
        raise RuntimeError(f"ARM binutils 도구를 찾을 수 없습니다: {tool_name} (prefix={self.arm_prefix!r})")

    def ensure_smali_tool(self) -> Path:
        """Windows용 POSIX 정렬 SmaliTool.class를 캐시에 1회 컴파일해 반환한다."""
        with self._smali_tool_lock:
            if self._smali_tool_dir is not None and (self._smali_tool_dir / "SmaliTool.class").is_file():
                return self._smali_tool_dir
            require(self.java is not None and self.smali_cp is not None, "SmaliTool 컴파일에 JDK 17과 smali_cp가 필요합니다")
            src = CHAIN_DIR / "SmaliTool.java"
            require(src.is_file(), f"SmaliTool.java 누락: {src}")
            key = sha256_file(src)[:16]
            dest = self.cache / "smali-tool-classes" / key
            if not (dest / "SmaliTool.class").is_file():
                dest.parent.mkdir(parents=True, exist_ok=True)
                with tempfile.TemporaryDirectory(dir=dest.parent, prefix="smali-tool-") as td:
                    stage = Path(td) / "classes"
                    stage.mkdir()
                    run_cmd([
                        self.java, "com.sun.tools.javac.Main",
                        "--release", "8", "-encoding", "UTF-8", "-Xlint:-options",
                        "-cp", self.smali_cp, "-d", stage, src,
                    ])
                    try:
                        stage.rename(dest)
                    except OSError:
                        if not (dest / "SmaliTool.class").is_file():
                            raise
            self._smali_tool_dir = dest
            return dest

    def use_smali_daemon(self) -> bool:
        return (
            os.name == "nt"
            and os.environ.get("DANPUNG_NO_DAEMON") != "1"
            and self.java is not None
            and self.smali_cp is not None
        )

    def run_smali_daemon(self, op: str, *args, log_path: Path | None = None) -> str:
        """Warm SmaliTool daemon 워커 풀에서 명령을 실행하고 진단 출력을 반환한다."""
        require(self.java is not None and self.smali_cp is not None, "SmaliTool daemon requires JDK 17 and smali_cp")
        tool_dir = self.ensure_smali_tool()
        cp_parts = [str(tool_dir), self.smali_cp]
        if self.r8_jar is not None:
            cp_parts.append(str(self.r8_jar))
        cp = os.pathsep.join(cp_parts)
        self._daemon_sem.acquire()
        worker: _SmaliWorker | None = None
        try:
            with self._daemon_lock:
                require(not self._daemon_closed, "ToolEnv daemon pool already closed")
                while self._daemon_idle:
                    cand = self._daemon_idle.pop()
                    if cand.alive and cand.proc.poll() is None:
                        worker = cand
                        break
            if worker is None:
                worker = _SmaliWorker(self.java, cp)
                with self._daemon_lock:
                    self._daemon_all.append(worker)
            diag = worker.call(op, *args)
            if log_path is not None:
                log_path.parent.mkdir(parents=True, exist_ok=True)
                log_path.write_text(diag, encoding="utf-8", newline="\n")
            return diag
        except Exception:
            if worker is not None:
                worker.close()
                worker = None
            raise
        finally:
            if worker is not None:
                with self._daemon_lock:
                    if self._daemon_closed or not worker.alive or worker.proc.poll() is not None:
                        worker.close()
                    else:
                        self._daemon_idle.append(worker)
            self._daemon_sem.release()

    def close(self) -> None:
        with self._daemon_lock:
            self._daemon_closed = True
            workers = list(self._daemon_all)
            self._daemon_idle.clear()
            self._daemon_all.clear()
        for w in workers:
            w.close()

    def _find_cc1(self, explicit: Path | None) -> tuple[Path | None, Path | None]:
        if explicit and explicit.is_file():
            root_lib = explicit.parents[4] / "lib/x86_64-linux-gnu" if len(explicit.parents) >= 5 else None
            return explicit.resolve(), (root_lib.resolve() if root_lib and root_lib.is_dir() else None)
        for root_name in ("arm-netlink-cc13-root", "gcc-arm-root"):
            for rel in (
                "usr/libexec/gcc-cross/arm-linux-gnueabi/13/cc1",
                "usr/lib/gcc-cross/arm-linux-gnueabi/13/cc1",
            ):
                cand = self.cache / root_name / rel
                if cand.is_file():
                    lib = self.cache / root_name / "usr/lib/x86_64-linux-gnu"
                    return cand.resolve(), (lib.resolve() if lib.is_dir() else None)
        gcc13 = shutil.which("arm-linux-gnueabi-gcc-13")
        if gcc13:
            out = subprocess.check_output([gcc13, "-print-prog-name=cc1"], text=True).strip()
            if out and Path(out).is_file():
                return Path(out).resolve(), None
        return None, None

    def _find_bsdiff(self, explicit: Path | None) -> Path | None:
        if explicit and explicit.is_dir():
            return explicit.resolve()
        cand = self.cache / "bsdiff-root"
        if (cand / "bsdiff4").is_dir():
            return cand.resolve()
        return None

    def env_with_libs(self, *lib_dirs: Path | None, extra_path: Path | None = None) -> dict[str, str]:
        env = dict(os.environ)
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        env["PYTHONUTF8"] = "1"
        env["PYTHONIOENCODING"] = "utf-8"
        env["LC_ALL"] = "C.UTF-8"
        libs = [str(d) for d in lib_dirs if d is not None]
        if libs and os.name != "nt":
            old = env.get("LD_LIBRARY_PATH", "")
            env["LD_LIBRARY_PATH"] = ":".join(libs + ([old] if old else []))
        if extra_path is not None:
            env["PATH"] = str(extra_path) + os.pathsep + env.get("PATH", "")
        if self.bsdiff_path is not None:
            old_pp = env.get("PYTHONPATH", "")
            env["PYTHONPATH"] = str(self.bsdiff_path) + (os.pathsep + old_pp if old_pp else "")
        return env

    def require_java_dex_tools(self) -> None:
        require(self.java is not None, "JDK 17 java를 찾을 수 없습니다 (--java 또는 apt install openjdk-17-jdk-headless)")
        require(self.smali_cp is not None, "smali/baksmali/dexlib2 2.5.2 JAR을 찾을 수 없습니다 (--smali-cp 또는 apt install libsmali-java)")
        require(self.android_jar is not None, "Android API 18 android.jar를 찾을 수 없습니다 (--android-jar 또는 ANDROID_HOME)")
        require(self.r8_jar is not None, "r8.jar 8.3.37을 찾을 수 없습니다 (toolchain/chain/rebuild.py fetch-tools)")
        require(sha256_file(self.android_jar) == ANDROID_API18_SHA256, f"android.jar SHA-256 불일치: {self.android_jar}")
        require(sha256_file(self.r8_jar) == R8_JAR_SHA256, f"r8.jar SHA-256 불일치: {self.r8_jar}")

    def summary(self) -> dict[str, str | None]:
        bsdiff_ok = False
        try:
            if self.bsdiff_path and str(self.bsdiff_path) not in sys.path:
                sys.path.insert(0, str(self.bsdiff_path))
            import bsdiff4
            bsdiff_ok = getattr(bsdiff4, "__version__", "") == "1.3.1"
        except ImportError:
            bsdiff_ok = False
        return {
            "cache": str(self.cache),
            "java": self.java,
            "smali_cp": "OK" if self.smali_cp else None,
            "android_jar": str(self.android_jar) if self.android_jar else None,
            "r8_jar": str(self.r8_jar) if self.r8_jar else None,
            "aapt2_jar": str(self.aapt2_jar) if self.aapt2_jar else None,
            "zig": str(self.zig) if self.zig else None,
            "arm_binutils": str(self.arm_bin_dir) if self.arm_bin_dir else None,
            "arm_cc1": str(self.cc1) if self.cc1 else None,
            "mksh": str(self.mksh) if self.mksh else None,
            "bsdiff4_1_3_1": "OK" if bsdiff_ok else None,
        }


def baksmali_d(tools: ToolEnv, dex_path: Path, out_dir: Path, log_path: Path, *, api: int = 18) -> None:
    if os.name == "nt":
        ensure_case_sensitive_dir(out_dir)
        if tools.use_smali_daemon():
            diag = tools.run_smali_daemon("baksmali-d", api, baksmali_jobs(), out_dir, dex_path, log_path=log_path)
            require(not diag.strip(), f"baksmali d diagnostics: {log_path}")
            return
    res = run_cmd([
        tools.java, *java_base_opts(), "-Xmx1536m", "-cp", tools.smali_cp,
        "org.jf.baksmali.Main", "d", "-a", str(api), "-j", str(baksmali_jobs()), "-o", out_dir, dex_path,
    ], log_path=log_path)
    require(not (res.stdout + res.stderr).strip(), f"baksmali d diagnostics: {log_path}")


def baksmali_x(
    tools: ToolEnv,
    odex_path: Path,
    framework_dir: Path,
    bcp_names: list[str],
    extra_files: list[Path],
    out_dir: Path,
    log_path: Path,
) -> None:
    if os.name == "nt":
        ensure_case_sensitive_dir(out_dir)
        # baksmali splits -b/-c on ':', which collides with Windows drive letters ('C:\...').
        # Passing filenames relative to -d avoids drive letters while resolving the exact files.
        bcp = ":".join(f"{name}.odex" for name in bcp_names)
        search_dirs: list[Path] = [framework_dir.resolve()]
        extra_names: list[str] = []
        for p in extra_files:
            rp = Path(p).resolve()
            if rp.parent not in search_dirs:
                search_dirs.append(rp.parent)
            extra_names.append(rp.name)
        if tools.use_smali_daemon():
            diag = tools.run_smali_daemon(
                "baksmali-x", 18, baksmali_jobs(), out_dir, odex_path,
                "\x1f".join(str(d) for d in search_dirs),
                bcp,
                ":".join(extra_names),
                log_path=log_path,
            )
            require(not diag.strip(), f"baksmali x diagnostics: {log_path}")
            return
        dir_flags = [arg for d in search_dirs for arg in ("-d", d)]
        cmd = [
            tools.java, *java_base_opts(), "-Xmx1536m", "-cp", tools.smali_cp,
            "org.jf.baksmali.Main", "x", "-a", "18", "-j", str(baksmali_jobs()),
            *dir_flags, "-b", bcp,
        ]
        if extra_names:
            cmd.extend(["-c", ":".join(extra_names)])
    else:
        bcp = ":".join(str(framework_dir / f"{name}.odex") for name in bcp_names)
        cmd = [
            tools.java, "-Xmx1536m", "-cp", tools.smali_cp,
            "org.jf.baksmali.Main", "x", "-a", "18", "-j", str(baksmali_jobs()),
            "-d", framework_dir, "-b", bcp,
        ]
        if extra_files:
            cmd.extend(["-c", ":".join(str(p) for p in extra_files)])
    res = run_cmd([*cmd, "-o", out_dir, odex_path], log_path=log_path)
    require(not (res.stdout + res.stderr).strip(), f"baksmali x diagnostics: {log_path}")


def smali_a(tools: ToolEnv, smali_dir: Path, out_dex: Path, log_path: Path) -> None:
    out_dex.parent.mkdir(parents=True, exist_ok=True)
    if os.name == "nt":
        if tools.use_smali_daemon():
            diag = tools.run_smali_daemon("assemble", 18, out_dex, smali_dir, log_path=log_path)
            require(not diag.strip(), f"smali a diagnostics: {log_path}")
            return
        tool_dir = tools.ensure_smali_tool()
        cp = os.pathsep.join([str(tool_dir), tools.smali_cp])
        res = run_cmd([
            tools.java, *java_base_opts(), "-Xmx1536m", "-cp", cp,
            "SmaliTool", "assemble", "18", out_dex, smali_dir,
        ], log_path=log_path)
    else:
        res = run_cmd([
            tools.java, "-Xmx1536m", "-cp", tools.smali_cp,
            "org.jf.smali.Main", "a", "-a", "18", "-j", "1", "-o", out_dex, smali_dir,
        ], log_path=log_path)
    require(not (res.stdout + res.stderr).strip(), f"smali a diagnostics: {log_path}")


def compile_java_to_smali(
    tools: ToolEnv,
    sources: list[Path],
    out_dir: Path,
    *,
    classpath_jar: Path | None = None,
    forbidden_stubs: set[str] | None = None,
    required_prefix: str | None = None,
    min_api: int = 18,
    expand_add_in: tuple[str, ...] = (),
    stamp: tuple[int, int, int, int, int, int] = (2026, 10, 31, 0, 0, 0),
) -> dict:
    """Java 7 소스를 API 18 DEX035 및 smali로 컴파일하고 스텁 유입 0건을 검증한다."""
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh output directory required: {out_dir}")
    out_dir.mkdir(parents=True)
    classes_dir = out_dir / "classes"
    dex_dir = out_dir / "dex"
    smali_dir = out_dir / "smali"
    classes_dir.mkdir()
    dex_dir.mkdir()

    snapshots: list[Path] = []
    source_hashes: dict[str, str] = {}
    for src in sorted(sources):
        src = src.resolve()
        raw = src.read_bytes()
        text = raw.decode("utf-8")
        pkg_match = re.search(r"^package\s+([A-Za-z0-9_.]+);", text, re.M)
        require(pkg_match is not None, f"missing package declaration: {src}")
        copy = out_dir / "source" / Path(*pkg_match.group(1).split(".")) / src.name
        copy.parent.mkdir(parents=True, exist_ok=True)
        copy.write_bytes(raw)
        snapshots.append(copy)
        source_hashes[src.name] = sha256_bytes(raw)

    javac_args = [
        "-encoding", "UTF-8", "-source", "7", "-target", "7", "-g:none", "-Xlint:-options",
        "-bootclasspath", tools.android_jar,
    ]
    if classpath_jar is not None:
        javac_args += ["-classpath", classpath_jar]
    # WirelessPolicy is compiled into each consuming app by the final USB Wi-Fi stage.
    # Compile callers against the actual declaration, never package a duplicate JNI owner.
    if any(p.name in {"DanpungProjectionOwner.java", "DanpungAutoProjection.java", "DanpungCpStandard.java"} for p in snapshots):
        javac_args += ["-implicit:none", "-sourcepath", ROOT / "src/kr-usbwifi-existing"]
        forbidden_stubs = (forbidden_stubs or set()) | {"Lkr/danpung/usbexisting/WirelessPolicy;"}
    javac_args += ["-d", classes_dir, *snapshots]
    if tools.use_smali_daemon():
        tools.run_smali_daemon("javac", *javac_args, log_path=out_dir / "javac.log")
    else:
        run_cmd([tools.java, "com.sun.tools.javac.Main", *javac_args], log_path=out_dir / "javac.log")

    class_files = sorted(classes_dir.rglob("*.class"))
    require(bool(class_files), "javac emitted no classes")
    expected_classes: set[str] = set()
    program_jar = out_dir / "program-only.jar"
    with zipfile.ZipFile(program_jar, "x", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for p in class_files:
            data = p.read_bytes()
            require(data[:4] == b"\xca\xfe\xba\xbe" and struct.unpack_from(">H", data, 6)[0] == 51,
                    f"Java 7 class major 51 required: {p}")
            rel = p.relative_to(classes_dir).as_posix()
            desc = "L" + rel.removesuffix(".class") + ";"
            if required_prefix is not None:
                require(desc.startswith(required_prefix), f"class outside namespace {required_prefix}: {desc}")
            expected_classes.add(desc)
            info = zipfile.ZipInfo(rel, stamp)
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            z.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)

    d8_args = [
        "--release", "--min-api", str(min_api), "--no-desugaring",
        "--lib", tools.android_jar,
    ]
    if classpath_jar is not None:
        d8_args += ["--classpath", classpath_jar]
    d8_args += ["--output", dex_dir, program_jar]
    if tools.use_smali_daemon() and tools.r8_jar is not None:
        tools.run_smali_daemon("d8", *d8_args, log_path=out_dir / "d8.log")
    else:
        run_cmd([tools.java, "-cp", tools.r8_jar, "com.android.tools.r8.D8", *d8_args], log_path=out_dir / "d8.log")

    require({p.name for p in dex_dir.iterdir()} == {"classes.dex"}, "single classes.dex required")
    dex_path = dex_dir / "classes.dex"
    actual = dex_classes(dex_path.read_bytes())
    require(actual == expected_classes, f"DEX class set mismatch: {actual ^ expected_classes}")
    if forbidden_stubs:
        leaked = actual & forbidden_stubs
        require(not leaked, f"compile-only stub leaked into program DEX: {sorted(leaked)}")

    baksmali_d(tools, dex_path, smali_dir, out_dir / "baksmali.log")
    # The API 18 porter consumes three-register integer adds in these lane helpers.
    if expand_add_in:
        for name in expand_add_in:
            path = smali_dir / (name + ".smali")
            body = path.read_text(encoding="utf-8")
            body = re.sub(r"(?m)^(    )add-int/2addr ([vp]\d+), ([vp]\d+)$",
                          r"\1add-int \2, \2, \3", body)
            path.write_text(body, encoding="utf-8", newline="\n")
        smali_dir.rename(out_dir / "three-register-smali")
        smali_a(tools, out_dir / "three-register-smali", out_dir / "portable.dex", out_dir / "portable-assemble.log")
        (out_dir / "portable.dex").replace(dex_path)
        require(dex_classes(dex_path.read_bytes()) == expected_classes, "portable DEX class set mismatch")
        baksmali_d(tools, dex_path, smali_dir, out_dir / "portable-disassemble.log")
        for name in expand_add_in:
            body = (smali_dir / (name + ".smali")).read_text(encoding="utf-8")
            require(not re.search(r"(?m)^\s*(?:xor-int\S*|add-int/2addr)\s", body), f"unsupported lane opcode: {name}")
    if os.name == "nt":
        smali_map = dict(sorted(smali_tree_hashes(smali_dir).items()))
    else:
        smali_map = {p.relative_to(smali_dir).as_posix(): sha256_file(p) for p in sorted(smali_dir.rglob("*.smali"))}
    require({n.removesuffix(".smali") for n in smali_map} == {d[1:-1] for d in actual}, "baksmali class inventory mismatch")
    receipt = {
        "pass": True,
        "dex_sha256": sha256_file(dex_path),
        "program_jar_sha256": sha256_file(program_jar),
        "program_classes": sorted(actual),
        "program_class_count": len(actual),
        "source_sha256": source_hashes,
        "smali_sha256": smali_map,
    }
    write_json(out_dir / "compile-receipt.json", receipt)
    return receipt
