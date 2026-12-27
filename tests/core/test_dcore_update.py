# SPDX-License-Identifier: GPL-3.0-or-later
"""관리 앱의 업데이트 설치 요청을 실제 ARM DCore로 검사한다.

시험용 nemesis는 1.17.4와 같은 순서로 답하고, queue add에서 받은 파일을 자기 폴더로 복사한다.
"""
import fcntl
import hashlib
import os
from pathlib import Path
import shlex
import subprocess
import sys
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tests.core import test_dpctl_parity as ctl  # noqa: E402

VERSION = "1.0.4.1"
INFO = """id=danpung
name=Danpung Wireless CarPlay/AA
version=1.3
type=application,service
types=application,service
package-version=1.0.4.1
short-desc=
detailed-desc=
changelog=
depends=
os=
models=
favicon=
syswrite=0
installed=1
installed-version=1.0.4.0
locked=0
compat=full
"""
# 저장하는 로그에 남는 번호. 이미 저장된 로그도 이 순서로 읽으므로 뒤에만 더한다. 0은 대기열에 넣은 것이다.
NUMBERS = ("queued", "compat", "busy", "nemesis", "settings", "park", "missing", "damaged", "space", "package", "depends",
           "queue", "restart", "refused")
# 훅 파일이 있으면 그 단계에서 실행한다. 차량에서 같은 순간에 일어나는 변화를 넣는 데 쓴다.
NEMESIS = """#!/bin/sh
S={state}; Q={queue}
hook() {{ if [ -f "$S/$1" ]; then . "$S/$1"; fi; }}
echo "$*" >> "$S/calls"
as_root() {{ if [ "$(/usr/bin/id -u)" = 0 ]; then /bin/sh -c "$1"; else unshare -Ur /bin/sh -c "$1"; fi; }}
case "$1" in
root)
  # 앱의 Bridge가 부르는 형식. 명령 전체가 한 인수로 온다.
  [ "$2" = -c ] && [ "$#" = 3 ] || exit 64
  case "$3" in *' ctl ui-state') as_root "$3"; exit ;; esac
  hook on_update
  as_root "$3" > "$S/reply"; rc=$?
  cat "$S/reply"; exit $rc ;;
version) cat "$S/version" ;;
livepatch) echo 'wrapper=0 safe=0' ;;
pkg-info)
  stat -c '%a %u' "$2" "${{2%/*}}" > "$S/mode"
  hook on_info "$2"
  cat "$S/info"; exit $(cat "$S/info_rc") ;;
queue)
  [ "$#" = 3 ] || exit 64
  if [ "$2" = delete ]; then rm "$Q/$3.job" "$Q-zips/$3.zip"; exit; fi
  [ "$2" = add ] || exit 64
  hook on_add
  mkdir -p "$Q" "$Q-zips"
  cp "$3" "$Q-zips/00000007.zip" || exit 1
  printf 'action=install\\nid=danpung\\nname=x\\nzip=%s\\nrisk=0\\nstate=queued\\nboot=x\\nrc=0\\nunclean=0\\n' \\
    "$Q-zips/00000007.zip" > "$Q/00000007.job"
  hook on_queued
  echo 'queued 7 danpung' ;;
*) exit 64 ;;
esac
"""
SERVICE = """#!/bin/sh
case "$*" in
list) echo '1 com.hkmc.micom.system: [com.hkmc.micom.ISystemService]' ;;
'call com.hkmc.micom.system 36') echo "Result: Parcel(00000000 $(cat {state}/gear))" ;;
'call com.hkmc.micom.system 33') echo "Result: Parcel(00000000 $(cat {state}/speed))" ;;
*) exit 1 ;;
esac
"""


def job(state, action="install", package="danpung"):
    return f"action={action}\nid={package}\nstate={state}\nrc=0\nunclean=0\n"


@unittest.skipUnless(sys.platform == "linux" and os.getenv("DANPUNG_DCORE_BIN"),
                     "requires ARM DCore, Linux user namespaces and QEMU")
