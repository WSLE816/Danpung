"""C-18. 같은 초기 상태에서 실제 ARM DCore와 0.9.7-r2 기준 커밋의 mksh 소스의 설정·속성·출력을 대조한다."""
import contextlib
import hashlib
import os
from pathlib import Path
import re
import shlex
import shutil
import socket
import stat
import statistics
import struct
import subprocess
import sys
import tempfile
import time
import tomllib
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tests.core import test_f11_prop_name_31char_writes as f11
from tests.core import test_storage_export as storage

BOOT = "12345678-1234-1234-1234-123456789abc"
PRODUCT = "NEEV.KOR.0000.V039.001.260902"
LANE_PACKAGES = ("com.google.android.projection.sink", "com.daudio.app.dipo",
                 "com.tcc.iap2server", "com.mnsoft.navi")
LANE_RECORDS = {"loading": f"v=1 boot={BOOT}\n", "starts": f"{BOOT} 60000 3\n",
                "sess_guard": f"{BOOT} 2 0\n"}
MIGRATED = (
    "collect", "pattern a", "pattern-stop", "scenario 1 1 0", "scenario-arm",
    "livepatch-safe on", "livepatch-repair", "dev-from-usb", "dev-off", "erase-unsaved",
    "status", "cp-theme-retry", "reconcile", "diag health",
    "diag integrity", "diag wifi", "set log on", "set log off",
)
CASES = [
    "ui-state", "job-status", "job-read", "livepatch-status", "diag lanes", "diag conn",
    "mark 1", "mark 5 30", "pattern-note 1 2 -3 0 99 3", "defaults",
    "set ar_dist_m 450", "set ar_dist_m 50", "set ar_high_m 1000",
    "set ar_low_m 300", "set ar_speed on", "set ar_low_kmh 5", "set ar_high_kmh 200",
    "set dist_round on", "set aa_seat_c 35", "set aa_dpi 160", "set aa_buffer large",
    "set cp_keepbt on",
    "set aa_version 1.6", "set aa_version 6.1", "set aa_climate on",
    "set media_auto_popup on", "set switch_autoplay off",
    "cc-layout 1", "cc-layout 7", "cpcc-layout v1:0", "cpcc-layout v1:131071",
    "cc-preset-save 2 4", "cpcc-preset-save 3 v1:42",
    "cc-preset-clear 1", "cpcc-preset-clear 3", "set ar_low_kmh 3",
    "set aa_dpi 161", "set cp_appearance DARK", "set bad on", "cc-layout 8",
    "cpcc-layout v1:0002", "cpcc-layout v1:131072", "cc-preset-save 0 1",
    "cpcc-preset-save 2 v1:000", "cc-preset-clear 4", "mark 0", "mark 4 012",
    "pattern-note 1 0 -4 0 0 0", "diag other",
]

def binaries():
    candidate = os.getenv("DANPUNG_DCORE_BIN")
    paths = [Path(candidate)] if candidate else list((ROOT / "build/d-native").glob("*/bin/DCore"))
    if len(paths) != 1:
        raise RuntimeError("시험할 ARM 산출물 하나를 DANPUNG_DCORE_BIN으로 지정하세요.")
    with paths[0].open("rb") as f:
        header = f.read(20)
    if header[:5] != b"\x7fELF\x01" or struct.unpack_from("<H", header, 18)[0] != 40:
        raise ValueError("ARM ELF32 DCore가 필요합니다.")
    qemu = os.getenv("QEMU_ARM") or shutil.which("qemu-arm-static")
    qemu = qemu or Path.home() / "leafia-dev/toolchain/qemu-root/usr/bin/qemu-arm-static"
    return str(qemu), str(paths[0].resolve())


@contextlib.contextmanager
def fixture():
    # F11과 동일한 R43 셸, PATH 속성 서비스 및 격리된 파일시스템을 사용한다.
    f = f11.PropNameWritesTest()
    f.setUp(legacy=True)
    try:
        for folder in (f.live, f.disk):
            for p in folder.iterdir():
                p.unlink()
        (f.live / "ro.build.product").write_text(PRODUCT)
        (f.live / "sys.boot_completed").write_text("1")
        for target, data in (("uptime", "123.45 200.00"), ("sys/kernel/random/boot_id", BOOT)):
            p = f.root / "proc" / target
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(data + "\n")
        for script in f.manager.iterdir():
            source = script.read_text().replace("/proc/uptime", str(f.root / "proc/uptime"))
            source = source.replace("/proc/sys/kernel/random/boot_id", str(f.root / "proc/sys/kernel/random/boot_id"))
            script.write_text(source)
        f.shim("df", "echo '/data 200.0M 100.0M 100.0M 4096'")
        f.env.pop("DANPUNG_DCORE_BIN", None)
        f.env.update(DANPUNG_ROOT=str(f.root), DANPUNG_PROP_MOCK_DIR=str(f.live),
                     PATH=str(f.commands) + ":/usr/bin:/bin", LL_PROP_DIR=str(f.disk))
        yield f
    finally:
        f.doCleanups()


FIXED = {
    "aa_version": ("aa.version", "6.1"), "aa_climate": ("aa.climate", "1"),
    "cp_climate": ("cp.climate", "1"), "cp_theme": ("cp.theme", "1"),
    "cp_keepbt": ("cp.keepbt", "0"), "cp_stability": ("cp.stab", "1"),
}
FIXED_PROPS = {f"persist.danpung.{prop}" for prop, _ in FIXED.values()}
FIXED_ROWS = tuple(f"{key}=".encode() for key in FIXED)
POST_R2_PREFIXES = tuple(f"{k}=".encode() for k in (
    "cp_demo", "music_resume", "nav_focus", "aa_split_cc", "aa_split_dpi", "projection_climate", "knob_focus",
    "cc_split",
    "cp_scale", "cp_dock", "cp_fps", "cp_vehicle", "cp_nav_db", "cp_stability", "aa_stock_lanes", "aa_roundabout", "boot_confirm", "warn_guard", "arrival_hold", "tunnel_guide", "tunnel_max_s", "tunnel_exit_s", "always_lanes"))
POST_R2_TXN_PREFIXES = tuple(f"prop={p}:".encode() for p in f11.POST_R2_PROPS)


def comparable_rows(data):
    # Legacy shell versions have no trial metadata or AA filter. Only accept
    # the exact unconfigured / default states in these old compatibility cases.
    # The ARM-only test_native_guidance suite checks all new semantics separately.
    for extra in (
        b"nav_filter=damaged\nnav_slot=0\nnav_revision=0\n",
        b"nav_filter=on\nnav_slot=2\nnav_revision=1\n"
        b"nav_preview=1,8,40,1000,100,1500,12000,1,30,1,-120,80,0\n",
        b"build_tier=unknown\nboot_notice=off\n",
        b"net_modem=0\nreboot_pending=unknown\n",
    ):
        data = data.replace(extra, b"", 1)
    return b"".join(
        row for row in data.splitlines(keepends=True)
        if row not in (b"detail_log=on\n", b"detail_log=off\n")
        and not row.startswith(POST_R2_PREFIXES + FIXED_ROWS + (b"projection.",))
    )


def files(directory):
    result = {p.name:p.read_bytes() for p in directory.iterdir() if p.is_file()}
    for name in ("settings.conf","settings.txn.old","settings.txn.new"):
        if name in result:
            result[name] = comparable_rows(result[name])
    # 은퇴로 순회 위치만 바뀐 속성은 양쪽 원장의 마지막에서 비교한다.
    # 백업한 값·존재 플래그·행 개수와 나머지 속성의 순서는 바이트 단위로 보존한다.
    if "settings.txn" in result:
        rows = [
            row for row in result["settings.txn"].splitlines(keepends=True)
            if not row.startswith(POST_R2_TXN_PREFIXES)
        ]
        moved = tuple(f"prop={name}:".encode() for name in FIXED_PROPS | {"persist.danpung.detail.log"})
        result["settings.txn"] = b"".join(sorted(rows, key=lambda row: row if row.startswith(moved) else b""))
    # r2 이후 추가된 속성은 전용 회귀 시험에서 전수 검증한다.
    result.pop("persist.danpung.detail.log",None)
    for prop in f11.POST_R2_PROPS:
        result.pop(prop, None)
    # Only the known preset 2 snapshot is generated by defaults. A user
    # file, damaged snapshot or unexpected live value must still fail parity.
    prefix = b"91e59cec12e8c385"
    if result.get("sys.danpung.nav") == b"1." + prefix + b".1,8,40,1000,100,1500,12000,1,30,1,-120,80,0":
        del result["sys.danpung.nav"]
    if "nav.active" in result:
        header, _, body = result["nav.active"].partition(b"\n")
        digest = hashlib.sha256(b"2:1\n" + body).hexdigest().encode()
        if header == b"# Danpung 2 1 " + digest and digest.startswith(prefix):
            del result["nav.active"]
    for obsolete in ("cpclimtheme1.migrated", "cptheme1.migrated", "keepbt0.migrated"):
        if result.get(obsolete) == b"v=1\n":
            del result[obsolete]
    # Native pins these process inputs. Compare the other preferences
    # against the legacy shell and assert the fixed values independently.
    for key in FIXED_PROPS | {"cpclimate.on", "cptheme.on", "aa_version"}:
        result.pop(key, None)
    return result


def snapshot(f, result):
    conf = f.conf / "settings.conf"
    debris = sorted(p.name for p in f.conf.iterdir() if p.name.startswith(("settings.txn", "settings.lock")))
    data = files(f.conf).get("settings.conf") if conf.exists() else None
    return (comparable_rows(result.stdout),result.returncode,data,
            files(f.disk),files(f.live),debris)


