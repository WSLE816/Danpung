# SPDX-License-Identifier: GPL-3.0-or-later
"""관리 앱의 업데이트 버튼부터 NEMESIS 대기열까지를 한 줄로 이어 검사한다.

앱의 클래스가 받은 ZIP에서 패키지를 꺼내고, 차량과 같은 Bridge 명령으로 실제 ARM DCore를 부른다. DCore는 받은 인수를
적어 두는 시험용 nemesis에 패키지를 넘긴다. 결과는 앱 화면에 남은 한국어와 영어로 확인한다.
GitHub는 시험 프로세스 안에 있으며, 바깥 네트워크가 없는 곳에서 실행한다.
"""
import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tests.core import test_dcore_update as core  # noqa: E402
from tests.core import test_dpctl_parity as ctl  # noqa: E402

UI = runpy.run_path(str(ROOT / "toolchain/manager/test_ui.py"))
CLASSES = "DANPUNG_MANAGER_CLASSES"  # 미리 컴파일한 폴더. Windows에서 시작하면 거기서 컴파일하고 WSL은 실행만 한다.
APP = json.loads((ROOT / "toolchain/manager/release.json").read_text(encoding="utf-8"))["versionName"].replace("-r", ".")
BASE, _, BUILD = APP.rpartition(".")
NEWER, OLDER = f"{BASE}-r{int(BUILD) + 1}", "1.0.2-r7"  # 설치된 버전의 다음 재빌드
NEWER_PACKAGE = NEWER.replace("-r", ".")
BRIDGE = "root -c exec /data/nemesis/apps/danpung/bin/DCore ctl "
# 차량의 nemesis처럼 넘겨받은 ZIP에서 ID와 버전을 읽는다. 나머지 줄은 시험이 정한 상태를 그대로 쓴다.
READ_PACKAGE = """import re, sys, zipfile
text = zipfile.ZipFile(sys.argv[1]).read("NEMESIS.data").decode()
info = open(sys.argv[2]).read()
for key in ("id", "package-version"):
    info = re.sub(f"(?m)^{key}=.*", re.search(f"(?m)^{key}=.*", text)[0], info, count=1)
open(sys.argv[2], "w").write(info)
"""


def java():
    cached = Path.home() / ".cache/danpung/java-root/usr/lib/jvm/java-17-openjdk-amd64/bin/java"
    return str(cached) if cached.is_file() else UI["jdk"]("java")


@unittest.skipUnless(sys.platform == "linux" and os.getenv("DANPUNG_DCORE_BIN"),
                     "requires ARM DCore, Linux user namespaces and QEMU")
