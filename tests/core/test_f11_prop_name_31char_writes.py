"""F11. KitKat 속성 쓰기 한도와 실제 설정·복구·제거 진입점을 검사한다."""
import io
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import tomllib
import unittest
import zipfile


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tests.porting.test_prop_name_length import check_shell
from tests.core.logd_archive_fixture import qemu_arm
from tests.core.r2_oracle import read_script

RUNTIME = Path("packaging/runtime")
AUTOENTER = "persist.danpung.switch.autoenter"
SKIP_USB = "persist.danpung.cp.skip_usb_reset"
POST_R2_PROPS = (
    "persist.danpung.cp.demo",
    "persist.danpung.music.resume",
    "persist.danpung.nav.focus",
    "persist.danpung.aa.split",
    "persist.danpung.proj.climate",
    "persist.danpung.knob.focus",
    "persist.danpung.split.dpi",
    "persist.danpung.cc.season",
    "persist.danpung.cc.smart",
    "persist.danpung.cp.scale",
    "persist.danpung.cp.dock",
    "persist.danpung.cp.fps",
    "persist.danpung.cp.vehicle",
    "persist.danpung.cp.nav.db",
    "persist.danpung.cp.stab",
    "persist.danpung.aa.lanes",
    "persist.danpung.aa.circle",
    "persist.danpung.warn.guard",
    "persist.danpung.boot.confirm",
    "persist.danpung.arrival",
    "persist.danpung.tunnel",
    "persist.danpung.tunnel.max",
    "persist.danpung.tunnel.exit",
    "persist.danpung.lanes.always",
)
MEMBERS = ("dp-manager/settings.sh", "dp-manager/control.sh", "dp-manager/common.sh", "scripts/preun.sh")


class PropNameWritesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mksh = os.environ.get("MKSH") or shutil.which("mksh")
        if not cls.mksh:
            cached = Path.home() / ".cache/danpung/privacy-mksh-R43/mksh"
            if cached.is_file():
                cls.mksh = str(cached)
        if not cls.mksh:
            raise RuntimeError("KitKat 셸 회귀 시험에는 Linux/WSL mksh가 필요합니다 (MKSH로 지정 가능).")
        with (ROOT / "src/d-native/schema/danpung_contract.toml").open("rb") as stream:
            settings = tomllib.load(stream)["settings"]
        cls.file_only = {key: name for key, name in settings["retired"].items()
                         if name in settings["file_cleanup_only"]}
        # Count protected process inputs in property writes, never in settings.conf.
        digits = {"on": "1", "off": "0", "normal": "0"}
        cls.expected = {
            prop: digits.get(settings["defaults"][key], settings["defaults"][key])
            for key, prop in settings["public"].items()
        }
        cls.expected.update({row["property"]: digits.get(row["value"], row["value"])
                             for row in settings["internal"].values()})
        cls.expected[settings["cleanup_alias"]] = cls.expected[settings["public"]["log"]]
        for key, prop in settings["retired"].items():
            cls.expected[prop] = "1" if key in ("cp_lanes", "switch_keep") else None
        archive = os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
        cls.packaged_core = None
        cls.legacy_archive = False
        cls.oracle_scripts = None
        if archive:
            with zipfile.ZipFile(archive) as outer, zipfile.ZipFile(io.BytesIO(outer.read("packages/danpung.zip"))) as pkg:
                cls.legacy_archive = "dp-manager/settings.sh" in pkg.namelist()
                if cls.legacy_archive:
                    cls.oracle_scripts = {Path(member).name: pkg.read(member) for member in MEMBERS}
                else:
                    cls.packaged_core = pkg.read("bin/DCore")
                cls.supports_d_controls = "bin/DCore" in pkg.namelist()
                defaults = pkg.read("files/settings-default.conf")
        else:
            cls.supports_d_controls = True
            defaults = (ROOT / RUNTIME / "files/settings-default.conf").read_bytes()
        cls.scripts = cls.oracle_scripts or {}
        if cls.legacy_archive:
            cls.expected["persist.danpung.detail.log"] = "0"
            for key, prop in settings["public"].items():
                if prop in POST_R2_PROPS and not re.search(rf"(?m)^{re.escape(key)}=".encode(), defaults):
                    cls.expected.pop(prop, None)
            if b"cp_stability=" not in defaults:
                cls.expected.pop("persist.danpung.cp.stab", None)

    def setUp(self, legacy=False):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.manager = self.root / "data/nemesis/apps/danpung/dp-manager"
        self.conf = self.root / "data/nemesis/danpung-control"
        self.disk = self.root / "data/property"
        self.live = self.root / "live"
        self.commands = self.root / "bin"
        self.trace = self.root / "writes"
        for folder in (self.manager, self.conf, self.disk, self.live, self.commands):
            folder.mkdir(parents=True)
        self.native = not (legacy or self.legacy_archive or self._testMethodName=="test_f11_r1_apply_oracle")
        if not self.native and self._testMethodName!="test_f11_r1_apply_oracle":
            if self.oracle_scripts is None:
                type(self).oracle_scripts = {Path(m).name: read_script(m) for m in MEMBERS}
            self.scripts = self.oracle_scripts
            self.expected = {
                k: v for k, v in self.expected.items() if k not in POST_R2_PROPS
            } | {"persist.danpung.detail.log":"0", "persist.danpung.cp.theme":"0",
                 "persist.danpung.cp.climate":"1"}
            for script in ("settings.sh", "control.sh", "common.sh"):
                self.install(script, self.scripts[script])
        self.env = dict(os.environ, LC_ALL="C", F11_LIVE=str(self.live), F11_DISK=str(self.disk),
                        F11_TRACE=str(self.trace), F11_CONF=str(self.conf))
        self.shim("id", "echo 'uid=0(root) gid=0(root)'")
        self.shim("sync", "exit 0")
        self.shim("getprop", """
case "$1" in
    ro.build.product) echo NEEV.KOR.0000.V039.001.260902 ;;
    sys.boot_completed) echo 1 ;;
    *) if [ -f "$F11_LIVE/$1" ]; then cat "$F11_LIVE/$1"; fi ;;
esac""")
        self.shim("setprop", """
export LC_ALL=C
if [ "$F11_NATIVE" = 1 ] && [ -n "$F11_CRASH" ] && [ -f "$F11_CONF/settings.txn" ]; then
    case "$F11_CRASH:$1" in
        before:persist.danpung.ar.dist|after:persist.danpung.log) kill -KILL "$PPID"; exit 1 ;;
    esac
fi
if [ "$#" -ne 2 ] || [ "${#1}" -gt 31 ] || [ "${#2}" -gt 127 ]; then
    printf 'reject %s %s\n' "$1" "$2" >> "$F11_TRACE"
    exit 1
fi
if [ "$F11_FAIL_PROP" = "$1" ]; then
    printf 'failure %s %s\n' "$1" "$2" >> "$F11_TRACE"
    exit 1
fi
printf 'write %s %s\n' "$1" "$2" >> "$F11_TRACE"
printf '%s' "$2" > "$F11_LIVE/$1" || exit 1
case "$1" in persist.*) printf '%s' "$2" > "$F11_DISK/$1" ;; esac""")
        expected_count = 38 if (not self.native and self._testMethodName != "test_f11_r1_apply_oracle") else 62
        self.assertEqual(len(self.expected), expected_count)
        self.seed_residues()
        if self.native:
            self.setup_native()

    def setup_native(self):
        if self.packaged_core is not None:
            exe = self.root / "candidate-DCore"
            exe.write_bytes(self.packaged_core)
            exe.chmod(0o755)
        else:
            configured = os.getenv("DANPUNG_DCORE_BIN") or os.getenv("DANPUNG_DCORE_HOST_BIN")
            if not configured:
                raise RuntimeError("F11 네이티브 시험의 DANPUNG_DCORE_BIN 또는 DANPUNG_DCORE_HOST_BIN을 지정하세요.")
            exe = Path(configured).resolve()
        with exe.open("rb") as stream:
            header = stream.read(20)
        self.assertEqual(header[:4],b"\x7fELF")
        self.native_cmd = [str(exe)]
        if header[4]==1 and int.from_bytes(header[18:20],"little")==40:
            self.native_cmd.insert(0,qemu_arm())
        if os.geteuid()!=0:
            # ctl은 UID 0이 필요하다. 시험 디렉터리의 000/0555를 실제 실패로 재생한다.
            self.native_cmd = ["unshare","-Ur","setpriv","--bounding-set=-dac_override,-dac_read_search",*self.native_cmd]
        self.env.update(DANPUNG_ROOT=str(self.root), LL_PROP_DIR=str(self.disk), F11_NATIVE="1",
                        PATH=f"{self.commands}:/usr/bin:/bin")
        for key in ("DANPUNG_PROP_MOCK_DIR", "DANPUNG_DATA_ROOT"):
            self.env.pop(key,None)
        boot=self.root/"proc/sys/kernel/random/boot_id"
        boot.parent.mkdir(parents=True)
        boot.write_text("12345678-1234-1234-1234-123456789abc\n")
        (self.root/"proc/uptime").write_text("123.45 200.00\n")
        self.native_env=self.env

    def seed_residues(self):
        for prop in self.expected:
            (self.disk / prop).write_text("stale")
            if prop != AUTOENTER:
                (self.live / prop).write_text("stale")

    def prepare_preun(self):
        if not self.native:
            self.install("preun.sh", self.scripts["preun.sh"])

    def install(self, name, source):
        # 호스트 임시 디렉터리와 도구 경로만 바꾼다. mksh의 함수·분기·잠금은 원문대로 실행한다.
        script = source.decode("utf-8").replace("/data/", f"{self.root}/data/")
        script = script.replace("/system/bin/sh", self.mksh)
        script = re.sub(r"(?m)^([ \t]*)export PATH=.*$", rf"\1export PATH={self.commands}:/usr/bin:/bin", script)
        (self.manager / name).write_text(script, encoding="utf-8")

    def shim(self, name, body):
        path = self.commands / name
        path.write_text("#!/bin/sh\n" + body + "\n")
        path.chmod(0o755)

    def run_script(self, script, *args, rc=0, rejected=(), message=None, check_stderr=True, stderr_pattern=None, **env):
        self.trace.write_text("")
        if self.native:
            commands={"control.sh": ["ctl",*args], "settings.sh":["ctl","reconcile"], "preun.sh":["hook","preun",*args]}
            cmd=[*self.native_cmd,*commands[script]]
        else:
            cmd=[self.mksh,self.manager / script,*args]
        result = subprocess.run(cmd, env=self.env | env,
                                capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, rc, (result.stdout, result.stderr))
        if stderr_pattern:
            self.assertRegex(result.stderr,stderr_pattern)
        elif check_stderr:
            self.assertEqual(result.stderr, "", (result.stdout, result.stderr))
        if message:
            self.assertIn(message, result.stdout)
        if rc == 0:
            self.assertNotIn("주의:", result.stdout)
        events = [line.split(" ", 2) for line in self.trace.read_text().splitlines()]
        self.assertEqual([name for event, name, _ in events if event == "reject"], list(rejected))
        return {name: value for event, name, value in events if event == "write"}

    def assert_state(self, live_only=(), **overrides):
        for prop, value in (self.expected | overrides).items():
            with self.subTest(prop=prop):
                persisted = self.disk / prop
                live = self.live / prop
                if value is None:
                    self.assertFalse(persisted.exists() or persisted.is_symlink())
                    self.assertEqual(live.read_text() if live.exists() else "", "")
                else:
                    if prop in live_only:
                        self.assertFalse(persisted.exists())
                    else:
                        self.assertEqual(persisted.read_text(), value)
                    self.assertEqual(live.read_text(), value)

    def assert_all_writes(self, writes):
        expected = {p: v or "" for p, v in self.expected.items() if p != AUTOENTER}
        self.assertEqual({p: v for p, v in writes.items() if p in self.expected}, expected)
        self.assert_state()

    def test_bionic_name_and_value_byte_boundaries(self):
        for name, value, rc in (("p" * 31, "v" * 127, 0), ("p" * 32, "", 1),
                                ("p", "v" * 128, 1), ("p", "가" * 43, 1)):
            with self.subTest(name_bytes=len(name.encode()), value_bytes=len(value.encode())):
                result = subprocess.run([self.commands / "setprop", name, value], env=self.env)
                self.assertEqual(result.returncode, rc)
                if self.native:
                    self.trace.write_text("")
                    result=subprocess.run([*self.native_cmd,"prop","set",name,value], env=self.env,
                                          capture_output=True,text=True)
                    self.assertEqual((result.returncode,result.stderr),(rc,""))
                    if rc: self.assertEqual(self.trace.read_text(),"")

    def test_f11_r1_apply_oracle(self):
        from tests.core.r1_oracle import read_script as read_r1_script
        for script in ("settings.sh", "control.sh", "common.sh"):
            self.install(script, read_r1_script(script))
        self.run_script("settings.sh", "apply", rc=1, rejected=[AUTOENTER])
        self.assertIn(f"reject {AUTOENTER} 1", self.trace.read_text().splitlines())
        self.assertEqual((self.disk / AUTOENTER).read_text(), "stale")
        self.run_script("control.sh", "defaults", rc=1, rejected=[AUTOENTER])
        self.assertEqual((self.disk / AUTOENTER).read_text(), "stale")

    def test_f11_prop_name_31char_writes(self):
        for script, raw in ({} if self.native else self.scripts).items():
            with self.subTest(script=script):
                check_shell(raw.decode("utf-8"), self.file_only)
        override = self.conf / "cg.mode"
        override.write_text("off\n")
        self.assert_all_writes(self.run_script("settings.sh", "apply"))
        self.assertEqual(override.read_text(), "off\n")
        self.seed_residues()
        self.run_script("control.sh", "set", "ar_dist_m", "450")
        dist = "persist.danpung.ar.dist"
        self.assertEqual((self.live / dist).read_text(), "450")
        self.assertIn("ar_dist_m=450", (self.conf / "settings.conf").read_text().splitlines())
        self.assertFalse((self.disk / AUTOENTER).exists())
        self.assertEqual(override.read_text(), "off\n")
        (self.disk / AUTOENTER).write_text("stale")
        self.assert_all_writes(self.run_script("control.sh", "defaults"))
        self.assertIn("ar_dist_m=350", (self.conf / "settings.conf").read_text().splitlines())
        settings_file = (self.conf / "settings.conf").read_bytes()
        for args in (("d-set", "DCore", "off"), ("d-reset",)):
            # W1a 패키지는 명령 거부, W1b는 셸 복구 경로로 플래그만 변경한다.
            if self.supports_d_controls:
                self.assertFalse(self.run_script("control.sh", *args))
            else:
                self.assertFalse(self.run_script("control.sh", *args, rc=1, message="지원하지 않습니다"))
            self.assertEqual(override.read_text(), "off\n")
            self.assertEqual((self.conf / "settings.conf").read_bytes(), settings_file)
            self.assertEqual((self.conf / "DCore.off").is_file(), self.supports_d_controls and args[0] == "d-set")
            self.assert_state()

    def test_malformed_rollback_record_preserves_journal_and_property(self):
        self.run_script("control.sh", "set", "ar_dist_m", "450")
        old = (self.conf / "settings.conf").read_bytes()
        (self.conf / "settings.txn.old").write_bytes(old)
        (self.conf / "settings.txn.new").write_bytes(old.replace(b"ar_dist_m=450", b"ar_dist_m=350"))
        journal = self.conf / "settings.txn"
        record = ("op=set\nold_conf=present\ntouch_aa=0\ntouch_cp=0\ntouch_cc=0\n"
                  "old_aa=absent\nold_cpc=0\nold_theme=0\nold_cc=absent\n"
                  "prop=persist.danpung.ar.dist:1:350\n")
        for invalid in (record.replace(":1:350", ":8:350"), record.replace("op=set", "op=unknown")):
            journal.write_text(invalid)
            for action in (("control.sh", "set", "ar_dist_m", "500"), ("settings.sh", "apply")):
                with self.subTest(record=invalid, action=action):
                    self.assertFalse(self.run_script(*action, rc=1))
                    self.assertEqual(journal.read_text(), invalid)
                    self.assertEqual((self.live / "persist.danpung.ar.dist").read_text(), "450")
                    self.assertEqual((self.disk / "persist.danpung.ar.dist").read_text(), "450")
                    self.assertEqual((self.conf / "settings.conf").read_bytes(), old)

    def test_interrupted_defaults_on_both_sides_of_rename(self):
        # SIGKILL 직전에 실제 txn_begin이 남긴 저널을 사용한다.
        self.shim("mv", """
case "$1:$2" in */settings.txn.new:*/settings.conf)
    case "$F11_CRASH" in
        before) kill -KILL "$PPID"; exit 1 ;;
        after) /bin/mv "$@" && kill -KILL "$PPID"; exit $? ;;
    esac ;;
esac
exec /bin/mv "$@"
""")
        self.run_script("settings.sh", "apply")
        for script in ("settings.sh", "control.sh"):
            for phase in ("before", "after"):
                with self.subTest(script=script, phase=phase):
                    self.run_script("control.sh", "set", "ar_dist_m", "450")
                    dist_prop = "persist.danpung.ar.dist"
                    live_only = (dist_prop,) if script == "control.sh" and phase == "before" else ()
                    if live_only:
                        # build.prop으로 받은 이전 값은 프로퍼티 영역에만 존재할 수 있다.
                        (self.disk / dist_prop).unlink()
                    self.run_script("control.sh", "defaults", rc=-signal.SIGKILL, F11_CRASH=phase)
                    journal = self.conf / "settings.txn"
                    self.assertTrue(journal.is_file())
                    self.assertEqual((self.conf / "settings.txn.new").exists(), phase == "before")
                    if live_only:
                        self.assertIn(f"prop={dist_prop}:0:450", journal.read_text().splitlines())
                    # 이전 릴리스의 저널은 32바이트 속성의 존재 비트와 과거 값을 포함할 수 있다.
                    with journal.open("a") as stream:
                        stream.write(f"prop={AUTOENTER}:1:1\n")
                        stream.write(f"prop={SKIP_USB}:1:1\n")
                    (self.disk / SKIP_USB).write_text("old")
                    (self.disk / AUTOENTER).write_text("old")
                    if phase == "after":
                        # 커밋된 설정값에서 다시 쓰는지 구별한다.
                        (self.live / "persist.danpung.ar.dist").write_text("partial")
                    if script == "settings.sh":
                        self.run_script(script, "apply")
                    else:
                        self.run_script(script, "set", "ar_high_m", "1000")
                    dist = "450" if phase == "before" else "350"
                    self.assert_state(live_only=live_only, **{dist_prop: dist})
                    self.assertFalse((self.disk / SKIP_USB).exists())
                    self.assertIn(f"ar_dist_m={dist}", (self.conf / "settings.conf").read_text().splitlines())
                    self.assertFalse(list(self.conf.glob("settings.txn*")))

    def test_effective_log_failure_keeps_committed_defaults_until_retry(self):
        prop = "persist.danpung.log"
        session = self.root / "data/nemesis/danpung-log/session"
        for action in (("control.sh", "set", "ar_high_m", "1000"), ("settings.sh", "apply")):
            with self.subTest(action=action):
                self.run_script("control.sh", "set", "ar_dist_m", "450")
                session.write_text("active session\n")
                (self.live / prop).write_text("stale")
                self.run_script("control.sh", "defaults", rc=1, F11_FAIL_PROP=prop)
                self.assertIn(f"failure {prop} 1", self.trace.read_text().splitlines())
                self.assertTrue((self.conf / "settings.txn").is_file())
                self.assertFalse((self.conf / "settings.txn.new").exists())
                self.assertIn("ar_dist_m=350", (self.conf / "settings.conf").read_text().splitlines())
                if self.native and action[0]=="settings.sh":
                    # 설치 설정을 재적용한 뒤 reconcile은 활성 세션의 실제 필터 수신 확인까지 기다린다.
                    with subprocess.Popen(["sleep","30"]) as consumer:
                        try:
                            stat=Path(f"/proc/{consumer.pid}/stat").read_text().rsplit(") ",1)[1].split()
                            owner=self.root/"data/nemesis/danpung-log/run/dfilter.pid"
                            owner.write_text(f"{consumer.pid} {stat[19]} 12345678-1234-1234-1234-123456789abc\n")
                            self.run_script(*action)
                        finally:
                            consumer.terminate()
                else:
                    self.run_script(*action)
                self.assert_state(**{prop: "1"})
                self.assertEqual(session.read_text(), "active session\n")
                self.assertFalse(list(self.conf.glob("settings.txn*")))

    def test_apply_preserves_non_regular_residue(self):
        residue = self.disk / AUTOENTER
        residue.unlink()
        target = self.root / "unrelated"
        target.write_text("keep")
        residue.symlink_to(target)
        self.run_script("settings.sh", "apply", rc=1)
        self.assertTrue(residue.is_symlink())
        self.assertEqual(target.read_text(), "keep")
        residue.unlink()
        residue.mkdir()
        self.run_script("settings.sh", "apply", rc=1)
        self.assertTrue(residue.is_dir())

    def test_preun_clears_37_then_unlinks_regular_long_files(self):
        self.prepare_preun()
        short = "persist.leafia.old"
        long = "persist.leafia." + "x" * 17
        for prop in (SKIP_USB, short, long):
            (self.disk / prop).write_text("stale")
        writes = self.run_script("preun.sh")
        for prop in {*self.expected, SKIP_USB, short, long}:
            with self.subTest(prop=prop):
                self.assertFalse((self.disk / prop).exists())
                if len(prop) <= 31:
                    self.assertEqual(writes[prop], "")
                else:
                    self.assertNotIn(prop, writes)

    def test_preun_leaves_non_regular_long_files(self):
        self.prepare_preun()
        target = self.root / "unrelated"
        target.write_text("keep")
        (self.disk / AUTOENTER).unlink()
        (self.disk / AUTOENTER).symlink_to(target)
        (self.disk / SKIP_USB).mkdir()
        self.run_script("preun.sh")
        self.assertTrue((self.disk / AUTOENTER).is_symlink())
        self.assertTrue((self.disk / SKIP_USB).is_dir())
        self.assertEqual(target.read_text(), "keep")

    def test_property_dir_symlink_rejected_symmetrically(self):
        self.prepare_preun()
        # 먼저 정상 디렉터리에서 설정·저널 기준 상태를 만든 뒤 /data/property를 외부 심볼릭 링크로 교체한다.
        self.run_script("control.sh", "set", "ar_dist_m", "450")
        old_conf = (self.conf / "settings.conf").read_bytes()
        outside = self.root / "outside_props"
        outside.mkdir()
        sentinels = {
            AUTOENTER: "keep-autoenter",
            SKIP_USB: "keep-skipusb",
            "persist.danpung.lane.mode": "keep-retired",
            "persist.danpung.ar.dist": "keep-dist",
            "persist.leafia.old": "keep-leafia",
        }
        for name, content in sentinels.items():
            (outside / name).write_text(content)
        shutil.rmtree(self.disk)
        self.disk.symlink_to(outside)

        def assert_outside_intact():
            self.assertTrue(self.disk.is_symlink())
            for name, content in sentinels.items():
                self.assertEqual((outside / name).read_text(), content, name)

        # 1) settings.sh: ls_apply_retired 및 ls_remove_prop_file이 심볼릭 링크 디렉터리를 거부하고 stderr가 비어야 한다.
        self.run_script("settings.sh", "apply", rc=1)
        self.assertEqual((outside / AUTOENTER).read_text(), "keep-autoenter")
        self.assertEqual((outside / "persist.danpung.lane.mode").read_text(), "keep-retired")

        # 2) settings.sh: ls_apply_retired 직접 호출(cp_lanes·일반 은퇴 키·switch_autoenter) 모두 거부·무출력.
        probe = (
            f'. "{self.manager}/settings.sh"\n'
            f'for _k in switch_autoenter cp_lanes lane_mode; do\n'
            f'  if ls_apply_retired "$_k" "{self.disk}"; then exit 9; fi\n'
            f'done\n'
        )
        if self.native:
            for key in ("switch_autoenter", "cp_lanes", "lane_mode"):
                self.run_script("control.sh", "set", key, "on", rc=1)
            assert_outside_intact()
        else:
            res = subprocess.run([self.mksh, "-c", probe], env=self.env, capture_output=True, text=True, timeout=30)
            self.assertEqual(res.returncode, 0, (res.stdout, res.stderr))
            self.assertEqual(res.stderr, "")
        # setprop이 심볼릭 링크 대상에 쓰지 않았는지 재확인하기 위해 outside 값을 복원한 뒤 control.sh·preun.sh를 검사한다.
        for name, content in sentinels.items():
            (outside / name).write_text(content)

        # 3) control.sh: do_set이 switch_autoenter 선행 검사에서 거부되어 외부 디렉터리를 건드리지 않는다.
        self.run_script("control.sh", "set", "ar_dist_m", "500", rc=1)
        assert_outside_intact()

        # 4) control.sh: prop_clear_if_set / prop_restore 직접 호출(사전 커밋 롤백 경로 포함) 거부·무출력.
        (self.conf / "settings.txn.old").write_bytes(old_conf)
        (self.conf / "settings.txn.new").write_bytes(old_conf.replace(b"ar_dist_m=450", b"ar_dist_m=350"))
        (self.conf / "settings.txn").write_text(
            "op=set\nold_conf=present\ntouch_aa=0\ntouch_cp=0\ntouch_cc=0\n"
            "old_aa=absent\nold_cpc=0\nold_theme=0\nold_cc=absent\n"
            "prop=persist.danpung.ar.dist:0:450\n"
            "prop=persist.danpung.lane.mode:0:\n"
        )
        self.run_script("control.sh", "set", "ar_dist_m", "500", rc=1)
        assert_outside_intact()
        # txn_rollback이 prop_clear_if_set / prop_restore까지 내려가는 경우도 심볼릭 링크 디렉터리에서 거부·무출력.
        for fn_call in (() if self.native else (
            'prop_clear_if_set persist.danpung.lane.mode',
            'prop_restore persist.danpung.ar.dist 450 0',
            'prop_restore persist.danpung.lane.mode "" 0',
        )):
            control_src = (self.manager / "control.sh").read_text(encoding="utf-8")
            # prop_set..prop_restore 정의 블록만 추출해 독립 실행한다.
            m = re.search(r"(prop_set\(\) \{.*?^prop_restore\(\) \{.*?^\})", control_src, re.M | re.S)
            self.assertIsNotNone(m)
            snippet = (
                f'export PATH="{self.commands}:/usr/bin:/bin"\n'
                f'll_getprop() {{ getprop "$1" 2>/dev/null; }}\n'
                f'LL_PROP_DIR="{self.disk}"\n'
                f'{m[1]}\n'
                f'if {fn_call}; then exit 9; fi\n'
            )
            res = subprocess.run([self.mksh, "-c", snippet], env=self.env, capture_output=True, text=True, timeout=30)
            self.assertEqual(res.returncode, 0, (fn_call, res.stdout, res.stderr))
            self.assertEqual(res.stderr, "", (fn_call, res.stderr))
        assert_outside_intact()

        # 5) preun.sh: /data/property가 심볼릭 링크면 내부 파일(<=31B·>31B·leafia)을 모두 건드리지 않고 stderr=0.
        self.run_script("preun.sh", rc=0)
        assert_outside_intact()

    def test_preun_adb_restore_and_ls_apply_locked_reject_conf_dir_symlink(self):
        self.prepare_preun()
        outside_conf = self.root / "outside_conf"
        outside_conf.mkdir()
        (outside_conf / "adb.saved").write_text("port\nenable\n")
        (outside_conf / "settings.txn.old").write_text("old=1\n")
        (outside_conf / "settings.txn.new").write_text("new=1\n")
        shutil.rmtree(self.conf)
        self.conf.symlink_to(outside_conf)

        # preun.sh: lp_adb_restore는 $LP_CONF_DIR이 심볼릭 링크이면 adb.saved를 읽거나 지우지 않는다.
        self.run_script("preun.sh", rc=0)
        self.assertTrue(self.conf.is_symlink())
        self.assertEqual((outside_conf / "adb.saved").read_text(), "port\nenable\n")

        # settings.sh: LS_SLOCK_HELD=1로 ls_apply에 진입해도 심볼릭 링크 $LS_CONF_DIR의 txn 파일을 지우지 않고 거부한다.
        probe = (
            f'. "{self.manager}/settings.sh"\n'
            f'LS_SLOCK_HELD=1\n'
            f'if ls_apply; then exit 9; fi\n'
        )
        if self.native:
            self.run_script("settings.sh", "apply", rc=1)
        else:
            res = subprocess.run([self.mksh, "-c", probe], env=self.env, capture_output=True, text=True, timeout=30)
            self.assertEqual(res.returncode, 0, (res.stdout, res.stderr))
            self.assertEqual(res.stderr, "")
        self.assertEqual((outside_conf / "settings.txn.old").read_text(), "old=1\n")
        self.assertEqual((outside_conf / "settings.txn.new").read_text(), "new=1\n")

    def test_zero_stderr_on_unwritable_property_dir_and_unreadable_journal(self):
        self.prepare_preun()
        self.run_script("control.sh", "set", "ar_dist_m", "450")
        old_conf = (self.conf / "settings.conf").read_bytes()

        # 읽기 불가 settings.txn에서 ls_txn_op 리다이렉션이 stderr를 누출하지 않는다.
        journal = self.conf / "settings.txn"
        journal.write_text("op=set\n")
        journal.chmod(0o000)
        self.addCleanup(lambda: journal.chmod(0o600) if journal.exists() else None)
        if os.geteuid() != 0:
            self.run_script("settings.sh", "apply", rc=1)
            self.run_script("control.sh", "set", "ar_dist_m", "500", rc=1)
        journal.chmod(0o600)
        journal.unlink()

        # 읽기 전용 /data/property(0555)에서 rm -f 실패가 stderr를 누출하지 않는다.
        for prop in (AUTOENTER, SKIP_USB, "persist.danpung.lane.mode", "persist.danpung.ar.dist"):
            (self.disk / prop).write_text("stale")
        self.disk.chmod(0o555)
        self.addCleanup(lambda: self.disk.chmod(0o755) if self.disk.exists() else None)
        if os.geteuid() != 0:
            # settings.sh: ls_remove_prop_file & ls_apply_retired rm -f
            self.run_script("settings.sh", "apply", rc=1)
            # control.sh: prop_restore(hf=0) & prop_clear_if_set rm -f
            (self.conf / "settings.txn.old").write_bytes(old_conf)
            (self.conf / "settings.txn.new").write_bytes(old_conf)
            (self.conf / "settings.txn").write_text(
                "op=set\nold_conf=present\ntouch_aa=0\ntouch_cp=0\ntouch_cc=0\n"
                "old_aa=absent\nold_cpc=0\nold_theme=0\nold_cc=absent\n"
                "prop=persist.danpung.ar.dist:0:450\n"
                "prop=persist.danpung.lane.mode:0:\n"
            )
            self.run_script("control.sh", "set", "ar_dist_m", "500", rc=1)
            for f in self.conf.glob("settings.txn*"):
                f.unlink()
            # preun.sh: lp_clear_persist (>31B) & skip_usb_reset rm -f
            if self.native:
                self.run_script("preun.sh",rc=1,stderr_pattern=r"\Adanpung\.preun\.error=properties_failed=[1-9][0-9]*\n\Z")
                self.assertTrue((self.disk / AUTOENTER).is_file())
            else:
                self.run_script("preun.sh", rc=0)
        self.disk.chmod(0o755)

    def test_preun_update_stops_connsnap_and_full_uninstall_cleans_cg_overrides(self):
        self.prepare_preun()
        # preun.sh 자체의 lp_stop_pidfile(connsnap.pid) 경로를 직접 검증하기 위해 control.sh를 제거한다.
        (self.manager / "control.sh").unlink(missing_ok=True)

        run_dir = self.root / "data/nemesis/danpung-log/run"
        seg_dir = self.root / "data/nemesis/danpung-log/seg/s000001"
        run_dir.mkdir(parents=True)
        seg_dir.mkdir(parents=True)
        fake_logd = self.manager / "logd.sh"
        # R43·R59 mksh 모두에서 SIGTERM 즉시 종료를 보장하도록 인터럽트 가능 대기를 쓴다.
        fake_logd.write_text(
            "#!/bin/sh\ntrap 'kill $! 2>/dev/null; exit 143' TERM\nsleep 30 &\nwait $!\n",
            encoding="utf-8",
        )
        fake_logd.chmod(0o755)
        # 실제 connsnap 실행 인자 형태(logd.sh conn <segdir>, cmdline에 리터럴 "connsnap" 없음)를 재현한다.
        conn_proc = subprocess.Popen([self.mksh, str(fake_logd), "conn", str(seg_dir)])
        self.addCleanup(lambda: (conn_proc.kill(), conn_proc.wait()) if conn_proc.poll() is None else None)
        stat = Path(f"/proc/{conn_proc.pid}/stat").read_text().rsplit(") ", 1)[1].split()
        (run_dir / "connsnap.pid").write_text(f"{conn_proc.pid} {stat[19]} 12345678-1234-1234-1234-123456789abc\n")

        (self.conf / "cg.mode").write_text("off\n")
        (self.conf / "cg.nice").write_text("12\n")
        (self.conf / "settings.conf").write_text("ar_dist_m=450\n")
        (self.disk / "persist.danpung.ar.dist").write_text("450")

        # 1) --update (LP_IS_UPDATE=1): connsnap.pid를 종료하고 cg.mode/cg.nice 및 속성은 보존한다.
        res = subprocess.run(
            ([*self.native_cmd, "hook", "preun", "--update"] if self.native else
             [self.mksh, "-c", '"$1" "$2"; exit $?', "nemesis", self.mksh, str(self.manager / "preun.sh"), "--update"]),
            env=self.env, capture_output=True, text=True, timeout=30,
        )
        self.assertEqual(res.returncode, 0, (res.stdout, res.stderr))
        self.assertEqual(res.stderr, "")
        self.assertIsNotNone(conn_proc.wait(timeout=5))
        self.assertTrue((self.conf / "cg.mode").is_file())
        self.assertTrue((self.conf / "cg.nice").is_file())
        self.assertEqual((self.disk / "persist.danpung.ar.dist").read_text(), "450")

        # 2) 완전 제거 (LP_IS_UPDATE=0): cg.mode/cg.nice(일반 파일 및 심볼릭 링크)를 정리하고 settings.conf는 보존한다.
        self.run_script("preun.sh", rc=0)
        self.assertFalse((self.conf / "cg.mode").exists())
        self.assertFalse((self.conf / "cg.nice").exists())
        self.assertEqual((self.conf / "settings.conf").read_text(), "ar_dist_m=450\n")

        # 심볼릭 링크 cg.mode/cg.nice는 링크만 제거하고 대상 파일은 보존한다.
        target = self.root / "keep_cg_target"
        target.write_text("untouched")
        (self.conf / "cg.mode").symlink_to(target)
        (self.conf / "cg.nice").symlink_to(target)
        self.run_script("preun.sh", rc=0)
        self.assertFalse((self.conf / "cg.mode").is_symlink())
        self.assertFalse((self.conf / "cg.nice").is_symlink())
        self.assertEqual(target.read_text(), "untouched")

    def test_control_stop_logger_checks_pcm_writer_residual(self):
        if self.native:
            import time
            marker = self.root / "pcm-ready"
            code = ("import pathlib,signal,sys,time;signal.signal(signal.SIGTERM, signal.SIG_IGN);"
                    "pathlib.Path(sys.argv[1]).touch();time.sleep(40)")
            with subprocess.Popen([sys.executable, "-I", "-B", "-c", code, str(marker)]) as pcm:
                try:
                    deadline = time.monotonic() + 4
                    while not marker.exists() and time.monotonic() < deadline:
                        time.sleep(.01)
                    self.assertTrue(marker.is_file())
                    run = self.root / "data/nemesis/danpung-log/run"
                    run.mkdir(parents=True)
                    stat = Path(f"/proc/{pcm.pid}/stat").read_text().rsplit(") ", 1)[1].split()
                    (run / "pcm.pid").write_text(f"{pcm.pid} {stat[19]} 12345678-1234-1234-1234-123456789abc\n")
                    self.run_script("control.sh", "stop-for-uninstall")
                    self.assertEqual(pcm.poll(), -signal.SIGKILL, "PCM 종료 전 성공이 반환됨")
                finally:
                    pcm.kill()
            return
        control_src = (self.manager / "control.sh").read_text(encoding="utf-8")
        m = re.search(r"stop_logger\(\) \{.*?\n\}", control_src, re.S)
        self.assertIsNotNone(m)
        self.assertIn("for _writer in logd producer filter detailp detailf pcm sampler dump connsnap conndump connsvc; do", m[0])
        snippet = (
            f'LL_RUN="{self.root}/run"\n'
            f'mkdir -p "$LL_RUN"\n'
            f'll_touch() {{ : > "$1"; }}\n'
            f'll_owned() {{ [ "$1" = pcm ]; }}\n'
            f'll_stop_pipeline() {{ return 0; }}\n'
            f'll_aaraw_off() {{ return 0; }}\n'
            f'{m[0]}\n'
            f'stop_logger\n'
        )
        res = subprocess.run([self.mksh, "-c", snippet], env=self.env, capture_output=True, text=True, timeout=30)
        self.assertEqual(res.returncode, 1, (res.stdout, res.stderr))
        self.assertEqual(res.stderr, "")

    def test_ll_setprop_checked_rejects_over_31_bytes_without_invoking_setprop(self):
        for prop in (AUTOENTER, "p" * 32, "persist.danpung.too.long.property"):
            with self.subTest(prop=prop, name_bytes=len(prop.encode())):
                self.trace.write_text("")
                probe = (
                    f'export PATH="{self.commands}:/usr/bin:/bin"\n'
                    f'. "{self.manager}/common.sh"\n'
                    f'll_setprop_checked "$1" "$2"\n'
                )
                res = subprocess.run(
                    ([*self.native_cmd, "prop", "set", prop, "1"] if self.native else
                     [self.mksh, "-c", probe, "probe", prop, "1"]),
                    env=self.env, capture_output=True, text=True, timeout=30,
                )
                self.assertNotEqual(res.returncode, 0, (prop, res.stdout, res.stderr))
                self.assertEqual(res.stderr, "")
                self.assertEqual(self.trace.read_text(), "", f"setprop must not be invoked for >31B prop {prop!r}")

        # 대조군: 정확히 31바이트 속성 이름은 정상적으로 setprop을 호출하고 성공한다.
        valid_prop = "p" * 31
        self.trace.write_text("")
        probe = (
            f'export PATH="{self.commands}:/usr/bin:/bin"\n'
            f'. "{self.manager}/common.sh"\n'
            f'll_setprop_checked "$1" "$2"\n'
        )
        res = subprocess.run(
            ([*self.native_cmd, "prop", "set", valid_prop, "ok"] if self.native else
             [self.mksh, "-c", probe, "probe", valid_prop, "ok"]),
            env=self.env, capture_output=True, text=True, timeout=30,
        )
        self.assertEqual(res.returncode, 0, (res.stdout, res.stderr))
        self.assertEqual(res.stderr, "")
        self.assertEqual(self.trace.read_text().splitlines(), [f"write {valid_prop} ok"])
        self.assertEqual((self.live / valid_prop).read_text(), "ok")


def load_tests(loader, tests, pattern):
    if os.name == "nt":
        # Windows unittest에서도 Linux의 프로세스 종료·심볼릭 링크·mksh 시험을 실제 실행한다.
        def wsl_suite():
            env = os.environ.copy()
            forwarding = env.get("WSLENV", "").split(":")
            for name, flags in (("DANPUNG_CP_TEST_ARCHIVE", "/p"), ("DANPUNG_DCORE_BIN", "/p"),
                                ("DANPUNG_DCORE_HOST_BIN", "/p"), ("MKSH", ""), ("DANPUNG_TEST_QEMU", "")):
                if name in env and name not in {item.partition("/")[0] for item in forwarding}:
                    forwarding.append(name + flags)
            env["WSLENV"] = ":".join(filter(None, forwarding))
            subprocess.run(["wsl.exe", "--cd", str(ROOT), "--exec", "env", "PYTHONDONTWRITEBYTECODE=1",
                            "python3", "-I", "-B", "tests/core/" + Path(__file__).name, "-v"],
                           env=env, check=True, timeout=240)
        return unittest.TestSuite([unittest.FunctionTestCase(wsl_suite)])
    return tests


if __name__ == "__main__":
    unittest.main()