class DCoreUpdate(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        ctl.DCoreParity.setUpClass()
        cls.addClassCleanup(ctl.DCoreParity.doClassCleanups)

    def setUp(self):
        self.ready()

    def ready(self):
        """모든 조건을 갖춘 차량. 각 시험은 여기서 하나만 바꾼다."""
        self.f = f = self.enterContext(ctl.fixture())
        data = f.root / "data"
        self.queue = data / "nemesis/queue"
        self.run_dir = data / "nemesis/danpung-log/run"
        self.source = data / "data/kr.danpung.manager/files/update/danpung.zip"
        self.source.parent.mkdir(parents=True)
        self.package = os.urandom(300_000)
        self.source.write_bytes(self.package)
        self.sum = hashlib.sha256(self.package).hexdigest()
        self.generation = data / "nemesis/danpung-native/generation"
        self.generation.parent.mkdir(parents=True)
        self.generation.write_text("v2 1 87654321-4321-4321-4321-cba987654321\n")
        self.state = f.root / "nemesis-state"
        self.state.mkdir()
        for name, text in (("version", "1.17.4\n"), ("info", INFO), ("info_rc", "0"),
                           ("gear", "00000001"), ("speed", "00000000")):
            (self.state / name).write_text(text)
        self.script("system/xbin/nemesis", NEMESIS.format(state=shlex.quote(str(self.state)),
                                                          queue=shlex.quote(str(self.queue))))
        self.script("system/bin/service", SERVICE.format(state=shlex.quote(str(self.state))))
        (f.live / "sys.danpung.accstop").write_text("0")
        (f.conf / "settings.conf").write_text("log=on\n")

    def script(self, name, text):
        path = self.f.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        path.chmod(0o755)

    def hook(self, name, text):
        (self.state / name).write_text(text + "\n")

    def command(self, version=VERSION, digest=None):
        command = [*ctl.DCoreParity.arm, "ctl", "update", version, digest or self.sum]
        return command if os.geteuid() == 0 else ["unshare", "-Ur", *command]

    def call(self, *args, timeout=30):
        result = subprocess.run(self.command(*args), env=self.f.env, capture_output=True, timeout=timeout)
        self.assertEqual(result.stderr, b"")
        return result.returncode, result.stdout.decode()

    def calls(self, prefix=""):
        log = self.state / "calls"
        return [row for row in log.read_text().splitlines() if row.startswith(prefix)] if log.exists() else []

    def queued(self, *args):
        self.assertEqual(self.call(*args), (0, "update=queued\nseq=7\n"))
        self.assertEqual(len(self.calls("queue")), 1)
        self.noted("queued")
        self.clean()

    def noted(self, word):
        self.assertRegex((self.f.conf / "update.request").read_text(), rf"\Av=1 at=1[0-9]{{9}} by=1 rc={NUMBERS.index(word)}\n\Z")

    def refused(self, word, *args, **kwargs):
        self.assertEqual(self.call(*args, **kwargs), (1, f"update_error={word}\n"))
        self.noted(word)
        if word != "refused":
            self.assertEqual(self.calls("queue"), [])
        self.clean()

    def clean(self):
        self.assertFalse(os.path.lexists(self.run_dir / "update.zip"))
        self.assertFalse((self.run_dir / "lock").exists())

    def each(self, word, changes):
        for name, change in changes.items():
            with self.subTest(name):
                self.ready()
                change()
                self.refused(word)

    # -- 성공 ---------------------------------------------------------------

    def test_a_parked_vehicle_queues_exactly_the_checked_file(self):
        self.queued()
        self.assertEqual((self.queue.parent / "queue-zips/00000007.zip").read_bytes(), self.package)
        copy = self.run_dir / "update.zip"
        self.assertEqual(self.calls("pkg-info") + self.calls("queue"), [f"pkg-info {copy}", f"queue add {copy}"])
        self.assertFalse(any("--" in row for row in self.calls()))
        owner = 0 if os.geteuid() else os.geteuid()
        self.assertEqual((self.state / "mode").read_text(), f"600 {owner}\n700 {owner}\n")
        self.assertTrue(self.source.exists())

    def test_partial_compatibility_and_finished_jobs_do_not_block(self):
        (self.state / "info").write_text(INFO.replace("compat=full", "compat=partial"))
        self.queue.mkdir()
        for number, text in enumerate((job("failed"), job("interrupted"), ""), 1):
            (self.queue / f"{number:08d}.job").write_text(text)
        self.queued()

    def test_only_a_version_and_a_lowercase_digest_are_an_action(self):
        for args in (("1.0.4", self.sum), ("1.0.4.1234", self.sum), ("1.0.4.1", self.sum.upper()),
                     ("1.0.4.1", self.sum[1:]), ("1.0.4.1", "../" + self.sum[3:])):
            with self.subTest(args):
                code, text = self.call(*args)
                self.assertEqual((code, "update" in text), (1, False), text)
        self.assertEqual(self.calls(), [])

    # -- 거절 ---------------------------------------------------------------

    def test_compat(self):
        product = self.f.live / "ro.build.product"
        for value in ("NEEV.EUR.0000.V039.001.260902", "NEEV.KOR.0000.V036.001.260902",
                      "DN8.KOR.0000.V039.001.260902"):
            with self.subTest(value):
                product.write_text(value)
                self.refused("compat")
        (self.f.live / "ro.mobis.targetdir").write_text("dn8_kr")
        self.refused("compat")

    def test_boot_must_be_finished(self):
        (self.f.live / "sys.boot_completed").write_text("0")
        code, text = self.call()
        self.assertEqual((code, "update" in text), (1, False), text)
        self.assertEqual(self.calls(), [])

    def test_busy_while_a_danpung_job_runs(self):
        with subprocess.Popen(["sleep", "60"]) as other:
            try:
                start = Path(f"/proc/{other.pid}/stat").read_text().rsplit(")", 1)[1].split()[19]
                self.run_dir.mkdir(parents=True)
                (self.run_dir / "job.pid").write_text(f"{other.pid} {start} {ctl.BOOT}\n")
                self.refused("busy")
            finally:
                other.kill()
        self.queued()

    def test_a_double_press_makes_one_job(self):
        self.hook("on_info", "sleep 4")
        with subprocess.Popen(self.command(), env=self.f.env, stdout=subprocess.PIPE) as first:
            end = time.monotonic() + 20
            while not self.calls("pkg-info") and time.monotonic() < end:
                time.sleep(.05)
            self.assertEqual(self.call(), (1, "update_error=busy\n"))
            self.assertEqual(first.communicate(timeout=30)[0], b"update=queued\nseq=7\n")
        self.assertEqual(self.call(), (1, "update_error=queue\n"))
        self.assertEqual(len(self.calls("queue")), 1)
        self.assertEqual(len(list(self.queue.iterdir())), 1)
        self.clean()

    def test_nemesis(self):
        self.each("nemesis", {
            "before rollback": lambda: (self.state / "version").write_text("1.17.2\n"),
            "older": lambda: (self.state / "version").write_text("1.17.3\n"),
            "preview": lambda: (self.state / "version").write_text("1.17.4-beta\n"),
            "ambiguous": lambda: (self.state / "version").write_text("1.18.0\n1.17.2\n"),
            "unreadable": lambda: (self.state / "version").write_text("nemesis\n"),
            "absent": lambda: (self.f.root / "system/xbin/nemesis").unlink(),
        })
        self.ready()
        version = self.state / "version"
        version.write_text("1.18.0\n")
        self.queued()

    def test_queue(self):
        def put(text):
            self.queue.mkdir()
            (self.queue / "00000003.job").write_text(text)

        def link():
            (self.f.root / "elsewhere").mkdir()
            self.queue.symlink_to(self.f.root / "elsewhere")
        self.each("queue", {
            "queued": lambda: put(job("queued", package="other")),
            "running": lambda: put(job("running", "uninstall", "other")),
            "unknown state": lambda: put(job("paused")),
            "no state": lambda: put("action=install\nid=other\n"),
            "linked folder": link,
            "added during the check": lambda: self.hook(
                "on_info", 'mkdir -p "$Q"; echo state=queued > "$Q/00000003.job"'),
        })

    def test_work_outside_the_queue_blocks_like_a_job(self):
        # NEMESIS Manager의 NEMESIS 업데이트와 셸의 설치는 작업 파일 없이 job.lock만 쥔다.
        lock = self.queue / "job.lock"
        self.queue.mkdir()
        with lock.open("w") as held:
            fcntl.flock(held, fcntl.LOCK_EX)
            self.refused("queue")
            self.assertEqual(self.calls("pkg-info"), [])
        self.queued()
        self.ready()
        self.hook("on_info", 'mkdir -p "$Q"; flock "$Q/job.lock" sleep 5 >/dev/null 2>&1 & '
                             'while flock -n "$Q/job.lock" true; do sleep .05; done')
        self.refused("queue")
        self.assertEqual(len(self.calls("pkg-info")), 1)

    def test_restart(self):
        def request():
            self.queue.mkdir()
            (self.queue / "reboot.req").write_text("reboot 0123456789abcdef\n")
        self.each("restart", {
            "installed in this boot": lambda: self.generation.write_text(f"v2 1 {ctl.BOOT}\n"),
            "unknown": lambda: self.generation.unlink(),
            "asked by another package": request,
        })

    def test_settings(self):
        self.each("settings", {name: lambda name=name: (self.f.conf / name).write_text("x\n")
                               for name in ("settings.txn", "settings.restore", "nav.rollback")})

    def test_park(self):
        self.each("park", {
            "gear": lambda: (self.state / "gear").write_text("00000004"),
            "speed": lambda: (self.state / "speed").write_text("00000003"),
            "ignition off": lambda: (self.f.live / "sys.danpung.accstop").write_text("1"),
            "service gone": lambda: (self.f.root / "system/bin/service").unlink(),
            "left P during the check": lambda: self.hook("on_info", 'printf 00000004 > "$S/gear"'),
        })

    def test_missing(self):
        def replace(make):
            def change():
                self.source.unlink()
                make(self.source)
            return change

        def outside(path):
            real = self.f.root / "outside.zip"
            real.write_bytes(self.package)
            return real

        def parent(level):
            def change():
                folder = self.source.parents[level]
                moved = self.f.root / "moved"
                folder.rename(moved)
                folder.symlink_to(moved)
            return change

        def large(path):
            with path.open("wb") as stream:
                stream.truncate((16 << 20) + 1)
        self.each("missing", {
            "absent": replace(lambda path: None),
            "link": replace(lambda path: path.symlink_to(outside(path))),
            "hard link": replace(lambda path: os.link(outside(path), path)),
            "linked folder": parent(0),
            "linked files folder": parent(1),
            "linked app folder": parent(2),
            "fifo": replace(os.mkfifo),
            "folder": replace(lambda path: path.mkdir()),
            "empty": replace(lambda path: path.touch()),
            "too large": replace(large),
        })

    def test_space(self):
        # 300 KB 패키지는 72 MiB, 네 배인 1 MiB와 올림 1 MiB를 요구한다.
        for free, enough in (("73.9M", False), ("0", False), ("?", False), ("74.0M", True)):
            with self.subTest(free):
                self.ready()
                self.f.shim("df", f"echo '/data 200.0M 100.0M {free} 4096'")
                self.queued() if enough else self.refused("space")
        self.ready()
        self.f.shim("df", "exit 1")
        self.refused("space")

    def test_space_when_livepatch_outputs_stay_on_data(self):
        # NEMESIS는 /oem_data로 옮기지 못한 폴더가 있으면 /data에 100 MiB와 패치할 파일의 크기를 요구한다.
        for linked, free, enough in ((False, "113.9M", False), (False, "114.0M", True), (True, "74.0M", True)):
            with self.subTest(linked=linked, free=free):
                self.ready()
                outputs = self.queue.parent / "livepatch/out"
                outputs.parent.mkdir(parents=True)
                (self.f.root / "oem_data").mkdir()
                outputs.symlink_to(self.f.root / "oem_data") if linked else outputs.mkdir()
                self.f.shim("df", f"echo '/data 200.0M 100.0M {free} 4096'")
                self.queued() if enough else self.refused("space")

    def test_damaged(self):
        self.refused("damaged", VERSION, "0" * 64)
        self.assertEqual(self.calls("pkg-info"), [])

    def test_a_file_changed_after_the_request_is_never_installed(self):
        # 여유 공간을 확인하는 df는 파일을 연 다음, 복사하기 전에 실행된다.
        reply = "echo '/data 200.0M 100.0M 100.0M 4096'"
        source, other = shlex.quote(str(self.source)), self.f.root / "other.zip"
        other.write_bytes(os.urandom(len(self.package)))
        with self.subTest("changed in place"):
            self.f.shim("df", f"cat {shlex.quote(str(other))} > {source}; {reply}")
            self.refused("damaged")
        with self.subTest("cut short"):
            self.source.write_bytes(self.package)
            self.f.shim("df", f": > {source}; {reply}")
            self.refused("damaged")
        with self.subTest("replaced by another file"):
            self.source.write_bytes(self.package)
            self.f.shim("df", f"cp {shlex.quote(str(other))} {source}.new; mv {source}.new {source}; {reply}")
            self.queued()
            self.assertEqual((self.queue.parent / "queue-zips/00000007.zip").read_bytes(), self.package)
        with self.subTest("changed after the check"):
            self.ready()
            self.hook("on_info", f"echo other > {shlex.quote(str(self.source))}")
            self.queued()
            self.assertEqual((self.queue.parent / "queue-zips/00000007.zip").read_bytes(), self.package)

    def test_package(self):
        def info(old, new):
            self.assertIn(old, INFO)
            return lambda: (self.state / "info").write_text(INFO.replace(old, new, 1))
        self.each("package", {
            "another package": info("id=danpung\n", "id=danpung.manager\n"),
            "another version": info("package-version=1.0.4.1\n", "package-version=1.0.4.2\n"),
            "locked": info("locked=0\n", "locked=1\n"),
            "incompatible": info("compat=full\n", "compat=incompatible\n"),
            "no answer about compatibility": info("compat=full\n", ""),
            "second line hidden in the name": info("name=Danpung", "name=x\ncompat=full\nDanpung"),
            "unreadable": lambda: (self.state / "info_rc").write_text("1"),
            "another package needs the current version": lambda: (self.state / "info").write_text(INFO + "dependent addon|Addon\n"),
            "conflict": lambda: (self.state / "info").write_text(INFO + "conflict other|Other\n"),
        })
        self.ready()
        self.refused("package", "1.0.4.2")

    def test_a_package_that_needs_a_newer_nemesis_is_not_queued(self):
        # NEMESIS 1.17.4는 요구하는 패키지가 모자라도 compat=full로 답하고, 설치할 때에야 22로 멈춘다.
        self.each("depends", {row: lambda row=row: (self.state / "info").write_text(INFO + row + "\n")
                              for row in ("dep-missing usb-handler", "dep-version usb-handler have 1.17.4 need >=1.18")})

    def test_refused(self):
        self.hook("on_add", "exit 20")
        self.refused("refused")
        self.assertEqual(len(self.calls("queue")), 1)
        self.assertFalse(any("accept-risk" in row for row in self.calls()))

    def test_a_queued_job_is_reported_even_without_an_answer(self):
        self.hook("on_queued", "exit 1")
        self.assertEqual(self.call(), (0, "update=queued\nseq=7\n"))
        self.clean()

    def test_queue_add_that_never_ends(self):
        # 복사하는 동안 NEMESIS에는 빈 작업 파일과 쓰다 만 ZIP이 있다. 멈추면 이번에 생긴 것만 치운다.
        copying = 'mkdir "$Q-zips"; : > "$Q/00000007.job"; echo part > "$Q-zips/00000007.zip"; '
        running = []
        for name, text, reply, left in (
            ("on_queued", "", (0, b"update=queued\nseq=7\n"), ["00000003.job", "00000007.job"]),
            ("on_add", "", (1, b"update_error=refused\n"), ["00000003.job"]),
            ("on_add", copying, (1, b"update_error=refused\n"), ["00000003.job"]),
        ):
            self.ready()
            self.queue.mkdir()
            (self.queue / "00000003.job").touch()
            self.hook(name, text + "exec sleep 300")
            running.append((name + text, reply, left, self.queue, self.run_dir, subprocess.Popen(
                self.command(), env=self.f.env, stdout=subprocess.PIPE)))
        for name, (code, text), left, queue, folder, process in running:
            with self.subTest(name), process:
                # 앱의 Bridge는 120초를 기다린다.
                self.assertEqual(process.communicate(timeout=100)[0], text)
                self.assertEqual(process.returncode, code)
                self.assertFalse((folder / "update.zip").exists())
                self.assertEqual(sorted(p.name for p in queue.glob("*.job")), left)
                zips = queue.with_name("queue-zips")
                self.assertEqual([p.stem for p in zips.iterdir()] if zips.exists() else [], [p[:-4] for p in left[1:]])

    def test_a_copy_left_by_a_power_cut_is_removed_at_the_next_start(self):
        # 부팅마다 시작하는 기록 서비스가 지운다. 기록을 끈 차량에서도 여기까지는 실행된다.
        (self.f.conf / "DLogd.off").touch()
        copy = self.run_dir / "update.zip"

        def start():
            subprocess.run([*(() if os.geteuid() == 0 else ("unshare", "-Ur")), *ctl.DCoreParity.arm, "logd", "supervise"],
                           env=self.f.env, check=True, timeout=30)
        self.hook("on_info", ': > "$S/waiting"; while [ -f "$S/waiting" ]; do sleep .05; done')
        for killed in (True, False):
            with self.subTest(killed=killed), subprocess.Popen(self.command(), env=self.f.env, stdout=subprocess.PIPE) as process:
                end = time.monotonic() + 20
                while not (self.state / "waiting").exists() and time.monotonic() < end:
                    time.sleep(.05)
                if killed:
                    process.kill()
                    process.wait()
                self.assertTrue(copy.exists())
                start()
                # 진행 중인 요청의 사본은 건드리지 않는다.
                self.assertEqual(copy.exists(), not killed)
                (self.state / "waiting").unlink()
        self.assertEqual((process.returncode, len(self.calls("queue"))), (0, 1))
        self.clean()

    def test_refusals_follow_the_agreed_order(self):
        (self.f.live / "ro.build.product").write_text("NEEV.EUR.0000.V039.001.260902")
        (self.state / "version").write_text("1.17.3\n")
        self.queue.mkdir()
        pending = self.queue / "00000003.job"
        pending.write_text(job("queued", package="other"))
        self.generation.write_text(f"v2 1 {ctl.BOOT}\n")
        journal = self.f.conf / "nav.rollback"
        journal.write_text("x\n")
        (self.state / "gear").write_text("00000004")
        self.source.rename(self.source.with_suffix(".old"))
        self.f.shim("df", "echo '/data 200.0M 199.0M 1.0M 4096'")
        other = INFO.replace("id=danpung", "id=other")
        (self.state / "info").write_text(other + "dep-missing usb-handler\n")
        self.hook("on_add", "exit 1")
        for word, repair in (
            ("compat", lambda: (self.f.live / "ro.build.product").write_text(ctl.PRODUCT)),
            ("nemesis", lambda: (self.state / "version").write_text("1.17.4\n")),
            ("queue", pending.unlink),
            ("restart", lambda: self.generation.write_text("v2 1 87654321-4321-4321-4321-cba987654321\n")),
            ("settings", journal.unlink),
            ("park", lambda: (self.state / "gear").write_text("00000001")),
            ("missing", lambda: self.source.write_bytes(b"other")),
            ("space", lambda: self.f.shim("df", "echo '/data 200.0M 100.0M 100.0M 4096'")),
            ("damaged", lambda: self.source.write_bytes(self.package)),
            ("depends", lambda: (self.state / "info").write_text(other)),
            ("package", lambda: (self.state / "info").write_text(INFO)),
            ("refused", (self.state / "on_add").unlink),
        ):
            with self.subTest(word):
                self.refused(word)
            repair()
        (self.state / "calls").unlink()
        self.queued()

    # -- 사본과 설정 --------------------------------------------------------

    def test_a_planted_copy_is_replaced_and_its_target_is_left_alone(self):
        victim = self.f.root / "victim"
        victim.write_text("keep\n")
        self.run_dir.mkdir(parents=True, mode=0o700)
        (self.run_dir / "update.zip").symlink_to(victim)
        self.queued()
        self.assertEqual(victim.read_text(), "keep\n")

    def test_settings_are_kept_once_before_an_older_version(self):
        kept = self.f.conf / "settings.txn.tmp.kept"
        self.queued()
        self.assertFalse(kept.exists())
        for installed in ("1.0.10.0", "1.0.5.0"):
            with self.subTest(installed):
                self.ready()
                kept = self.f.conf / "settings.txn.tmp.kept"
                kept.write_text("old copy\n")
                kept.chmod(0o644)
                (self.state / "info").write_text(INFO.replace("version=1.0.4.0", f"version={installed}"))
                self.queued()
                self.assertEqual((kept.read_text(), kept.stat().st_mode & 0o777), ("log=on\n", 0o600))
                left = [p.name for p in self.f.conf.iterdir() if p.name.startswith("settings.")]
                self.assertEqual(sorted(left), ["settings.conf", "settings.txn.tmp.kept"])

    def test_an_older_version_is_refused_if_the_settings_cannot_be_kept(self):
        settings = self.f.conf / "settings.conf"
        settings.rename(self.f.root / "moved.conf")
        settings.symlink_to(self.f.root / "moved.conf")
        (self.state / "info").write_text(INFO.replace("version=1.0.4.0", "version=1.0.5.0"))
        self.refused("settings")

    # -- 상태 조회 ----------------------------------------------------------

    def ui(self):
        result = ctl.DCoreParity().invoke(self.f, ["ui-state"], True)
        self.assertEqual(result.returncode, 0)
        rows = [row.split("=", 1) for row in result.stdout.decode().splitlines() if "=" in row]
        for key in ("net_modem", "reboot_pending", "build"):
            self.assertEqual([row[0] for row in rows].count(key), 1, key)
        return dict(rows)

    def test_ui_state_tells_whether_a_restart_is_pending(self):
        for text, value in (("v2 1 87654321-4321-4321-4321-cba987654321\n", "0"),
                            (f"v2 1 {ctl.BOOT}\n", "1"), ("v1\n", "unknown"), (None, "unknown")):
            with self.subTest(value, text=text):
                self.generation.unlink() if text is None else self.generation.write_text(text)
                self.assertEqual(self.ui()["reboot_pending"], value)

    def test_ui_state_reads_the_modem_switch_of_nemesis(self):
        self.assertEqual(self.ui()["net_modem"], "0")
        prefs = self.f.root / "data/data/com.nemesis.manager/shared_prefs/network.xml"
        prefs.parent.mkdir(parents=True)
        self.assertEqual(self.ui()["net_modem"], "0")
        head = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
        row = '    <boolean name="use_telematics" value="{}" />\n'
        for text, value in ((head + row.format("true") + "</map>\n", "1"),
                            (head + row.format("false") + "</map>\n", "0"),
                            (head + "</map>\n", "0"), (head + row.format("true"), "unknown"), ("", "unknown"),
                            (head + row.format("true") + " " * 4096 + "</map>\n", "unknown")):
            with self.subTest(value, text=text[:120]):
                prefs.write_text(text)
                self.assertEqual(self.ui()["net_modem"], value)
        prefs.write_text(head + row.format("true") + "</map>\n")
        backup = prefs.with_name("network.xml.bak")
        backup.write_text("x")
        self.assertEqual(self.ui()["net_modem"], "unknown")
        backup.unlink()
        prefs.rename(prefs.with_name("real.xml"))
        prefs.symlink_to(prefs.with_name("real.xml"))
        self.assertEqual(self.ui()["net_modem"], "unknown")
        prefs.unlink()
        os.mkfifo(prefs)
        self.assertEqual(self.ui()["net_modem"], "unknown")


def load_tests(loader, suite, pattern):
    return ctl.wsl_suite(suite, __file__)


if __name__ == "__main__":
    unittest.main()