class UpdatePath(unittest.TestCase):
    script, hook, calls, clean, command, call = (getattr(core.DCoreUpdate, name) for name in ("script", "hook", "calls", "clean", "command", "call"))

    @classmethod
    def setUpClass(cls):
        ctl.DCoreParity.setUpClass()
        cls.addClassCleanup(ctl.DCoreParity.doClassCleanups)
        temp = tempfile.TemporaryDirectory(prefix="danpung-path-")
        cls.addClassCleanup(temp.cleanup)
        given, work = os.getenv(CLASSES), Path(temp.name)
        cls.classes = Path(shutil.copytree(given, work / "classes")) if given else UI["compile_app"](work)

    def setUp(self):
        self.ready()

    def ready(self):
        """설치할 수 있는 상태의 차량. 받아 둔 파일은 없다."""
        core.DCoreUpdate.ready(self)
        self.source.unlink()
        ctl.DCoreParity.install_dcore_wrapper(ctl.DCoreParity, self.f)
        info = core.INFO.replace("installed-version=1.0.4.0", f"installed-version={APP}")
        (self.state / "info").write_text(info.replace("id=danpung\n", "id=\n").replace("package-version=1.0.4.1", "package-version="))
        (self.state / "read.py").write_text(READ_PACKAGE)
        self.hook("on_info", '/usr/bin/python3 -I "$S/read.py" "$2" "$S/info"')

    def press(self, version, network="wifi", *archive):
        """앱을 열어 확인, 받기, 설치를 차례로 누른다. 앱과 DCore는 차량과 같은 경로를 쓴다."""
        command = ["bwrap", "--unshare-user", "--unshare-net", "--die-with-parent"]
        for entry in sorted(Path("/").iterdir()):
            if entry.is_symlink():
                command += ["--symlink", os.readlink(entry), str(entry)]
            elif entry.is_dir() and entry.name not in ("data", "system"):
                command += ["--dev-bind", str(entry), str(entry)]
        for name in ("data", "system"):
            command += ["--bind", str(self.f.root / name), "/" + name]
        result = subprocess.run([*command, "--", *UI["command"](java(), self.classes, "path", version, network, *map(str, archive))],
                                env=self.f.env, capture_output=True, encoding="utf-8", timeout=300)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        return dict(row.split("=", 1) for row in result.stdout.splitlines())

    def handed(self):
        """앱이 부른 DCore 동작. 설치 요청 앞에는 상태 조회만 있어야 한다."""
        actions = [row.removeprefix(BRIDGE) for row in self.calls("root")]
        self.assertFalse(any("accept-risk" in row for row in self.calls()))
        self.assertEqual(actions[:-1], ["ui-state"] * (len(actions) - 1))
        return actions[-1]

    def saved(self, version):
        """앱이 받아 둔 설치 ZIP 안의 패키지."""
        archive, = self.source.parent.glob(version + "_*.zip")
        self.assertEqual(archive.stem.partition("_")[2], hashlib.sha256(archive.read_bytes()).hexdigest())
        with zipfile.ZipFile(archive) as outer:
            return outer.read("packages/danpung.zip")

    def installs(self, version, package_version, *archive):
        screen = self.press(version, "wifi", *archive)
        package = self.saved(version)
        self.assertEqual(self.handed(), f"update {package_version} {hashlib.sha256(package).hexdigest()}")
        self.assertEqual((self.state / "reply").read_text(), "update=queued\nseq=7\n")
        # NEMESIS가 받은 인수와 파일.
        copy = self.run_dir / "update.zip"
        self.assertEqual(self.calls("pkg-info") + self.calls("queue"), [f"pkg-info {copy}", f"queue add {copy}"])
        queued = (self.queue.parent / "queue-zips/00000007.zip").read_bytes()
        self.assertEqual(queued, package)
        with zipfile.ZipFile(io.BytesIO(queued)) as inner:
            self.assertIn(f"package-version={package_version}\n", inner.read("NEMESIS.data").decode())
        self.assertIn("NEMESIS에 설치를 맡겼습니다.", screen["ko"])
        self.assertIn("NEMESIS is installing it.", screen["en"])
        self.assertIn("답하지 않아도 25초 뒤", screen["window"])
        self.assertFalse(self.source.exists())
        self.clean()
        return screen

    def test_upgrade(self):
        screen = self.installs(NEWER, NEWER_PACKAGE)
        self.assertNotIn("이전 버전", screen["window"])
        self.assertFalse((self.f.conf / "settings.txn.tmp.kept").exists())

    def test_downgrade_names_the_losses_and_keeps_the_settings(self):
        settings = (self.f.conf / "settings.conf").read_bytes()
        screen = self.installs(OLDER, "1.0.2.7")
        for loss in ("지금보다 이전 버전입니다.", "다시 올리려면 USB가 필요합니다.", "이 버전에 없는 설정 6개를 잃습니다.",
                     "꺼 둔 공조가 다시 켜집니다."):
            self.assertIn(loss, screen["window"])
        self.assertEqual((self.f.conf / "settings.txn.tmp.kept").read_bytes(), settings)

    def test_downgrade_to_the_published_1_0_3_r4(self):
        dist = Path(os.getenv("DANPUNG_DIST") or Path(os.getenv("DANPUNG_PRIVATE") or ".", "dist"))
        archive = dist / "danpung-1.0.3-r4-ready/assets/Danpung_1.0.3-r4_Native_Install.zip"
        if APP == "1.0.3.4" or not archive.is_file():
            self.skipTest("앱이 아직 1.0.3-r4이거나 DANPUNG_PRIVATE에 공개한 설치 ZIP이 없습니다")
        screen = self.installs("1.0.3-r4", "1.0.3.4", archive)
        self.assertIn("지금보다 이전 버전입니다.", screen["window"])
        self.assertEqual(hashlib.sha256(self.saved("1.0.3-r4")).hexdigest(), "863868136d830863223a9c56ad3e320abb491b8e03e18c287287ec2b4a8e8ef8")

    def test_downgrade_to_a_release_without_a_table_row(self):
        settings = (self.f.conf / "settings.conf").read_bytes()
        screen = self.installs("1.0.4-r0", "1.0.4.0")
        self.assertIn("지금보다 이전 버전입니다. · 설정은 유지하고, 이 버전이 모르는 것은 기본값이 됩니다.", screen["window"])
        self.assertEqual((self.f.conf / "settings.txn.tmp.kept").read_bytes(), settings)

    def change(self, old, new):
        """NEMESIS가 업데이트할 때처럼 이전 버전의 preun, 새 버전의 pre와 post를 차례로 부른다. 두 버전 모두 이 소스의 DCore다."""
        app, stage = (self.f.root / "data/nemesis" / name for name in ("apps/danpung", "tmp/stage"))

        def label(version):
            (app / "BUILD").write_text(f"danpung-{version} target=GEN5W variant=native tier=official-release wave={version}\n")
        label(old)
        for name, where, options in (("preun", app, ["--update"]), ("pre", stage, []), ("post", app, [])):
            if name == "post":
                label(new)
            command = [*ctl.DCoreParity.arm, "hook", name, *options]
            result = subprocess.run(command if os.geteuid() == 0 else ["unshare", "-Ur", *command],
                                    env=self.f.env, cwd=where, capture_output=True, timeout=60)
            self.assertEqual(result.returncode, 0, (name, result.stdout, result.stderr))
            self.assertEqual((self.f.conf / "hooks.last").read_text(), f"v=1 hook={name} update={int(name != 'post')} rc=0 err=-\n")

    def ask(self, *args):
        result = ctl.DCoreParity().invoke(self.f, list(args), True)
        self.assertEqual(result.returncode, 0, (args, result.stdout, result.stderr))
        return result.stdout.decode()

    def restart(self):
        """차량 화면을 다시 시작한다. 부팅마다 사라지는 속성을 비우고 두 감독자를 NEMESIS처럼 띄운다. 감독자가 부를 서버는 이름만 남긴다."""
        f, server, started = self.f, self.f.root / "data/nemesis/apps/danpung/bin/DCore", self.state / "started"
        kept = server.read_text()
        self.script("data/nemesis/apps/danpung/bin/DCore", f'#!/bin/sh\necho "$*" >> {shlex.quote(str(started))}\nexec sleep 60\n')
        for name in f.live.glob("sys.danpung.*"):
            name.unlink()
        (f.root / "proc/sys/kernel/random/boot_id").write_text("56565656-5656-4565-8565-565656565656\n")
        for number, name in enumerate(("health", "climate"), 1):
            service = subprocess.Popen(["unshare", "-Urn", *ctl.DCoreParity.arm, name, "supervise"], env=f.env,
                                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            self.addCleanup(service.kill)
            until = time.monotonic() + 30
            while service.poll() is None and time.monotonic() < until and (
                    not started.exists() or len(started.read_text().split()) < number):
                time.sleep(0.05)
            service.terminate()
            self.assertEqual((service.communicate(timeout=30)[0], service.returncode), (b"", 0), name)
        self.assertEqual(started.read_text(), "health\nclimate\n")
        server.write_text(kept)
        (f.live / "sys.danpung.accstop").write_text("0")

    def test_an_older_release_keeps_what_it_can_read_of_a_later_one(self):
        """UpdateOffer가 표 없이 1.0.4 이후 버전으로 돌아가게 하는 근거. 이 소스가 이전 버전이 되었을 때를 미리 검사한다.

        더 새 버전이 모르는 키와 값, 새 형식의 안내 필터와 공조 배치를 남긴 상태에서 이 버전을 설치하고, 차를 다시 시작하고, 다시 올린다.
        이 버전이 읽을 수 있는 설정은 그대로 남고, 읽지 못하는 파일은 다시 올렸을 때 쓰도록 그대로 두며, 후크와 서비스 시작이 실패하지 않아야 한다.
        """
        from tests.porting.test_vehicle_selection import CLUSTER_SYMBOLS
        f, conf = self.f, self.f.conf
        (f.live / "ro.mobis.targetdir").write_text("neev_kr")
        (f.root / "proc/sys/kernel/random/uuid").write_text("30000000-0000-4000-8000-000000000003\n")
        for name, data in (("framework/automotive.odex", CLUSTER_SYMBOLS), ("lib/libCarPlayUtils.so", b""), ("lib/libopus.so", b"")):
            path = f.root / "system" / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        for name in ("apps/danpung", "tmp/stage"):
            self.script(f"data/nemesis/{name}/bin/lp-danpung", '#!/bin/sh\n[ "$1" = audit-audio ] && [ -f "$3" ]\n')
            (f.root / "data/nemesis" / name / "NEMESIS.data").write_text(f"[nemesis]\nid=danpung\nos={ctl.PRODUCT}\nmodels=neev_kr\n")
        f.shim("log", "exit 0")
        nemesis = f.root / "system/xbin/nemesis"
        text = nemesis.read_text()
        self.assertIn("wrapper=0 safe=0", text)
        nemesis.write_text(text.replace("wrapper=0 safe=0", "wrapper=1 safe=0"))

        # 이 버전에서 바꾼 설정과 안내 필터.
        (conf / "d.build").write_text(f"danpung-{APP}+{APP}\n")
        self.change("1.0.4-r0", "1.0.4-r0")
        for key, value in (("ar_dist_m", "450"), ("aa_dpi", "240"), ("projection_climate", "off"), ("cp_nav_db", "6"), ("tunnel_guide", "on"), ("knob_focus", "on")):
            self.ask("set", key, value)
        self.ask("nav-save", "0", "0", b"mine".hex(), "1,9,40,1000,100,1500,12000,1,30,1,-120,80,0")

        def read():
            return dict(row.split("=", 1) for row in (conf / "settings.conf").read_text().splitlines())
        mine = read()
        self.assertEqual((len(mine), mine["ar_dist_m"], mine["cp_nav_db"]), (31, "450", "6"))
        self.assertEqual(mine["knob_focus"],"on")

        # 더 새 버전이 남긴 상태.
        def record(slot, revision, body):
            return f"# Danpung {slot} {revision} {hashlib.sha256(f'{slot}:{revision}'.encode() + bytes([10]) + body.encode()).hexdigest()}\n{body}"
        body = (conf / "nav.03.toml").read_text().split("\n", 1)[1]
        self.assertIn("schema = 1", body)
        body = body.replace("schema = 1", "schema = 2").replace('"mine"', '"later"') + "\n[speed]\nlimit = 3\n"
        unreadable = {"cp_appearance": "system", "aa_stock_lanes": "smart", "cp_scale": "120"}
        rows = [f"{key}={unreadable.get(key, value)}" for key, value in mine.items()]
        rows[3:3] = ["future_mode=wide", "future_text=" + "x" * 300, "[future]", "# future"]
        settings = "\n".join(rows) + "\nfuture_last=on\n"
        later = {"nav.04.toml": record(4, 7, body), "nav.active": record(4, 7, body), "future.state": "v=3\n",
                 "cc.layout": "v4:compact:TEMP_DRV,FUTURE:FAN_SPEED:x\n", "cc.preset.1": "v2:compact:TEMP_DRV,AC:FAN_SPEED\n",
                 "cc.preset.2": "v4:wide:FUTURE\n", "cc.split": "v4:wide:FUTURE\n", "cpcc.layout": "v3:abc\n", "cpcc.preset.1": "v1:42\n"}
        records = {"cc.layout.rollback": "op=set\nfuture=1\n", "dpi216.migrated": "v=2\n", "d.build": "danpung-1.0.9-r3+1.0.9-r3\n",
                   "d.build.boot": "v2 later\n", "aa_version": "7.0\n", "dev.origin": "v2 danpung-1.0.9-r3 later\n",
                   "update.request": "v=2 at=5 by=1 rc=0 more=1\n", "settings.conf": settings,
                   "dcrash.health": f"{ctl.BOOT} 1 later\n", "dcrash.climate": f"{ctl.BOOT} 2\n"}
        for name, text in (later | records).items():
            (conf / name).write_text(text)
        for name, value in (("persist.danpung.future.mode", "3"), ("persist.danpung.cp.scale", "120"), ("persist.danpung.aa.version", "7.0")):
            (f.live / name).write_text(value)
            (f.disk / name).write_text(value)

        # 새 버전의 DCore는 이전 버전을 맡기기 전에 설정 사본을 남긴다.
        self.source.write_bytes(self.package)
        (self.state / "info").write_text(core.INFO.replace("installed-version=1.0.4.0", "installed-version=1.0.9.3"))
        (self.state / "on_info").unlink()
        self.generation.write_text("v2 1 87654321-4321-4321-4321-cba987654321\n")
        self.assertEqual(self.call(core.VERSION), (0, "update=queued\nseq=7\n"))
        kept = conf / "settings.txn.tmp.kept"
        self.assertEqual(kept.read_text(), settings)

        def untouched():
            for name, text in later.items():
                self.assertEqual((conf / name).read_text(), text, name)
            self.assertEqual(kept.read_text(), settings)
            self.assertEqual((f.live / "persist.danpung.future.mode").read_text(), "3")

        self.change("1.0.9-r3", "1.0.4-r0")
        default = dict(row.split("=", 1) for row in (ROOT / "packaging/runtime/files/settings-default.conf").read_text(encoding="utf-8").splitlines()
                       if row and row[0] not in "#[")
        down = mine | {key: default[key] for key in unreadable}
        self.assertEqual(read(), down)
        self.assertEqual((f.live / "persist.danpung.cp.scale").read_text(), down["cp_scale"])
        untouched()
        self.restart()
        self.assertEqual(read(), down)
        untouched()
        # 마지막에 정하는 속성이 있으면 시작할 때의 설정을 끝까지 맞춘 것이다. 읽지 못하는 필터는 켜지지 않는다.
        self.assertIn((f.live / "sys.danpung.diag").read_text(), ("0", "1"))
        self.assertFalse((f.live / "sys.danpung.nav").exists())
        state = dict(row.split("=", 1) for row in self.ask("ui-state").splitlines() if "=" in row)
        self.assertEqual({key: state[key] for key in mine}, down)
        self.assertEqual((state["nav_filter"], state["cc_layout"]), ("damaged", "1"))  # 읽지 못하는 필터는 적용하지 않고, 배치는 기본값이다.
        filters = self.ask("nav-list")
        self.assertIn(f" {b'mine'.hex()} 1,9,40,", filters)
        self.assertIn("\nbad 4\n", filters)
        self.ask("set", "ar_dist_m", "300")

        self.change("1.0.4-r0", "1.0.9-r3")
        self.assertEqual(read(), down | {"ar_dist_m": "300"})
        untouched()

    def refusals(self):
        """낱말마다 그 조건 하나만 바꾼다. 앱이 먼저 막는 조건은 앱이 확인한 뒤, DCore를 부르기 직전에 바꾼다."""
        state, live, conf, ready = self.state, self.f.live, self.f.conf, shlex.quote(str(self.source))

        def job():
            self.queue.mkdir()
            (self.queue / "00000003.job").write_text(core.job("queued", package="other"))

        def busy():
            other = self.enterContext(subprocess.Popen(["sleep", "300"]))
            self.addCleanup(other.kill)
            start = Path(f"/proc/{other.pid}/stat").read_text().rsplit(")", 1)[1].split()[19]
            self.run_dir.mkdir(parents=True)
            (self.run_dir / "job.pid").write_text(f"{other.pid} {start} {ctl.BOOT}\n")

        def late(command):
            return lambda: self.hook("on_update", command)
        return {
            "compat": (late(f"printf NEEV.EUR.0000.V039.001.260902 > {shlex.quote(str(live / 'ro.build.product'))}"),
                       "등록되지 않은 차량이라 주차 상태를 확인할 수 없습니다.", "This vehicle is not registered"),
            "busy": (busy, "단풍이 다른 작업을 하고 있습니다.", "Danpung is busy with another task."),
            "nemesis": (lambda: (state / "version").write_text("1.17.3\n"),
                        "NEMESIS가 1.17.4 이상인지 확인하지 못했습니다.", "Could not confirm NEMESIS 1.17.4 or newer."),
            "queue": (job, "NEMESIS가 다른 설치를 처리하고 있습니다.", "NEMESIS is handling another install."),
            "restart": (late(f"echo 'v2 1 {ctl.BOOT}' > {shlex.quote(str(self.generation))}"),
                        "먼저 차량 화면을 다시 시작해야 합니다.", "The head unit has to restart first."),
            "settings": (late(f"echo x > {shlex.quote(str(conf / 'nav.rollback'))}"),
                         "끝나지 않은 설정 변경이 있거나", "A settings change is unfinished"),
            "park": (lambda: (state / "gear").write_text("00000004"),
                     "P단과 차속 0을 확인한 뒤 다시 시도하세요.", "Park the vehicle and try again at zero speed."),
            "missing": (late(f"rm {ready}"), "설치 파일을 넘기는 중에 문제가 생겨", "The file could not be handed over intact."),
            "space": (lambda: self.f.shim("df", "echo '/data 200.0M 199.0M 1.0M 4096'"),
                      "차량 저장 공간이 부족합니다.", "Not enough storage in the car."),
            "damaged": (late(f"echo x >> {ready}"), "설치 파일을 넘기는 중에 문제가 생겨", "The file could not be handed over intact."),
            "package": (lambda: (state / "info").write_text((state / "info").read_text().replace("compat=full", "compat=incompatible")),
                        "NEMESIS에서 이 차에 설치할 수 있는 파일인지 확인하지 못해", "NEMESIS did not confirm that this file can be installed"),
            "depends": (lambda: (state / "info").write_text((state / "info").read_text() + "dep-version usb-handler have 1.17.4 need >=1.18\n"),
                        "이 버전에 필요한 NEMESIS 패키지가 없거나 오래되어", "This version needs a NEMESIS package that is missing or too old."),
            "refused": (lambda: self.hook("on_add", "exit 20"),
                        "NEMESIS가 설치를 받지 않았습니다.", "NEMESIS did not accept the install."),
        }

    def test_each_refusal_is_explained_on_the_screen(self):
        words = list(self.refusals())
        self.assertEqual(sorted(words), sorted("compat busy queue restart park missing space damaged depends package nemesis settings refused".split()))
        for word in words:
            with self.subTest(word):
                self.ready()
                change, ko, en = self.refusals()[word]
                change()
                screen = self.press(NEWER)
                self.assertTrue(self.handed().startswith(f"update {NEWER_PACKAGE} "))
                self.assertEqual((self.state / "reply").read_text(), f"update_error={word}\n")
                self.assertIn(ko, screen["ko"])
                self.assertIn(en, screen["en"])
                self.assertEqual(len(self.calls("queue")), word == "refused")
                self.assertFalse(self.source.exists())
                self.saved(NEWER)
                self.clean()

    def test_a_refusal_without_a_word(self):
        self.hook("on_update", f"printf 0 > {shlex.quote(str(self.f.live / 'sys.boot_completed'))}")
        screen = self.press(NEWER)
        self.assertNotIn("update", (self.state / "reply").read_text())
        self.assertIn("설치를 요청하지 못했습니다.", screen["ko"])
        self.assertIn("Could not request the install.", screen["en"])

    def test_the_app_reads_both_state_lines_of_dcore(self):
        self.generation.write_text(f"v2 1 {ctl.BOOT}\n")
        prefs = self.f.root / "data/data/com.nemesis.manager/shared_prefs/network.xml"
        prefs.parent.mkdir(parents=True)
        for value in ("false", "true"):
            with self.subTest(value):
                prefs.write_text(f'<map>\n    <boolean name="use_telematics" value="{value}" />\n</map>\n')
                screen = self.press(NEWER, "modem")
                self.assertIn("설치했습니다. 다시 시작하면 적용됩니다.", screen["opened"])
                self.assertEqual(int(screen["requests"]) > 0, value == "true")
                # 받을 수는 있지만, 다시 시작하기 전에는 DCore에 설치를 맡기지 않는다.
                self.assertEqual("먼저 차량 화면을 다시 시작해야 합니다." in screen.get("window", ""), value == "true")
                self.assertEqual(self.handed(), "ui-state")
                self.assertEqual("지금은 차량 내장 통신망만 연결되어 있습니다." in screen["ko"], value == "false")


def load_tests(loader, suite, pattern):
    if os.name != "nt":
        return suite

    def wsl():
        with tempfile.TemporaryDirectory(prefix="danpung-path-") as temp, mock.patch.dict(os.environ):
            os.environ[CLASSES] = str(UI["compile_app"](Path(temp)))
            os.environ["WSLENV"] = ":".join(filter(None, [os.environ.get("WSLENV"), CLASSES + "/p", "DANPUNG_PRIVATE/p"]))
            ctl.wsl_suite(suite, __file__).debug()
    return unittest.TestSuite([unittest.FunctionTestCase(wsl)])


if __name__ == "__main__":
    unittest.main()
