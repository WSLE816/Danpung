# SPDX-License-Identifier: GPL-3.0-or-later
"""C-16/C-20. KitKat mksh 트램펄린·SafeMode와 실제 DCore 감독자·퓨즈·훅·제어 경로를 함께 검증한다."""

from contextlib import contextmanager
import os
from pathlib import Path
import platform
import re
import shutil
import signal
import stat
import subprocess
import tempfile
import time
import tomllib
import unittest

try:
    import fcntl
except ImportError:
    fcntl = None


ROOT = Path(__file__).resolve().parents[2]
BUILD = "danpung-0.9.7-r5"
with (ROOT / "src/d-native/schema/danpung_contract.toml").open("rb") as _contract_file:
    CONTRACT = tomllib.load(_contract_file)
MODULES = tuple(CONTRACT["d_modules"]["toggleable"])
LANE_PACKAGES = (
    "com.google.android.projection.sink",
    "com.daudio.app.dipo",
    "com.tcc.iap2server",
    "com.mnsoft.navi",
)
IAP2_PROPS = (
    "persist.iap2.debug.dbg",
    "persist.iap2.debug.data",
    "persist.iap2.dbg.control",
    "persist.iap2.data.control",
)
RETIRED_SHELLS = ("common.sh", "settings.sh", "logfilter.sh", "detailfilter.sh", "pattern.sh")
DEVICE_PATH = re.compile(
    r"(?<![\w./])/(data|system|sbin|vendor|cache|storage|mnt/media_rw|dev/cpuctl|proc/mounts)\b"
)


def contents(path: Path) -> str:
    return path.read_text(encoding="utf-8") if path.exists() else ""


def mode(path: Path) -> int:
    return stat.S_IMODE(path.stat().st_mode)


def contract_owned_properties() -> tuple[list[str], list[str], str, list[str]]:
    settings = CONTRACT["settings"]
    public = [*settings["public"].values(), *(row["property"] for row in settings["internal"].values())]
    retired = list(settings["retired"].values())
    cleanup_alias = settings["cleanup_alias"]
    distinct = list(dict.fromkeys([*public, *retired, cleanup_alias]))
    return public, retired, cleanup_alias, distinct


def _cache_root() -> Path:
    return Path(
        os.environ.get(
            "DANPUNG_CACHE",
            Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "danpung",
        )
    )


def _find_cargo() -> Path:
    if env_cargo := os.environ.get("CARGO"):
        cand = Path(env_cargo)
        if cand.is_file():
            return cand
    cache_root = _cache_root()
    pinned = cache_root / "rust-1.98.1/bin/cargo"
    if pinned.is_file():
        return pinned
    if found := shutil.which("cargo"):
        return Path(found)
    for cand in (
        *sorted(cache_root.glob("rust-*/bin/cargo"), reverse=True),
        Path.home() / ".cargo/bin/cargo",
    ):
        if cand.is_file():
            return cand
    raise RuntimeError("Linux DCore 컴파일을 위한 cargo를 찾을 수 없습니다.")


def _find_zig() -> Path | None:
    if found := shutil.which("zig"):
        return Path(found)
    for cand in sorted((_cache_root() / "zig").glob("*/zig"), reverse=True):
        if cand.is_file():
            return cand
    return None


@contextmanager
def hold_flock(lock_path: Path):
    if fcntl is None:
        raise RuntimeError("POSIX flock 지원이 필요합니다.")
    with lock_path.open("r+b") as handle:
        fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            yield
        finally:
            fcntl.flock(handle.fileno(), fcntl.LOCK_UN)


class NemesisServiceFuseTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cache_root = _cache_root()
        cached = cache_root / "privacy-mksh-R43/mksh"
        cls.mksh = os.environ.get("MKSH") or (str(cached) if cached.is_file() else shutil.which("mksh"))
        if os.name != "posix" or not cls.mksh:
            raise RuntimeError("Linux/WSL에서 MKSH를 KitKat mksh R43 경로로 지정하세요.")
        version = subprocess.check_output([cls.mksh, "-c", 'print -r -- "$KSH_VERSION"'], text=True)
        if not re.search(r"\bR43\w*\b", version):
            raise RuntimeError(f"KitKat mksh R43이 필요합니다. 현재 셸 {version.strip()}")

        if os.geteuid() != 0:
            unshare = shutil.which("unshare")
            if not unshare:
                raise RuntimeError("비루트 Linux/WSL 실행에는 unshare -r 지원이 필요합니다.")
            cls.root_prefix = [unshare, "-r"]
        else:
            cls.root_prefix = []

        build_tmp = tempfile.TemporaryDirectory(prefix="danpung-svc-dcore-")
        cls.addClassCleanup(build_tmp.cleanup)
        scratch = Path(build_tmp.name)
        target_dir = scratch / "target"

        cargo = _find_cargo()
        build_env = dict(os.environ)
        for key in tuple(build_env):
            if key.startswith(("CARGO_", "RUSTFLAGS", "RUSTC_", "CLIPPY_")):
                del build_env[key]
        path_entries = [str(cargo.parent)]
        if build_env.get("PATH"):
            path_entries.append(build_env["PATH"])
        rustc = cargo.parent / "rustc"
        if rustc.is_file():
            build_env["RUSTC"] = str(rustc)
        joined_path = os.pathsep.join(path_entries)
        if shutil.which("cc", path=joined_path) is None:
            zig = _find_zig()
            if zig is not None:
                cc_dir = scratch / "cc-wrap"
                cc_dir.mkdir(parents=True, exist_ok=True)
                wrapper = cc_dir / "cc"
                wrapper.write_text(
                    '#!/bin/sh\nexec "$DANPUNG_HOST_ZIG" cc -target "$DANPUNG_HOST_TARGET" "$@"\n',
                    encoding="ascii",
                    newline="\n",
                )
                wrapper.chmod(0o755)
                build_env["DANPUNG_HOST_ZIG"] = str(zig)
                build_env["DANPUNG_HOST_TARGET"] = f"{platform.machine()}-linux-gnu.2.31"
                path_entries.insert(0, str(cc_dir))
        build_env.update(
            CARGO_TARGET_DIR=str(target_dir),
            CARGO_INCREMENTAL="0",
            CARGO_NET_OFFLINE="true",
            PATH=os.pathsep.join(path_entries),
            PYTHONDONTWRITEBYTECODE="1",
        )
        proc = subprocess.run(
            [
                str(cargo),
                "build",
                "--offline",
                "--locked",
                "--manifest-path",
                str(ROOT / "src/d-native/Cargo.toml"),
                "-p",
                "d-core",
            ],
            env=build_env,
            capture_output=True,
            text=True,
            timeout=300,
        )
        if proc.returncode != 0:
            raise RuntimeError(f"DCore 컴파일 실패:\n{proc.stdout}\n{proc.stderr}")
        cls.real_dcore = target_dir / "debug/DCore"
        if not cls.real_dcore.is_file():
            raise RuntimeError(f"빌드된 DCore 바이너리를 찾을 수 없습니다: {cls.real_dcore}")
        selftest = subprocess.check_output([str(cls.real_dcore), "selftest"], text=True, timeout=10)
        if selftest.strip() != "DCore selftest ok":
            raise RuntimeError(f"DCore selftest 실패: {selftest!r}")

    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="danpung-svc-")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.state = self.root / "data/nemesis"
        self.app = self.state / "apps/danpung"
        self.manager = self.app / "dp-manager"
        self.usbwifi_dir = self.app / "dp-usbwifi"
        self.flags = self.state / "danpung-control"
        self.usb = self.root / "storage/usb0"
        self.commands = self.root / "system/bin"
        self.dcore = self.app / "bin/DCore"
        self.ini = self.usb / "DANPUNG-DEV.ini"
        self.props = self.root / "props"
        self.prop_disk = self.root / "data/property"
        self.dev_log = self.root / "dev/log"
        proc_random = self.root / "proc/sys/kernel/random"
        native = self.state / "danpung-native"
        for directory in (
            self.manager,
            self.usbwifi_dir,
            self.flags,
            native,
            self.usb,
            self.commands,
            self.dcore.parent,
            self.root / "system/xbin",
            proc_random,
            self.props,
            self.prop_disk,
            self.dev_log,
        ):
            directory.mkdir(parents=True, exist_ok=True)
        self.flags.chmod(0o700)
        self.boot = Path("/proc/sys/kernel/random/boot_id").read_text(encoding="utf-8").strip()
        (proc_random / "boot_id").write_text(f"{self.boot}\n", encoding="utf-8")
        (proc_random / "uuid").symlink_to("/proc/sys/kernel/random/uuid")
        (self.root / "proc/uptime").symlink_to("/proc/uptime")
        (native / "generation").write_text(f"v2 {self.boot} {self.boot}\n", encoding="utf-8")
        (self.root / "proc/mounts").write_text("/dev/block/test /storage/usb0 vfat rw 0 0\n", encoding="utf-8")
        (self.root / "status").write_text("safe=0\n", encoding="utf-8")
        (self.app / "BUILD").write_text(f"{BUILD} wave=097r5\n", encoding="utf-8")
        (self.props / "sys.boot_completed").write_text("1", encoding="utf-8")
        (self.props / "ro.build.product").write_text("NEEV.KOR.0000.V039.001.260902", encoding="utf-8")

        self.env = dict(
            os.environ,
            TEST_ROOT=str(self.root),
            TEST_MKSH=self.mksh,
            REAL_DCORE=str(self.real_dcore),
            DANPUNG_ROOT=str(self.root),
            DANPUNG_PROP_MOCK_DIR=str(self.props),
            DANPUNG_DEV_LOG_DIR=str(self.dev_log),
            DANPUNG_TZ="Asia/Seoul",
            PATH=f"{self.commands}:/usr/bin:/bin",
            PYTHONDONTWRITEBYTECODE="1",
        )
        self.env.pop("DANPUNG_DCORE_BIN", None)
        self.env.pop("LL_PROP_DIR", None)
        self.env.pop("DANPUNG_DATA_ROOT", None)

        runtime = ROOT / "packaging/runtime"
        for name in ("control.sh", "native-health.sh", "climate.sh", "logd.sh"):
            self.install(runtime / "dp-manager" / name, self.manager / name)
        self.usbwifi_svc = self.usbwifi_dir / "service.sh"
        self.install(runtime / "dp-usbwifi/service.sh", self.usbwifi_svc)
        self.pre = self.app / "pre.sh"
        self.post = self.root / "post.sh"
        self.preun = self.root / "preun.sh"
        self.postun = self.root / "postun.sh"
        self.safe = self.root / "NEMESIS.sh"
        self.install(runtime / "scripts/pre.sh", self.pre)
        self.install(runtime / "scripts/post.sh", self.post)
        self.install(runtime / "scripts/preun.sh", self.preun)
        self.install(runtime / "scripts/postun.sh", self.postun)
        self.install(ROOT / "packaging/safemode/NEMESIS.sh", self.safe)

        for name in ("cat", "chmod", "cmp", "cp", "date", "dd", "mkdir", "mv", "rm", "sleep"):
            found = shutil.which(name)
            if found:
                (self.commands / name).symlink_to(found)
        self.command(self.commands / "df", 'echo "/data 512M 320M 192M 4096"')
        for name in ("log", "am"):
            self.command(self.commands / name, "exit 0")
        self.command(
            self.commands / "sync",
            '''
if [ -f "$TEST_ROOT/data/nemesis/danpung-control/D.off.safemode" ]; then
    echo present >> "$TEST_ROOT/sync.flag"
else
    echo absent >> "$TEST_ROOT/sync.flag"
fi
exit 0''',
        )
        self.command(
            self.commands / "reboot",
            '''
if [ -f "$TEST_ROOT/data/nemesis/danpung-control/D.off.safemode" ]; then
    echo present >> "$TEST_ROOT/reboot.flag"
else
    echo absent >> "$TEST_ROOT/reboot.flag"
fi
exit 0''',
        )
        self.command(self.commands / "id", 'case "$1" in -u) echo 0;; *) echo "uid=0(root)";; esac')
        self.command(self.commands / "sh", 'exec "$TEST_MKSH" "$@"')
        self.command(
            self.commands / "logcat",
            '''
echo "$PPID" > "$TEST_ROOT/reader.parent"
exec /bin/sleep 300''',
        )
        self.command(
            self.root / "system/xbin/nemesis",
            '''
echo "$*" >> "$TEST_ROOT/nemesis.calls"
case "$*" in
  "livepatch status") cat "$TEST_ROOT/status" ;;
  "livepatch safe on") echo "safe=1" > "$TEST_ROOT/status" ;;
  "livepatch safe off") echo "safe=0" > "$TEST_ROOT/status" ;;
  version) echo "1.17.2" ;;
  reboot|"service stop "*|"service start "*|"service restart "*|"service status "*) exit 0 ;;
  *) exit 1 ;;
esac''',
        )
        self.install_dcore_wrapper()
        self.reply(0)

    def install_dcore_wrapper(self):
        self.command(
            self.dcore,
            '''
ulimit -c 0
echo "$*" >> "$TEST_ROOT/dcore.calls"
if [ "$#" -eq 1 ] && { [ "$1" = "health" ] || [ "$1" = "climate" ]; }; then
    echo "$1" >> "$TEST_ROOT/worker.calls"
    IFS= read -r action < "$TEST_ROOT/reply"
    case "$action" in
        real) exec "$REAL_DCORE" "$@" ;;
        crash) kill -SEGV "$$" ;;
        wait) trap 'echo TERM > "$TEST_ROOT/child.term"; exit 0' TERM
              echo "$$" > "$TEST_ROOT/child.ready"
              while :; do /bin/sleep 0.01; done ;;
        *) exit "$action" ;;
    esac
fi
exec "$REAL_DCORE" "$@"''',
        )

    def install(self, source: Path, dest: Path):
        # /proc/<pid>, boot_id와 CPU 시간은 커널/모의 루트에서 읽고 절대 기기 경로만 격리한다.
        script = DEVICE_PATH.sub(lambda m: str(self.root) + m.group(), source.read_text(encoding="utf-8"))
        dest.write_text(script, encoding="utf-8")

    @staticmethod
    def command(path: Path, body: str):
        path.write_text("#!/bin/sh\n" + body.strip() + "\n", encoding="utf-8")
        path.chmod(0o755)

    def reply(self, value):
        (self.root / "reply").write_text(f"{value}\n", encoding="utf-8")

    def run_proc(self, argv: list, *, rc: int | None = 0, cwd: Path | None = None, timeout: int = 20):
        result = subprocess.run(
            [*self.root_prefix, *argv],
            env=self.env,
            cwd=cwd or self.root,
            capture_output=True,
            text=True,
            timeout=timeout,
        )
        if rc is not None:
            self.assertEqual(result.returncode, rc, (argv, result.stdout, result.stderr))
        return result

    def run_shell(self, *args, rc: int = 0, cwd: Path | None = None) -> str:
        return self.run_proc([self.mksh, *args], rc=rc, cwd=cwd).stdout

    def ctl(self, *args, rc: int = 0) -> str:
        return self.run_shell(self.manager / "control.sh", *args, rc=rc)

    def calls(self) -> list[str]:
        return contents(self.root / "dcore.calls").splitlines()

    def worker_calls(self) -> list[str]:
        return contents(self.root / "worker.calls").splitlines()

    def cleared(self) -> str:
        return contents(self.props / "sys.danpung.doff_cleared").strip()

    def seed_lane_guards(self, app_data: Path, *, with_locks: bool = True):
        guards = []
        keep = []
        for pkg in LANE_PACKAGES:
            directory = app_data / pkg / "files"
            directory.mkdir(parents=True, exist_ok=True)
            for stem in ("d_lanes.loading", "d_lanes.starts", "d_lanes.sess_guard"):
                for suffix in ("", ".new", ".tmp"):
                    guards.append(directory / (stem + suffix))
            if with_locks:
                keep.append(directory / "d_lanes.lock")
            keep.append(directory / "d_lanes.starts.prev")
        for marker in guards + keep:
            marker.write_bytes(b"original")
        return guards, keep

    def service(self, marker: str | Path | None = None, *, predicate=None, restart: bool = True, script: str = "native-health.sh"):
        """svc.c restart(최대 5회) 또는 background 기동 후 살아 있는 감독자 프로세스를 반환한다."""
        evidence = (self.root / marker) if marker is not None else None
        if evidence is not None:
            evidence.unlink(missing_ok=True)
        for attempt in range(6 if restart else 1):
            proc = subprocess.Popen(
                [*self.root_prefix, self.mksh, self.manager / script],
                env=self.env,
                cwd=self.root,
                start_new_session=True,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            self.addCleanup(self.reap_group, proc)
            deadline = time.monotonic() + 5
            while proc.poll() is None and time.monotonic() < deadline:
                ready = predicate(proc) if predicate is not None else bool(contents(evidence).strip())
                if ready:
                    self.assertEqual(attempt, 0, "감독자가 조기 종료되어 NEMESIS 재시작 예산을 소모함")
                    if marker == "reader.parent":
                        self.assertEqual(
                            int(contents(evidence)),
                            proc.pid,
                            "트램펄린이 exec 대신 별도 하위 셸에서 감독자를 실행함",
                        )
                    return proc
                time.sleep(0.005)
            if proc.poll() is None:
                self.fail(f"서비스가 준비 조건({marker})에 도달하지 못함, DCore 호출 {self.calls()}")
        self.fail(f"서비스가 조기 종료됨, restart={restart}, DCore 호출 {self.calls()}")

    @staticmethod
    def reap_group(proc: subprocess.Popen):
        try:
            os.killpg(proc.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        try:
            proc.wait(timeout=2)
        except subprocess.TimeoutExpired:
            pass

    def stop_service(self, proc: subprocess.Popen, *, timeout: float = 0.2):
        proc.terminate()
        try:
            rc = proc.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            proc.kill()
            self.fail(f"TERM 후 {int(timeout * 1000)}ms 이내에 정상 정지하지 못해 KILL을 보냄")
        self.assertEqual(rc, 0)

    @staticmethod
    def _has_no_children(pid: int) -> bool:
        children_file = Path(f"/proc/{pid}/task/{pid}/children")
        if children_file.is_file():
            return children_file.read_text(encoding="utf-8").strip() == ""
        return True

    def test_retired_helper_shells_absent_and_nine_trampolines_self_heal(self):
        runtime = ROOT / "packaging/runtime"
        for retired in RETIRED_SHELLS:
            self.assertFalse((runtime / "dp-manager" / retired).exists(), retired)

        trampolines = (
            runtime / "dp-manager/control.sh",
            runtime / "dp-manager/climate.sh",
            runtime / "dp-manager/logd.sh",
            runtime / "dp-manager/native-health.sh",
            runtime / "dp-usbwifi/service.sh",
            runtime / "scripts/pre.sh",
            runtime / "scripts/post.sh",
            runtime / "scripts/preun.sh",
            runtime / "scripts/postun.sh",
        )
        for path in (*trampolines, ROOT / "packaging/safemode/NEMESIS.sh"):
            raw = path.read_bytes()
            self.assertNotIn(b"\r\n", raw, f"CRLF in {path}")
            self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), f"BOM in {path}")
            self.run_proc([self.mksh, "-n", path], rc=0)
        for path in trampolines:
            text = path.read_text(encoding="utf-8")
            self.assertLessEqual(len(text.splitlines()), 16, path)
            self.assertIn("bin/DCore", text)

        # postun.sh는 bin/DCore가 이미 삭제된 뒤 호출되면 0으로 조용히 종료하고, 존재하면 0755 복구 후 실행한다.
        self.dcore.chmod(0o644)
        (self.state / "danpung-storage.key").write_bytes(b"k" * 32)
        self.run_shell(self.postun)
        self.assertEqual(mode(self.dcore), 0o755)
        self.assertFalse((self.state / "danpung-storage.key").exists())
        self.dcore.unlink()
        self.run_shell(self.postun, rc=0)

        # /data/nemesis 런타임 트램펄린 5종은 bin/DCore 또는 상위 디렉터리가 심볼릭 링크이면
        # 대상을 chmod 하거나 exec 하지 않고 즉시 1로 종료해야 한다.
        victim = self.root / "symlink-victim"
        victim.write_text(f"#!/bin/sh\necho ran > {self.root / 'symlink.ran'}\nexit 0\n", encoding="utf-8")
        victim.chmod(0o600)
        self.dcore.symlink_to(victim)
        guarded_trampolines = (
            (self.manager / "control.sh", ("ui-state",)),
            (self.manager / "climate.sh", ()),
            (self.manager / "logd.sh", ()),
            (self.manager / "native-health.sh", ()),
            (self.usbwifi_svc, ()),
        )
        for script, args in guarded_trampolines:
            self.run_shell(script, *args, rc=1)
        self.assertEqual(mode(victim), 0o600)
        self.assertFalse((self.root / "symlink.ran").exists())

        self.dcore.unlink()
        real_bin = self.app / "bin"
        saved_bin = self.root / "saved-bin"
        real_bin.rename(saved_bin)
        outside_bin = self.root / "outside-bin"
        outside_bin.mkdir()
        outside_dcore = outside_bin / "DCore"
        outside_dcore.write_text(f"#!/bin/sh\necho ran > {self.root / 'symlink.ran'}\nexit 0\n", encoding="utf-8")
        outside_dcore.chmod(0o600)
        real_bin.symlink_to(outside_bin, target_is_directory=True)
        for script, args in guarded_trampolines:
            self.run_shell(script, *args, rc=1)
        self.assertEqual(mode(outside_dcore), 0o600)
        self.assertFalse((self.root / "symlink.ran").exists())

        real_bin.unlink()
        saved_bin.rename(real_bin)
        self.install_dcore_wrapper()

    def test_installed_scripts_allow_only_the_official_apps_migration(self):
        self.command(self.commands / "toolbox", '[ "$1" = readlink ] && exec readlink "$2"')
        apps = self.state / "apps"
        storage = self.state / "storage"
        storage.mkdir()
        migrated = storage / "apps"
        # Scripts are already opened by the caller in production. Keep copies outside
        # the test tree so a wrong symlink cannot change the script under test.
        scripts = [
            (self.manager / "control.sh", "ctl"),
            (self.manager / "climate.sh", "climate supervise"),
            (self.manager / "logd.sh", "logd supervise"),
            (self.manager / "native-health.sh", "health supervise"),
            (self.usbwifi_svc, "usbwifi"),
            (self.post, "hook post"),
            (self.preun, "hook preun"),
            (self.postun, "hook postun"),
        ]
        entry = self.root / "entry"
        entry.mkdir()
        for path, _ in scripts:
            shutil.copyfile(path, entry / path.name)
        self.command(self.dcore, 'echo "$0|$*"')

        def exercise(target, ok):
            for path, role in scripts:
                with self.subTest(script=path.name, accepted=ok, target=target):
                    target.chmod(0o600)
                    out = self.run_shell(entry / path.name, "test", rc=0 if ok else 1)
                    self.assertEqual(out, f"{target}|{role} test\n" if ok else "")
                    self.assertEqual(mode(target), 0o755 if ok else 0o600)

        exercise(self.dcore, True)
        apps.rename(migrated)
        core = migrated / "danpung/bin/DCore"
        apps.symlink_to(migrated)
        exercise(core, True)
        apps.unlink()
        for bad in ("storage/apps", str(migrated) + "/", str(migrated) + "\n", str(storage / "alias")):
            apps.symlink_to(bad)
            exercise(core, False)
            apps.unlink()
        apps.symlink_to(migrated)
        for path in (core, core.parent, core.parent.parent, migrated, storage):
            other = path.with_name(path.name + "-real")
            path.rename(other)
            path.symlink_to(other)
            exercise(core, False)
            path.unlink()
            other.rename(path)
        (self.commands / "toolbox").unlink()
        exercise(core, False)

    def test_app_guard_clean_directory_allowlist_symlinks_and_lock_contention(self):
        app_data = self.root / "alt-app-data"
        self.env["DANPUNG_DATA_ROOT"] = str(app_data)

        for bad_args in ((), ("check",), ("bogus", "DLanes"), ("check", "DHealth")):
            self.run_proc([self.dcore, "app-guard-clean", *bad_args], rc=1)

        guards, keep = self.seed_lane_guards(app_data, with_locks=True)
        lock_file = next(p for p in keep if p.name == "d_lanes.lock")
        before_ino = lock_file.stat().st_ino

        # 허용되지 않은 루트 경로(/, /system 하위, 상대경로, ..) 거부
        for bad_root in ("/", "/system/app", "relative/data", str(app_data) + "/../alt-app-data"):
            self.env["DANPUNG_DATA_ROOT"] = bad_root
            self.run_proc([self.dcore, "app-guard-clean", "check", "DLanes"], rc=1)
        self.env["DANPUNG_DATA_ROOT"] = str(app_data)

        # 앱 files 디렉터리가 심볼릭 링크이면 check/apply 모두 거부하고 대상 파일을 보존한다.
        target_dir = app_data / LANE_PACKAGES[-1] / "files"
        outside = self.root / "outside-files"
        target_dir.rename(outside)
        target_dir.symlink_to(outside, target_is_directory=True)
        self.run_proc([self.dcore, "app-guard-clean", "apply", "DLanes", "DCarPlay", "DAA"], rc=1)
        self.assertTrue(all((outside / p.name).read_bytes() == b"original" for p in guards if p.parent == target_dir))
        target_dir.unlink()
        outside.rename(target_dir)

        # 비정규 가드 파일(심볼릭 링크·디렉터리·FIFO)이 섞여 있으면 형제 정규 파일도 하나도 지우지 않는다.
        bad_guard = guards[0]
        bad_guard.unlink()
        bad_guard.symlink_to(keep[-1])
        self.run_proc([self.dcore, "app-guard-clean", "apply", "DLanes"], rc=1)
        self.assertTrue(all(p.is_file() for p in guards[1:]))
        bad_guard.unlink()
        fifo_guard = guards[0]
        os.mkfifo(fifo_guard)
        self.run_proc([self.dcore, "app-guard-clean", "apply", "DLanes"], rc=1)
        self.assertTrue(all(p.is_file() for p in guards[1:]))
        fifo_guard.unlink()
        bad_guard.write_bytes(b"original")

        # d_lanes.lock이 다른 프로세스에 의해 잠겨 있으면 부분 삭제 없이 rc=1을 반환한다.
        with hold_flock(lock_file):
            self.run_proc([self.dcore, "app-guard-clean", "apply", "DLanes", "DCarPlay", "DAA"], rc=1)
        self.assertTrue(all(p.read_bytes() == b"original" for p in guards))

        # 잠금이 해제되면 check는 보존, apply는 d_lanes.lock(inode 유지)과 starts.prev만 남기고 모두 삭제한다.
        self.run_proc([self.dcore, "app-guard-clean", "check", "DLanes", "DCarPlay", "DAA"], rc=0)
        self.assertTrue(all(p.is_file() for p in guards))
        self.run_proc([self.dcore, "app-guard-clean", "apply", "DLanes", "DCarPlay", "DAA"], rc=0)
        self.assertFalse(any(p.exists() for p in guards))
        self.assertEqual(lock_file.stat().st_ino, before_ino)
        self.assertTrue(all(p.read_bytes() == b"original" for p in keep))

    def test_post_clears_four_apps_on_generation_change_and_retries_safely(self):
        self.run_shell(self.post)
        app_data = self.root / "alt-app-data"
        self.env["DANPUNG_DATA_ROOT"] = str(app_data)
        guards, keep = self.seed_lane_guards(app_data, with_locks=False)
        self.run_shell(self.post)
        self.assertTrue(all(p.read_bytes() == b"original" for p in guards))

        token = self.flags / "d.build"
        old = token.read_bytes()
        (self.app / "BUILD").write_text(f"{BUILD} wave=r3-w2\n", encoding="utf-8")

        directory = guards[-1].parent
        outside = self.root / "outside"
        directory.rename(outside)
        directory.symlink_to(outside, target_is_directory=True)
        res_link = self.run_proc([self.mksh, self.post], rc=1)
        self.assertIn("danpung.post.error=d_flags", res_link.stderr)
        self.assertEqual(token.read_bytes(), old)
        self.assertTrue(all((outside / p.name).read_bytes() == b"original" for p in guards if p.parent == directory))
        directory.unlink()
        outside.rename(directory)

        self.run_shell(self.post)
        self.assertEqual(contents(token).strip(), f"{BUILD}+r3-w2")
        committed = [p for p in guards if p.suffix not in (".tmp", ".new")]
        temp_guards = [p for p in guards if p.suffix in (".tmp", ".new")]
        self.assertFalse(any(p.exists() for p in committed))
        # 잠금 파일이 아직 생성되지 않은 앱 디렉터리는 진행 중일 수 있는 .tmp/.new를 보존하고 lock을 새로 만들지 않는다.
        self.assertTrue(all(p.read_bytes() == b"original" for p in temp_guards))
        self.assertTrue(all(p.read_bytes() == b"original" for p in keep))
        self.assertFalse(any((app_data / pkg / "files/d_lanes.lock").exists() for pkg in LANE_PACKAGES))

        # d_lanes.lock 잠금 경합(Busy) 발생 시 d.build를 갱신하지 않고 4개 앱 전체 가드를 원자적으로 보존한다.
        guards, keep = self.seed_lane_guards(app_data, with_locks=True)
        contended_lock = next(p for p in keep if p.name == "d_lanes.lock")
        (self.app / "BUILD").write_text(f"{BUILD} wave=r3-w3\n", encoding="utf-8")
        with hold_flock(contended_lock):
            res_busy = self.run_proc([self.mksh, self.post], rc=1)
        self.assertIn("danpung.post.error=d_flags", res_busy.stderr)
        self.assertEqual(contents(token).strip(), f"{BUILD}+r3-w2")
        self.assertTrue(all(p.read_bytes() == b"original" for p in guards))

        # 잠금이 풀린 뒤 재시도하면 .tmp/.new까지 깨끗이 정리하고 d.build를 커밋한다.
        self.run_shell(self.post)
        self.assertEqual(contents(token).strip(), f"{BUILD}+r3-w3")
        self.assertFalse(any(p.exists() for p in guards))
        self.assertTrue(all(p.read_bytes() == b"original" for p in keep))

    def test_post_permissions_build_and_wave(self):
        self.dcore.chmod(0o644)
        self.run_shell(self.post)
        self.assertEqual(mode(self.dcore), 0o755)
        self.assertEqual(mode(self.flags), 0o755)
        self.assertTrue((self.flags / "settings.conf").is_file())
        self.assertEqual(self.cleared(), "")
        for token in (f"{BUILD} wave=W2", f"{BUILD}-next wave=W2", f"{BUILD}-next"):
            with self.subTest(build=token):
                for name in ("D.off", "dcrash.health", "dcrash.climate"):
                    (self.flags / name).touch()
                self.run_shell(self.post)
                self.assertTrue((self.flags / "D.off").is_file())
                self.assertTrue((self.flags / "dcrash.health").is_file())
                (self.app / "BUILD").write_text(token + "\n", encoding="utf-8")
                self.run_shell(self.post)
                self.assertFalse((self.flags / "D.off").exists())
                self.assertEqual(list(self.flags.glob("dcrash.*")), [])
                self.assertEqual(self.cleared(), "1")
                (self.props / "sys.danpung.doff_cleared").unlink()
        (self.flags / "D.off.safemode").touch()
        self.run_shell(self.post)
        self.assertFalse((self.flags / "D.off.safemode").exists())
        self.assertEqual(self.cleared(), "1")

    def test_safemode_usb_round_trip_and_first_line(self):
        safe_flag = self.flags / "D.off.safemode"
        self.run_shell(self.safe)
        self.assertEqual(contents(safe_flag), f"v=1 boot={self.boot} reason=safemode\n")
        self.assertEqual((mode(self.flags), mode(safe_flag)), (0o755, 0o644))
        self.assertFalse((self.flags / "D.off").exists())
        original = safe_flag.stat()
        self.run_shell(self.safe)
        self.assertEqual(safe_flag.stat().st_mtime_ns, original.st_mtime_ns)
        self.assertEqual(contents(self.root / "nemesis.calls").splitlines().count("reboot"), 1)

        self.reply(0)
        for status in ("safe=1\nignored safe=0\n", "unsafe=0\n", "no-status\nsafe=0\n"):
            (self.root / "status").write_text(status, encoding="utf-8")
            self.stop_service(self.service("reader.parent"))
            self.assertTrue(safe_flag.is_file())
            self.assertEqual(self.worker_calls(), [])

        (self.root / "status").write_text("version=1 safe=0 active=0\n", encoding="utf-8")
        self.run_shell(self.manager / "native-health.sh")
        self.assertFalse(safe_flag.exists())
        self.assertEqual(self.cleared(), "1")
        self.assertEqual(self.worker_calls(), ["health"])

    def test_health_delegation_and_switches(self):
        for rc in (75, 126, 127):
            with self.subTest(rc=rc):
                self.dcore.chmod(0o644)
                self.reply(rc)
                self.stop_service(self.service("reader.parent", restart=rc != 75))
                self.assertEqual(mode(self.dcore), 0o755)
                self.assertEqual(self.worker_calls(), ["health"])
                self.assertFalse((self.flags / "dcrash.health").exists())
                (self.root / "worker.calls").unlink(missing_ok=True)
        for name in ("D.off", "D.off.safemode", "DCore.off", "DHealth.off"):
            with self.subTest(flag=name):
                if name == "D.off.safemode":
                    (self.root / "status").write_text("safe=1\n", encoding="utf-8")
                (self.flags / name).touch()
                try:
                    self.stop_service(self.service("reader.parent"))
                    self.assertEqual(self.worker_calls(), [])
                finally:
                    (self.flags / name).unlink(missing_ok=True)
                    (self.root / "status").write_text("safe=0\n", encoding="utf-8")

    def test_health_double_crash_and_previous_boot(self):
        fuse = self.flags / "dcrash.health"
        self.reply("crash")
        self.stop_service(self.service("reader.parent"))
        self.assertEqual(self.worker_calls(), ["health", "health"])
        self.assertEqual(contents(fuse), f"{self.boot} 2\n")
        self.assertEqual(mode(fuse), 0o644)

        self.stop_service(self.service("reader.parent"))
        self.assertEqual(self.worker_calls(), ["health", "health"])

        fuse.write_text("00000000-0000-4000-8000-000000000000 2\n", encoding="utf-8")
        self.reply(0)
        self.run_shell(self.manager / "native-health.sh")
        self.assertEqual(self.worker_calls(), ["health"] * 3)

    def test_health_term_never_increments_fuse(self):
        self.reply("wait")
        self.stop_service(self.service("child.ready"))
        deadline = time.monotonic() + 0.2
        while not (self.root / "child.term").exists() and time.monotonic() < deadline:
            time.sleep(0.002)
        self.assertEqual(contents(self.root / "child.term"), "TERM\n")
        self.assertFalse((self.flags / "dcrash.health").exists())
        self.assertEqual(self.worker_calls(), ["health"])

    def test_live_health_reset_then_crash_restarts_once(self):
        fuse = self.flags / "dcrash.health"
        fuse.write_text(f"{self.boot} 1\n", encoding="utf-8")
        self.reply("wait")
        proc = self.service("child.ready")
        child = int(contents(self.root / "child.ready"))
        self.ctl("d-set", "DHealth", "on")
        self.assertFalse(fuse.exists())
        self.reply(0)
        os.kill(child, signal.SIGSEGV)
        self.assertEqual(proc.wait(timeout=2), 0)
        self.assertEqual(contents(fuse), f"{self.boot} 1\n")
        self.assertEqual(self.worker_calls(), ["health", "health"])

    def test_health_chmod_failure_and_symlinks(self):
        self.dcore.chmod(0o644)
        chmod = self.commands / "chmod"
        chmod.unlink()
        self.command(
            chmod,
            '''
case "$2" in */bin/DCore) echo attempt >> "$TEST_ROOT/chmod.calls"; exit 1 ;; esac
exec /bin/chmod "$@"''',
        )
        self.run_shell(self.manager / "native-health.sh", rc=126)
        self.assertEqual(contents(self.root / "chmod.calls"), "attempt\n")
        self.assertEqual(self.worker_calls(), [])

        chmod.unlink()
        (self.commands / "chmod").symlink_to(shutil.which("chmod"))
        self.dcore.chmod(0o755)
        target = self.root / "symlink-target"
        self.dcore.rename(target)
        self.dcore.symlink_to(target)
        # bin/DCore가 심볼릭 링크이면 DCore health supervise는 hooks::regular(&core) 검사에서 즉시 거부한다.
        self.run_shell(self.manager / "native-health.sh", rc=1)
        self.assertEqual(self.worker_calls(), [])

        target.chmod(0o644)
        flag = self.flags / "D.off.safemode"
        flag.symlink_to(target)
        before = target.read_bytes()
        self.run_shell(self.safe)
        self.assertTrue(flag.is_symlink())
        self.assertEqual(target.read_bytes(), before)
        self.assertEqual(mode(target), 0o644)

    def test_climate_crash_fuse_and_idle_service_pid(self):
        self.reply("crash")
        fuse = self.flags / "dcrash.climate"
        fuse.write_text("00000000-0000-4000-8000-000000000000 2\n", encoding="utf-8")
        for _ in range(2):
            self.flags.chmod(0o700)
            proc = self.service(
                predicate=lambda p: contents(fuse) == f"{self.boot} 2\n"
                and mode(self.flags) == 0o755
                and self._has_no_children(p.pid),
                script="climate.sh",
            )
            self.assertIsNone(proc.poll())
            self.assertEqual(contents(fuse), f"{self.boot} 2\n")
            self.assertEqual(mode(fuse), 0o644)
            self.assertEqual(self.worker_calls(), ["climate"] * 2)
            self.stop_service(proc)

        fuse.unlink()
        for flag in ("D.off", "D.off.safemode", "DCore.off", "DClimate.off"):
            with self.subTest(flag=flag):
                (self.flags / flag).touch()
                self.flags.chmod(0o700)
                proc = self.service(
                    predicate=lambda p: mode(self.flags) == 0o755 and self._has_no_children(p.pid),
                    script="climate.sh",
                )
                self.stop_service(proc)
                (self.flags / flag).unlink()
        self.assertEqual(self.worker_calls(), ["climate"] * 2)
        self.assertFalse(fuse.exists())

    def test_climate_exec_error_126_127_fuses_and_prevents_false_ready(self):
        fuse = self.flags / "dcrash.climate"
        for rc in (126, 127):
            with self.subTest(rc=rc):
                fuse.unlink(missing_ok=True)
                (self.root / "worker.calls").unlink(missing_ok=True)
                self.reply(rc)
                proc = self.service(
                    predicate=lambda p: contents(fuse) == f"{self.boot} 2\n" and self._has_no_children(p.pid),
                    script="climate.sh",
                )
                self.assertEqual(self.worker_calls(), ["climate"])
                self.assertEqual(contents(fuse), f"{self.boot} 2\n")
                self.assertEqual(mode(fuse), 0o644)
                self.stop_service(proc)
                state = self.ctl("ui-state").splitlines()
                self.assertIn("d_fused=DClimate", state)
                self.assertTrue(any("DClimate:fused" in line for line in state if line.startswith("d_state=")))

        for rc in (0, 75):
            with self.subTest(benign_rc=rc):
                fuse.unlink(missing_ok=True)
                (self.root / "worker.calls").unlink(missing_ok=True)
                self.reply(rc)
                proc = self.service(
                    predicate=lambda p: self.worker_calls() == ["climate"] and self._has_no_children(p.pid),
                    script="climate.sh",
                )
                self.assertFalse(fuse.exists())
                self.stop_service(proc)

    def test_climate_term_during_child_and_diagnostics(self):
        self.reply("wait")
        proc = self.service("child.ready", script="climate.sh")
        self.stop_service(proc)
        deadline = time.monotonic() + 0.2
        while not (self.root / "child.term").exists() and time.monotonic() < deadline:
            time.sleep(0.002)
        self.assertEqual(contents(self.root / "child.term"), "TERM\n")
        self.assertFalse((self.flags / "dcrash.climate").exists())
        self.assertIn("service.climate=", self.ctl("diag", "health"))
        self.assertIn("service status danpung/dp-climate", contents(self.root / "nemesis.calls").splitlines())

    def seed_logd_detail(self):
        run = self.state / "danpung-log/run"
        run.mkdir(parents=True, exist_ok=True)
        for key in IAP2_PROPS:
            (self.props / key).write_text("t", encoding="utf-8")
        (run / "iap2.saved").write_text("".join(f"{key}=f\n" for key in IAP2_PROPS), encoding="utf-8")
        (run / "iap2.touched").write_text("1\n", encoding="utf-8")
        (self.flags / "aaraw.on").write_text("on\n", encoding="utf-8")
        return run

    def test_logd_kill_switches_idle_recovery_and_chmod_failure(self):
        # 기록 비활성(idle) 기동 시 bin/DCore 권한을 자가 복구하고 중단된 상세 상태(iap2.*, aaraw.on)를 원복한다.
        run = self.seed_logd_detail()
        self.dcore.chmod(0o644)
        self.run_shell(self.manager / "logd.sh")
        self.assertEqual(mode(self.dcore), 0o755)
        self.assertEqual(contents(run / "state"), "idle\n")
        self.assertFalse((run / "logd.pid").exists())
        self.assertFalse((run / "iap2.touched").exists())
        self.assertFalse((run / "iap2.saved").exists())
        self.assertFalse((self.flags / "aaraw.on").exists())
        for key in IAP2_PROPS:
            self.assertEqual(contents(self.props / key), "f")
        self.assertFalse((self.flags / "dcrash.logd").exists())

        # 상시 기록이 켜져 있어도 킬스위치(DLogd.off, D.off, D.off.safemode, DCore.off)가 있으면 세그먼트를 열지 않고 정리 후 종료한다.
        (self.props / "persist.danpung.lane.log").write_text("1", encoding="utf-8")
        self.ctl("d-set", "DLogd", "off")
        self.assertTrue((self.flags / "DLogd.off").is_file())
        for flag in ("DLogd.off", "D.off", "D.off.safemode", "DCore.off"):
            with self.subTest(flag=flag):
                if flag != "DLogd.off":
                    (self.flags / "DLogd.off").unlink(missing_ok=True)
                    (self.flags / flag).touch()
                self.seed_logd_detail()
                self.run_shell(self.manager / "logd.sh")
                self.assertFalse((self.flags / "aaraw.on").exists())
                self.assertFalse((self.state / "danpung-log/seg/s000001").exists())
                for key in IAP2_PROPS:
                    self.assertEqual(contents(self.props / key), "f")
                (self.flags / flag).unlink(missing_ok=True)

        # 단풍 소유 마커(iap2.touched, iap2.saved, aaraw.on)가 모두 없으면 외부 persist.iap2.*를 건드리지 않는다.
        (self.props / "persist.danpung.lane.log").write_text("0", encoding="utf-8")
        for key in IAP2_PROPS:
            (self.props / key).write_text("t", encoding="utf-8")
        (self.flags / "DLogd.off").touch()
        self.run_shell(self.manager / "logd.sh")
        for key in IAP2_PROPS:
            self.assertEqual(contents(self.props / key), "t")
        (self.flags / "DLogd.off").unlink(missing_ok=True)
        self.run_shell(self.manager / "logd.sh")
        for key in IAP2_PROPS:
            self.assertEqual(contents(self.props / key), "t")

        # chmod 복구가 실패해 실행 권한이 없으면 트램펄린 exec가 126으로 실패하고 셸 퓨즈 파일을 남기지 않는다.
        self.dcore.chmod(0o644)
        chmod = self.commands / "chmod"
        chmod.unlink()
        self.command(
            chmod,
            '''
case "$2" in */bin/DCore) exit 1 ;; esac
exec /bin/chmod "$@"''',
        )
        self.run_shell(self.manager / "logd.sh", rc=126)
        self.assertFalse((self.flags / "dcrash.logd").exists())

    def test_logd_supervise_dual_filters_calendar_rotation_and_sigterm_cleanup(self):
        (self.props / "persist.danpung.lane.log").write_text("1", encoding="utf-8")
        (self.flags / "cg.mode").write_text("off\n", encoding="utf-8")
        raw = self.flags / "aaraw.on"
        raw.write_text("on\n", encoding="utf-8")
        tasks = self.root / "dev/cpuctl/apps/tasks"
        tasks.parent.mkdir(parents=True, exist_ok=True)
        tasks.touch()

        handles = []
        for ring in ("main", "system"):
            fifo = self.dev_log / ring
            os.mkfifo(fifo)
            fd = os.open(fifo, os.O_RDWR | os.O_NONBLOCK)
            handles.append(fd)
        self.addCleanup(lambda: [os.close(fd) for fd in handles])

        run = self.state / "danpung-log/run"
        seg1 = self.state / "danpung-log/seg/s000001"
        seg2 = self.state / "danpung-log/seg/s000002"
        proc = self.service(
            predicate=lambda _p: (seg1 / "hb").is_file()
            and (run / "dfilter.pid").is_file()
            and (run / "ddetailf.pid").is_file()
            and not raw.exists(),
            restart=False,
            script="logd.sh",
        )
        self.assertTrue(contents(run / "logd.pid").startswith(f"{proc.pid} "))
        self.assertEqual(contents(run / "state"), "running\n")
        for key in IAP2_PROPS:
            self.assertEqual(contents(self.props / key), "t")
        (self.flags / "dev.mode").write_text(f"v=1 build={BUILD}\n", encoding="utf-8")

        # 존재하지 않는 날짜(02-30)는 무시하고 유효한 윤일(02-29)로 세그먼트를 회전한다.
        (run / "reattach.request").write_text(f"{self.boot} 02-30\n", encoding="utf-8")
        (run / "reattach.detail").write_text(f"{self.boot} 02-29\n", encoding="utf-8")
        os.kill(proc.pid, signal.SIGUSR1)
        deadline = time.monotonic() + 4
        while not (seg2 / "seg.meta").is_file() and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertIn("skip_before=02-29 00:00:00.000|0", contents(seg2 / "seg.meta").splitlines())
        self.assertEqual(contents(seg1 / "filter.done"), "ok\n")
        self.assertEqual(contents(seg1 / "detail.done"), "ok\n")
        self.assertFalse((run / "reattach.request").exists())
        self.assertFalse((run / "reattach.detail").exists())
        deadline = time.monotonic() + 4
        while not raw.is_file() and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertTrue(raw.is_file(), "developer mode must retain raw capture across rotation")
        self.ctl("dev-off")
        self.assertFalse(raw.exists())
        self.assertTrue((run / "ddetailf.pid").is_file())

        # SIGTERM 수신 시 링 드레인 후 persist.iap2.*=f 복원, aaraw.on·PID 정리, state=stopped를 완료한다.
        proc.terminate()
        self.assertEqual(proc.wait(timeout=5), 0)
        self.assertEqual(contents(run / "state"), "stopped\n")
        self.assertEqual(contents(seg2 / "filter.done"), "ok\n")
        self.assertEqual(contents(seg2 / "detail.done"), "ok\n")
        self.assertFalse((self.flags / "aaraw.on").exists())
        self.assertFalse((run / "iap2.touched").exists())
        self.assertFalse((run / "iap2.saved").exists())
        for pidfile in ("logd.pid", "dfilter.pid", "ddetailf.pid"):
            self.assertFalse((run / pidfile).exists(), pidfile)
        for key in IAP2_PROPS:
            self.assertEqual(contents(self.props / key), "f")
        self.assertTrue(bool(contents(tasks).splitlines()))

    def test_ctl_ui_state_module_switches_and_lock_independence(self):
        self.dcore.chmod(0o644)
        initial_ui = self.ctl("ui-state").splitlines()
        self.assertEqual(mode(self.dcore), 0o755)
        self.assertIn("d_off=none", initial_ui)
        self.assertIn("d_fused=none", initial_ui)
        self.assertIn("거부:", self.ctl("job", "stop", "extra", rc=1))

        # 진행 중인 수집 작업의 소유자 토큰(run/lock). 모듈 설정 명령은 이 잠금을 건드리지 않는다.
        lock = self.state / "danpung-log/run/lock"
        lock.mkdir(parents=True, exist_ok=True)
        start = Path(f"/proc/{os.getpid()}/task/{os.getpid()}/stat").read_text(encoding="utf-8").rsplit(") ", 1)[1].split()[19]
        owner_line = f"{os.getpid()} {start} {self.boot}\n"
        (lock / "owner").write_text(owner_line, encoding="utf-8")

        for key in ("DCore", "DCorectl", "D"):
            with self.subTest(module=key):
                self.ctl("d-set", key, "off")
                self.assertEqual(mode(self.flags / f"{key}.off"), 0o644)
                self.ctl("d-set", key, "on")
                self.assertFalse((self.flags / f"{key}.off").exists())

        for key in MODULES:
            self.ctl("d-set", key, "off")
        for suffix in ("ctl", "health", "logd", "climate"):
            (self.flags / f"dcrash.{suffix}").write_text(f"{self.boot} 2\n", encoding="utf-8")
        self.ctl("d-reset")
        self.assertEqual(list(self.flags.glob("D*.off")), [])
        self.assertEqual(list(self.flags.glob("dcrash.*")), [])
        self.assertEqual(contents(lock / "owner"), owner_line)

    def test_ctl_ui_state_and_module_specific_recovery(self):
        (self.flags / "D.off.safemode").touch()
        self.ctl("d-set", "DHealth", "off")
        (self.flags / "dcrash.health").write_text(f"{self.boot} 2\n", encoding="utf-8")
        (self.flags / "dcrash.logd").write_text(f"{self.boot} 1\n", encoding="utf-8")
        (self.flags / "dcrash.climate").write_text("00000000-0000-4000-8000-000000000000 2\n", encoding="utf-8")
        state = self.ctl("ui-state").splitlines()
        self.assertIn("d_off=D,DHealth", state)
        self.assertIn("d_fused=DHealth", state)
        self.ctl("d-set", "DHealth", "on")
        self.assertFalse((self.flags / "DHealth.off").exists())
        self.assertFalse((self.flags / "dcrash.health").exists())
        self.assertTrue((self.flags / "dcrash.logd").is_file())
        self.assertTrue((self.flags / "D.off.safemode").is_file())

    def test_async_job_stop_status_and_busy_lock_protection(self):
        run = self.state / "danpung-log/run"
        run.mkdir(parents=True, exist_ok=True)
        out = self.ctl("job", "stop")
        self.assertIn("job=started", out)
        self.assertIn("job_kind=stop", out)
        deadline = time.monotonic() + 5
        while contents(run / "job.state") != f"stop done 0 {self.boot}\n" and time.monotonic() < deadline:
            time.sleep(0.02)
        self.assertEqual(contents(run / "job.state"), f"stop done 0 {self.boot}\n")
        self.assertTrue((run / "stop.request").exists())
        self.assertFalse((run / "job.pid").exists())
        job_status = self.ctl("job-status").splitlines()
        self.assertIn("job=done", job_status)
        self.assertIn("kind=stop", job_status)
        self.assertIn("rc=0", job_status)
        self.ctl("job-read")
        self.assertTrue((run / "job.read").is_file())
        (run / "stop.request").unlink()

        other = f"collect running 0 {self.boot}\n"
        (run / "job.state").write_text(other, encoding="utf-8")
        start = Path(f"/proc/{os.getpid()}/task/{os.getpid()}/stat").read_text(encoding="utf-8").rsplit(") ", 1)[1].split()[19]
        owner = f"{os.getpid()} {start} {self.boot}\n"
        (run / "job.pid").write_text(owner, encoding="utf-8")
        for busy in (False, True):
            with self.subTest(collect_lock=busy):
                if busy:
                    (run / "lock").mkdir(exist_ok=True)
                    (run / "lock/owner").write_text(owner, encoding="utf-8")
                self.ctl("job", "stop", rc=1)
                self.assertEqual(contents(run / "job.state"), other)
                self.assertEqual(contents(run / "job.pid"), owner)
                self.assertFalse((run / "stop.request").exists())

    def test_update_preserves_flags_and_uninstall_cleans_them(self):
        public_props, retired_props, cleanup_alias, owned_props = contract_owned_properties()
        self.assertGreaterEqual(len(public_props), 19)
        self.assertGreaterEqual(len(retired_props), 18)
        self.assertEqual(len(owned_props), len(public_props) + len(retired_props) + 1)

        for prop_name in (*owned_props, "persist.danpung.cp.skip_usb_reset", "persist.leafia.legacy"):
            (self.prop_disk / prop_name).write_text("1", encoding="utf-8")
            if len(prop_name.encode("ascii")) <= 31:
                (self.props / prop_name).write_text("1", encoding="utf-8")
        for iap_key in IAP2_PROPS:
            (self.props / iap_key).write_text("t", encoding="utf-8")

        switches = [f"{mod}.off" for mod in MODULES]
        switches += [
            "D.off.safemode",
            "dcrash.health",
            "dcrash.ctl",
            "dcrash.lanes",
            "dcrash.climate",
            "cg.mode",
            "cg.nice",
            "d_climate.detected",
            "d_climate.detected.tmp",
            "d_climate.addr",
            "d_climate.addr.tmp",
            "d_climate.probe",
            "d_climate.probe.tmp",
        ]
        guards, keep = self.seed_lane_guards(self.root / "data/data")
        for pkg, prefix in ((LANE_PACKAGES[0], "d_aa"), (LANE_PACKAGES[1], "d_carplay")):
            directory = self.root / "data/data" / pkg / "files"
            for marker in ("loading", "starts", "sess_guard", "lock"):
                f = directory / f"{prefix}.{marker}"
                f.write_bytes(b"original")
                guards.append(f)
        for name in switches:
            (self.flags / name).touch()
        for preserved_conf in ("settings.conf", "cc.layout"):
            (self.flags / preserved_conf).write_text("keep\n", encoding="utf-8")
        outside_preset = self.root / "preset-sentinel"
        outside_preset.write_text("sentinel\n", encoding="utf-8")
        (self.flags / "cpcc.preset.1").symlink_to(outside_preset)
        climate_prop = self.props / "sys.danpung.d.climate"
        climate_prop.write_text("dcore", encoding="utf-8")

        # NEMESIS 1.17.2에서 훅이 읽는 --update는 훅 자신의 argv가 아닌 부모 프로세스의 cmdline에 있다.
        self.run_shell("-c", '"$1" "$2"; rc=$?; exit "$rc"', "--update", self.mksh, self.preun)
        self.assertTrue(all((self.flags / name).is_file() for name in switches))
        self.assertTrue(all(p.read_bytes() == b"original" for p in guards + keep))
        self.assertTrue(all((self.prop_disk / name).is_file() for name in owned_props))
        self.assertEqual(contents(climate_prop), "dcore")

        self.run_shell(self.preun)
        self.assertEqual([name for name in switches if (self.flags / name).exists()], [])
        self.assertFalse(any(p.exists() for p in guards))
        self.assertEqual([name for name in owned_props if (self.prop_disk / name).exists()], [])
        self.assertFalse((self.prop_disk / "persist.danpung.cp.skip_usb_reset").exists())
        self.assertFalse((self.prop_disk / "persist.leafia.legacy").exists())
        for prop_name in owned_props:
            if len(prop_name.encode("ascii")) <= 31:
                self.assertEqual(contents(self.props / prop_name), "", prop_name)
        for iap_key in IAP2_PROPS:
            self.assertEqual(contents(self.props / iap_key), "f", iap_key)
        self.assertEqual(contents(climate_prop), "")
        self.assertFalse((self.flags / "cpcc.preset.1").is_symlink())
        self.assertEqual(contents(outside_preset), "sentinel\n")
        for preserved_conf in ("settings.conf", "cc.layout"):
            self.assertEqual(contents(self.flags / preserved_conf), "keep\n")
        for marker in keep:
            if marker.name == "d_lanes.lock":
                self.assertFalse(marker.exists())
            else:
                self.assertEqual(marker.read_bytes(), b"original")

    def test_preun_does_not_follow_lane_directory_or_file_links(self):
        app_data = self.root / "alt-app-data"
        self.env["DANPUNG_DATA_ROOT"] = str(app_data) + "//."
        guards, keep = self.seed_lane_guards(app_data)
        directory = guards[0].parent
        outside = self.root / "outside"
        directory.rename(outside)
        directory.symlink_to(outside, target_is_directory=True)
        guards[-1].unlink()
        guards[-1].symlink_to(keep[-1])
        linked_lock = keep[-2]
        linked_lock.unlink()
        linked_lock.symlink_to(keep[-1])

        self.run_shell(self.preun)
        self.assertTrue(all((outside / p.name).read_bytes() == b"original" for p in guards if p.parent == directory))
        self.assertTrue(guards[-1].is_symlink())
        self.assertFalse(any(p.exists() for p in guards[:-1] if p.parent != directory))
        self.assertTrue(linked_lock.is_symlink())
        for marker in keep:
            if marker.parent == directory:
                self.assertEqual((outside / marker.name).read_bytes(), b"original")
            elif marker.name == "d_lanes.lock" and marker != linked_lock:
                self.assertFalse(marker.exists())
            else:
                self.assertEqual(marker.read_bytes(), b"original")

    def dev_ini(self, version: int, options: list[str]):
        # 버전 키가 뒤에 와도 앞선 옵션을 같은 스키마로 판정해야 한다.
        self.ini.write_text(
            "\n".join(
                (
                    "[danpung-dev]",
                    "package=danpung",
                    *options,
                    "danpung_dev=danpung-dev-v" + str(version),
                    "build=" + BUILD,
                    "",
                )
            ),
            encoding="utf-8",
        )

    def test_dev_schema_and_install_application(self):
        dev = self.flags / "dev.mode"
        marker = f"v=1 build={BUILD}\n"
        options = [f"{mod}=off" for mod in MODULES] + ["cg.mode=on", "cg.nice=19"]
        self.dev_ini(1, [])
        self.run_shell(self.post)
        self.assertEqual(contents(dev), marker)
        for version, rows in [(1, [row]) for row in options] + [
            (2, ["DCore=off", bad])
            for bad in ("DHealth=oops", "cg.mode=1", "cg.nice=-1", "cg.nice=20", "Other=on")
        ]:
            with self.subTest(version=version, rows=rows):
                self.dev_ini(version, rows)
                self.run_shell(self.post)
                self.assertFalse(dev.exists())
                self.ctl("dev-from-usb", rc=1)
                self.assertFalse(dev.exists())
                self.assertEqual(list(self.flags.glob("D*.off")), [])
                self.assertEqual(list(self.flags.glob("cg.*")), [])
        self.dev_ini(2, options)
        self.run_shell(self.post)
        self.assertEqual(contents(dev), marker)
        for key in MODULES:
            self.assertEqual(mode(self.flags / f"{key}.off"), 0o644)
        self.assertEqual(contents(self.flags / "cg.mode"), "on\n")
        self.assertEqual(contents(self.flags / "cg.nice"), "19\n")
        self.dev_ini(2, [f"{mod}=on" for mod in MODULES] + ["cg.mode=off", "cg.nice=0"])
        self.ctl("dev-from-usb")
        self.assertEqual(list(self.flags.glob("D*.off")), [])
        self.assertEqual(contents(dev), marker)
        for key, value in (("cg.mode", "off"), ("cg.nice", "0")):
            self.assertEqual(contents(self.flags / key), value + "\n")
            self.assertEqual(mode(self.flags / key), 0o644)

    def test_dev_v2_bad_destination_preserves_previous_options(self):
        target = self.root / "cg-original"
        target.write_text("keep mode\n", encoding="utf-8")
        (self.flags / "cg.nice").symlink_to(target)
        self.dev_ini(2, ["DClimate=off", "cg.nice=19"])
        # 설치 훅은 선택 USB 설정 실패 후에도 세대 초기화를 마치고, 수동 요청은 실패를 반환한다.
        for script, args, rc in ((self.post, (), 0), (self.manager / "control.sh", ("dev-from-usb",), 1)):
            with self.subTest(script=script.name):
                self.run_shell(script, *args, rc=rc)
                self.assertFalse((self.flags / "DClimate.off").exists())
                self.assertFalse((self.flags / "dev.mode").exists())
                self.assertTrue((self.flags / "cg.nice").is_symlink())
                self.assertEqual(contents(target), "keep mode\n")

    def test_post_preserves_safemode_when_safe1_and_clears_when_safe0(self):
        flag = self.flags / "D.off.safemode"
        marker = f"v=1 boot={self.boot} reason=safemode\n"
        for status_text in (
            "safe=1\n",
            "wrapper=0 safe=1\n",
            "wrapper=1 safe=1\n",
            "safe=1\nignored safe=0\n",
            "no-status\nsafe=0\n",
        ):
            with self.subTest(preserve=status_text.strip()):
                (self.root / "status").write_text(status_text, encoding="utf-8")
                (self.props / "sys.danpung.doff_cleared").unlink(missing_ok=True)
                flag.write_text(marker, encoding="utf-8")
                self.run_shell(self.post)
                self.assertTrue(flag.is_file())
                self.assertEqual(contents(flag), marker)
                self.assertEqual(self.cleared(), "")
        for status_text in ("safe=0\n", "wrapper=1 safe=0\n", "wrapper=1 safe=0\nignored safe=1\n"):
            with self.subTest(clear=status_text.strip()):
                (self.root / "status").write_text(status_text, encoding="utf-8")
                (self.props / "sys.danpung.doff_cleared").unlink(missing_ok=True)
                flag.write_text(marker, encoding="utf-8")
                self.run_shell(self.post)
                self.assertFalse(flag.exists())
                self.assertEqual(self.cleared(), "1")

    def test_livepatch_safe_toggles_flag_before_sync(self):
        flag = self.flags / "D.off.safemode"
        reboot_flag = self.root / "reboot.flag"
        self.flags.chmod(0o700)
        out_on = self.ctl("livepatch-safe", "on")
        self.assertIn("안전 모드를 변경했습니다. 헤드유닛을 재부팅합니다.", out_on)
        self.assertEqual(mode(self.flags), 0o755)
        self.assertEqual(mode(flag), 0o644)
        self.assertEqual(contents(flag), f"v=1 boot={self.boot} reason=safemode\n")
        deadline = time.monotonic() + 2.5
        while contents(reboot_flag).splitlines() != ["present"] and time.monotonic() < deadline:
            time.sleep(0.02)
        self.assertEqual(contents(reboot_flag).splitlines(), ["present"])

        out_off = self.ctl("livepatch-safe", "off")
        self.assertIn("안전 모드를 변경했습니다. 헤드유닛을 재부팅합니다.", out_off)
        self.assertFalse(flag.exists())
        deadline = time.monotonic() + 2.5
        while contents(reboot_flag).splitlines() != ["present", "absent"] and time.monotonic() < deadline:
            time.sleep(0.02)
        self.assertEqual(contents(reboot_flag).splitlines(), ["present", "absent"])

        # D.off.safemode가 심볼릭 링크이면 livepatch-safe on은 링크를 따라가지 않고 거부한다.
        target = self.root / "safe-symlink-target"
        target.write_text("untouched\n", encoding="utf-8")
        flag.symlink_to(target)
        self.ctl("livepatch-safe", "on", rc=1)
        self.assertTrue(flag.is_symlink())
        self.assertEqual(contents(target), "untouched\n")

    def test_queue_summary_all_post_error_codes_and_cc_layout_chmod(self):
        added = (
            "control_path",
            "safemode",
            "build",
            "wave",
            "settings_lib",
            "control_mode",
            "d_flags",
            "d_flags_busy",
        )
        epoch_codes = (
            "native_dir",
            "epoch_read",
            "boot_read",
            "epoch_format",
            "epoch_path",
            "epoch_write",
            "epoch_prop",
        )
        queue = self.state / "queue"
        for batch in (added, epoch_codes):
            shutil.rmtree(queue, ignore_errors=True)
            queue.mkdir(exist_ok=True)
            for idx, code in enumerate(batch, start=1):
                seq = f"{idx:08d}"
                (queue / f"{seq}.job").write_text(
                    "state=failed\naction=install\nid=danpung\nrc=1\nunclean=0\n",
                    encoding="utf-8",
                )
                (queue / f"{seq}.out").write_text(f"danpung.post.error={code}\n", encoding="utf-8")
            out = self.ctl("livepatch-status")
            for idx, code in enumerate(batch, start=1):
                self.assertIn(f"nemesis.queue.{idx:08d}=", out)
                self.assertIn(f"step=post.sh error={code}", out)

        for layout in ("1", "7"):
            self.flags.chmod(0o700)
            self.ctl("cc-layout", layout)
            self.assertEqual(mode(self.flags), 0o755)
        self.assertEqual(contents(self.flags / "cc.layout"), "7\n")

    def test_d_control_safemode_guard_refusal_clear_prop_and_health_restart(self):
        safe_refusal = "거부: 안전 모드가 켜져 있어 전체 복구를 실행할 수 없습니다.\n"
        err_refusal = "거부: D 모듈 설정을 변경할 수 없습니다.\n"
        flag = self.flags / "D.off.safemode"
        prop = self.props / "sys.danpung.doff_cleared"
        calls = self.root / "nemesis.calls"

        (self.root / "status").write_text("wrapper=0 safe=1\n", encoding="utf-8")
        flag.write_text(f"v=1 boot={self.boot} reason=safemode\n", encoding="utf-8")
        (self.flags / "DHealth.off").touch()
        prop.write_text("1", encoding="utf-8")
        calls.unlink(missing_ok=True)
        for args in (("d-reset",), ("d-set", "D", "on")):
            self.assertEqual(self.ctl(*args, rc=1), safe_refusal)
            self.assertTrue(flag.is_file())
            self.assertTrue((self.flags / "DHealth.off").is_file())
            self.assertEqual(self.cleared(), "1")
        self.assertFalse(any(line.startswith("service ") for line in contents(calls).splitlines()))

        (self.root / "status").write_text("wrapper=1 safe=0\n", encoding="utf-8")
        calls.unlink(missing_ok=True)
        self.assertEqual(self.ctl("d-reset"), "")
        self.assertFalse(flag.exists())
        self.assertFalse((self.flags / "DHealth.off").exists())
        self.assertEqual(self.cleared(), "")
        self.assertEqual(
            [line for line in contents(calls).splitlines() if line.startswith("service ")],
            ["service restart danpung/dp-native-health", "service restart danpung/dp-climate"],
        )

        # Toggle health off -> restart, no-op off -> no restart, DLanes -> no restart, on -> restart.
        calls.unlink(missing_ok=True)
        self.assertEqual(self.ctl("d-set", "DHealth", "off"), "")
        self.assertEqual(self.ctl("d-set", "DHealth", "off"), "")
        self.assertEqual(self.ctl("d-set", "DLanes", "off"), "")
        self.assertEqual(self.ctl("d-set", "DHealth", "on"), "")
        self.assertEqual(
            [line for line in contents(calls).splitlines() if line.startswith("service ")],
            ["service restart danpung/dp-native-health"] * 2,
        )

        # Symlink obstruction yields O-4 refusal message.
        (self.flags / "DHealth.off").symlink_to("absent")
        self.assertEqual(self.ctl("d-set", "DHealth", "off", rc=1), err_refusal)
        self.assertEqual(self.ctl("d-reset", rc=1), err_refusal)

    def test_d_set_d_on_and_dev_commit_clear_four_app_lanes_and_preserve_lock(self):
        app_data = self.root / "alt-app-data"
        self.env["DANPUNG_DATA_ROOT"] = str(app_data)

        # 1) control.sh d-set D on: 4개 앱 d_lanes.* 정리, 기존 lock inode 유지, 미존재 lock에 O_CREAT 금지.
        guards, keep = self.seed_lane_guards(app_data)
        missing_lock = app_data / LANE_PACKAGES[-1] / "files/d_lanes.lock"
        missing_lock.unlink()
        kept_locks = [(p, p.stat().st_ino) for p in keep if p.name == "d_lanes.lock" and p != missing_lock]
        (self.flags / "D.off").touch()
        (self.flags / "D.off.safemode").touch()
        (self.flags / "DHealth.off").touch()
        (self.flags / "dcrash.lanes").write_text(f"{self.boot} 2\n", encoding="utf-8")

        # 심볼릭 링크 d_lanes.lock은 파일/플래그 변경 없이 원자적으로 차단한다.
        missing_lock.symlink_to(keep[0])
        self.ctl("d-set", "D", "on", rc=1)
        self.assertTrue(all(p.is_file() for p in guards))
        self.assertTrue((self.flags / "D.off").is_file())
        missing_lock.unlink()

        # 잠금 경합(Busy) 발생 시 부분 삭제 없이 전체 파일과 플래그를 보존한다.
        with hold_flock(kept_locks[0][0]):
            self.ctl("d-set", "D", "on", rc=1)
        self.assertTrue(all(p.is_file() for p in guards))
        self.assertTrue((self.flags / "D.off").is_file())
        self.assertTrue((self.flags / "dcrash.lanes").is_file())

        # 잠금이 해제된 상태에서는 잠금이 있는 3개 앱은 .tmp/.new까지 정리하고, 잠금이 없는 앱은 완성본만 삭제하고 .tmp/.new를 보존한다.
        unlocked_dir = missing_lock.parent
        committed = [p for p in guards if p.suffix not in (".tmp", ".new")]
        locked_temps = [p for p in guards if p.suffix in (".tmp", ".new") and p.parent != unlocked_dir]
        unlocked_temps = [p for p in guards if p.suffix in (".tmp", ".new") and p.parent == unlocked_dir]
        self.ctl("d-set", "D", "on")
        self.assertFalse(any(p.exists() for p in committed))
        self.assertFalse(any(p.exists() for p in locked_temps))
        self.assertTrue(all(p.read_bytes() == b"original" for p in unlocked_temps))
        for lock_path, before_ino in kept_locks:
            self.assertEqual(lock_path.stat().st_ino, before_ino)
            self.assertEqual(lock_path.read_bytes(), b"original")
        self.assertFalse(missing_lock.exists() or missing_lock.is_symlink())
        self.assertFalse((self.flags / "D.off").exists())
        self.assertFalse((self.flags / "D.off.safemode").exists())
        self.assertFalse((self.flags / "dcrash.lanes").exists())
        self.assertTrue((self.flags / "DHealth.off").is_file())

        # 2) DANPUNG-DEV.ini (dev-from-usb & post.sh) with D=on and DLanes=on.
        for lock_path, _ in kept_locks:
            lock_path.unlink(missing_ok=True)
        for pair in ("D=on", "DLanes=on"):
            with self.subTest(pair=pair):
                guards, keep = self.seed_lane_guards(app_data, with_locks=False)
                committed = [p for p in guards if p.suffix not in (".tmp", ".new")]
                temp_guards = [p for p in guards if p.suffix in (".tmp", ".new")]
                (self.flags / "dev.mode").unlink(missing_ok=True)

                # 제어 디렉터리의 심볼릭 링크 방해물(cg.nice)은 d_lanes.* 삭제 전에 중단해야 한다.
                cg_target = self.root / "cg-keep"
                cg_target.write_text("keep\n", encoding="utf-8")
                (self.flags / "cg.nice").unlink(missing_ok=True)
                (self.flags / "cg.nice").symlink_to(cg_target)
                self.dev_ini(2, [pair, "cg.nice=19"])
                self.ctl("dev-from-usb", rc=1)
                self.assertTrue(all(p.is_file() for p in guards))
                self.assertFalse((self.flags / "dev.mode").exists())
                (self.flags / "cg.nice").unlink()

                # 앱 디렉터리의 심볼릭 링크 방해물(d_lanes.lock)은 dev.mode나 cg.nice 기록 전에 중단해야 한다.
                missing_lock.symlink_to(keep[0])
                self.ctl("dev-from-usb", rc=1)
                self.assertTrue(all(p.is_file() for p in guards))
                self.assertFalse((self.flags / "cg.nice").exists())
                self.assertFalse((self.flags / "dev.mode").exists())
                missing_lock.unlink()

                # 정상 커밋(dev-from-usb) 시 완성본 3종을 정리하고 lock 미생성 불변식을 지킨다.
                self.ctl("dev-from-usb")
                self.assertFalse(any(p.exists() for p in committed))
                self.assertTrue(all(p.read_bytes() == b"original" for p in temp_guards))
                self.assertFalse(missing_lock.exists() or missing_lock.is_symlink())
                self.assertEqual(contents(self.flags / "cg.nice"), "19\n")

                # 동일 빌드에서 post.sh 재실행 시에도 DANPUNG-DEV.ini 커밋 경로가 4개 앱 가드를 정리한다.
                self.run_shell(self.post)
                guards, _ = self.seed_lane_guards(app_data, with_locks=False)
                committed = [p for p in guards if p.suffix not in (".tmp", ".new")]
                temp_guards = [p for p in guards if p.suffix in (".tmp", ".new")]
                self.run_shell(self.post)
                self.assertFalse(any(p.exists() for p in committed))
                self.assertTrue(all(p.read_bytes() == b"original" for p in temp_guards))
                self.assertFalse(missing_lock.exists() or missing_lock.is_symlink())


def load_tests(loader, tests, pattern):
    if os.name != "nt":
        return tests

    def wsl_suite():
        env = os.environ.copy()
        forwarded = [item for item in env.get("WSLENV", "").split(":") if item]
        for var in ("MKSH", "CARGO", "DANPUNG_CACHE"):
            if var in env and not any(item.partition("/")[0] == var for item in forwarded):
                forwarded.append(var)
        if forwarded:
            env["WSLENV"] = ":".join(forwarded)
        subprocess.run(
            [
                "wsl.exe",
                "--cd",
                str(ROOT),
                "--exec",
                "env",
                "PYTHONDONTWRITEBYTECODE=1",
                "python3",
                "-I",
                "-B",
                "tests/core/" + Path(__file__).name,
                "-v",
            ],
            env=env,
            check=True,
            timeout=300,
        )

    return unittest.TestSuite([unittest.FunctionTestCase(wsl_suite)])


if __name__ == "__main__":
    unittest.main()