class DCoreParity(unittest.TestCase):
    @staticmethod
    def developer(f):
        build = "danpung-0.9.7-r4"
        (f.manager.parent / "BUILD").write_text(build + " wave=097r4\n")
        (f.conf / "dev.mode").write_text("v=1 build=" + build + "\n")

    @classmethod
    def setUpClass(cls):
        f11.PropNameWritesTest.setUpClass()
        qemu, source = binaries()
        # ARM 파일은 실제 배치처럼 Linux 파일시스템에서 실행한다. Windows 공유
        # 마운트의 페이지 폴트 대기 시간이 애플릿 시간 측정에 섞이지 않게 한다.
        folder = tempfile.TemporaryDirectory()
        cls.addClassCleanup(folder.cleanup)
        binary = Path(folder.name) / "DCore"
        shutil.copyfile(source, binary)
        if binary.read_bytes() != Path(source).read_bytes():
            raise ValueError("ARM 시험 바이너리 복사본 불일치")
        binary.chmod(0o755)
        cls.arm = qemu, str(binary)

    def install_dcore_wrapper(self, f):
        core = f.manager.parent / "bin/DCore"
        core.parent.mkdir(parents=True, exist_ok=True)
        core.write_text(
            f"#!/bin/sh\nexec {shlex.quote(self.arm[0])} {shlex.quote(self.arm[1])} \"$@\"\n",
            encoding="utf-8",
        )
        core.chmod(0o755)
        return core

    def invoke(self, f, args, native, applet="ctl", **kwargs):
        f.checked_native = native
        command = [*self.arm, applet] if native else [f.mksh, f.manager / "control.sh"]
        if native and os.geteuid() != 0:
            command = ["unshare", "-Ur", *command]
        result = subprocess.run([*command, *args], env=f.env, capture_output=True, timeout=25, **kwargs)
        if native:
            self.assertEqual(result.stderr, b"", (args, result))
        return result

    def check_maintenance(self, result, state="unknown", command="ui-state"):
        # The historical shell lacks the cross-package maintenance report.
        # Verify its exact value and cardinality before comparing the rest.
        key = b"lp_maintenance=" if command == "ui-state" else b"maintenance="
        expected = key + state.encode() + b"\n"
        lines = result.stdout.splitlines(keepends=True)
        self.assertEqual([line for line in lines if line.startswith(key)], [expected])
        lines.remove(expected)
        result.stdout = b"".join(lines)

    def compare(self, args, prepare=None, *, committed_projection=False, maintenance="unknown"):
        states = []
        for native in (False, True):
            with fixture() as f:
                if args[0] == "set":
                    self.developer(f)
                    (f.conf / "settings.conf").write_text("cp_climate=off\ncp_theme=off\n")
                if prepare:
                    prepare(f)
                result = self.invoke(f, args, native)
                if native and not result.returncode and args[0] in ("defaults", "set"):
                    self.fixed_inputs(f)
                if native and args[0] in ("ui-state", "livepatch-status"):
                    self.check_maintenance(result, maintenance, args[0])
                if committed_projection:
                    self.assertEqual(result.returncode, 0)
                    expected = (b"cp_theme_gate=on\ncp_theme_state=wait_first\ncp_climate_gate=on\ncp_climate_state=not_ready\n"
                                if native else b"cp_theme_gate=off\ncp_theme_state=off\ncp_climate_gate=off\ncp_climate_state=off\n")
                    view = comparable_rows(result.stdout)
                    self.assertIn(expected, view)
                    if native:
                        self.fixed_inputs(f)
                    result.stdout = view.replace(expected, b"", 1)
                states.append((snapshot(f, result), files(f.conf)))
        self.assertEqual(states[0], states[1], args)

    def fixed_inputs(self, f):
        conf = (f.conf / "settings.conf").read_text().splitlines()
        self.assertEqual(len(conf), 31)
        self.assertFalse(any(k.partition("=")[0] in {*FIXED, "cp_climate_theme"} for k in conf))
        for key, (prop, value) in FIXED.items():
            for folder in (f.live, f.disk):
                self.assertEqual((folder / ("persist.danpung." + prop)).read_text(), value, key)
        self.assertEqual((f.conf / "aa_version").read_bytes(), b"6.1\n")
        for gate in ("cpclimate.on", "cptheme.on"):
            self.assertEqual((f.conf / gate).read_bytes(), b"on\n")

    def cp_settings(self, f, climate, theme):
        conf = dict(row.split("=", 1) for row in (f.conf / "settings.conf").read_text().splitlines())
        if getattr(f, "checked_native", False):
            with (ROOT / "src/d-native/schema/danpung_contract.toml").open("rb") as schema:
                self.assertEqual(set(conf), set(tomllib.load(schema)["settings"]["public"]))
        else:
            self.assertEqual(len(conf), 20)
            self.assertEqual((conf["cp_climate"], conf["cp_theme"]), (climate, theme))
            self.assertEqual((f.conf / "cptheme1.migrated").read_bytes(), b"v=1\n")
        for key, flag, desired in (("climate", "cpclimate.on", climate), ("theme", "cptheme.on", theme)):
            expected = b"1" if desired == "on" else b"0"
            self.assertEqual((f.conf / flag).is_file(), desired == "on")
            for folder in (f.live, f.disk):
                self.assertEqual((folder / f"persist.danpung.cp.{key}").read_bytes(), expected)
        self.assertFalse((f.disk / f11.AUTOENTER).exists())

    def test_theme_install_upgrade_and_roundtrip(self):
        # The old gate is sampled before applying cp_climate, including after r1 strips the theme row.
        cases = ((None, False, False, "on", "off"),
                 ("cp_climate=on", False, False, "on", "on"),
                 ("cp_climate=off", False, True, "off", "off"),
                 ("cp_climate=on", True, True, "on", "on"),
                 ("cp_climate=on", True, False, "on", "off"),
                 ("cp_climate=off", True, True, "off", "off"),
                 ("cp_climate=on\ncp_theme=off", False, True, "on", "off"),
                 ("cp_climate=on\ncp_theme=invalid", False, True, "on", "off"))
        for old, marked, old_gate, climate, theme in cases:
            for route in ("install", "shell", "native"):
                with self.subTest(route=route, old=old, marked=marked, old_gate=old_gate), fixture() as f:
                    if old is not None:
                        (f.conf / "settings.conf").write_text(old + "\n")
                    if marked:
                        (f.conf / "cptheme1.migrated").write_text("v=1\n")
                    if old_gate:
                        (f.conf / "cpclimate.on").write_text("on\n")
                    (f.disk / f11.AUTOENTER).write_text("stale")
                    for attempt in range(2):
                        if route == "install":
                            f.run_script("settings.sh", "apply")
                        else:
                            result = self.invoke(f, ["set", "ar_dist_m", "350"], route == "native")
                            self.assertEqual(result.returncode, 0, result.stdout)
                        if route == "native":
                            self.cp_settings(f, "on", "on")
                            self.fixed_inputs(f)
                        else:
                            self.cp_settings(f, climate, theme)

    def test_w4a_all_38_install_and_defaults_properties(self):
        schema = ROOT / "src/d-native/schema/danpung_contract.toml"
        with schema.open("rb") as stream:
            settings = tomllib.load(stream)["settings"]
        self.assertEqual((len(settings["public"]), len(settings["internal"]), len(settings["retired"])), (31, 6, 24))
        cleanup = set(settings["public"].values()) | set(settings["retired"].values()) | {settings["cleanup_alias"]}
        cleanup.update(row["property"] for row in settings["internal"].values())
        self.assertEqual(len(cleanup), 62)
        self.assertEqual(settings["retired"]["cp_vehicle"], "persist.danpung.cp.vehicle")
        for route in ("install", "shell", "native"):
            with self.subTest(route=route), fixture() as f:
                # 보관된 r1/F11 판정은 유지하고 네이티브는 62개, r2 셸 오라클은 38개 값을 스키마에서 읽는다.
                f.expected = dict(f11.PropNameWritesTest.expected if route == "native" else f.expected)
                for key, prop in settings["public"].items():
                    if route != "native" and prop in f11.POST_R2_PROPS:
                        continue
                    value = settings["defaults"][key]
                    f.expected[prop] = {"on": "1", "off": "0", "normal": "0"}.get(value, value)
                if route=="native":
                    f.expected["persist.danpung.detail.log"]=None
                    f.expected["persist.danpung.cp.vehicle"]=None
                    f.expected["persist.danpung.lanes.always"]=None
                else:
                    f.expected["persist.danpung.cp.climate"]="1"
                f.seed_residues()
                if route == "install":
                    writes = f.run_script("settings.sh", "apply")
                    f.assert_all_writes(writes)
                else:
                    result = self.invoke(f, ["defaults"], route == "native")
                    self.assertEqual(result.returncode, 0, result.stdout)
                    f.assert_state()
                self.cp_settings(f, "on", "on" if route == "native" else "off")

    def test_carplay_display_and_audio_settings_roundtrip_and_validation(self):
        cases = (
            ("cp_scale", "persist.danpung.cp.scale", "100", ("85", "92", "100", "108", "115"), ("80", "120", "auto")),
            ("cp_dock", "persist.danpung.cp.dock", "auto", ("auto", "bottom", "left"), ("right", "top", "AUTO")),
            ("cp_fps", "persist.danpung.cp.fps", "60", ("60", "30"), ("24", "120", "0")),
            ("cp_nav_db", "persist.danpung.cp.nav.db", "0", ("0", "3", "6", "9", "12"), ("-3", "15", "00")),
        )
        with fixture() as f:
            self.developer(f)
            self.assertEqual(self.invoke(f, ["defaults"], True).returncode, 0)
            ui = dict(row.split("=", 1) for row in self.invoke(f, ["ui-state"], True).stdout.decode().splitlines())
            self.assertNotIn("cp_vehicle", ui)
            vehicle_prop = "persist.danpung.cp.vehicle"
            (f.disk / vehicle_prop).write_text("1")
            (f.live / vehicle_prop).write_text("1")
            retired = self.invoke(f, ["set", "cp_vehicle", "on"], True)
            self.assertEqual((retired.returncode, retired.stdout), (0, "은퇴한 설정을 정리했습니다: cp_vehicle\n".encode()))
            self.assertFalse((f.disk / vehicle_prop).exists())
            self.assertEqual((f.live / vehicle_prop).read_bytes(), b"")
            for key, prop, default, valid_vals, invalid_vals in cases:
                expected_prop = {"on": "1", "off": "0"}.get(default, default)
                self.assertEqual(ui[key], default)
                self.assertEqual((f.live / prop).read_text(), expected_prop)
                self.assertEqual((f.disk / prop).read_text(), expected_prop)
                for val in valid_vals:
                    res = self.invoke(f, ["set", key, val], True)
                    self.assertEqual(res.returncode, 0, (key, val, res.stdout))
                    stored = {"on": "1", "off": "0"}.get(val, val)
                    self.assertEqual((f.live / prop).read_text(), stored)
                    self.assertEqual((f.disk / prop).read_text(), stored)
                    ui_now = dict(row.split("=", 1) for row in self.invoke(f, ["ui-state"], True).stdout.decode().splitlines())
                    self.assertEqual(ui_now[key], val)
                last_valid = valid_vals[-1]
                last_stored = {"on": "1", "off": "0"}.get(last_valid, last_valid)
                for bad in invalid_vals:
                    res = self.invoke(f, ["set", key, bad], True)
                    self.assertNotEqual(res.returncode, 0, (key, bad))
                    self.assertEqual((f.live / prop).read_text(), last_stored)
                    self.assertEqual((f.disk / prop).read_text(), last_stored)

    def test_independent_theme_flags_and_guard_recovery(self):
        for native in (False, True):
            with fixture() as f:
                self.developer(f)
                dipo = f.root / "data/data/com.daudio.app.dipo/files"
                dipo.mkdir(parents=True, exist_ok=True)
                for cmd, climate, theme, reset in (
                        (["defaults"], "off" if native else "on", "off", True),
                        (["set", "cp_climate", "on"], "on", "off", False),
                        (["set", "cp_theme", "on"], "on", "on", True),
                        (["set", "cp_climate", "off"], "off", "on", False),
                        (["set", "cp_climate", "off"], "off", "on", False),
                        (["set", "cp_theme", "on"], "off", "on", False),
                        (["set", "cp_theme", "off"], "off", "off", True),
                        (["defaults"], "off" if native else "on", "off", True)):
                    for guard, directory in (("cptheme.guard", f.conf), ("cpstd.guard", dipo)):
                        (directory / guard).write_bytes(b"blocked")
                        (f.live / f"sys.danpung.{guard}").write_bytes(b"1")
                    result = self.invoke(f, cmd, native)
                    rejected = native and cmd[0] == "set"
                    self.assertEqual(result.returncode != 0, rejected, result.stdout)
                    self.cp_settings(f, "on" if native else climate, "on" if native else theme)
                    for guard, directory in (("cptheme.guard", f.conf), ("cpstd.guard", dipo)):
                        cleared = cmd[0] == "defaults" if native else reset or guard == "cpstd.guard"
                        self.assertEqual((directory / guard).exists(), not cleared)
                        self.assertEqual((f.live / f"sys.danpung.{guard}").read_bytes(),
                                         b"" if cleared else b"1")

    def test_fixed_inputs_reject_legacy_commands_in_both_modes(self):
        for dev in (False, True):
            with self.subTest(dev=dev), fixture() as f:
                if dev:
                    self.developer(f)
                self.assertEqual(self.invoke(f, ["defaults"], True).returncode, 0)
                self.fixed_inputs(f)
                for key in (*FIXED, "cp_climate_theme"):
                    for value in (("6.1", "1.6") if key == "aa_version" else ("off", "on")):
                        self.assertNotEqual(self.invoke(f, ["set", key, value], True).returncode, 0)
                        self.fixed_inputs(f)
                for val in ("light", "dark", "auto"):
                    self.assertEqual(self.invoke(f, ["set", "cp_appearance", val], True).returncode, 0)
                    self.assertEqual((f.live / "persist.danpung.cp.appearance").read_text(), val)
                    self.fixed_inputs(f)
                for key, val in (("cp_dock", "left"), ("cp_fps", "30"), ("music_resume", "on")):
                    self.assertEqual(self.invoke(f, ["set", key, val], True).returncode == 0, dev)
                if dev:
                    (f.conf / "dev.mode").unlink()
                    self.assertEqual(self.invoke(f, ["set", "ar_dist_m", "450"], True).returncode, 0)
                    conf = (f.conf / "settings.conf").read_text().splitlines()
                    self.assertIn("cp_dock=auto", conf)
                    self.assertIn("cp_fps=60", conf)
                    self.assertIn("music_resume=off", conf)
                self.fixed_inputs(f)

    def test_aa_lanes_persist_in_both_modes_and_idle_setting_is_retired(self):
        with fixture() as f:
            def ctl(*args):
                return self.invoke(f, list(args), True)

            conf = f.conf / "settings.conf"
            aa_prop = "persist.danpung.aa.lanes"
            idle_prop = "persist.danpung.lanes.always"

            def check(aa):
                ui = ctl("ui-state").stdout.splitlines()
                row = f"aa_stock_lanes={aa}"
                self.assertIn(row, conf.read_text().splitlines())
                self.assertIn(row.encode(), ui)
                self.assertNotIn("always_lanes=", conf.read_text())
                self.assertFalse(any(x.startswith(b"always_lanes=") for x in ui))
                self.assertFalse((f.disk / idle_prop).exists())
                for directory in (f.live, f.disk):
                    self.assertEqual((directory / aa_prop).read_text(), "1" if aa == "on" else "0")

            self.assertEqual(ctl("defaults").returncode, 0)
            check("off")
            self.assertNotEqual(ctl("set", "aa_version", "1.6").returncode, 0)
            self.assertEqual(ctl("set", "aa_stock_lanes", "on").returncode, 0)
            check("on")
            self.developer(f)
            with conf.open("a") as stream:
                stream.write("always_lanes=on\n")
            for directory in (f.live, f.disk):
                (directory / idle_prop).write_text("1")
            retired = ctl("set", "always_lanes", "on")
            self.assertEqual((retired.returncode, retired.stdout), (0, "은퇴한 설정을 정리했습니다: always_lanes\n".encode()))
            self.assertEqual((f.live / idle_prop).read_bytes(), b"")
            check("on")
            self.assertEqual(ctl("set", "aa_stock_lanes", "off").returncode, 0)
            check("off")
            self.assertEqual(ctl("set", "aa_stock_lanes", "on").returncode, 0)
            self.assertEqual(ctl("dev-off").returncode, 0)
            check("on")
            (f.live / aa_prop).unlink()
            self.assertEqual(ctl("reconcile").returncode, 0)
            check("on")
            self.assertNotEqual(ctl("set", "aa_stock_lanes", "1").returncode, 0)
            check("on")
            self.assertEqual(ctl("defaults").returncode, 0)
            check("off")

    def test_guidance_buffer_is_not_a_lab_control_even_with_old_properties(self):
        with fixture() as f:
            def ctl(*args):
                return self.invoke(f, list(args), True)

            self.assertEqual(ctl("defaults").returncode, 0)
            keys = ("aalead", "cplead")
            for key in keys:
                self.assertNotEqual(ctl("lab", key, "0").returncode, 0)
            self.developer(f)
            before = (f.conf / "settings.conf").read_bytes()
            # A running trial can leave a volatile property behind. It must
            # never enable an action or appear as an editable setting.
            for key, stale in zip(keys, ("0", "120")):
                (f.live / ("sys.danpung." + key)).write_text(stale)
                for length in ("0", "40", "60", "80", "100", "120", "121", "080", "-5", "80ms"):
                    result = ctl("lab", key, length)
                    self.assertNotEqual(result.returncode, 0, (key, length, result.stdout))
                self.assertFalse((f.disk / ("sys.danpung." + key)).exists())
            for args in (("lab", "inspect"), ("ui-state",)):
                result = ctl(*args)
                self.assertEqual(result.returncode, 0, result.stdout)
                for key in keys:
                    self.assertNotIn(("lab_" + key + "=").encode(), result.stdout)
            self.assertEqual((f.conf / "settings.conf").read_bytes(), before)
            self.assertEqual(ctl("dev-off").returncode, 0)
            self.developer(f)
            for key in keys:
                self.assertNotEqual(ctl("lab", key, "100").returncode, 0)

    def test_map_knob_is_saved_for_both_protocols_without_enabling_developer_actions(self):
        with fixture() as f:
            def ctl(*args):
                return self.invoke(f, list(args), True)

            conf = f.conf / "settings.conf"
            prop = "persist.danpung.knob.focus"

            def check(value):
                rows = ctl("ui-state").stdout.splitlines()
                self.assertIn(f"knob_focus={value}".encode(), rows)
                self.assertIn(f"knob_focus={value}", conf.read_text().splitlines())
                for directory in (f.live, f.disk):
                    self.assertEqual((directory / prop).read_text(), "1" if value == "on" else "0")

            self.assertEqual(ctl("defaults").returncode, 0)
            check("off")
            self.assertEqual(ctl("set", "knob_focus", "on").returncode, 0)
            check("on")
            self.assertNotEqual(ctl("lab", "mode", "3").returncode, 0)
            self.assertEqual(ctl("set", "projection_climate", "off").returncode, 0)
            check("on")
            self.developer(f)
            self.assertEqual(ctl("lab", "mode", "1").returncode, 0)
            self.assertEqual(ctl("dev-off").returncode, 0)
            check("on")
            self.assertNotEqual((f.live / "sys.danpung.lab").read_text(), "1")
            (f.live / prop).unlink()
            self.assertEqual(ctl("reconcile").returncode, 0)
            check("on")
            for invalid in ("1", "3", "auto"):
                self.assertNotEqual(ctl("set", "knob_focus", invalid).returncode, 0)
            check("on")
            self.assertEqual(ctl("defaults").returncode, 0)
            check("off")

    def test_common_projection_inputs_repair_and_read_only_diagnostics(self):
        with fixture() as f:
            def ctl(*args):
                return self.invoke(f, list(args), True)
            conf = f.conf / "settings.conf"
            product = f.live / "ro.build.product"
            product.write_text("NEEV.KOR.0000.V040.001.261103")
            (f.live / "ro.mobis.targetdir").write_text("/system/onebin/neev_kr")
            self.assertEqual(ctl("defaults").returncode, 0)
            for dev in (False, True):
                if dev:
                    self.developer(f)
                ui = ctl("ui-state").stdout.splitlines()
                self.assertIn(b"cp_stability=on", ui)
                self.assertEqual(b"cp_probe=off" in ui, dev)
                self.fixed_inputs(f)
                saved = conf.read_bytes()
                for old in ("on", "off", "1", "0"):
                    self.assertNotEqual(ctl("cp-stability", old).returncode, 0)
                    self.assertNotEqual(ctl("set", "cp_stability", old).returncode, 0)
                self.assertEqual(conf.read_bytes(), saved)
                # Stale file, IPC properties and gates can disagree after a failed update.
                with conf.open("a") as stream:
                    stream.write("cp_climate_theme=off\ncp_stability=off\nCP_KEEPBT = on\n"
                                 "CP_THEME=off\ncp_climate=off\naa_version=1.6\naa_climate=off\n")
                for prop, value in FIXED.values():
                    for directory in (f.live, f.disk):
                        (directory / ("persist.danpung." + prop)).write_text("1" if value == "0" else "0")
                for gate in ("cpclimate.on", "cptheme.on", "aa_version"):
                    (f.conf / gate).unlink()
                (f.conf / "cptheme.guard").write_text("guarded")
                (f.live / "persist.danpung.aa.version").write_text("x-do-not-export")
                before = conf.read_bytes()
                report = ctl("diag", "conn").stdout
                self.assertNotIn(b"x-do-not-export", report)
                # Old property residue is visible only as raw diagnostic data.
                view = ctl("ui-state").stdout.splitlines()
                self.assertIn(b"cp_stability=on", view)
                self.assertIn(b"cp_keepbt=off", view)
                self.assertIn(b"projection.cp_stability=off", report)
                self.assertIn(b"projection.cp_keepbt=on", report)
                self.assertIn(b"projection.aa_version=?", report)
                self.assertIn(b"projection.gates=1.6,0,0", report)
                self.assertEqual(conf.read_bytes(), before)
                self.assertEqual(ctl("set", "aa_dpi", "216").returncode, 0)
                self.fixed_inputs(f)
                self.assertEqual((f.conf / "cptheme.guard").read_text(), "guarded")
                self.assertEqual(conf.read_bytes(), saved)
                lines = ctl("diag", "conn").stdout.splitlines()
                for key, (_, raw) in FIXED.items():
                    value = {"0": "off", "1": "on"}.get(raw, raw)
                    self.assertIn(f"projection.{key}={value}".encode(), lines)
                self.assertIn(b"projection.gates=6.1,1,1", lines)
            self.assertEqual(ctl("dev-off").returncode, 0)
            (f.live / "persist.danpung.cp.stab").unlink()
            self.assertEqual(ctl("reconcile").returncode, 0)
            self.fixed_inputs(f)
            product.write_text("NEEV.KOR.0000.V041.001.261103")
            before = conf.read_bytes()
            self.assertNotIn(b"cp_stability=", ctl("ui-state").stdout)
            self.assertNotEqual(ctl("cp-stability", "on").returncode, 0)
            self.assertNotEqual(ctl("set", "cp_stability", "on").returncode, 0)
            self.assertEqual(conf.read_bytes(), before)
            product.write_text("ECOHMC.KOR.S5W_M.V040.001.261103")
            self.assertEqual(ctl("defaults").returncode, 0)
            self.fixed_inputs(f)

    def test_registered_projection_switches_agree_with_nine_firmware_profiles(self):
        import json
        from tools import package_format as fmt

        with fixture() as f:
            self.developer(f)
            def ctl(*args):
                return self.invoke(f, list(args), True)
            product = f.live / "ro.build.product"
            primary = f.live / "ro.mobis.targetdir"
            secondary = f.live / "ro.mobis.onebindir"
            (f.live / "sys.danpung.accstop").write_text("0")
            (f.root / "proc/uptime").write_text("123.45 100.00")
            self.assertEqual(ctl("defaults").returncode, 0)
            seen = set()
            for key, pid in fmt.OFFICIAL_PROFILES.items():
                profile = json.loads((ROOT / "profiles" / pid / "profile.json").read_bytes())
                model = profile["model"]
                primary.write_text("/system/onebin/" + model + "/")
                secondary.write_text(model)
                for name in profile["selectors"]:
                    seen.add((key, name))
                    product.write_text(name)
                    with self.subTest(profile=key, product=name):
                        self.assertEqual(ctl("light-test", "on").returncode, 0)
                        self.assertEqual((f.live / "sys.danpung.lighttest").read_text(), "123450")
                        self.assertEqual(ctl("light-test", "off").returncode, 0)
                        self.assertNotEqual(ctl("cp-stability", "off").returncode, 0)
                        self.assertNotEqual(ctl("cp-stability", "on").returncode, 0)
                        self.assertIn(b"cp_stability=on", ctl("ui-state").stdout.splitlines())
                        self.fixed_inputs(f)
                for bad in ("unknown_kr", "ax1_kr" if model != "ax1_kr" else "nx4_kr"):
                    secondary.write_text(bad)
                    self.assertNotEqual(ctl("light-test", "on").returncode, 0)
                    self.assertNotEqual(ctl("cp-stability", "off").returncode, 0)
            self.assertEqual(len(seen), 36)
            self.assertEqual({name for _, name in seen}, set(fmt.MULTI_VEHICLE_SELECTORS))
            primary.write_text("")
            secondary.write_text("")
            for family in ("CVEV", "ECOKMC"):
                product.write_text(f"{family}.KOR.0000.V040.001.261103")
                self.assertNotEqual(ctl("light-test", "on").returncode, 0)
                self.assertNotEqual(ctl("cp-stability", "off").returncode, 0)
                primary.write_text("cvev_kr")
                product.write_text(f"{family}.KOR.0000.V039.001.260902")
                self.assertNotEqual(ctl("light-test", "on").returncode, 0)
                self.assertNotEqual(ctl("cp-stability", "off").returncode, 0)
                primary.write_text("")
            product.write_text("HYUNDAI.KOR.S5W_M.V040.001.261103")
            self.assertNotEqual(ctl("light-test", "on").returncode, 0)
            self.assertNotEqual(ctl("cp-stability", "off").returncode, 0)
            primary.write_text("ceev_kr")
            product.write_text("CEEV.KOR.0000.V040.001.261104")
            self.assertNotEqual(ctl("light-test", "on").returncode, 0)
            self.assertNotEqual(ctl("cp-stability", "off").returncode, 0)
            self.assertEqual((f.live / "sys.danpung.lighttest").read_text(), "")
            self.assertEqual((f.live / "persist.danpung.cp.stab").read_text(), "1")

    def test_listen_loop_pause_is_temporary_and_respects_explicit_selection(self):
        with fixture() as f:
            key = "sys.danpung.cc.pause"
            def ctl(*args):
                return self.invoke(f, list(args), True)
            (f.live / "ro.build.product").write_text("NEEV.KOR.0000.V040.001.261103")
            (f.live / "ro.mobis.targetdir").write_text("/system/onebin/neev_kr")
            self.assertEqual(ctl("defaults").returncode, 0)
            self.assertNotEqual(ctl("set", "aa_climate", "on").returncode, 0)
            self.assertEqual(ctl("set", "aa_dpi", "160").returncode, 0)
            saved = (f.conf / "settings.conf").read_bytes()
            for expires in ("123", "304", "0", "-5", "0124", "1234-unsafe", ""):
                (f.live / key).write_text(expires)
                self.assertNotIn(b"aa_pause_next=1", ctl("ui-state").stdout.splitlines())
            (f.live / key).write_text("303")
            self.assertIn(b"aa_pause_next=1", ctl("ui-state").stdout.splitlines())
            self.assertFalse((f.disk / key).exists())
            (f.live / key).write_text("")
            (f.live / "sys.danpung.aaclimate").write_text("paused")
            state = ctl("ui-state").stdout.splitlines()
            for line in (b"aa_climate=on", b"aa_dpi=160", b"aa_climate_state=paused"):
                self.assertIn(line, state)
            self.assertEqual((f.conf / "settings.conf").read_bytes(), saved)
            (f.live / key).write_text("200")
            for action in ("off", "on"):
                self.assertNotEqual(ctl("set", "aa_climate", action).returncode, 0)
                self.assertEqual((f.live / key).read_text(), "200")
                self.assertEqual((f.live / "sys.danpung.aaclimate").read_text(), "paused")
            self.assertEqual(ctl("defaults").returncode, 0)
            self.assertEqual((f.live / key).read_text(), "")

    def test_light_test_uses_volatile_boot_epoch_and_leaves_preference_intact(self):
        with fixture() as f:
            key = "sys.danpung.lighttest"
            def ctl(*args):
                return self.invoke(f, list(args), True)
            (f.live / "ro.build.product").write_text("NEEV.KOR.0000.V040.001.261103")
            (f.live / "ro.mobis.targetdir").write_text("/system/onebin/neev_kr")
            self.assertEqual(ctl("defaults").returncode, 0)
            self.assertNotEqual(ctl("light-test", "on").returncode, 0)
            self.developer(f)
            self.assertEqual(ctl("set", "cp_appearance", "dark").returncode, 0)
            saved = (f.conf / "settings.conf").read_bytes()
            self.assertNotEqual(ctl("light-test", "10").returncode, 0)
            (f.live / "sys.danpung.accstop").write_text("1")
            self.assertNotEqual(ctl("light-test", "on").returncode, 0)
            (f.live / "sys.danpung.accstop").write_text("0")
            self.assertEqual(ctl("light-test", "on").returncode, 0)
            self.assertEqual((f.live / key).read_text(), "123450")
            self.assertFalse((f.disk / key).exists())
            self.assertIn(b"light_test=on", ctl("ui-state").stdout.splitlines())
            (f.root / "proc/uptime").write_text("134.00 200.00")
            self.assertEqual(ctl("light-test", "on").returncode, 0)
            self.assertEqual((f.live / key).read_text(), "123450")
            self.assertEqual(ctl("light-test", "off").returncode, 0)
            self.assertEqual((f.live / key).read_text(), "")
            self.assertNotIn(b"light_test=on", ctl("ui-state").stdout.splitlines())
            self.assertEqual((f.conf / "settings.conf").read_bytes(), saved)
            for stop in ("defaults", "dev-off"):
                self.assertEqual(ctl("light-test", "on").returncode, 0)
                self.assertEqual((f.live / key).read_text(), "134000")
                self.assertEqual(ctl(stop).returncode, 0)
                self.assertEqual((f.live / key).read_text(), "")
            self.assertNotEqual(ctl("light-test", "on").returncode, 0)

    def test_theme_precommit_restores_independent_flags(self):
        for native in (False, True):
            with fixture() as f:
                self.assertEqual(self.invoke(f, ["defaults"], native).returncode, 0)
                conf = (f.conf / "settings.conf").read_bytes()
                (f.conf / "settings.txn.old").write_bytes(conf)
                (f.conf / "settings.txn.new").write_bytes(conf.replace(b"ar_dist_m=350", b"ar_dist_m=500"))
                (f.conf / "settings.txn").write_text(
                    f"op=set\nold_conf=present\ntouch_cp=1\nold_cpc=1\nold_theme=0\n"
                    "prop=persist.danpung.cp.theme:1:0\n")
                (f.conf / "cptheme.on").write_bytes(b"on\n")
                (f.live / "persist.danpung.cp.theme").write_bytes(b"1")
                (f.disk / "persist.danpung.cp.theme").write_bytes(b"1")
                guard = f.root / "data/data/com.daudio.app.dipo/files/cpstd.guard"
                guard.parent.mkdir(parents=True, exist_ok=True)
                guard.write_bytes(b"blocked")
                self.assertEqual(self.invoke(f, ["ui-state"], native).returncode, 0)
                self.cp_settings(f, "on", "off")
                if native:
                    self.assertEqual(self.invoke(f, ["set", "aa_dpi", "216"], True).returncode, 0)
                    self.fixed_inputs(f)
                self.assertEqual(guard.read_bytes(), b"blocked")
                self.assertFalse((f.conf / "settings.txn").exists())

    def test_interrupted_transactions(self):
        for op in ("set", "defaults"):
            for committed in (False, True):
                with self.subTest(op=op, committed=committed):
                    def prepare(f):
                        (f.conf / "settings.conf").write_text("ar_dist_m=450\ncp_climate=off\ncp_theme=off\n")
                        (f.conf / "settings.txn.old").write_text("ar_dist_m=350\n")
                        if not committed:
                            (f.conf / "settings.txn.new").write_text("ar_dist_m=450\n")
                        (f.conf / "settings.txn").write_text(
                            f"op={op}\nold_conf=present\ntouch_aa=0\ntouch_cp=0\ntouch_cc=0\n"
                            "prop=persist.danpung.ar.dist:0:350\n")
                        (f.live / "persist.danpung.ar.dist").write_text("500")
                        (f.disk / "persist.danpung.ar.dist").write_text("500")
                    self.compare(["ui-state"], prepare, committed_projection=committed)

    def test_settings_sh_live_owner_and_native_waiter(self):
        with fixture() as f:
            journal = f.conf / "settings.txn"
            journal.write_text("op=set\nold_conf=absent\n")
            (f.conf / "settings.txn.new").write_text("ar_dist_m=500\n")
            lock = f.conf / "settings.lock"
            script = ('. "$1"; ls_settings_lock 0 || exit 2; '
                      'read -r release; ls_settings_unlock')
            with subprocess.Popen([f.mksh, "-c", script, "lock-holder", f.manager / "settings.sh"],
                                  env=f.env, stdin=subprocess.PIPE) as owner:
                try:
                    deadline = time.monotonic() + 4
                    while not (lock / "owner").is_file() and time.monotonic() < deadline:
                        if owner.poll() is not None:
                            self.fail("settings.sh 잠금 소유자가 준비되기 전에 종료됨")
                        time.sleep(.01)
                    token = (lock / "owner").read_text()
                    self.assertEqual(token.split()[0], str(owner.pid))
                    self.assertEqual(stat.S_IMODE(lock.stat().st_mode), 0o700)
                    started = time.monotonic()
                    self.assertEqual(self.invoke(f, ["ui-state"], True).returncode, 0)
                    self.assertLess(time.monotonic() - started, 1)
                    self.assertTrue(journal.is_file())
                    cmd = [*self.arm, "ctl", "set", "ar_dist_m", "490"]
                    if os.geteuid() != 0:
                        cmd = ["unshare", "-Ur", *cmd]
                    with subprocess.Popen(cmd, env=f.env, stdout=subprocess.PIPE,
                                          stderr=subprocess.PIPE) as waiter:
                        try:
                            with self.assertRaises(subprocess.TimeoutExpired):
                                waiter.communicate(timeout=.2)
                            self.assertEqual((lock / "owner").read_text(), token)
                            owner.communicate(input=b"release\n", timeout=3)
                            self.assertEqual(owner.returncode, 0)
                            out, err = waiter.communicate(timeout=5)
                            self.assertEqual((waiter.returncode, out, err),
                                             (0, "설정했습니다: ar_dist_m=490\n".encode(), b""))
                        finally:
                            if waiter.poll() is None:
                                waiter.kill()
                finally:
                    if owner.poll() is None:
                        owner.kill()
            self.assertFalse(lock.exists())
            self.assertFalse(journal.exists())
            self.assertEqual((f.live / "persist.danpung.ar.dist").read_text(), "490")

    def test_settings_stale_owner_is_evicted(self):
        with subprocess.Popen(["sleep", "60"]) as exited:
            try:
                start = Path(f"/proc/{exited.pid}/stat").read_text().rsplit(") ", 1)[1].split()[19]
            finally:
                exited.terminate()
                exited.wait()
        def stale(f):
            lock = f.conf / "settings.lock"
            lock.mkdir(mode=0o700)
            (lock / "owner").write_text(f"{exited.pid} {start} {BOOT}\n")
        self.compare(["set", "ar_dist_m", "490"], stale)

    def test_invalid_journal_keeps_previous_configuration(self):
        for record in ("op=unknown", "op=set\nop=defaults", "op=set\nprop=persist.danpung.ar.dist:x:350"):
            def malformed(f):
                (f.conf / "settings.conf").write_bytes(b"ar_dist_m=450\n")
                (f.conf / "settings.txn").write_text(record + "\n")
                (f.conf / "settings.txn.new").write_bytes(b"ar_dist_m=500\n")
            with self.subTest(record=record):
                self.compare(["set", "ar_dist_m", "490"], malformed)
                with fixture() as f:
                    malformed(f)
                    before = files(f.conf), files(f.disk), files(f.live)
                    result = self.invoke(f, ["set", "ar_dist_m", "490"], True)
                    self.assertEqual(result.returncode, 1)
                    self.assertEqual((files(f.conf), files(f.disk), files(f.live)), before)

    def test_defaults_guard_failure_retains_committed_journal_for_retry(self):
        def obstruction(f):
            block = f.root / "data/data/com.google.android.projection.sink/files"
            block.parent.mkdir(parents=True)
            block.touch()
            (f.conf / "settings.conf").write_text("ar_dist_m=450\n")
            return block
        self.compare(["defaults"], obstruction)
        with fixture() as f:
            block = obstruction(f)
            result = self.invoke(f, ["defaults"], True)
            self.assertEqual(result.returncode, 1)
            self.assertTrue((f.conf / "settings.txn").is_file())
            self.assertFalse((f.conf / "settings.txn.new").exists())
            self.assertEqual((f.conf / "settings.txn.old").read_text(), "ar_dist_m=450\n")
            block.unlink()
            self.assertEqual(self.invoke(f, ["ui-state"], True).returncode, 0)
            self.assertFalse((f.conf / "settings.txn").exists())
            self.assertFalse((f.conf / "settings.txn.old").exists())
            self.assertEqual((f.live / "persist.danpung.ar.dist").read_text(), "350")

    def test_defaults_log_change_runs_native_reconcile(self):
        def prepare(f):
            (f.conf / "settings.conf").write_text("log=on\n")
            for prop in ("persist.danpung.lane.log", "persist.danpung.log"):
                (f.live / prop).write_text("1")
                (f.disk / prop).write_text("1")
        with fixture() as f:
            prepare(f)
            result = self.invoke(f, ["defaults"], True)
            self.assertEqual(result.returncode, 0, result.stdout)
            self.assertEqual((f.live/"persist.danpung.log").read_bytes(),b"0")
            self.assertFalse((f.root/"system/bin/sh").exists())

    def test_defaults_with_idle_logger_drains_owned_process(self):
        snapshots = []
        for native in (False, True):
            with fixture() as f, subprocess.Popen(["sleep", "60"]) as orphan:
                try:
                    run = f.root / "data/nemesis/danpung-log/run"
                    run.mkdir(parents=True)
                    start = Path(f"/proc/{orphan.pid}/stat").read_text().rsplit(") ", 1)[1].split()[19]
                    (run / "logd.pid").write_text(f"{orphan.pid} {start} {BOOT}\n")
                    (run / "stop.wall").write_text("12-01 02:03:04.000\n")
                    result = self.invoke(f, ["defaults"], native)
                    self.assertEqual(result.returncode, 0, result.stdout)
                    self.assertLess(orphan.wait(timeout=2), 0)
                    self.assertTrue((run / "stop.request").is_file())
                    self.assertFalse((run / "logd.pid").exists())
                    self.assertFalse((run / "job.state").exists())
                    self.assertEqual((run / "stop.wall").read_text(), "12-01 02:03:04.000\n")
                    snapshots.append(snapshot(f, result))
                finally:
                    if orphan.poll() is None:
                        orphan.kill()
        self.assertEqual(*snapshots)

    def test_job_result_and_latest_24_lines(self):
        def prepare(f):
            run = f.root / "data/nemesis/danpung-log/run"
            run.mkdir(parents=True)
            (run / "job.state").write_text(f"collect done 12 {BOOT}\n")
            (run / "job.out").write_text("".join(f"줄 {i}\n" for i in range(29)))
        self.compare(["job-status"], prepare)
        self.compare(["job-read"], prepare)

    def test_migrated_commands_obey_firmware_guard(self):
        with fixture() as f:
            (f.live/"ro.build.product").write_text("unsupported")
            for cmd in MIGRATED:
                with self.subTest(cmd=cmd):
                    before = (files(f.conf),files(f.disk),files(f.live))
                    res = self.invoke(f,cmd.split(),True)
                    self.assertEqual(res.returncode,1)
                    self.assertIn("거부".encode(),res.stdout)
                    self.assertEqual(before,(files(f.conf),files(f.disk),files(f.live)))

    def test_retired_detail_cleanup(self):
        with fixture() as f:
            for value in ("on","off"):
                (f.conf/"settings.conf").write_text("ar_dist_m=450\ndetail_log=on\n")
                key = "persist.danpung.detail.log"
                (f.live/key).write_text("1")
                (f.disk/key).write_text("1")
                result = self.invoke(f,["set","detail_log",value],True)
                self.assertEqual(result.returncode,0,result.stdout)
                self.assertFalse((f.disk/key).exists())
                self.assertEqual((f.live/key).read_text(),"")
                self.assertNotIn("detail_log=",(f.conf/"settings.conf").read_text())
                self.assertIn("ar_dist_m=450",(f.conf/"settings.conf").read_text())

    def test_stop_for_uninstall_releases_capture_on_unsupported_firmware(self):
        with fixture() as f:
            (f.live/"ro.build.product").write_text("unsupported")
            (f.live/"sys.boot_completed").write_text("0")
            (f.conf/"aaraw.on").write_text("on\n")
            props = ("persist.iap2.debug.dbg", "persist.iap2.debug.data",
                     "persist.iap2.dbg.control", "persist.iap2.data.control")
            for key in props:
                (f.live/key).write_text("t")
                (f.disk/key).write_text("t")
            result = self.invoke(f,["stop-for-uninstall"],True)
            self.assertEqual(result.returncode,0,result.stdout)
            self.assertFalse((f.conf/"aaraw.on").exists())
            for key in props:
                self.assertEqual((f.live/key).read_text(),"f")
                self.assertEqual((f.disk/key).read_text(),"f")

    def test_start_existing_live_session(self):
        def running(f):
            root = f.root / "data/nemesis/danpung-log"
            run = root / "run"
            run.mkdir(parents=True)
            (root / "session").write_text("existing\n")
            start = Path("/proc/self/stat").read_text().rsplit(") ", 1)[1].split()[19]
            for name in ("logd", "filter"):
                (run / f"{name}.pid").write_text(f"{os.getpid()} {start} {BOOT}\n")
        self.compare(["start"], running)
        with fixture() as f:
            running(f)
            result = self.invoke(f, ["start"], True)
            self.assertEqual((result.returncode, result.stdout), (0, "이미 기록 중입니다.\n".encode()))
            self.assertFalse((f.root / "data/nemesis/danpung-log/run/lock").exists())

    def test_front_seat_diagnostic_and_installed_build_are_read_only(self):
        with fixture() as f:
            def ctl(*args):
                result = self.invoke(f, list(args), True)
                self.assertEqual(result.returncode, 0)
                return dict(line.split("=", 1) for line in result.stdout.decode().splitlines() if "=" in line)
            before = (f.conf / "settings.conf").read_bytes() if (f.conf / "settings.conf").is_file() else None
            report = ctl("diag", "climate")
            self.assertEqual(report["seat.backend"], "none")
            for seat in ("driver", "passenger"):
                self.assertEqual(report[f"seat.{seat}.reason"], "unavailable")
            (f.conf / "DClimate.off").touch()
            self.assertEqual(ctl("diag", "climate")["seat.driver.reason"], "disabled")
            self.assertNotEqual(self.invoke(f, ["diag", "climate", "on"], True).returncode, 0)
            target = f.manager.parent / "BUILD"
            info = "danpung-1.0.3-r4 variant=native tier=fast-test native_test=1 wave=1.0.3-r4\n"
            revision = {k: c * 40 for k,c in zip(("commit","product_commit","test_commit"),"abc")}
            record = info + " ".join(f"{k}={v}" for k,v in revision.items()) + "\n"
            target.write_text(record)
            for action in ("ui-state", "sysinfo"):
                values = ctl(action)
                self.assertEqual(values["build_tier"], "fast-test")
                self.assertEqual({k: values.get(k) for k in revision}, revision)
            target.write_text(record + "junk=NEVER\n")
            self.assertNotIn("product_commit", ctl("ui-state"))
            self.assertEqual(ctl("ui-state")["build_tier"], "unknown")
            self.assertEqual(before, (f.conf / "settings.conf").read_bytes() if (f.conf / "settings.conf").is_file() else None)

    def test_wifi_diagnostic_reads_current_dongles_without_log_or_dev(self):
        with fixture() as f:
            def read():
                result = self.invoke(f, ["diag", "wifi"], True)
                self.assertEqual(result.returncode, 0)
                rows = result.stdout.decode("utf-8").splitlines()
                self.assertTrue(rows and all(row.startswith("out=") for row in rows))
                return "\n".join(row[4:] for row in rows)

            def radio(name, index, parent):
                dev = f.root / "sys/class/net" / name
                dev.mkdir(parents=True)
                parent.mkdir(parents=True)
                (dev / "device").symlink_to(parent)
                (dev / "ifindex").write_text(str(index))
                return dev

            self.assertNotEqual(self.invoke(f, ["diag", "wifi", "extra"], True).returncode, 0)
            sys = f.root / "sys/devices"
            builtin = radio("wlan0", 2, sys / "platform/wifi")
            self.assertEqual(read(), "차량 Wi-Fi 감지 · 외장 USB 동글 없음")
            (f.live / "sys.danpung.wlan").write_text("1;123400;stock;hit;zero;6")
            live = read()
            self.assertIn("순정 관리 AP", live)
            self.assertIn("AA 예외 적용 · 요청 감지 · CP 예외 적용 · 요청 0건 (IPv6)", live)
            self.assertNotIn("드라이버를 확인", live)
            (f.live / "sys.danpung.wlan").unlink()
            (builtin / "device").unlink()
            parent = sys / "usb2/2-1"
            child = parent / "2-1:1.0"
            child.mkdir(parents=True)
            (builtin / "device").symlink_to(child)
            (child / "driver").symlink_to("/drivers/8821cu")
            (parent / "idVendor").write_text("0bda\n")
            (parent / "idProduct").write_text("c811\n")
            (parent / "serial").write_text("NEVER_EXPORT")
            before = read()
            self.assertIn("권장 사양 미달 · 2×2 이상 필요", before)
            self.assertIn("RTL8821CU 계열 · wlan0", before)
            self.assertIn("USB 0BDA:C811 · 드라이버 8821cu", before)
            self.assertNotIn("NEVER_EXPORT", before)
            self.developer(f)
            self.assertEqual(read(), before)
            other = radio("wlx001122334455", 3, sys / "usb2/2-2/2-2:1.0")
            both = read()
            self.assertIn(before + "\n\n사양 확인 필요", both)
            self.assertNotIn("001122334455", both)
            (builtin / "device").unlink()
            self.assertNotIn("RTL8821CU", read())
            (other / "device").unlink()
            self.assertIn("감지되지 않았습니다", read())

    def test_missing_wlan_notice_needs_fresh_status_and_kernel_absence(self):
        with fixture() as f:
            def notice():
                ui = self.invoke(f, ["ui-state"], True)
                self.assertEqual(ui.returncode, 0)
                return b"wifi_notice=missing" in ui.stdout.splitlines()

            state = f.live / "sys.danpung.wlan"
            state.write_text("1;123400;missing;off;off;0")
            self.assertFalse(notice())  # An unreadable sysfs tree is inconclusive.
            net = f.root / "sys/class/net"
            (net / "lo").mkdir(parents=True)
            self.assertTrue(notice())
            usb = f.root / "sys/bus/usb/devices/2-1"
            usb.mkdir(parents=True)
            (usb / "idVendor").write_text("0bda")
            (usb / "idProduct").write_text("b832")
            (usb / "serial").write_text("NEVER_EXPORT")
            reply = self.invoke(f, ["diag", "wifi"], True)
            self.assertEqual(reply.returncode, 0)
            text = reply.stdout.decode("utf-8")
            self.assertIn("USB 0BDA:B832 · RTL8852BU 계열 후보 · WLAN 미생성", text)
            self.assertIn("https://github.com/JMK-labs/jmk-gen5w", text)
            self.assertNotIn("사양 미달", text)
            self.assertNotIn("NEVER_EXPORT", text)
            (net / "dl3ap0").mkdir()
            self.assertFalse(notice())
            self.assertNotIn(b"JMK", self.invoke(f, ["diag", "wifi"], True).stdout)
            (net / "dl3ap0").rmdir()
            for value in ("1;111450;missing;off;off;0", "1;123400;sta;off;off;0",
                          "1;123400;missing;off;off;4", "1;123400;missing;INVALID;off;0"):
                state.write_text(value)
                self.assertFalse(notice(), value)

    def test_populated_connection_and_lane_diagnostics(self):
        def recording(f):
            seg = f.root / "data/nemesis/danpung-log/seg/s000004"
            seg.mkdir(parents=True)
            (seg / "live.kv").write_text("conn.generation=4\nlane.count=2\n"
                                         "cplink.native=v=1 gen=invalid\ncplink.state=ended\n")
            keys = ("v gen ka_prof ka_err lp_neg first_end end_err scr_phase scr_exp scr_got "
                    "scr_err grace_try grace_ok grace_fail grace_cancel dt_scr_end_ms "
                    "dt_rtsp_ms dt_aud_ms dt_scr_ms").split()
            values = (1, 5, 2, -3, 1, 4, -2, 5, 1, 0, 0, 0, 0, 0, 0, 123, -1, 90, 110)
            data = f.root / "data/data/com.daudio.app.dipo/files"
            data.mkdir(parents=True)
            (data / "danpung-cpc.link").write_text("".join(f"{k}={v}\n" for k, v in zip(keys, values)))
        for kind in ("lanes", "conn"):
            with self.subTest(kind=kind):
                self.compare(["diag", kind], recording)

    def test_climate_bridge_summary_in_health_and_sysinfo(self):
        row = "v=1 side=dcore stage=hello rc=0 n=1"
        with fixture() as f:
            bridge = f.conf / "d_climate.bridge"
            for data, expected in [
                (row + "\n", ["climbridge=" + row]),
                ("v=1 backend=bcm_vr\n", []),
                (row + "\nprivate-canary\n", []),
            ]:
                bridge.write_text(data)
                for args in (["diag", "health"], ["sysinfo"]):
                    with self.subTest(args=args, data=data):
                        result = self.invoke(f, args, True)
                        self.assertEqual(result.returncode, 0)
                        output = result.stdout.decode().splitlines()
                        self.assertEqual([s for s in output if s.startswith("climbridge=")], expected)
                        self.assertNotIn(b"private-canary", result.stdout)

    def test_connection_v2_snapshot_and_live_validation(self):
        fields = ("v=2 gen=2147483647 ka_prof=3 ka_err=-2147483648 lp_neg=1 first_end=4 "
                  "end_err=-2147483648 scr_phase=5 scr_exp=2147483647 scr_got=2147483647 "
                  "scr_err=-2147483648 grace_try=2147483647 grace_ok=2147483647 grace_fail=2147483647 "
                  "grace_cancel=2147483647 dt_scr_end_ms=2147483647 dt_rtsp_ms=2147483647 "
                  "dt_aud_ms=2147483647 dt_scr_ms=2147483647 real_end=3 real_end_err=-2147483648 "
                  "bg_td_cnt=2147483647 last_scr_phase=5 last_scr_exp=2147483647 last_scr_got=2147483647 "
                  "last_scr_err=-2147483648 dt_http_ms=2147483647 dt_ka3_ms=2147483647")
        self.assertEqual(len(fields), 524)
        snapshots = []
        for native in (False, True):
            with fixture() as f:
                data = f.root / "data/data/com.daudio.app.dipo/files"
                data.mkdir(parents=True)
                (data / "danpung-cpc.link").write_text(fields.replace(" ", "\n") + "\n")
                # 끝의 확장 필드 하나가 잘못되어도 유효한 앞부분을 내보낼 수 없다.
                (data / "danpung-cpc.link.prev").write_text(
                    fields.replace(" ", "\n").replace("dt_ka3_ms=2147483647", "dt_ka3_ms=USER_SECRET") + "\n")
                seg = f.root / "data/nemesis/danpung-log/seg/s000004"
                seg.mkdir(parents=True)
                (seg / "live.kv").write_text(f"cplink.native={fields}\ncplink.native={fields} FIELD_CANARY\n")
                result = self.invoke(f, ["diag", "conn"], native)
                self.assertEqual(result.returncode, 0)
                lines = result.stdout.decode().splitlines()
                self.assertEqual([s for s in lines if s.startswith("cp.link.")],
                                 ["cp.link." + kv for kv in fields.split()])
                self.assertEqual([s for s in lines if s.startswith("cplink.native=")],
                                 ["cplink.native=" + fields])
                snapshots.append(snapshot(f, result))
        self.assertEqual(*snapshots)

    def test_populated_livepatch_queue_and_mounts(self):
        def mounted(f):
            nemesis = f.root / "system/xbin/nemesis"
            nemesis.parent.mkdir(parents=True)
            nemesis.write_text("#!/bin/sh\necho 'wrapper=1 safe=0'\n"
                               "echo '/system/lib/libDProbe.so farmed'\n"
                               "echo '/system/app/example.odex mounted'\n")
            nemesis.chmod(0o755)
            common = f.manager / "common.sh"
            common.write_text(common.read_text().replace("LL_NEMESIS=/system/xbin/nemesis",
                                                        f"LL_NEMESIS={nemesis}"))
            (f.manager / "livepatch-targets.txt").write_text(
                "farmed /system/lib/libDProbe.so -\nmounted /system/app/example.odex -\n"
                "mounted /system/app/missing.odex -\n")
            (f.manager.parent / "BUILD").write_text("0.9.7-r2 example\n")
            queue = f.root / "data/nemesis/queue"
            queue.mkdir()
            (queue / "00000008.job").write_text("state=failed\naction=install\nid=danpung\nrc=7\nunclean=0\n")
            (queue / "00000008.out").write_text("danpung.post.error=epoch_format\n")
            (queue.parent / "nemesis.log").write_text("2026-12-06 19:14:23 queue: job 8 install danpung rc=7\n")
        self.compare(["livepatch-status"], mounted, maintenance="lib")
        self.compare(["ui-state"], mounted, maintenance="lib")

    def test_ui_state_latency(self):
        """이전 정식 버전과 번갈아 재서 비교한다.

        벽시계 한계는 PC가 바쁘면 넘고, 사용률로는 보정되지 않는다. WSL에서는 Windows의 부하가 보이지 않고 100%에 닿은 뒤에도
        시간은 더 늘기 때문이다. 붙여서 잰 두 프로그램은 같은 부하를 받는다. 시스템 호출 수는 부하와 관계없이 한두 번
        차이로 같다.
        """
        previous = os.getenv("DANPUNG_PREVIOUS_DCORE")
        if not previous:
            self.skipTest("비교할 이전 정식 버전의 DCore가 필요합니다. 시험 단계(qualify.py)가 지정합니다")
        qemu, current = self.arm
        with fixture() as f:
            f.checked_native = True
            isolate = [] if os.geteuid() == 0 else ["unshare", "-Ur"]

            def run(program, *options):
                result = subprocess.run([*isolate, qemu, *options, program, "ctl", "ui-state"], env=f.env,
                                        capture_output=True, timeout=25)
                self.assertEqual(result.returncode, 0, result)
                self.assertIn(b"free_mib=100\n", result.stdout)
                self.assertIn(b"uptime_s=123\n", result.stdout)
                return result.stderr

            def calls(program):
                return len(re.findall(rb"^\d+ \w+\(", run(program, "-strace"), re.M))

            def wall(program):
                start = time.monotonic_ns()  # QEMU를 기동한 시점부터 표준 출력 파이프 EOF까지
                errors = run(program)
                elapsed = (time.monotonic_ns() - start) / 1e6
                self.assertEqual(errors, b"")
                return elapsed

            before, after = calls(previous), calls(current)
            pairs = []
            for index in range(41):
                order = (previous, current) if index % 2 else (current, previous)
                times = {program: wall(program) for program in order}
                pairs.append((times[previous], times[current]))
        old, new = (statistics.median(column) for column in zip(*pairs))
        ratio = statistics.median(b / a for a, b in pairs)
        shown = f"ui-state 이전 {old:.1f} ms, 현재 {new:.1f} ms, 비율 {ratio:.2f}, 시스템 호출 {before} -> {after}"
        print(shown, flush=True)
        self.assertGreater(before, 100, shown)
        self.assertLessEqual(after, before * 1.10, shown)
        self.assertLessEqual(ratio, 1.25, shown)

    def test_killswitch_with_log_lock(self):
        with fixture() as f:
            run = f.root / "data/nemesis/danpung-log/run/lock"
            run.mkdir(parents=True)
            token = f"{os.getpid()} {Path('/proc/self/stat').read_text().rsplit(')',1)[1].split()[19]} {BOOT}\n"
            (run / "owner").write_text(token)
            modules = ("D", "DCore", "DCorectl", "DHealth", "DLogd", "DClimate", "DCarPlay", "DLanes", "DAA")
            for module in modules:
                self.assertEqual(self.invoke(f, ["d-set", module, "off"], True).returncode, 0)
                self.assertEqual(stat.S_IMODE((f.conf / (module + ".off")).stat().st_mode), 0o644)
            self.assertEqual(stat.S_IMODE(f.conf.stat().st_mode), 0o755)
            (f.conf / "dcrash.health").touch()
            self.assertEqual(self.invoke(f, ["d-set", "DHealth", "on"], True).returncode, 0)
            self.assertFalse((f.conf / "DHealth.off").exists())
            self.assertFalse((f.conf / "dcrash.health").exists())
            (f.conf / "D.off.safemode").touch()
            (f.conf / "dcrash.logd").touch()
            self.assertEqual(self.invoke(f, ["d-reset"], True).returncode, 0)
            self.assertEqual(set(files(f.conf)), set())
            self.assertEqual((run / "owner").read_text(), token)

    def test_observed_carplay_mode_matches_session_and_layout(self):
        def session(number=17, event=2, transport=1):
            return ";".join(map(str, ["v1", number, event, transport] + [0] * 16))

        def layout(enabled, themed, number=17, event=2, offer=15):
            return ";".join(map(str, ["v1", number, event, 1] + [0] * 13
                                + [1, offer, enabled, 1, themed, 0]))

        # 실제 CpLayoutDiag의 SETUP 비트. 저장 설정이 다음 연결을 가리킬 때도 현재 세션만 표시한다.
        cases = (
            (session(transport=0), "", "", "", "S0"),
            (session(), layout(0, 0), "", "", "S0"),
            (session(), layout(5, 0), "", "", "S1"),
            (session(), layout(15, 1), "", "", "S2"),
            (session(), layout(15, 1), "0", "", "S0"),
            (session(), layout(15, 1), "", "1", "S0"),
            (session(event=3), layout(15, 1), "", "", "unknown"),
            (session(), layout(15, 1, number=16), "", "", "unknown"),
            (session(), layout(15, 1, event=1), "", "", "unknown"),
            (session(), layout(15, 1, offer=5), "", "", "unknown"),
            (session(), layout(15, 1) + ";USER_SECRET", "", "", "unknown"),
        )
        for native in (False, True):
            with fixture() as f:
                for sess, negotiated, runtime, guard, expected in cases:
                    with self.subTest(native=native, session=sess, layout=negotiated, expected=expected):
                        for key, value in (("cpsess", sess), ("cplayout", negotiated),
                                           ("d.carplay", runtime), ("cpstd.guard", guard)):
                            (f.live / ("sys.danpung." + key)).write_text(value)
                        result = self.invoke(f, ["ui-state"], native)
                        self.assertEqual(result.returncode, 0)
                        self.assertIn(("cp_mode_live=" + expected).encode(), result.stdout.splitlines())
                        self.assertNotIn(b"USER_SECRET", result.stdout)

    def test_carplay_climate_state_belongs_to_the_current_connection(self):
        """실제 기록 순서대로 이번 연결, 연결 종료, 재부팅, DiPO 재시작, 설정 변경을 재생한다."""
        s2, s0 = "2 15 15 1 1 3 1 1 1 1 1 4 3 1\n", "2 15 0 0 0 2 0 2 1 1 0 0 0 0\n"
        fields = ("v gen ka_prof ka_err lp_neg first_end end_err scr_phase scr_exp scr_got scr_err grace_try "
                  "grace_ok grace_fail grace_cancel dt_scr_end_ms dt_rtsp_ms dt_aud_ms dt_scr_ms real_end "
                  "real_end_err bg_td_cnt last_scr_phase last_scr_exp last_scr_got last_scr_err dt_http_ms "
                  "dt_ka3_ms").split()

        def link(gen, end):
            values = [2, gen, 1, 0, 0, 4, 0, 1, 0, 0, -6753, 0, 0, 0, 0, 1, 1, 1, 1, end, 0, 1, 1, 0, 0, 0, 1, -1]
            return "".join(f"{k}={v}\n" for k, v in zip(fields, values))

        def history(*rows, run=7):
            """네이티브 연결 이력. 시작할 때 바로 쓰며 이어지는 동안 종료 시각은 -1이다. 값은 번호, 시작, 종료."""
            body = "3 0 1 2 -1 0 0 0 0 0 0 0 0 -1 782 -1 -1"
            return "".join(f"1 {run} {begin} {end} {int(end > 0)} 2 1 12 2 {gen} {body} {int(end > 0)} -1 0 0 0 0 0 "
                           "782 30144 0 0 0\n" for gen, begin, end in rows)

        def session(event, start=94074, number=1, transport=1):
            return f"v1;{number};{event};{transport};{start};3;0;1;1;1;1;-1;1;1;0;0;1;1;1;4"

        layout = "v1;1;2;1" + ";0" * 13 + ";1;15;15;1;1;0"
        boot, restart = "v1;26484;3;0;30598;30598;3", "v1;95000;3;0;95100;95100;1"
        # 실차 기록의 시각. 네이티브 연결은 DiPO 시작 행보다 0.1~0.7초 먼저 시작한다.
        first, ended = (1, 93367, -1), (1, 93367, 170000)
        # 이름, 세션 속성, 테마 속성, SETUP 파일, 연결 기록, 연결 이력, 이번 부팅 여부, 공조 상태, 관측 모드
        cases = (
            ("connected", session(2), boot, s2, None, history(first), True, "active", "S2"),
            ("ended", session(3), boot, s2, link(1, 1), history(ended), True, "idle", "unknown"),
            ("rebooted", "", boot, s2, link(2, 1), history((2, 105101, 117647)), False, "idle", "unknown"),
            ("rebooted_s0", "", boot, s0, link(2, 2), history((2, 105101, 117647)), False, "idle", "unknown"),
            ("power_cut_during_s0", "", boot, s0, None, history((2, 105101, -1)), False, "idle", "unknown"),
            ("dipo_restarted", session(2), restart, s2, None, history(first), True, "idle", "unknown"),
            ("dipo_restarted_during_s0", "", restart, s0, None, history(first), True, "idle", "unknown"),
            ("settings_off_then_disconnected", session(2), boot, s2, link(1, 1), history(ended), True, "idle", "unknown"),
            ("settings_on_during_connection", "", boot, s0, None, history(first), True, "not_ready", "unknown"),
            # 연결 1은 켠 채 끝났고, 끈 채 연결 2를 시작한 뒤 다시 켰다(0.9.8-r7 실차 기록과 같은 순서).
            ("settings_on_during_second_connection", session(3), boot, s0, None,
             history(ended, (2, 193204, -1)), True, "not_ready", "unknown"),
            ("second_connection_ended", session(3), boot, s0, link(2, 1),
             history(ended, (2, 193204, 220000)), True, "idle", "unknown"),
            # 연결 1 도중에 꺼서 시작 행이 남았다(0.9.8-r4 실차 기록과 같은 순서). 그 행은 연결 2의 것이 아니다.
            ("start_row_of_an_earlier_connection", session(2), boot, s0, None,
             history(ended, (2, 193204, -1)), True, "not_ready", "unknown"),
            # DiPO는 유선도 세고 네이티브는 무선만 세어 번호가 다르다.
            ("wireless_after_wired", session(2, number=2), boot, s2, None, history(first), True, "active", "S2"),
            ("wireless_after_wired_ended", session(2, number=2), boot, s2, link(1, 1), history(ended), True,
             "idle", "unknown"),
            ("wired", session(2, transport=0), boot, s0, link(3, 1), history((3, 60000, 70000)), True, "not_ready", "S0"),
            ("wired_ended", session(3, transport=0), boot, s0, None, "", True, "idle", "unknown"),
        )
        with fixture() as f:
            dipo = f.root / "data/data/com.daudio.app.dipo/files"
            dipo.mkdir(parents=True)
            peer = f.root / "proc/4321"
            peer.mkdir()
            (peer / "cmdline").write_bytes(b"com.daudio.app.dipo\0")
            (dipo / "danpung-cpc.ready").write_text("4321\n")
            (dipo / "danpung-cpc.streams").write_text("2 3 1 1 0 0 0 0 0 0\n")
            (f.conf / "cpclimate.on").touch()
            for key, value in (("persist.danpung.cp.climate", "1"), ("sys.danpung.cpview", "wide"),
                               ("sys.danpung.cplayout", layout)):
                (f.live / key).write_text(value)
            for name, sess, theme, setup, record, log, current, state, mode in cases:
                with self.subTest(name=name):
                    (f.live / "sys.danpung.cpsess").write_text(sess)
                    (f.live / "sys.danpung.cptheme").write_text(theme)
                    number = sess.split(";")[1] if sess else "1"
                    (f.live / "sys.danpung.cplayout").write_text(layout.replace("v1;1;", f"v1;{number};", 1))
                    path = dipo / "danpung-cpc.setup"
                    path.write_text(setup)
                    # The fixture booted 123 s ago. A previous subcase may
                    # have backdated this same inode. Set each timestamp
                    # explicitly, away from both the boot and wall clock.
                    written = time.time() - (60 if current else 3600)
                    os.utime(path, (written, written))
                    for leaf, text in (("danpung-cpc.link", record), ("danpung-cpc.link.history", log)):
                        (dipo / leaf).unlink(missing_ok=True)
                        if text:
                            (dipo / leaf).write_text(text)
                    result = self.invoke(f, ["ui-state"], True)
                    self.assertEqual(result.returncode, 0)
                    rows = dict(r.split("=", 1) for r in result.stdout.decode().splitlines() if "=" in r)
                    self.assertEqual((rows["cp_climate_state"], rows["cp_mode_live"]), (state, mode))
                    result = self.invoke(f, ["sysinfo"], True)
                    self.assertEqual(result.returncode, 0)
                    rows = result.stdout.decode().splitlines()
                    self.assertEqual(sum(r.startswith("cp.link.history.") for r in rows), log.count("\n"))
                    self.assertIn("cp_climate_state=" + state, rows)
                    bits = "en=15 mode=2" if setup == s2 else "en=0 mode=0"
                    self.assertIn(f"cpclimsrc=v1 offer=15 {bits} streams=3 old={int(not current)}", rows)
            # A wall-clock correction can leave a valid-looking setup in the future.
            # It must be rejected independently of pre-boot timestamps.
            path.write_text(s2)
            future = time.time() + 3600
            os.utime(path, (future, future))
            result = self.invoke(f, ["sysinfo"], True)
            self.assertEqual(result.returncode, 0)
            self.assertIn(b"cpclimsrc=v1 offer=15 en=15 mode=2 streams=3 old=1", result.stdout.splitlines())
            for bad in ("2 15 15 1 1 USER_SECRET\n", "2 999 15 1 1 3\n", "2 15 15 7 1 3\n", ""):
                (dipo / "danpung-cpc.setup").write_text(bad)
                output = self.invoke(f, ["sysinfo"], True).stdout
                self.assertNotIn(b"USER_SECRET", output)
                if "USER_SECRET" not in bad:
                    self.assertNotIn(b"cpclimsrc=", output)

    def test_cp_view_is_validated_and_separate_from_negotiated_mode(self):
        with fixture() as f:
            for view in ("compact", "split", "wide", "pending", "", "secret", "split;wide"):
                with self.subTest(view=view):
                    (f.live / "sys.danpung.cpview").write_text(view)
                    result = self.invoke(f, ["ui-state"], True)
                    self.assertEqual(result.returncode, 0)
                    entries = result.stdout.decode().splitlines()
                    actual = [row for row in entries if row.startswith("cp_view=")]
                    self.assertEqual(actual, ["cp_view=" + view] if view in
                                     ("compact", "split", "wide", "pending") else [])
                    self.assertIn("cp_mode_live=unknown", entries)

    def test_post_and_preun_carplay_files(self):
        with fixture() as f:
            # 실제 ELF에서 post·preun 설치/갱신 경로를 재생한다.
            (f.manager.parent/"BUILD").write_text("danpung-0.9.7-r4 wave=097r4\n")
            (f.manager.parent/"bin").mkdir()
            (f.root/"proc/sys/kernel/random/uuid").write_text(BOOT+"\n")
            parent=f.root/"proc"/str(os.getpid())
            parent.mkdir()
            (parent/"cmdline").write_bytes(b"nemesis\0uninstall\0danpung\0")
            (f.root / "data/nemesis/danpung-native").mkdir()
            f.shim("log", "exit 0")
            data = f.root / "data/data"
            dipo = data / "com.daudio.app.dipo/files"
            iap2 = data / "com.tcc.iap2server/files"
            for folder in (dipo, iap2):
                folder.mkdir(parents=True)
            for slot in (0, 1, 2, 3):
                for suffix in ("key", "key.tmp"):
                    (dipo / f"cpc-vs-{slot}.{suffix}").write_text("old")
            self.assertEqual(self.invoke(f,["post"],True,applet="hook").returncode,0)
            self.assertEqual({p.name for p in dipo.glob("cpc-vs-*")}, {"cpc-vs-2.key", "cpc-vs-2.key.tmp"})
            marker = f.conf / "cptheme1.migrated"
            self.assertFalse(marker.exists())
            marker.write_text("v=1\n")  # legacy receipt is preserved
            self.fixed_inputs(f)
            for name in ("d_carplay.loading", "d_carplay.starts.new", "d_carplay.lock", "other"):
                (iap2 / name).touch()
            guard = dipo / "cpstd.guard"
            guard.touch()
            starts = [dipo / name for name in ("danpung-cpc.starts", "danpung-cpc.starts.tmp")]
            stock = dipo / "danpung-cpc.starts.stock"
            for path in (*starts, stock):
                path.write_text("1 2\n")
            for name in ("sys.danpung.d.carplay", "sys.danpung.cpstd.guard"):
                (f.live / name).write_text("1")
            update = self.invoke(f,["preun","--update"],True,applet="hook")
            self.assertEqual(update.returncode, 0)
            self.assertTrue(guard.exists())
            self.assertTrue(starts[0].exists())  # the last connections survive an update
            self.assertTrue((iap2 / "d_carplay.starts.new").exists())
            self.assertEqual(self.invoke(f,["preun"],True,applet="hook").returncode,0)
            self.assertFalse(guard.exists())
            self.assertEqual([path.exists() for path in (*starts, stock)], [False, False, True])
            self.assertEqual(marker.read_text(), "v=1\n")
            self.assertEqual({p.name for p in iap2.iterdir()}, {"other"})
            for name in ("sys.danpung.d.carplay", "sys.danpung.cpstd.guard"):
                self.assertEqual((f.live / name).read_bytes(), b"")

    def test_manager_module_and_job_state(self):
        for native in (False, True):
            with self.subTest(native=native), fixture() as f:
                def state():
                    result = self.invoke(f, ["ui-state"], native)
                    self.assertEqual(result.returncode, 0)
                    return dict(row.split("=", 1) for row in result.stdout.decode().splitlines())

                values = state()
                self.assertEqual((values["d_off"], values["d_fused"]), ("none", "none"))
                self.assertEqual((values["job"], values["job_kind"]), ("none", "-"))
                (f.conf / "D.off.safemode").touch()
                (f.conf / "DClimate.off").symlink_to("missing")
                (f.conf / "dcrash.ctl").write_text(BOOT + " 2\n")
                (f.conf / "dcrash.health").write_text(BOOT + " 10\n")
                (f.conf / "dcrash.logd").write_text(BOOT + " 1\n")
                (f.conf / "dcrash.climate").write_text(BOOT + " 02\n")
                (f.conf / "dcrash.carplay").write_text("old 2\n")
                (f.conf / "dcrash.lanes").write_text(BOOT + " 9 extra\n")
                (f.conf / "dcrash.aa").symlink_to("dcrash.ctl")
                job = f.root / "data/nemesis/danpung-log/run/job.state"
                job.write_text(f"stop running 0 {BOOT}\n")
                values = state()
                self.assertEqual((values["d_off"], values["d_fused"]), ("D,DClimate", "DCorectl,DHealth"))
                self.assertEqual((values["job"], values["job_kind"], values["job_unread"]), ("lost", "stop", "1"))
                job.write_text(f"collect done 7 {BOOT}\n")
                values = state()
                self.assertEqual((values["job"], values["job_kind"], values["job_rc"]), ("done", "collect", "7"))

    def test_lane_state_and_fuses_on_all_four_apps(self):
        observations = []
        for native in (False, True):
            with fixture() as f:
                states = []
                data = f.root / "app-data"
                system = f.root / "system-image"
                f.env.update(DANPUNG_DATA_ROOT=str(data), DANPUNG_SYSTEM_ROOT=str(system))
                library = system / "lib/libDLanes.so"
                library.parent.mkdir(parents=True)

                def check(expected, fused="none"):
                    result = self.invoke(f, ["ui-state"], native)
                    self.assertEqual(result.returncode, 0, result.stdout)
                    rows = result.stdout.splitlines()
                    self.assertEqual([r for r in rows if r.startswith(b"d_fused=")],
                                     [f"d_fused={fused}".encode()])
                    common_off = any((f.conf / flag).exists() for flag in ("D.off", "D.off.safemode"))
                    climate = carplay = "off" if common_off else "absent"
                    aa_present = (system / "lib/libDAA.so").is_file()
                    aa = (
                        "off"
                        if common_off
                        else "absent"
                        if not aa_present
                        else "fused"
                        if "DAA" in fused.split(",")
                        else "ready"
                    )
                    self.assertEqual([r for r in rows if r.startswith(b"d_state=")], [
                        f"d_state=DLanes:{expected},DClimate:{climate},DCarPlay:{carplay},DAA:{aa}".encode()])
                    if native:
                        self.check_maintenance(result)
                    states.append(snapshot(f, result))

                check("absent")
                library.touch()
                check("ready")
                # NEMESIS farm_dir()는 [file.5]를 설치된 소스로 가는 링크로 노출한다.
                installed = f.root / "libDLanes.so"
                library.rename(installed)
                library.symlink_to(installed)
                check("ready")
                installed.unlink()
                check("absent")
                installed.touch()
                for pkg in LANE_PACKAGES:
                    directory = data / pkg / "files"
                    directory.mkdir(parents=True)
                    for name, record in LANE_RECORDS.items():
                        with self.subTest(native=native, package=pkg, marker=name):
                            marker = directory / ("d_lanes." + name)
                            marker.write_text(record)
                            check("fused", "DLanes")
                            marker.write_text(record.replace(BOOT, "old-boot"))
                            check("ready")
                            marker.unlink()
                (directory / "d_lanes.starts").write_text(f"{BOOT} 60000 2\n")
                (directory / "d_lanes.sess_guard").write_text(f"{BOOT} 2 12345\n")
                check("ready")
                (directory / "d_lanes.sess_guard").write_text(f"{BOOT} 1 12345\n")
                (directory / "d_lanes.loading").symlink_to(library)
                library.write_text(LANE_RECORDS["loading"])
                check("ready")
                (directory / "d_lanes.starts").write_text(f"{BOOT} 60000 bogus\n")
                (directory / "d_lanes.sess_guard").write_text(f"{BOOT} 2bad 12345\n")
                check("ready")
                (f.conf / "dcrash.lanes").write_text(f"{BOOT} 2\n")
                check("fused", "DLanes")
                for pkg in LANE_PACKAGES:
                    (data / pkg / "files/d_lanes.starts").write_text(LANE_RECORDS["starts"])
                for name in ("dcrash.health", "dcrash.aa"):
                    (f.conf / name).write_text(f"{BOOT} 2\n")
                for name in ("D.off", "D.off.safemode", "DLanes.off"):
                    (f.conf / name).touch()
                    check("off", "DHealth,DLanes,DAA")
                    (f.conf / name).unlink()
                check("fused", "DHealth,DLanes,DAA")
                # libDAA.so가 없으면 잔류 퓨즈가 있어도 d_state는 absent, 존재하면 fused로 표시한다.
                aa_lib = system / "lib/libDAA.so"
                aa_lib.touch()
                check("fused", "DHealth,DLanes,DAA")
                aa_lib.unlink()
                check("fused", "DHealth,DLanes,DAA")
                observations.append(states)
        self.assertEqual(*observations)

    def test_climate_and_adapter_state_recovery(self):
        observed = []
        for native in (False, True):
            with fixture() as f:
                rows = []
                data, system = f.root / "app-data", f.root / "system-image"
                f.env.update(DANPUNG_DATA_ROOT=str(data), DANPUNG_SYSTEM_ROOT=str(system))
                core = f.manager.parent / "bin/DCore"
                # 셸 경로는 설치 판정용 더미를 ctl로 실행하지 않는다.
                (f.conf / "DCorectl.off").touch()
                core.parent.mkdir()
                core.touch()
                cp_dir = data / LANE_PACKAGES[1] / "files"
                aa_dir = data / LANE_PACKAGES[0] / "files"
                iap_dir = data / LANE_PACKAGES[2] / "files"
                cp_dir.mkdir(parents=True)
                iap_dir.mkdir(parents=True)
                aa_dir.mkdir(parents=True)
                system.joinpath("lib").mkdir(parents=True)
                for module in ("DCarPlay", "DAA"):
                    (system / f"lib/lib{module}.so").touch()

                def check(climate="ready", cp="ready", aa="ready", fused="none"):
                    result = self.invoke(f, ["ui-state"], native)
                    self.assertEqual(result.returncode, 0)
                    parsed = dict(line.split("=", 1) for line in result.stdout.decode().splitlines())
                    self.assertEqual(parsed["d_state"], f"DLanes:absent,DClimate:{climate},DCarPlay:{cp},DAA:{aa}")
                    self.assertEqual(parsed["d_fused"], fused)
                    self.assertEqual(parsed["cpcc_detected"], "16" if climate == "ready" else "64")
                    if native:
                        self.check_maintenance(result)
                    rows.append(snapshot(f, result))

                seed = f.root / "data/data" / LANE_PACKAGES[1] / "files/danpung-cpc.detected"
                seed.parent.mkdir(parents=True)
                scope = f"{PRODUCT}|none|none"
                for cache, mask in ((seed, 64), (f.conf / "d_climate.detected", 16)):
                    cache.write_text(f"v=2\nscope={scope}\ndetected={mask}\n")
                core.unlink()
                check(climate="absent")
                core.touch()
                check()
                for name in ("DCore.off", "DClimate.off"):
                    (f.conf / name).touch()
                    check(climate="off")
                    (f.conf / name).unlink()
                (f.conf / "dcrash.climate").write_text(f"{BOOT} 2\n")
                check(climate="fused", fused="DClimate")
                core.unlink()
                check(climate="absent", fused="DClimate")
                core.touch()
                check(climate="fused", fused="DClimate")
                (f.conf / "dcrash.climate").unlink()
                for suffix, record in LANE_RECORDS.items():
                    cp = cp_dir / f"d_carplay.{suffix}"
                    aa = aa_dir / f"d_aa.{suffix}"
                    wrong_cp = aa_dir / cp.name
                    wrong_aa = cp_dir / aa.name
                    for marker in (wrong_cp, wrong_aa):
                        marker.write_text(record)
                    check()
                    iap_guard = iap_dir / cp.name
                    iap_guard.write_text(record)
                    check(cp="fused", fused="DCarPlay")
                    for marker in (cp, aa):
                        marker.write_text(record)
                    check(cp="fused", aa="fused", fused="DCarPlay,DAA")
                    for module, marker in (("DCarPlay", cp), ("DAA", aa)):
                        result = self.invoke(f, ["d-set", module, "on"], native)
                        self.assertEqual(result.returncode, 0)
                        rows.append(snapshot(f, result))
                        self.assertFalse(marker.exists())
                        if module == "DCarPlay":
                            self.assertFalse(iap_guard.exists())
                            check(aa="fused", fused="DAA")
                    check()
                    for marker in (wrong_cp, wrong_aa):
                        self.assertTrue(marker.exists())
                        marker.unlink()
                observed.append(rows)
        self.assertEqual(*observed)

    def test_lane_recovery_removes_only_owned_files(self):
        for cmd in (["d-set", "DLanes", "on"], ["d-reset"]):
            observations = []
            for native in (False, True):
                with self.subTest(command=cmd, native=native), fixture() as f:
                    data = f.root / "app-data"
                    f.env["DANPUNG_DATA_ROOT"] = str(data)
                    # DCorectl.off로 셸 경로를 강제하되 bin/DCore 존재 시 app-guard-clean 패리티를 대조한다.
                    self.install_dcore_wrapper(f)
                    (f.conf / "DCorectl.off").touch()
                    guards = []
                    keep = []
                    for pkg in LANE_PACKAGES:
                        directory = data / pkg / "files"
                        directory.mkdir(parents=True)
                        for name, record in LANE_RECORDS.items():
                            for suffix in ("", ".tmp", ".new"):
                                marker = directory / ("d_lanes." + name + suffix)
                                marker.write_text(record)
                                guards.append(marker)
                        keep.extend((directory / "d_lanes.lock", directory / "d_lanes.starts.prev"))
                    keep.append(data / "other.app/files/d_lanes.loading")
                    keep[-1].parent.mkdir(parents=True)
                    for marker in keep:
                        marker.write_bytes(b"keep")
                    (f.conf / "DLanes.off").touch()
                    (f.conf / "dcrash.lanes").write_text(f"{BOOT} 2\n")
                    target = guards[-1]
                    target.unlink()
                    target.symlink_to(keep[0])
                    refused = self.invoke(f, cmd, native)
                    self.assertEqual(refused.returncode, 1, refused.stdout)
                    self.assertTrue(target.is_symlink())
                    self.assertTrue(all(p.is_file() for p in guards))
                    self.assertTrue((f.conf / "DLanes.off").exists())
                    self.assertTrue((f.conf / "dcrash.lanes").exists())
                    before = snapshot(f, refused)
                    target.unlink()
                    target.write_bytes(b"retry")
                    result = self.invoke(f, cmd, native)
                    self.assertEqual(result.returncode, 0, result.stdout)
                    self.assertFalse(any(p.exists() for p in guards))
                    for p in keep:
                        self.assertEqual(p.read_bytes(), b"keep")
                    self.assertFalse((f.conf / "dcrash.lanes").exists())
                    self.assertFalse((f.conf / "DLanes.off").exists())
                    observations.append((before, snapshot(f, result), files(f.conf)))
            self.assertEqual(*observations)

        # bin/DCore 미설치 및 0바이트 더미 순수 mksh 폴백에서는 .tmp/.new를 절대 삭제하지 않는다.
        for dummy_core in (False, True):
            with self.subTest(pure_mksh_dummy_core=dummy_core), fixture() as f:
                data = f.root / "app-data"
                f.env["DANPUNG_DATA_ROOT"] = str(data)
                if dummy_core:
                    (f.conf / "DCorectl.off").touch()
                    core = f.manager.parent / "bin/DCore"
                    core.parent.mkdir(parents=True, exist_ok=True)
                    core.touch()
                committed, temp_files = [], []
                for pkg in LANE_PACKAGES:
                    directory = data / pkg / "files"
                    directory.mkdir(parents=True)
                    for name, record in LANE_RECORDS.items():
                        for suffix in ("", ".tmp", ".new"):
                            marker = directory / ("d_lanes." + name + suffix)
                            marker.write_text(record)
                            (temp_files if suffix else committed).append(marker)
                (f.conf / "DLanes.off").touch()
                (f.conf / "dcrash.lanes").write_text(f"{BOOT} 2\n")
                result = self.invoke(f, ["d-set", "DLanes", "on"], False)
                self.assertEqual((result.returncode, result.stdout), (0, b""))
                self.assertFalse(any(p.exists() for p in committed))
                self.assertTrue(all(p.is_file() for p in temp_files))
                self.assertFalse((f.conf / "DLanes.off").exists())
                self.assertFalse((f.conf / "dcrash.lanes").exists())

    def test_d_set_d_on_clears_four_app_lanes_no_creat_and_lock_guard_parity(self):
        observations = []
        for native in (False, True):
            with self.subTest(native=native), fixture() as f:
                data = f.root / "app-data"
                f.env["DANPUNG_DATA_ROOT"] = str(data)
                self.install_dcore_wrapper(f)
                (f.conf / "DCorectl.off").touch()
                guards = []
                locks = []
                keep = []
                for idx, pkg in enumerate(LANE_PACKAGES):
                    directory = data / pkg / "files"
                    directory.mkdir(parents=True)
                    for name, record in LANE_RECORDS.items():
                        for suffix in ("", ".tmp", ".new"):
                            marker = directory / ("d_lanes." + name + suffix)
                            marker.write_text(record)
                            guards.append(marker)
                    prev = directory / "d_lanes.starts.prev"
                    prev.write_bytes(b"keep")
                    keep.append(prev)
                    # 마지막 앱은 d_lanes.lock이 없는 상태로 두어 O_CREAT 미생성 계약을 검증한다.
                    if idx < len(LANE_PACKAGES) - 1:
                        lock = directory / "d_lanes.lock"
                        lock.write_bytes(b"keep")
                        locks.append((lock, lock.stat().st_ino))
                missing_lock = data / LANE_PACKAGES[-1] / "files/d_lanes.lock"
                other = data / "other.app/files/d_lanes.loading"
                other.parent.mkdir(parents=True)
                other.write_bytes(b"keep")
                keep.append(other)
                (f.conf / "D.off").touch()
                (f.conf / "D.off.safemode").touch()
                (f.conf / "DHealth.off").touch()
                (f.conf / "dcrash.lanes").write_text(f"{BOOT} 2\n")

                # 심볼릭 링크 d_lanes.lock 거절 및 원자성(어느 앱 파일도 삭제 금지) 대조.
                missing_lock.symlink_to(keep[0])
                refused_link = self.invoke(f, ["d-set", "D", "on"], native)
                self.assertEqual(refused_link.returncode, 1, refused_link.stdout)
                self.assertTrue(missing_lock.is_symlink())
                self.assertTrue(all(p.is_file() for p in guards))
                self.assertTrue((f.conf / "D.off").is_file())
                self.assertTrue((f.conf / "D.off.safemode").is_file())
                self.assertTrue((f.conf / "dcrash.lanes").is_file())
                missing_lock.unlink()

                # 디렉터리 d_lanes.lock 거절 및 원자성 대조.
                missing_lock.mkdir()
                refused_dir = self.invoke(f, ["d-set", "D", "on"], native)
                self.assertEqual(refused_dir.returncode, 1, refused_dir.stdout)
                self.assertTrue(missing_lock.is_dir())
                self.assertTrue(all(p.is_file() for p in guards))
                missing_lock.rmdir()

                # FIFO 타깃 거절 및 원자성 대조.
                fifo_target = guards[0]
                fifo_target.unlink()
                os.mkfifo(fifo_target)
                refused_fifo = self.invoke(f, ["d-set", "D", "on"], native)
                self.assertEqual(refused_fifo.returncode, 1, refused_fifo.stdout)
                self.assertTrue(stat.S_ISFIFO(fifo_target.stat().st_mode))
                self.assertTrue(all(p.is_file() for p in guards[1:]))
                fifo_target.unlink()
                fifo_target.write_text(LANE_RECORDS["loading"])

                # 잠금을 보유한 세 앱의 전체 기록과 나머지 앱의 완성본을 정리한다.
                result = self.invoke(f, ["d-set", "D", "on"], native)
                self.assertEqual((result.returncode, result.stdout), (0, b""))
                for marker in guards:
                    unlocked_tmp = marker.parent == missing_lock.parent and marker.suffix in (".tmp", ".new")
                    self.assertEqual(marker.exists(), unlocked_tmp, marker)
                for lock, before_ino in locks:
                    self.assertEqual(lock.stat().st_ino, before_ino)
                    self.assertEqual(lock.read_bytes(), b"keep")
                self.assertFalse(missing_lock.exists() or missing_lock.is_symlink())
                for p in keep:
                    self.assertEqual(p.read_bytes(), b"keep")
                self.assertFalse((f.conf / "D.off").exists())
                self.assertFalse((f.conf / "D.off.safemode").exists())
                self.assertFalse((f.conf / "dcrash.lanes").exists())
                self.assertTrue((f.conf / "DHealth.off").is_file())

                # 잠금 없는 임시 파일을 보존한 채 재시도해도 성공한다.
                repeat = self.invoke(f, ["d-set", "D", "on"], native)
                self.assertEqual((repeat.returncode, repeat.stdout), (0, b""))
                observations.append((
                    snapshot(f, refused_link),
                    snapshot(f, refused_dir),
                    snapshot(f, refused_fifo),
                    snapshot(f, result),
                    snapshot(f, repeat),
                    files(f.conf),
                ))
        self.assertEqual(*observations)

    def test_native_d_lanes_lock_posix_fcntl_serialization_and_no_creat(self):
        holder_code = (
            "import fcntl, sys\n"
            "with open(sys.argv[1], 'r+b') as fp:\n"
            "    fcntl.lockf(fp.fileno(), fcntl.LOCK_EX)\n"
            "    print('LOCKED', flush=True)\n"
            "    sys.stdin.readline()\n"
        )
        for native in (False, True):
            for args in (["d-set", "DLanes", "on"], ["d-set", "D", "on"]):
                with self.subTest(native=native, args=args), fixture() as f:
                    data = f.root / "app-data"
                    f.env["DANPUNG_DATA_ROOT"] = str(data)
                    if not native:
                        self.install_dcore_wrapper(f)
                        (f.conf / "DCorectl.off").touch()
                    app0 = data / LANE_PACKAGES[0] / "files"
                    app1 = data / LANE_PACKAGES[1] / "files"
                    app0.mkdir(parents=True)
                    app1.mkdir(parents=True)
                    lock0 = app0 / "d_lanes.lock"
                    lock0.write_bytes(b"keep")
                    ino0 = lock0.stat().st_ino
                    lock1 = app1 / "d_lanes.lock"
                    target0 = app0 / "d_lanes.starts"
                    target0_tmp = app0 / "d_lanes.starts.tmp"
                    target1 = app1 / "d_lanes.loading"
                    for p in (target0, target0_tmp, target1):
                        p.write_text(LANE_RECORDS["loading"])

                    with subprocess.Popen(
                        [sys.executable, "-I", "-B", "-c", holder_code, str(lock0)],
                        stdin=subprocess.PIPE,
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                    ) as holder:
                        try:
                            self.assertEqual(holder.stdout.readline(), b"LOCKED\n")
                            cmd = (
                                [*self.arm, "ctl", *args]
                                if native
                                else [f.mksh, f.manager / "control.sh", *args]
                            )
                            if native and os.geteuid() != 0:
                                cmd = ["unshare", "-Ur", *cmd]
                            with subprocess.Popen(
                                cmd, env=f.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE
                            ) as waiter:
                                try:
                                    with self.assertRaises(subprocess.TimeoutExpired):
                                        waiter.communicate(timeout=0.25)
                                    self.assertTrue(target0.is_file())
                                    self.assertTrue(target0_tmp.is_file())
                                    holder.communicate(input=b"release\n", timeout=3)
                                    self.assertEqual(holder.returncode, 0)
                                    out, err = waiter.communicate(timeout=5)
                                    self.assertEqual((waiter.returncode, out, err), (0, b"", b""))
                                finally:
                                    if waiter.poll() is None:
                                        waiter.kill()
                        finally:
                            if holder.poll() is None:
                                holder.kill()
                    self.assertFalse(target0.exists())
                    self.assertFalse(target0_tmp.exists())
                    self.assertFalse(target1.exists())
                    self.assertEqual(lock0.stat().st_ino, ino0)
                    self.assertEqual(lock0.read_bytes(), b"keep")
                    self.assertFalse(lock1.exists() or lock1.is_symlink())

    def test_busy_app_lock_refuses_without_partial_delete_parity(self):
        holder_code = (
            "import fcntl, sys\n"
            "with open(sys.argv[1], 'r+b') as fp:\n"
            "    fcntl.lockf(fp.fileno(), fcntl.LOCK_EX)\n"
            "    print('LOCKED', flush=True)\n"
            "    sys.stdin.readline()\n"
        )
        refusal = "거부: D 모듈 설정을 변경할 수 없습니다.\n".encode("utf-8")
        for args in (["d-set", "DLanes", "on"], ["d-set", "D", "on"], ["d-reset"]):
            observations = []
            for native, has_helper in ((False, False), (False, True), (True, True)):
                with self.subTest(args=args, native=native, helper=has_helper), fixture() as f:
                    data = f.root / "app-data"
                    f.env["DANPUNG_DATA_ROOT"] = str(data)
                    if has_helper:
                        self.install_dcore_wrapper(f)
                    (f.conf / "DCorectl.off").touch()
                    (f.conf / "D.off").touch()
                    (f.conf / "DLanes.off").touch()
                    (f.conf / "dcrash.lanes").write_text(f"{BOOT} 2\n")
                    app0 = data / LANE_PACKAGES[0] / "files"
                    app1 = data / LANE_PACKAGES[1] / "files"
                    app0.mkdir(parents=True)
                    app1.mkdir(parents=True)
                    lock0 = app0 / "d_lanes.lock"
                    lock1 = app1 / "d_lanes.lock"
                    lock0.write_bytes(b"keep0")
                    lock1.write_bytes(b"keep1")
                    ino1 = lock1.stat().st_ino
                    files_to_keep = [
                        app0 / "d_lanes.loading",
                        app0 / "d_lanes.loading.tmp",
                        app1 / "d_lanes.starts",
                        app1 / "d_lanes.starts.new",
                    ]
                    for p in files_to_keep:
                        p.write_text(LANE_RECORDS["loading"])

                    with subprocess.Popen(
                        [sys.executable, "-I", "-B", "-c", holder_code, str(lock1)],
                        stdin=subprocess.PIPE,
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                    ) as holder:
                        try:
                            self.assertEqual(holder.stdout.readline(), b"LOCKED\n")
                            result = self.invoke(f, args, native)
                        finally:
                            holder.communicate(input=b"release\n", timeout=3)
                    self.assertEqual((result.returncode, result.stdout), (1, refusal))
                    for p in files_to_keep:
                        self.assertTrue(p.is_file(), f"busy must preserve {p}")
                    self.assertEqual(lock1.stat().st_ino, ino1)
                    self.assertTrue((f.conf / "D.off").is_file())
                    self.assertTrue((f.conf / "DLanes.off").is_file())
                    self.assertTrue((f.conf / "dcrash.lanes").is_file())
                    observations.append((snapshot(f, result), files(f.conf)))
            self.assertEqual(observations, [observations[0]] * len(observations))

    def test_selftest_banner_ok(self):
        result = subprocess.run([*self.arm, "selftest"], capture_output=True, timeout=15)
        self.assertEqual((result.returncode, result.stdout, result.stderr), (0, b"DCore selftest ok\n", b""))

    def test_module_control_preflights_all_targets(self):
        for native in (False, True):
            with self.subTest(native=native), fixture() as f:
                (f.conf / "DCore.off").touch()
                (f.conf / "dcrash.ctl").touch()
                (f.conf / "DHealth.off").symlink_to("absent")
                for args in (["d-set", "DHealth", "off"], ["d-reset"]):
                    result = self.invoke(f, args, native)
                    self.assertEqual(result.returncode, 1, result.stdout)
                    self.assertTrue((f.conf / "DHealth.off").is_symlink())
                    self.assertTrue((f.conf / "DCore.off").is_file())
                    self.assertTrue((f.conf / "dcrash.ctl").is_file())
                (f.conf / "DHealth.off").unlink()
                (f.conf / "dcrash.HEALTH").touch()
                (f.conf / "dcrash.DHealth").touch()
                (f.conf / "dcrash.health").touch()
                self.assertEqual(self.invoke(f, ["d-set", "DHealth", "on"], native).returncode, 0)
                self.assertTrue((f.conf / "dcrash.HEALTH").is_file())
                self.assertFalse((f.conf / "dcrash.DHealth").exists())
                self.assertFalse((f.conf / "dcrash.health").exists())

    @staticmethod
    def _install_mock_nemesis(f, status_text, calls_log=None, restart_rc=0):
        nemesis = f.root / "system/xbin/nemesis"
        nemesis.parent.mkdir(parents=True, exist_ok=True)
        log_stmt = f'echo "$*" >> {shlex.quote(str(calls_log))}\n' if calls_log else ""
        nemesis.write_text(
            "#!/bin/sh\n"
            + log_stmt
            + 'if [ "$1:$2" = "livepatch:status" ]; then\n'
            + f"    printf '%s' {shlex.quote(status_text)}\n"
            + "    exit 0\n"
            + "fi\n"
            + f"exit {restart_rc}\n",
            encoding="utf-8",
        )
        nemesis.chmod(0o755)
        common = f.manager / "common.sh"
        common.write_text(
            common.read_text(encoding="utf-8").replace(
                "LL_NEMESIS=/system/xbin/nemesis", f"LL_NEMESIS={nemesis}"
            ),
            encoding="utf-8",
        )

    def test_post_error_codes_all_15_parity(self):
        added = (
            "control_path", "safemode", "build", "wave",
            "settings_lib", "control_mode", "d_flags", "d_flags_busy",
        )

        def prepare(f):
            queue = f.root / "data/nemesis/queue"
            queue.mkdir(parents=True, exist_ok=True)
            for idx, code in enumerate(added, start=1):
                seq = f"{idx:08d}"
                (queue / f"{seq}.job").write_text(
                    "state=failed\naction=install\nid=danpung\nrc=1\nunclean=0\n",
                    encoding="utf-8",
                )
                (queue / f"{seq}.out").write_text(f"danpung.post.error={code}\n", encoding="utf-8")

        self.compare(["livepatch-status"], prepare)
        with fixture() as f:
            prepare(f)
            out = self.invoke(f, ["livepatch-status"], False).stdout.decode("utf-8")
            for idx, code in enumerate(added, start=1):
                self.assertIn(
                    f"nemesis.queue.{idx:08d}=state=failed action=install id=danpung rc=1 unclean=0 step=post.sh error={code}",
                    out,
                )

    def test_cc_layout_repairs_0700_control_dir_parity(self):
        for layout in ("1", "7"):
            with self.subTest(layout=layout):
                states = []
                for native in (False, True):
                    with fixture() as f:
                        if layout == "1":
                            (f.conf / "cc.layout").write_text("7\n", encoding="utf-8")
                        f.conf.chmod(0o700)
                        result = self.invoke(f, ["cc-layout", layout], native)
                        mode = stat.S_IMODE(f.conf.stat().st_mode)
                        self.assertEqual(mode, 0o755, (native, layout))
                        states.append((snapshot(f, result), files(f.conf), mode))
                self.assertEqual(states[0], states[1], layout)

    def test_d_control_safemode_refusal_recovery_and_symlink_parity(self):
        safe_refusal = "거부: 안전 모드가 켜져 있어 전체 복구를 실행할 수 없습니다.\n".encode("utf-8")
        err_refusal = "거부: D 모듈 설정을 변경할 수 없습니다.\n".encode("utf-8")

        for status_text in ("safe=1\n", "wrapper=0 safe=1\n", "safe=1\nignored safe=0\n"):
            for args in (["d-reset"], ["d-set", "D", "on"]):
                with self.subTest(mode="safe1", status=status_text.strip(), args=args):
                    states = []
                    for native in (False, True):
                        with fixture() as f:
                            calls_log = f.root / "nemesis.calls"
                            self._install_mock_nemesis(f, status_text, calls_log=calls_log)
                            (f.conf / "D.off.safemode").write_text("v=1 reason=safemode\n", encoding="utf-8")
                            (f.conf / "DHealth.off").touch()
                            (f.conf / "dcrash.health").touch()
                            (f.live / "sys.danpung.doff_cleared").write_text("1", encoding="utf-8")
                            result = self.invoke(f, args, native)
                            self.assertEqual((result.returncode, result.stdout), (1, safe_refusal))
                            self.assertTrue((f.conf / "D.off.safemode").is_file())
                            self.assertTrue((f.conf / "DHealth.off").is_file())
                            self.assertEqual((f.live / "sys.danpung.doff_cleared").read_text(), "1")
                            restarts = [
                                line for line in (calls_log.read_text().splitlines() if calls_log.exists() else [])
                                if line.startswith("service ")
                            ]
                            self.assertEqual(restarts, [])
                            states.append((snapshot(f, result), files(f.conf), restarts))
                    self.assertEqual(states[0], states[1])

        for status_text in ("wrapper=1 safe=0\n", "no-status\nsafe=1\n"):
            for args in (["d-reset"], ["d-set", "D", "on"]):
                with self.subTest(mode="safe0", status=status_text.strip(), args=args):
                    states = []
                    for native in (False, True):
                        with fixture() as f:
                            calls_log = f.root / "nemesis.calls"
                            self._install_mock_nemesis(f, status_text, calls_log=calls_log)
                            (f.conf / "D.off.safemode").write_text("v=1 reason=safemode\n", encoding="utf-8")
                            (f.conf / "dcrash.health").touch()
                            (f.live / "sys.danpung.doff_cleared").write_text("1", encoding="utf-8")
                            result = self.invoke(f, args, native)
                            self.assertEqual((result.returncode, result.stdout), (0, b""))
                            self.assertFalse((f.conf / "D.off.safemode").exists())
                            self.assertFalse((f.conf / "dcrash.health").exists())
                            self.assertEqual((f.live / "sys.danpung.doff_cleared").read_text(), "")
                            restarts = [
                                line for line in (calls_log.read_text().splitlines() if calls_log.exists() else [])
                                if line.startswith("service ")
                            ]
                            self.assertEqual(restarts, ["service restart danpung/dp-native-health",
                                                        "service restart danpung/dp-climate"])
                            states.append((snapshot(f, result), files(f.conf), restarts))
                    self.assertEqual(states[0], states[1])

        for args, bad_name in (
            (["d-set", "DHealth", "off"], "DHealth.off"),
            (["d-reset"], "DHealth.off"),
            (["d-set", "D", "on"], "D.off.safemode"),
        ):
            with self.subTest(mode="symlink", args=args, bad=bad_name):
                states = []
                for native in (False, True):
                    with fixture() as f:
                        self._install_mock_nemesis(f, "wrapper=1 safe=0\n")
                        (f.conf / "DCore.off").touch()
                        (f.conf / bad_name).symlink_to("absent")
                        result = self.invoke(f, args, native)
                        self.assertEqual((result.returncode, result.stdout), (1, err_refusal))
                        self.assertTrue((f.conf / bad_name).is_symlink())
                        self.assertTrue((f.conf / "DCore.off").is_file())
                        states.append((snapshot(f, result), files(f.conf)))
                self.assertEqual(states[0], states[1])

    def test_d_control_health_restart_parity(self):
        cases = (
            ("dhealth_off", (), ["d-set", "DHealth", "off"], True),
            ("dhealth_off_noop", ("DHealth.off",), ["d-set", "DHealth", "off"], False),
            ("dhealth_on_from_off", ("DHealth.off",), ["d-set", "DHealth", "on"], True),
            ("dhealth_on_from_fuse", ("dcrash.health",), ["d-set", "DHealth", "on"], True),
            ("dhealth_on_noop", (), ["d-set", "DHealth", "on"], False),
            ("d_off", (), ["d-set", "D", "off"], True),
            ("d_on", ("D.off",), ["d-set", "D", "on"], True),
            ("d_reset_from_off", ("DHealth.off",), ["d-reset"], True),
            ("d_reset_noop", (), ["d-reset"], False),
            ("dcore_off", (), ["d-set", "DCore", "off"], True),
            ("dcore_on", ("DCore.off",), ["d-set", "DCore", "on"], True),
            ("dclimate_off", (), ["d-set", "DClimate", "off"], False),
            ("dclimate_on_from_fuse", ("dcrash.climate",), ["d-set", "DClimate", "on"], False),
            ("dclimate_off_masked", ("DCore.off",), ["d-set", "DClimate", "off"], False),
            ("d_reset_climate_fuse", ("dcrash.climate",), ["d-reset"], False),
            ("dlanes_off_no_restart", (), ["d-set", "DLanes", "off"], False),
            ("dlanes_on_no_restart", ("DLanes.off",), ["d-set", "DLanes", "on"], False),
        )
        for label, pre_files, args, expect_restart in cases:
            with self.subTest(case=label):
                states = []
                for native in (False, True):
                    with fixture() as f:
                        calls_log = f.root / "nemesis.calls"
                        # restart_rc=1 verifies non-zero nemesis restart exit still yields rc=0 and empty stdout.
                        self._install_mock_nemesis(f, "wrapper=1 safe=0\n", calls_log=calls_log, restart_rc=1)
                        for name in pre_files:
                            (f.conf / name).touch()
                        result = self.invoke(f, args, native)
                        self.assertEqual((result.returncode, result.stdout), (0, b""))
                        restarts = [
                            line for line in (calls_log.read_text().splitlines() if calls_log.exists() else [])
                            if line.startswith("service ")
                        ]
                        expected = ["service restart danpung/dp-native-health"] if expect_restart else []
                        if label in ("d_off", "d_on", "dcore_off", "dcore_on", "dclimate_off",
                                     "dclimate_on_from_fuse", "d_reset_climate_fuse"):
                            expected.append("service restart danpung/dp-climate")
                        self.assertEqual(restarts, expected, (label, native))
                        states.append((snapshot(f, result), files(f.conf), restarts))
                self.assertEqual(states[0], states[1], label)

    def test_ui_state_rejects_symlinks_to_regular_files_parity(self):
        def prepare(f):
            target = f.root / "symlink-regular-target"
            target.write_text("on\n", encoding="utf-8")
            for name in ("cptheme.on", "cpclimate.on", "aaraw.on", "settings.conf"):
                (f.conf / name).symlink_to(target)

        self.compare(["ui-state"], prepare)
        with fixture() as f:
            prepare(f)
            result = self.invoke(f, ["ui-state"], False)
            self.assertEqual(result.returncode, 0)
            values = dict(row.split("=", 1) for row in result.stdout.decode("utf-8").splitlines())
            self.assertEqual(values["cp_theme_gate"], "off")
            self.assertEqual(values["cp_climate_gate"], "off")
            self.assertEqual(values["raw_log"], "off")
            self.assertEqual(values["conf"], "absent")

    def test_fixed_inputs_reject_links_before_any_setting_write(self):
        for gate in ("aa_version", "cpclimate.on", "cptheme.on"):
            with self.subTest(gate=gate), fixture() as f:
                self.assertEqual(self.invoke(f, ["defaults"], True).returncode, 0)
                self.fixed_inputs(f)
                outside = f.root / "other"
                outside.write_bytes(b"6.1\n")
                slot = f.conf / gate
                slot.unlink()
                slot.symlink_to(outside)
                saved = (f.conf / "settings.conf").read_bytes()
                before = {p.name: p.read_bytes() for p in f.disk.iterdir()}
                for cmd in (["set", "aa_dpi", "160"], ["defaults"]):
                    self.assertNotEqual(self.invoke(f, cmd, True).returncode, 0)
                    self.assertTrue(slot.is_symlink(), "rollback must not remove an unowned entry")
                    self.assertEqual(outside.read_bytes(), b"6.1\n")
                    self.assertEqual((f.conf / "settings.conf").read_bytes(), saved)
                    self.assertEqual({p.name: p.read_bytes() for p in f.disk.iterdir()}, before)
                    self.assertFalse((f.conf / "settings.txn").exists())

    def test_native_module_reset_waits_for_shell_settings_lock(self):
        with fixture() as f:
            flag = f.conf / "DHealth.off"
            flag.touch()
            script = '. "$1"; ls_settings_lock 0 || exit 2; echo ready; read -r release; ls_settings_unlock'
            with subprocess.Popen([f.mksh, "-c", script, "lock-holder", f.manager / "settings.sh"],
                                  env=f.env, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as holder:
                try:
                    self.assertEqual(holder.stdout.readline(), b"ready\n")
                    cmd = [*self.arm, "ctl", "d-reset"]
                    if os.geteuid() != 0:
                        cmd = ["unshare", "-Ur", *cmd]
                    with subprocess.Popen(cmd, env=f.env, stdout=subprocess.PIPE, stderr=subprocess.PIPE) as waiter:
                        try:
                            with self.assertRaises(subprocess.TimeoutExpired):
                                waiter.communicate(timeout=.2)
                            self.assertTrue(flag.is_file())
                            holder.communicate(input=b"release\n", timeout=3)
                            self.assertEqual(waiter.communicate(timeout=5), (b"", b""))
                            self.assertEqual(waiter.returncode, 0)
                            self.assertFalse(flag.exists())
                        finally:
                            if waiter.poll() is None:
                                waiter.kill()
                finally:
                    if holder.poll() is None:
                        holder.kill()

    def test_stop_pipe_eof_and_completion(self):
        with fixture() as f:
            run = f.root / "data/nemesis/danpung-log/run"
            run.mkdir(parents=True)
            with subprocess.Popen(["sleep", "30"]) as reader:
                try:
                    ticks = Path(f"/proc/{reader.pid}/stat").read_text().rsplit(")", 1)[1].split()[19]
                    (run / "filter.pid").write_text(f"{reader.pid} {ticks} {BOOT}\n")
                    start = time.monotonic()
                    res = self.invoke(f, ["stop"], True)
                    elapsed = time.monotonic() - start
                    self.assertEqual(res.returncode, 0)
                    self.assertIn(b"job=started\n", res.stdout)
                    self.assertIn(b"job_kind=stop\n", res.stdout)
                    self.assertLessEqual(elapsed, .070, f"ARM QEMU stdio EOF {elapsed:.3f}s")
                    self.assertIn(b"stop running ", (run / "job.state").read_bytes())
                    self.assertFalse((run / "stop.done").exists())
                    self.assertIsNone(reader.poll())
                finally:
                    reader.terminate()
            deadline = start + 15
            while time.monotonic() < deadline and not list(run.glob("*.done")):
                time.sleep(.02)
            self.assertTrue(list(run.glob("*.done")))
            self.assertIn(b"stop done 0 ", (run / "job.state").read_bytes())

    def test_collect_trace_repeated_worker_and_commit_receipt_failure(self):
        h = storage.StorageExportTest("test_recording_off_export_repeat_and_partial_segment")
        h.binary = self.arm[1]
        self.addCleanup(h.doCleanups)
        h.setUp()
        self.addCleanup(h.tearDown)
        h.mounts.write_text("fixture /storage/usb0 texfat rw 0 0\n")
        h.mountinfo.write_text("12 1 8:9 / /storage/usb0 rw,private-label - texfat /dev/block/private-serial rw\n")
        device = h.root / "sys/devices/usb1/1-1"
        disk = device / "block/sda"
        partition = disk / "sda1"
        partition.mkdir(parents=True)
        (partition / "partition").write_text("1")
        (device / "idVendor").write_text("private-vendor")
        (device / "speed").write_text("480")
        devlink = h.root / "sys/dev/block/8:9"
        devlink.parent.mkdir(parents=True)
        devlink.symlink_to(partition)
        (disk / "stat").write_text("10 0 0 0 20 0 30 0 0 40 50\n")
        h.executable(h.commands / "df",
                     f"echo '12 0 0 0 25 0 38 0 0 47 69' > {shlex.quote(str(disk / 'stat'))}\n"
                     "echo '/data 512M 320M 192M 4096'")
        h.executable(h.commands / "netcfg", "echo private-ssid >&2\nexit 23")
        exe = h.root / "system/xbin/nemesis"
        exe.parent.mkdir(parents=True)
        target = "/system/app/HKMC_DiPO.odex"
        h.executable(exe, f'case "$1" in version) echo 1.17.4;; livepatch) '
                     f'echo "wrapper=1 safe=0"; echo "{target} farmed";; esac')
        patch_dir = h.nemesis / "livepatch"
        odex = b"dey\n035\0fixture"
        digest = hashlib.md5(odex).hexdigest()
        for dest in (h.root / target[1:], patch_dir / "out" / target[1:]):
            dest.parent.mkdir(parents=True)
            dest.write_bytes(odex)
        h.executable(h.commands / "md5", 'exec md5sum "$@"')
        # NEMESIS uses LP_OUT + target in column two, including farmed rows.
        (patch_dir / "table").write_text(f"{target} /data/nemesis/livepatch/out{target} {digest} {digest}\n")
        (h.bin / "livepatch-targets.txt").write_text(f"farmed {target} -\n")
        for package in ("danpung", "korea.projection"):
            pkg_status = patch_dir / "pkg" / package / "status"
            pkg_status.parent.mkdir(parents=True)
            pkg_status.write_text(f"{target}\tactive\n")
        spool = h.nemesis / "danpung-log/spool/c000001"
        spool.mkdir(parents=True)
        source = spool / "aa.log"
        source.write_bytes(b"saved fixture\n")
        first = h.collect(1)
        report = (first / "REPORT.txt").read_text()
        trace = (first / "collect-trace.txt").read_text()
        self.assertIn("RESULT=OK\n", report)
        self.assertIn("verification_scope=prepared_members\n", report)
        self.assertNotIn("reverify=", report)
        self.assertIn("USB_MOUNT fstype=texfat mount_opts=rw\n", report)
        member = next(line for line in trace.splitlines() if "rel=spool/c000001/aa.log " in (line + " "))
        fields = dict(field.split("=", 1) for field in member.split() if "=" in field)
        self.assertEqual(int(fields["in_b"]), len(b"saved fixture\n"))
        self.assertEqual(int(fields["out_b"]), len((first / "spool/c000001/aa.log").read_bytes()))
        for key in ("read_ms", "sanitize_ms", "total_ms"):
            self.assertGreaterEqual(int(fields[key]), 0)
        for label, rc in (("netcfg", 23), ("date", 0), ("lp_status", 0),
                          ("integrity_md5", 0), ("df_data", 0), ("nemesis_ver", 0)):
            self.assertRegex(trace, rf"(?m)^SYSINFO cmd={label} wall_ms=[0-9]+ rc={rc}$")
        for forbidden in ("private-label", "private-serial", "private-ssid", "private-vendor", str(h.root), target):
            self.assertNotIn(forbidden, trace + report)
        self.assertIn("shared=1 peers=korea.projection", (first / "sysinfo.txt").read_text())
        saved = h.run / "last-collect-trace.txt"
        internal = saved.read_text()
        self.assertTrue(internal.startswith(trace))
        self.assertIn("USB_BLOCK_IO ios_r=2 ios_w=5 sectors_w=8 io_ticks_ms=7 wait_ms=19 speed_mbps=480",
                      internal + report)
        self.assertEqual(stat.S_IMODE(saved.stat().st_mode), 0o600)
        archive = h.archive_path(1).read_bytes()
        byte_count = len(archive)
        digest = hashlib.sha256(archive).hexdigest()
        archive_row = f"ARCHIVE bytes={byte_count} sha256={digest} reverify=cold name=DANPUNG-LOG-1.zip"
        self.assertIn(archive_row, internal.splitlines())
        state = (h.run / "job.state").read_text().splitlines()
        self.assertIn(archive_row, state)
        ui_ready = next(line for line in internal.splitlines() if line.startswith("STEP name=ui-ready "))
        self.assertIn(ui_ready, state)
        for step in ("tap", "barrier", "seal", "prepare", "first-create", "write", "fsync", "readback",
                     "rename", "parent-barrier", "ui-ready"):
            self.assertRegex(internal, rf"(?m)^STEP name={step} wall_ms=[0-9]+ since_tap_ms=[0-9]+$")
        for step in ("first-create", "write", "fsync", "readback", "rename", "parent-barrier", "ui-ready"):
            self.assertNotIn(f"STEP name={step} ", trace)
        self.assertNotIn(digest, trace + report)
        self.assertTrue((h.run / "last-collect-commit.txt").is_file())
        self.assertFalse(source.exists())
        second = h.collect(2)
        sysinfo = (second / "sysinfo.txt").read_text().splitlines()
        worker = next(r.removeprefix("WORKER ") for r in internal.splitlines() if r.startswith("WORKER "))
        self.assertIn(f"last_collect_worker={worker}", sysinfo)
        self.assertRegex(internal, r"(?m)^WORKER worker_done=1 elapsed_ms=[0-9]+ rc=0$")
        self.assertFalse(list(h.run.glob("last-collect-trace.txt.tmp.*")))

        # The USB name is published, but a blocked durable internal receipt prevents all reclaim.
        spool.mkdir(parents=True, exist_ok=True)
        source.write_bytes(b"saved fixture\n")
        receipt = h.run / "last-collect-commit.txt"
        receipt.unlink()
        receipt.mkdir()
        third = h.collect(3)
        self.assertEqual((third / "spool/c000001/aa.log").read_bytes(), b"saved fixture\n")
        third_report = (third / "REPORT.txt").read_text().splitlines()
        for field in ("RESULT=OK", "report_version=2", "verification_scope=prepared_members"):
            self.assertIn(field, third_report)
        member_report = next(row for row in report.splitlines() if row.startswith("MEMBER rel=spool/c000001/aa.log "))
        self.assertIn(member_report, third_report)
        self.assertFalse(any(row.startswith(("ARCHIVE ", "RECLAIM ")) for row in third_report))
        self.assertTrue(receipt.is_dir())
        self.assertEqual(source.read_bytes(), b"saved fixture\n")
        self.assertIn("RECLAIM deleted=0 pending=1", saved.read_text())
        receipt.rmdir()

        # The diagnostic trace and the durable commit receipt have independent roles.
        saved.unlink()
        saved.mkdir()
        fourth = h.collect(4)
        self.assertTrue(saved.is_dir())
        self.assertIn("RESULT=OK\n", (fourth / "REPORT.txt").read_text())
        self.assertIn(" done 0 ", (h.run / "job.state").read_text())
        self.assertFalse(source.exists())
        self.assertFalse(list(h.run.glob("last-collect-trace.txt.tmp.*")))

    def test_multicall_alias_comm_and_caller_scheduling(self):
        # PID를 이름 설정 직후의 정상 I/O에서 대기시켜 /proc의 실제 값을 읽는다.
        with fixture() as f, contextlib.ExitStack() as stack:
            epoch = f.root / "dev/log"
            epoch.mkdir(parents=True)
            listener = stack.enter_context(socket.socket(socket.AF_UNIX, socket.SOCK_STREAM))
            listener.bind(str(epoch / "main"))
            listener.listen(0)
            queued = stack.enter_context(socket.socket(socket.AF_UNIX, socket.SOCK_STREAM))
            queued.connect(str(epoch / "main"))
            for comm, args, fifo in (
                ("DProp", ["get", "test.pause"], "test.pause"),
                ("DCtl", ["job-status"], "ro.build.product"),
                ("DLogEpoch", ["token"], None),
            ):
                with self.subTest(comm=comm):
                    alias = f.root / comm
                    alias.symlink_to(self.arm[1])
                    if fifo:
                        target = f.live / fifo
                        target.unlink(missing_ok=True)
                        os.mkfifo(target)
                    prefix = ["unshare", "-Ur"] if comm == "DCtl" and os.geteuid() else []
                    with subprocess.Popen([*prefix, self.arm[0], alias, *args], env=f.env,
                                          stdout=subprocess.DEVNULL, stderr=subprocess.PIPE) as app:
                        try:
                            proc = Path(f"/proc/{app.pid}")
                            deadline = time.monotonic() + 2
                            while (proc / "comm").read_text().strip() != comm:
                                self.assertIsNone(app.poll())
                                self.assertLess(time.monotonic(), deadline)
                                time.sleep(.002)
                            if comm in ("DCtl", "DProp"):
                                self.assertEqual(os.getpriority(os.PRIO_PROCESS, app.pid),
                                                 os.getpriority(os.PRIO_PROCESS, 0))
                                self.assertEqual((proc / "cgroup").read_bytes(), Path("/proc/self/cgroup").read_bytes())
                        finally:
                            app.terminate()
            # selftest의 표준 출력을 꽉 찬 파이프에 연결해 DCore 이름도 관측한다.
            read_end, write_end = os.pipe()
            try:
                os.set_blocking(write_end, False)
                with contextlib.suppress(BlockingIOError):
                    while True:
                        os.write(write_end, b"x" * 4096)
                os.set_blocking(write_end, True)
                with subprocess.Popen([*self.arm, "selftest"], stdout=write_end) as app:
                    try:
                        commfile = Path(f"/proc/{app.pid}/comm")
                        deadline = time.monotonic() + 2
                        while commfile.read_text().strip() != "DCore":
                            self.assertIsNone(app.poll())
                            self.assertLess(time.monotonic(), deadline)
                            time.sleep(.002)
                    finally:
                        app.terminate()
            finally:
                os.close(read_end)
                os.close(write_end)


def _case(command):
    def check(self):
        args = command.split()
        if args[0] == "set" and args[1] in FIXED:
            for native in (False, True):
                with fixture() as f:
                    self.developer(f)
                    if args[1] == "aa_climate":
                        (f.conf / "aa_version").write_bytes(b"6.1\n")
                    before = [(p.name, p.read_bytes()) for p in f.conf.iterdir() if p.is_file()]
                    result = self.invoke(f, args, native)
                    self.assertEqual(result.returncode != 0, native, command)
                    if native:
                        self.assertEqual(before, [(p.name, p.read_bytes()) for p in f.conf.iterdir() if p.is_file()])
        else:
            self.compare(args)
    return check


for index, command in enumerate(CASES):
    setattr(DCoreParity, f"test_shell_{index:02d}_{command.split()[0].replace('-', '_')}", _case(command))


def wsl_suite(suite, script):
    if os.name != "nt":
        return suite
    def wsl():
        env = dict(os.environ)
        env["WSLENV"] = ":".join(filter(None, [env.get("WSLENV"), "DANPUNG_DCORE_BIN/p"]))
        subprocess.run(["wsl", "--cd", str(ROOT), "-e", "env", "PYTHONDONTWRITEBYTECODE=1",
                        "python3", "-I", "-B", Path(script).resolve().relative_to(ROOT).as_posix(), "-v"],
                       env=env, check=True, timeout=600)
    return unittest.TestSuite([unittest.FunctionTestCase(wsl)])


def load_tests(loader, suite, pattern):
    return wsl_suite(suite, __file__)


if __name__ == "__main__":
    unittest.main()
