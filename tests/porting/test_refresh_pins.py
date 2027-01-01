# SPDX-License-Identifier: GPL-3.0-or-later
"""작은 가짜 체인으로 지문 갱신을 검사한다. 저장소는 apply만 고치고, 조건이 하나라도 어긋나면 아무것도 쓰지 않는다."""
import contextlib
import copy
import hashlib
import io
import json
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import time
import types
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]
import cp_history_check as history  # noqa: E402
import package_format as fmt  # noqa: E402
import porter_stage  # noqa: E402
import refresh_pins as refresh  # noqa: E402

NEEV, NEEV040 = (f"profiles/{fmt.OFFICIAL_PROFILES[key]}" for key in ("neev", "neev040"))
PACK_FILES = [name.format(app) for app in fmt.PORTER_APPS
              for name in ("fp/{}.zip", "fp/{}.ids", "delta/{}.delta", "ref/{}.res")]
JARS = ("dp-manager/DClimateBinder.jar", "dp-manager/DEvBinder.jar", "dp-manager/DTbtBinder.jar", "dp-manager/pattern.jar", "dp-usbwifi/provider.jar")
PRODUCTS = ("bin/DCore", "libDAA.so")
LANES = ("HKMC_GPM", "HKMC_DiPO", "HKMC_Navi_ExSL", "Iap2ServerApp")
OLD = "0" * 64


def sha(data):
    return hashlib.sha256(data).hexdigest()


def md5(data):
    return hashlib.md5(data).hexdigest()


def put(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data if isinstance(data, bytes) else refresh.encode(data))


def lpd(stock, target):
    """차분 없이 결과 전체를 담은 델타."""
    body = struct.pack("<IiiiII", 1, 0, len(target), 0, 0, len(target)) + target
    return (b"LPD1" + struct.pack("<I", len(stock)) + hashlib.md5(stock).digest() + struct.pack("<I", len(target))
            + hashlib.md5(target).digest() + struct.pack("<II", 0, len(body)) + body)


def native_package(folder, content):
    rules = {name: b"DNP1" + struct.pack("<I", 1) + bytes(40) + (name + content).encode() for name in fmt.DEX_NATIVE_RULES}
    rows = "".join(f"{sha(rules[name])}  {name}\n" for name in sorted(rules)).encode()
    tool = (b"\x7fELF\x01\x01".ljust(16, b"\0") + b"\x02\x00\x28\x00" + bytes(40)
            + f"DANPUNG-DNP1|{sha(rows)}".encode())
    for name, data in {**rules, fmt.DEX_NATIVE_TOOL: tool,
                       fmt.DEX_NATIVE_INDEX: f"{sha(tool)}  {fmt.DEX_NATIVE_TOOL}\n".encode() + rows}.items():
        put(folder / name, data)
    return folder


class RefreshTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="danpung-refresh-test-")
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name).resolve()
        self.repo, self.targets = self.base / "repo", 0
        self.stocks = {model: self.base / "stock" / model for model in fmt.OFFICIAL_PROFILES}
        self.content = dict.fromkeys(fmt.PORTER_APPS, "one")
        self.write_repo()
        native = types.SimpleNamespace(PRODUCT_NAMES=PRODUCTS, d_native_source_digest=lambda root: sha(b"d-native source"),
                                       verify_d_native_dir=self.d_native_dir)
        for owner, name, value in (
                (refresh, "ROOT", self.repo), (refresh, "PROFILE_DIR", self.repo / NEEV),
                (refresh.rebuild, "ROOT", self.repo), (refresh.rebuild, "_build_d_native", lambda: native),
                (refresh.porter_stage, "verify_packs", self.verify_packs)):
            patcher = patch.object(owner, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.repo), "-c", "user.name=t", "-c", "user.email=t@example.invalid",
                               "-c", "commit.gpgsign=false", *args], check=True, capture_output=True, text=True).stdout

    def commit(self):
        self.git("add", "-A")
        self.git("commit", "-qm", "test", "--allow-empty")

    def write_repo(self):
        """지문만 빠진 저장소. 형식과 파일 목록은 실제 저장소와 같다."""
        put(self.repo / "packaging/reference.sha256", b"old\n")
        put(self.repo / "artifacts/DanpungManager.apk", b"apk")
        put(self.repo / refresh.MANAGER, {"versionName": "t", "apk_sha256": sha(b"apk"), "cert_sha256": "cert",
                                          "compared_members_sha256": {}, "tools_sha256": {"d8_jar": OLD}})
        put(self.repo / "src/kr-usbwifi-existing/a.inc", b"nop\n")
        put(self.repo / "src/kr-bluetooth/b.inc", b"nop\n")
        put(self.repo / refresh.HOOKS, {
            "input_dex_sha256": {**dict.fromkeys(("HKMC_GPM", "HKMC_DiPO", "Iap2ServerApp"), OLD), "PhoneProjection": "stock"},
            "hooks": [{"fragment": "a.inc", "fragment_sha256": sha(b"nop\n")}]})
        put(self.repo / "src/kr-bluetooth/hooks.json", {"hooks": [{"fragment": "b.inc", "fragment_sha256": sha(b"nop\n")}]})
        put(self.repo / NEEV / "chain-specs/chain.json", {"owner": {"expected_dex_sha256": OLD, "expected_delta_sha256": OLD}})
        for name in JARS:
            put(self.repo / "packaging/runtime" / name, name.encode())
        put(self.repo / refresh.PINS, dict.fromkeys(
            [fmt.DEX_NATIVE_TOOL, *("d-native/" + name for name in PRODUCTS), "d_native_source_sha256",
             "dp-manager/DanpungManager.apk", *JARS, fmt.DEX_NATIVE_INDEX,
             NEEV + "/porter-pins.json", NEEV040 + "/porter-pins.json", "src/kr-livepatch/prebuilt/lp-danpung.tpl"], OLD))
        for model, profile_id in fmt.OFFICIAL_PROFILES.items():
            stock, rows = {}, [{"kind": "cfg", "key": "featurexml.cfg"}, *(
                {"kind": "so", "key": name, "output_sha256": sha(name.encode()), "out_md5": md5(name.encode())}
                for name in refresh.rebuild.SOURCE_STAGES)]
            for app in fmt.PORTER_APPS:
                data = f"stock {model} {app}".encode()
                put(self.stocks[model] / f"app/{app}.odex", data)
                stock[f"app/{app}.odex"] = {"size": len(data), "md5": md5(data), "sha256": sha(data)}
                rows.append({"kind": "odex", "key": app, "stock_rel": f"app/{app}.odex", "stock_md5": md5(data), "out_md5": "",
                             "pkg_delta": f"patches/{app}.lpd" if model in refresh.REFERENCES else None,
                             "delta_sha256": None, "output_sha256": ""})
                if model == "neev":
                    put(self.repo / NEEV / f"patches/{app}.lpd", b"old")
            put(self.repo / f"profiles/{profile_id}/profile.json",
                {"id": profile_id, "selectors": [model], "stock": stock, "patches": rows})
            if model in refresh.REFERENCES:
                for name in PACK_FILES:
                    put(self.repo / f"profiles/{profile_id}/porter" / name, b"old")
                put(self.repo / f"profiles/{profile_id}/porter-pins.json",
                    {"files": dict.fromkeys(PACK_FILES)})
        self.git("init", "-q")
        self.commit()

    def dex(self, model, app):
        return f"dex {model} {app} {self.content[app]}".encode()

    def d_native_dir(self, folder, *, require_pins):
        self.assertFalse(require_pins, "새 D-native는 아직 핀에 없다")
        return folder

    def verify_packs(self, tools, stock_dir, dex_map, out_dir, built, *, additional_stock_dirs, **_):
        self.assertEqual({"neev", *additional_stock_dirs}, set(fmt.OFFICIAL_PROFILES))
        report = {}
        for model in fmt.OFFICIAL_PROFILES:
            for app in fmt.PORTER_APPS:
                put(out_dir / f"verify-{model}/{app}.rebuilt.dex", self.dex(model, app))
            report["verify_" + model] = {
                "pass": True, "apps": {app: {"rebuilt_dex_sha256": sha(self.dex(model, app))} for app in fmt.PORTER_APPS},
                "dalvik_verify": {app: {"pass": True, "violations": 0, "new_unresolved": 0, "danpung_or_patched_unresolved": 0}
                                  for app in fmt.PORTER_APPS}}
        return report

    def chain(self, signed=None):
        """package를 뺀 모든 단계를 마친 폴더와 그 영수증의 stages."""
        self.targets += 1
        # A WSL wall-clock correction can leave this freshly created fixture
        # ahead of the guest clock. Wait BEFORE assembly, never move its start
        # past a later edit or relax refresh.write's source-change check.
        deadline = time.monotonic() + 8
        while refresh.edited_since(self.repo, time.time()):
            if time.monotonic() >= deadline:
                self.fail("fixture timestamps are still ahead of the build clock")
            time.sleep(0.05)
        self.since = time.time()  # rebuild.py가 단계를 시작한 시각
        chain = self.base / f"chain{self.targets}"
        stages = {name: {"pass": True} for name in refresh.rebuild.STAGES if name != "package"}
        for name in PRODUCTS:
            put(chain / "d-native" / name, name.encode())
        for name, stage in refresh.rebuild.SOURCE_STAGES.items():
            stages[stage]["output_sha256"] = sha(name.encode())
        for name in JARS:
            put(chain / "components" / name, name.encode())
        stages["components"]["built_sha256"] = {name: sha(name.encode()) for name in JARS}
        stages["manager"].update(mode="verified-prebuilt", apk_sha256=sha(b"apk"))
        if signed:
            put(chain / "manager/DanpungManager.apk", signed)
            stages["manager"].update(mode="rebuilt-and-signed", apk_sha256=sha(signed))
            put(chain / "manager/sign.log", {"apk_sha256": sha(signed), "cert_sha256": "cert",
                                             "compared_members_sha256": {"classes.dex": sha(signed)}})
        stages["owner"].update(dex_sha256=sha(self.dex("owner", "HKMC_DiPO")), delta_sha256=sha(self.dex("lpd", "HKMC_DiPO")))
        stages["lanes"]["apps"] = {app: {"dex_sha256": sha(self.dex("lanes", app))} for app in LANES}
        for model, (pack, pins, field) in refresh.REFERENCES.items():
            files, dex_map, rows = {}, {}, {}
            for name in PACK_FILES:
                data = f"{model} {name} {self.content[Path(name).stem]}".encode()
                put(chain / pack / name, data)
                files[name] = {"bytes": len(data), "sha256": sha(data)}
            for app in fmt.PORTER_APPS:
                dex_map[app] = self.base / "direct" / model / f"{app}.dex"
                put(dex_map[app], self.dex(model, app))
                stock = (self.stocks[model] / f"app/{app}.odex").read_bytes()
                delta = lpd(stock, self.dex(model, app))
                if model == "neev":
                    put(chain / f"patches/{app}.lpd", delta)
                rows[app] = {"stock_md5": md5(stock), "pkg_delta": f"patches/{app}.lpd", "delta_sha256": sha(delta),
                             "out_md5": md5(self.dex(model, app)), "output_sha256": sha(self.dex(model, app))}
            with patch.object(history, "backend_digest", return_value=OLD):  # write()가 새 값으로 바꾼다.
                doc = porter_stage.build_porter_pins_doc(self.stocks[model], dex_map, files)
            put(chain / pins, doc)
            stages["porter-fp"][field] = doc["pack_sha256"]
        put(chain / "neev040-port/fast-reference-rows.json", rows)
        put(chain / "chain-receipt.json", {"commit": self.git("rev-parse", "HEAD").strip(), "stages": stages})
        return chain, stages

    def write(self, chain, stages, target=None):
        target = target or self.base / f"target{self.targets}"
        with contextlib.redirect_stdout(io.StringIO()):
            ported = refresh.porter_stage.verify_packs(
                None, self.stocks["neev"], {}, chain / "porter-fp", {},
                additional_stock_dirs={key: path for key, path in self.stocks.items() if key != "neev"})
            package = native_package(self.base / "native" / str(len(list(self.base.glob("native/*")))), str(self.content))
            record = refresh.write(None, chain, target, stages=stages, stock_dirs=self.stocks, ported=ported, package=package,
                                   private_dir=self.base / "vault", since=self.since)
        self.assertEqual(json.loads((target / "refresh.json").read_text(encoding="utf-8")), record)
        return target, {name for name, row in record["files"].items() if row["changed"]}

    def review(self, target):
        return json.loads((target / "refresh.json").read_text(encoding="utf-8"))["review"]

    def replay(self, change):
        """아홉 조합 재실행의 결과를 change(report, 출력 폴더)로 바꾼다."""
        def verify_packs(*args, **options):
            report = self.verify_packs(*args, **options)
            change(report, args[3])
            return report
        return patch.object(refresh.porter_stage, "verify_packs", verify_packs)

    def refreshed(self, **options):
        """갱신을 한 번 끝내고 커밋한다."""
        target, changed = self.write(*self.chain(**options))
        self.assertEqual(refresh.apply(target, self.repo), sorted(changed))
        self.assertEqual(set(self.git("diff", "--name-only").split()), changed)
        self.commit()
        return changed

    def read(self, name):
        return json.loads((self.repo / name).read_text(encoding="utf-8"))

    def test_same_product_changes_nothing(self):
        self.refreshed()
        target, changed = self.write(*self.chain())
        self.assertEqual(changed, set())
        self.assertEqual(self.review(target), {
            "apps": dict.fromkeys(fmt.OFFICIAL_PROFILES, []), "binary_pins": [], "manager": "verified-prebuilt",
            "porter_sources_changed": False, "notices": []})
        self.assertEqual(self.git("status", "--porcelain"), "")

    def test_review_points_out_changes_a_person_must_check(self):
        self.refreshed()

        def other(report, out):
            put(out / "verify-ax1/Bluetooth.rebuilt.dex", b"other")
            report["verify_ax1"]["apps"]["Bluetooth"]["rebuilt_dex_sha256"] = sha(b"other")
        chain, stages = self.chain()
        put(chain / "d-native/bin/DCore", b"other")
        with self.replay(other):
            review = self.review(self.write(chain, stages)[0])
        self.assertEqual({model: apps for model, apps in review["apps"].items() if apps}, {"ax1": ["Bluetooth"]})
        self.assertEqual(review["binary_pins"], ["d-native/bin/DCore"])
        for notice, words in zip(review["notices"], (("Bluetooth", "ax1"), ("D-native 소스는 그대로", "bin/DCore")), strict=True):
            for word in words:
                self.assertIn(word, notice)
        self.content["Bluetooth"] = "two"  # 모든 차종에서 함께 바뀐 앱은 요약에만 나온다.
        review = self.review(self.write(*self.chain())[0])
        self.assertEqual((review["apps"], review["notices"]), (dict.fromkeys(fmt.OFFICIAL_PROFILES, ["Bluetooth"]), []))

    def test_one_changed_app_changes_only_its_pins(self):
        self.refreshed()
        for app in ("Bluetooth", "Iap2ServerApp"):
            with self.subTest(app=app):
                self.content[app] = "two"
                own_inputs = {refresh.HOOKS} if app in LANES else set()
                self.assertEqual(self.refreshed(), own_inputs | {
                    refresh.PINS, "packaging/reference.sha256", f"{NEEV}/patches/{app}.lpd",
                    *(f"profiles/{profile_id}/profile.json" for profile_id in fmt.OFFICIAL_PROFILES.values()),
                    *(f"{folder}/{name}" for folder in (NEEV, NEEV040) for name in (
                        "porter-pins.json", *(f"porter/{name}" for name in PACK_FILES if Path(name).stem == app)))})
                pins = self.read(NEEV + "/porter-pins.json")
                self.assertEqual(pins["backend_sources_sha256"], history.backend_digest(self.repo))
                self.assertEqual(self.read(refresh.PINS)[NEEV + "/porter-pins.json"],
                                 sha((self.repo / NEEV / "porter-pins.json").read_bytes()))
                self.assertEqual((self.repo / "packaging/reference.sha256").read_text(),
                                 sha((self.repo / NEEV / "profile.json").read_bytes()) + "\n")
                for model, profile_id in fmt.OFFICIAL_PROFILES.items():
                    profile = self.read(f"profiles/{profile_id}/profile.json")
                    self.assertEqual({row["key"]: row["output_sha256"] for row in profile["patches"] if row["kind"] == "odex"},
                                     {name: sha(self.dex(model, name)) for name in fmt.PORTER_APPS})

    def test_signed_manager(self):
        self.refreshed()
        self.assertEqual(self.refreshed(signed=b"new apk"), {"artifacts/DanpungManager.apk", refresh.MANAGER, refresh.PINS})
        release = self.read(refresh.MANAGER)
        self.assertEqual((release["apk_sha256"], release["compared_members_sha256"], release["versionName"]),
                         (sha(b"new apk"), {"classes.dex": sha(b"new apk")}, "t"))
        self.assertEqual(self.read(refresh.PINS)["dp-manager/DanpungManager.apk"], sha(b"new apk"))

    def test_write_refuses(self):
        self.refreshed()
        chain, stages = self.chain()

        def refused(message, change=lambda stages: None, **options):
            changed = copy.deepcopy(stages)
            change(changed)
            with self.subTest(message), self.assertRaisesRegex((RuntimeError, ValueError), message):
                self.write(options.get("chain", chain), changed, options.get("target"))

        refused("끝나지 않은 단계", lambda s: s.pop("manager"))
        refused("native-specs", lambda s: s["iap2-native"].update(output_sha256=OLD))
        refused("다른 순정|파일 없음|해시 다름", lambda s: put(self.stocks["nx4"] / "app/Bluetooth.odex", b"x"))
        put(self.stocks["nx4"] / "app/Bluetooth.odex", b"stock nx4 Bluetooth")
        refused("새 폴더", target=chain)
        refused("밖의 새 폴더", target=self.repo / "pins")
        self.content["Bluetooth"] = "two"
        self.git("tag", "v" + fmt.VERSION)
        refused("배포한 v.*release.json", chain=self.chain()[0], change=lambda s: s.update(self.chain()[1]))
        self.git("tag", "-d", "v" + fmt.VERSION)
        self.content["Bluetooth"] = "one"
        put(chain / "patches/Bluetooth.lpd", lpd(b"stock neev Bluetooth", b"other"))
        refused("다른 DEX를 복원")
        with patch.object(refresh.rebuild, "check_vehicle_receipts", side_effect=RuntimeError("incomplete verify_nx4")):
            refused("incomplete verify_nx4")
        put(self.repo / "src/kr-bluetooth/b.inc", b"changed\n")
        refused("커밋하지 않은 변경")
        self.commit()
        refused("체인을 만든 커밋")
        self.assertEqual(self.git("status", "--porcelain"), "")

    def test_write_refuses_source_that_was_edited_and_put_back(self):
        """조립은 이 결과를 다시 빌드하지 않는다. 커밋과 다시 같아져도 그사이 만든 단계는 어느 소스의 것인지 모른다."""
        self.refreshed()
        chain, stages = self.chain()
        source = self.repo / "src/kr-bluetooth/b.inc"
        time.sleep(0.05)  # 파일 시각은 time.time()보다 한 틱까지 늦을 수 있다.
        for data in (b"changed\n", b"nop\n"):
            put(source, data)
        self.assertEqual(self.git("status", "--porcelain"), "")
        with self.assertRaisesRegex(RuntimeError, "고친 파일이 있습니다.*src/kr-bluetooth/b.inc"):
            self.write(chain, stages)
        self.assertFalse((self.base / f"target{self.targets}/refresh.json").exists())
        self.write(*self.chain())  # 되돌린 뒤 처음부터 다시 실행하면 통과한다.

    def test_write_refuses_mixed_builds(self):
        """단계 결과끼리 어긋나면 어느 쪽이 맞는지 고르지 않고 멈춘다."""
        self.refreshed()
        chain, stages = self.chain(signed=b"new apk")

        def refused(message, path=None, data=None, change=lambda stages: None):
            changed, before = copy.deepcopy(stages), path and path.read_bytes()
            change(changed)
            if path:
                put(path, data)
            with self.subTest(message), self.assertRaisesRegex(RuntimeError, message):
                self.write(chain, changed)
            if path:
                put(path, before)

        def edited(path, change):
            value = json.loads(path.read_text(encoding="utf-8"))
            change(value)
            return path, value

        refused("서명 결과나 인증서", *edited(chain / "manager/sign.log", lambda v: v.update(cert_sha256="other")))
        refused("components 단계 뒤에", chain / "components" / JARS[0], b"x")
        refused("이 빌드의 것이 아닙니다", *edited(chain / "neev040-port/porter-pins.json", lambda v: v.update(pack_sha256=OLD)))
        refused("기준 델타가 규칙 팩", *edited(chain / "neev040-port/fast-reference-rows.json",
                                       lambda v: v["Bluetooth"].update(output_sha256=OLD)))

        with self.replay(lambda report, out: report["verify_ax1"]["dalvik_verify"]["HKMC_GPM"].update(new_unresolved=1)):
            refused("ax1: 해석하지 못한 참조")
        with self.replay(lambda report, out: put(out / "verify-ax1/HKMC_GPM.rebuilt.dex", b"x")):
            refused("ax1/HKMC_GPM: 검증 뒤에 바뀐")
        put(self.repo / refresh.HOOKS, json.dumps(self.read(refresh.HOOKS), indent=4).encode())
        self.commit()
        chain, stages = self.chain()
        refused("JSON 형식이 달라")

    def test_every_file_with_the_version_is_compared(self):
        """버전은 packaging/release.json에만 적는다. 관리 앱의 네 파일이 다르면 지문을 만들기 전에 멈춘다."""
        self.assertEqual(fmt.version_problems(ROOT), [])
        with patch.object(fmt, "VERSION", "9.8.7-r6"):
            self.assertEqual([row.rsplit("/", 1)[1] for row in fmt.version_problems(ROOT)],
                             ["release.json", "AndroidManifest.xml", "strings.xml", "About.java"])
        for bad in (b"{", b"[]", b"{}", b'{"version": "1.0.4"}', b'{"version": "1.0.4-r1 "}', b'{"version": 1}',
                    b'{"version": "1.0.4-r1", "package": "1.0.4.1"}'):
            with self.subTest(bad), self.assertRaises(ValueError):
                fmt.release_version(bad)

    def test_source_problems_are_reported_together_before_the_stages(self):
        shown = io.StringIO()

        def check(message=None, versions=(), templates=None):
            with patch.object(fmt, "version_problems", return_value=list(versions)), \
                    patch.object(refresh.package_usb, "check_templates", side_effect=templates), \
                    patch.object(refresh.package_usb.asm_package_rows, "portable_tool"), contextlib.redirect_stdout(shown), \
                    contextlib.nullcontext() if message is None else self.assertRaisesRegex(RuntimeError, message):
                refresh.check_source()

        check()
        self.assertEqual(shown.getvalue(), "")
        put(self.repo / "src/kr-bluetooth/b.inc", b"changed\n")
        check(r"(?s)a\.java.*kr-bluetooth/b\.inc.*옛 템플릿.*build-lp-danpung\.py", ["a.java"], ValueError("옛 템플릿"))
        put(self.repo / "src/kr-bluetooth/b.inc", b"nop\n")
        # clean 검사는 .gitignore에 있는 파일을 보여 주지 않지만 소스 지문에는 그 파일이 들어간다.
        put(self.repo / ".gitignore", b"*.log\ntarget/\n")
        self.commit()
        put(self.repo / "src/kr-bluetooth/target/build.log", b"x")
        check()
        put(self.repo / "src/kr-bluetooth/build.log", b"x")
        self.assertEqual(self.git("status", "--porcelain"), "")
        check("커밋에 없는 파일")
        (self.repo / "src/kr-bluetooth/build.log").unlink()
        self.git("tag", "v" + fmt.VERSION)
        check()
        self.assertIn("이미 배포한 버전", shown.getvalue())

    def test_a_published_version_keeps_its_rules(self):
        """배포한 버전은 태그의 규칙과 대조한다. 배포하지 않은 버전은 아무것도 지우지 않고 다시 만들 수 있다."""
        self.refreshed()
        built = self.chain()[1]["porter-fp"]
        other = [{**built, field: OLD} for field in ("pack_sha256", "v040_pack_sha256")]
        for changed in other:
            refresh.check_published(changed)
        self.git("tag", "v" + fmt.VERSION)
        for folder in (NEEV, NEEV040):  # 체크아웃의 지문을 고쳐도 태그의 기록이 남는다.
            put(self.repo / folder / "porter-pins.json", dict(self.read(folder + "/porter-pins.json"), pack_sha256=OLD))
        self.commit()
        refresh.check_published(built)
        for changed in other:
            with self.subTest(changed), self.assertRaisesRegex(RuntimeError, "버전을 올리세요"):
                refresh.check_published(changed)
        with patch.object(fmt, "VERSION", "9.8.7-r6"):
            refresh.check_published(other[0])

    def sealed(self, signed=b"new apk"):
        """지문을 만들어 저장소에 옮긴 폴더. 관리 앱도 바뀌면 지문 커밋에 여러 파일이 있다."""
        chain, stages = self.chain(signed=signed)
        receipt = json.loads((chain / "chain-receipt.json").read_text(encoding="utf-8"))
        for model in refresh.REFERENCES:  # 소스 커밋에서 만든 규칙 팩 문서에는 그 커밋의 소스 지문이 있다.
            path = chain / refresh.REFERENCES[model][1]
            put(path, {**json.loads(path.read_text(encoding="utf-8")), "backend_sources_sha256": history.backend_digest(self.repo)})
        rules = {"result": {}, "outputs": {}, "inputs": {
            "packs": {"neev": stages["porter-fp"]["pack_sha256"], "neev040": stages["porter-fp"]["v040_pack_sha256"]},
            "porter_sources": porter_stage.porter_sources_sha256(), "commit": receipt["commit"],
            "stock": {model: str(path) for model, path in self.stocks.items()}}}
        put(chain / "chain-receipt.json", {**receipt, "stages": stages, "chain_root": str(chain), "rule_port": rules,
                                           "rust_rebuild": {"builds": {}}, "tools": {"x": str(chain / "x")}})
        target, changed = self.write(chain, stages)
        for path in (chain / "porter-fp").glob("verify-*/*"):
            self.assertTrue(path.name.endswith(".rebuilt.dex"))
        refresh.seal(None, chain, json.loads((target / "refresh.json").read_text(encoding="utf-8")))
        refresh.apply(target, self.repo)
        self.assertEqual(len(changed) > 3, bool(signed))
        return chain, receipt["commit"], changed

    def take_over(self, chain):
        self.targets += 1
        out = self.base / f"next{self.targets}"
        return refresh.take_over(None, chain, out, self.stocks), out

    def test_the_pin_commit_reuses_the_sealed_outputs(self):
        with patch.object(refresh, "tool_state", return_value={"java": "17"}), \
                patch.object(porter_stage, "_vehicle_input_digest", side_effect=str):
            chain, source, changed = self.sealed()
            self.commit()
            head = self.git("rev-parse", "HEAD").strip()
            taken, out = self.take_over(chain)
            self.assertEqual(set(taken["stages"]), set(refresh.rebuild.STAGES) - {"manager", "package"})
            self.assertEqual((taken["stages_built"]["commit"], set(taken["stages_built"]["pins"])), (source, changed))
            self.assertEqual(taken["rule_port"]["inputs"]["commit"], head)
            for model, (_, path, _) in refresh.REFERENCES.items():  # 새 커밋에서 처음부터 만든 문서와 같다.
                self.assertEqual((out / path).read_bytes(),
                                 (self.repo / f"profiles/{fmt.OFFICIAL_PROFILES[model]}/porter-pins.json").read_bytes())
            for name in PRODUCTS:
                self.assertEqual((out / "d-native" / name).read_bytes(), (chain / "d-native" / name).read_bytes())

    def test_unchanged_pins_need_no_commit(self):
        self.refreshed()
        with patch.object(refresh, "tool_state", return_value={"java": "17"}), \
                patch.object(porter_stage, "_vehicle_input_digest", side_effect=str):
            chain, source, changed = self.sealed(signed=None)
            self.assertEqual((changed, self.git("status", "--porcelain")), (set(), ""))
            taken, _ = self.take_over(chain)
            self.assertEqual(taken["stages_built"]["pins"], {})
            self.assertEqual(taken["rule_port"]["inputs"]["commit"], source)
            self.git("commit", "-qm", "extra", "--allow-empty")
            with self.assertRaisesRegex(RuntimeError, "바로 뒤의 지문 커밋이 아닙니다"):
                self.take_over(chain)

    def test_the_sealed_outputs_are_refused_for_anything_else(self):
        with patch.object(refresh, "tool_state", return_value={"java": "17"}), \
                patch.object(porter_stage, "_vehicle_input_digest", side_effect=str):
            chain, source, _ = self.sealed()

            def refused(message):
                with self.subTest(message), self.assertRaisesRegex(RuntimeError, message):
                    self.take_over(chain)

            refused("커밋하지 않은 변경")
            self.commit()
            good = self.git("rev-parse", "HEAD").strip()
            self.take_over(chain)
            for path, data in ((chain / "d-native/bin/DCore", b"other"), (chain / "handover.json", b"{}"),
                               (chain / "porter-fp/verify-ax1/Bluetooth.rebuilt.dex", None), (chain / "extra.txt", b"x"),
                               (self.repo / "packaging/reference.sha256", b"edited\n")):
                before = path.read_bytes() if path.exists() else None
                path.unlink() if data is None else put(path, data)
                refused("커밋하지 않은 변경" if path.is_relative_to(self.repo) else
                        "목록이 바뀌었습니다" if path.name == "handover.json" else
                        "뒤에 바뀐 파일" if path.name == "DCore" else "빠졌거나 늘었습니다")
                path.unlink(missing_ok=True) if before is None else put(path, before)
            with patch.object(refresh, "tool_state", return_value={"java": "18"}):
                refused("도구가 다릅니다|지금 도구")
            with patch.object(porter_stage, "_vehicle_input_digest", return_value="other"):
                refused("재실행한 입력")
            self.take_over(chain)

            self.git("commit", "-qm", "extra", "--allow-empty")
            refused("바로 뒤의 지문 커밋이 아닙니다")
            for name, data, message in (("src/kr-bluetooth/b.inc", b"nop2\n", "지문 파일이 아닌 변경"),
                                        ("new.txt", b"x", "지문 파일이 아닌 변경"),
                                        ("packaging/reference.sha256", b"edited\n", "기록과 다릅니다"),
                                        ("packaging/reference.sha256", b"old\n", "지문 파일이 빠졌습니다")):
                self.git("reset", "-q", "--hard", good)
                put(self.repo / name, data)
                self.git("add", "-A")
                self.git("commit", "-q", "--amend", "-m", "test")
                refused(message)
            self.git("reset", "-q", "--hard", source)
            refused("바로 뒤의 지문 커밋이 아닙니다")

    def test_apply_refuses(self):
        target, changed = self.write(*self.chain())
        record = json.loads((target / "refresh.json").read_text(encoding="utf-8"))
        before = {name: (self.repo / name).read_bytes() for name in changed}

        def refused(message):
            with self.subTest(message), self.assertRaisesRegex((RuntimeError, OSError), message):
                refresh.apply(target, self.repo)
            self.assertEqual({name: (self.repo / name).read_bytes() for name in changed}, before)

        put(self.repo / "note", b"x")
        refused("커밋하지 않은 변경")
        (self.repo / "note").unlink()
        good = (target / NEEV040 / "profile.json").read_bytes()
        put(target / NEEV040 / "profile.json", b"{}\n")
        refused("새 파일이 기록과")
        put(target / NEEV040 / "profile.json", good)
        put(target / "refresh.json", {**record, "files": {"../outside": record["files"][refresh.PINS]}})
        refused("저장소 밖")
        put(target / "refresh.json", {**record, "backend_sources_sha256": OLD})
        refused("기록한 지문과 다릅니다")
        put(target / "refresh.json", record)
        write_bytes, paths = Path.write_bytes, []

        def full(path, data):
            paths.append(path)
            if len(paths) == 3:
                raise OSError("디스크 부족")
            return write_bytes(path, data)
        with patch.object(Path, "write_bytes", full):
            refused("디스크 부족")
        self.assertEqual(self.git("status", "--porcelain"), "")
        # Git이 보여 주지 않는 변경도 이전 지문에서 드러난다.
        self.git("update-index", "--assume-unchanged", refresh.PINS)
        put(self.repo / refresh.PINS, b"{}\n")
        self.assertEqual(self.git("status", "--porcelain"), "")
        before[refresh.PINS] = b"{}\n"
        refused("이전 지문이 다릅니다")
        self.git("update-index", "--no-assume-unchanged", refresh.PINS)
        self.git("checkout", "--", refresh.PINS)
        before[refresh.PINS] = (self.repo / refresh.PINS).read_bytes()
        self.commit()
        refused("지문을 만든 커밋이 아닙니다")

    def test_apply_writes_exactly_the_listed_files(self):
        target, changed = self.write(*self.chain())
        put(target / "src/extra.txt", b"x")
        untouched = {path: path.stat().st_mtime_ns for path in self.repo.rglob("*") if path.is_file()
                     and ".git" not in path.parts and path.relative_to(self.repo).as_posix() not in changed}
        self.assertEqual(refresh.apply(target, self.repo), sorted(changed))
        self.assertEqual({line[3:] for line in self.git("status", "--porcelain").splitlines()}, changed)
        self.assertEqual({path: path.stat().st_mtime_ns for path in untouched}, untouched)
        self.assertEqual({name: (self.repo / name).read_bytes() for name in changed},
                         {name: (target / name).read_bytes() for name in changed})


if __name__ == "__main__":
    unittest.main()
