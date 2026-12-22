"""CP33. 후보의 ARM 데몬 및 복원 DEX로 공조 권한·단절·세션 수명을 재생한다."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
import json
import os
from pathlib import Path
import shlex
import struct
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from tests.climate import test_dcore_climate as daemon
from tests.core.candidate_artifacts import native_outputs, profile_jobs, restore_delta, translate_rail
from tests.core import test_nemesis_svc_fuse as supervisor
from tests.core.test_cp_lifecycle_history import _chain_matches_archive, _find_matching_stock_odex
from tools import build, package_format as fmt
from toolchain.chain import dalvik_verify as dv

ROOT = Path(__file__).resolve().parents[2]
LIBS = {"HKMC_DiPO": "libDCarPlay.so", "HKMC_GPM": "libDAA.so"}


def archive_dex(archive, members, app):
    if fmt.DEX_NATIVE_TOOL in members:
        yield from native_outputs(archive, members, app)
        return
    lpds = sorted(n for n in members if n.startswith(f"patches/{app}.") and n.endswith(".lpd"))
    if lpds:
        for name in lpds:
            data = fmt.read_fast_delta(members, name)
            stock = _find_matching_stock_odex(app, data[8:24])
            if stock is None:
                raise AssertionError(f"{name}: 순정 MD5에 일치하는 입력이 필요함")
            yield name, restore_delta(stock, data)
        return

    # 두 펌웨어 팩의 실제 serve 결과를 같은 후보의 체인 영수증과 대조한다.
    dual = any(key.startswith("files/porter-v040/") for key in members)
    packs = [("porter-v039", "pack_files"), ("porter-v040", "v040_pack_files")] if dual else [("porter", "pack_files")]
    if any(f"files/{directory}/delta/{app}.delta" not in members for directory, _ in packs):
        raise AssertionError(f"{app}: 후보의 델타 누락")
    receipt = Path(os.environ["DANPUNG_CP_CHAIN_RECEIPT"])
    if not _chain_matches_archive(receipt.parent, archive):
        raise AssertionError("후보 SHA-256과 복원 체인 영수증 불일치")
    stages = json.loads(receipt.read_bytes())["stages"]["porter-fp"]
    for directory, key in packs:
        for rel, pin in stages[key].items():
            if hashlib.sha256(members[f"files/{directory}/{rel}"]).hexdigest() != pin["sha256"]:
                raise AssertionError(f"{directory} {rel}: 복원 체인과 ZIP의 지문 팩 불일치")
    models = ("neev", "ax1", "nx4", "ceev") + (("neev040", "ax1040", "nx4040", "cvev040", "ceev040") if dual else ())
    for model in models:
        directory = receipt.parent / "porter-fp" / f"verify-{model}"
        data = (directory / f"{app}.rebuilt.dex").read_bytes()
        expected = stages[f"verify_{model}"]["apps"][app]["rebuilt_dex_sha256"]
        if hashlib.sha256(data).hexdigest() != expected:
            raise AssertionError(f"{model} {app}: 복원 DEX SHA-256 불일치")
        yield model, data


def matching_pairs(dipo, gpm):
    """같은 펌웨어에 설치되는 두 앱의 복원 결과를 짝짓고 후보에서 빠진 조합을 거부한다."""
    if any(label.startswith("patches/") for label in dipo):
        pairs = set()
        for profile_id in fmt.OFFICIAL_PROFILES.values():
            profile = ROOT / "profiles" / profile_id / "profile.json"
            stock = json.loads(profile.read_bytes())["stock"]
            labels = tuple(f"patches/{app}.{stock[f'app/{app}.odex']['md5'][:8]}.lpd"
                           for app in ("HKMC_DiPO", "HKMC_GPM"))
            if labels[0] in dipo and labels[1] in gpm:
                pairs.add(labels)
    else:
        pairs = {(model, model) for model in dipo if model in gpm}
    if not pairs or {a for a, _ in pairs} != set(dipo) or {b for _, b in pairs} != set(gpm):
        raise AssertionError("후보의 DiPO/GPM 복원 결과와 차량 프로필 조합 불일치")
    return sorted(pairs)


def run_owner_profiles(test, work, cases, *, mode=None, legacy=None):
    """Run each real profile in a fresh JVM and report every result on unittest's thread."""
    from tools.cp_history_workers import LOOPBACK_PREFIX

    jobs = min(profile_jobs(), len(cases))
    args = ["--only", mode] if mode is not None else []

    def launch(paths):
        with tempfile.TemporaryDirectory(dir=work) as cwd:
            env = dict(os.environ, TMPDIR=cwd)
            if legacy is not None:
                env["DANPUNG_CP33_LEGACY_CLIMATE"] = legacy
            command = [build.jdk("java"), "-Dfile.encoding=UTF-8",
                       "-cp", os.pathsep.join(str(Path(p).resolve()) for p in paths),
                       "kr.danpung.cpc.ClimateOwnerFixture", *args]
            if jobs > 1:
                command = [*LOOPBACK_PREFIX, *command]
            result = subprocess.run(command, cwd=cwd, env=env, capture_output=True, text=True,
                                    encoding="utf-8", errors="replace", timeout=240)
            if result.returncode:
                raise AssertionError(f"ClimateOwnerFixture {args}: {result.stdout[-6000:]}\n{result.stderr[-6000:]}")

    if jobs <= 1:
        for labels, paths in cases:
            with test.subTest(**labels):
                launch(paths)
        return
    with ThreadPoolExecutor(max_workers=jobs) as pool:
        pending = [(labels, pool.submit(launch, paths)) for labels, paths in cases]
        for labels, future in pending:
            with test.subTest(**labels):
                future.result()


def compile_harness(work, sdk):
    # 원본 Java 선언에서 내부 클래스/제네릭 형식을 읽어 시험을 컴파일한다.
    # 실제 실행 classpath에는 이 디렉터리를 포함하지 않는다.
    lanes = ROOT / "src/kr-lanes"
    climate = ROOT / "tests/climate"
    android = list((climate / "stubs/android").rglob("*.java"))
    android.extend(ROOT / "tests/lanes/stubs/android" / p for p in ("os/Process.java", "util/Log.java"))
    stubs, api, harness = (work / name for name in ("android", "compile-api", "fixtures"))
    build.compile_java(android, stubs, [sdk])
    signature_sources = [p for module in ("kr-cpclimate", "kr-cptheme")
                         for p in (ROOT / "src" / module / "java").rglob("*.java")]
    signature_sources.extend(p for p in build.domain_sources() if p.parent == lanes or p.name == "WirelessPolicy.java")
    signature_sources.extend(lanes / f"{name}.java"
                             for name in ("NativeFiles", "DAaBridge", "DIap2Bridge", "DanpungAaClimateClient"))
    signature_sources.extend((ROOT / "src/dp-climate-binder/kr").rglob("*.java"))
    # Compile production declarations against the SDK. The runtime fixtures
    # implement only the services exercised below and intentionally shadow it.
    build.compile_java(signature_sources, api, [sdk, stubs])
    build.compile_java([climate / "ClimateOwnerFixture.java", climate / "DipoBinderPortTest.java",
                        *sorted((climate / "dcb").glob("*.java")),
                        climate / "CarPlayPolicyTest.java",
                        ROOT / "tests/lanes/HostDAaTest.java"], harness, [api, stubs, sdk])
    return harness, stubs


def binder_fixtures(work, sdk, members, stubs):
    """Test the actual standalone bridge. Never add the declaration directory to the runtime classpath."""
    from tools.check import run_test
    binder = ROOT / "src/dp-climate-binder"
    with zipfile.ZipFile(io.BytesIO(members["dp-manager/DClimateBinder.jar"])) as jar:
        if jar.namelist() != ["classes.dex"]:
            raise AssertionError("unexpected standalone climate binder members")
        dex = jar.read("classes.dex")
    image = dv.DexImage(dex, verify_header=True)
    if "Lkr/danpung/dclimate/DClimateBinderMain;" not in image.classes:
        raise AssertionError("missing standalone DClimateBinderMain")
    shipped = work / "binder.jar"
    translate_rail(dex, "DClimateBinder", shipped, roots=("kr/danpung/dclimate/",))
    fixture = work / "binder-fixture"
    # Enjarify omits InnerClasses attributes. Use Java declarations only for
    # javac and keep that output off the runtime classpath.
    declarations = work / "binder-compile-api"
    build.compile_java((binder / "kr").rglob("*.java"), declarations, [stubs, sdk])
    build.compile_java([ROOT / "tests/core/dclimate/DClimateBinderFixture.java"], fixture, [declarations, stubs, sdk])
    run_test([fixture, stubs, shipped, sdk], "kr.danpung.dclimate.DClimateBinderFixture", directory=work)
    # Only the test transport and assertions come from the harness. Every
    # wire function, OEM method and listener below must resolve to this JAR.
    return shipped


def check_climate_hello(data):
    from tools.d_native import contract
    image = dv.DexImage(data, verify_header=True)
    client = image.classes["Lkr/danpung/cpc/DCoreClimateClient;"]
    method = client.methods["serve", "(IJ)V"]
    pos = method.code_off
    end = pos + 16 + 2 * struct.unpack_from("<I", data, pos + 12)[0]
    version = contract.BUILD_VERSION.encode("ascii")
    expected = hashlib.sha256(version + contract.SCHEMA.read_bytes()).digest()[:8][::-1]
    if not pos or expected not in data[pos + 16:end]:
        raise AssertionError("restored DiPO HELLO does not match the DCore build")


class ClimateRailHistory(unittest.TestCase):
    def test_cp33_dclimate_rail_integrity(self):
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        if not archive:
            self.skipTest("INCOMPLETE CP33 출고 설치 ZIP 필요")
        with zipfile.ZipFile(archive) as outer:
            members = fmt.read_zip(outer.read("packages/danpung.zip"))
        sections, _ = fmt.parse_ini_strict(members["NEMESIS.data"].decode("utf-8"))
        libraries = {part["target"].rsplit("/", 1)[1]: members[part["source"]]
                     for name, part in sections.items()
                     if name.startswith("file.") and part.get("target", "").startswith("/system/lib/libD")}
        wireless = "libDWireless.so"
        missing = sorted(({*LIBS.values(), "libDLanes.so", wireless} - libraries.keys())
                         | ({"bin/DCore", "dp-manager/climate.sh", "dp-manager/DClimateBinder.jar",
                             "dp-manager/control.sh",
                             "scripts/preun.sh"} - members.keys()))
        self.assertFalse(missing, f"CP33 출고 멤버 누락 {missing}")
        self.assertIn(b"hook preun", members["scripts/preun.sh"])
        sdk = os.environ.get("DANPUNG_ANDROID_JAR")
        self.assertTrue(sdk and Path(sdk).is_file(), "API 18 android.jar 필요")
        with tempfile.TemporaryDirectory(prefix="cp33-") as temp:
            work = Path(temp)
            core = work / "DCore"
            core.write_bytes(members["bin/DCore"])
            core.chmod(0o755)
            with patch.dict(os.environ, DANPUNG_DCORE_BIN=str(core)):
                daemon.ClimateDaemonTest.setUpClass()
                for name in ("test_roles_and_starttime", "test_address_pair_and_stop",
                             "test_confirm_once_lock_and_delayed_bridge",
                             "test_hvac_bits_across_hello_evt_rep_and_cp_vent_during_auto_defrost"):
                    with self.subTest(daemon=name):
                        probe = daemon.ClimateDaemonTest(name)
                        probe.setUp()
                        try:
                            getattr(probe, name)()
                        finally:
                            probe.doCleanups()

            supervisor.NemesisServiceFuseTest.setUpClass()
            self.addCleanup(supervisor.NemesisServiceFuseTest.doClassCleanups)
            arm_runner = work / "run-DCore"
            from tests.core.logd_archive_fixture import qemu_arm
            arm_runner.write_text("#!/bin/sh\nexec " + shlex.join([qemu_arm(), str(core)]) + ' "$@"\n',
                                  encoding="utf-8")
            arm_runner.chmod(0o755)
            for sup_name in ("test_climate_crash_fuse_and_idle_service_pid",
                             "test_climate_exec_error_126_127_fuses_and_prevents_false_ready"):
                with self.subTest(supervisor=sup_name):
                    service = supervisor.NemesisServiceFuseTest(sup_name)
                    service.setUp()
                    try:
                        service.env["REAL_DCORE"] = str(arm_runner)
                        for name in ("climate.sh", "control.sh"):
                            source = work / name
                            source.write_bytes(members["dp-manager/" + name])
                            service.install(source, service.manager / name)
                        getattr(service, sup_name)()
                    finally:
                        service.doCleanups()

            from tools.check import run_test
            harness, stubs = compile_harness(work, sdk)
            shipped_binder = binder_fixtures(work, sdk, members, stubs)
            jars = {app: {} for app in LIBS}
            for app, lib in LIBS.items():
                specs = {name: libraries[name] for name in ("libDLanes.so", lib, wireless)}
                for i, (label, data) in enumerate(archive_dex(archive, members, app)):
                    with self.subTest(app=app, restored=label):
                        if app == "HKMC_DiPO":
                            check_climate_hello(data)
                        registration = dv.verify_jni_bindings(data, specs)
                        self.assertEqual(registration["matched_registrations"][wireless], [
                            ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativeDecide", "(IIIIIJJ)I")])
                        owner = ("Lkr/danpung/dnative/DCarPlayBridge;" if app == "HKMC_DiPO"
                                 else "Lkr/danpung/dnative/DAaBridge;")
                        self.assertEqual(registration["matched_owners"][lib], [owner])
                        rows = dv.read_dpjni_table(libraries[lib], lib)
                        self.assertEqual(registration["matched_registrations"][lib],
                                         sorted(row for row in rows if row[0] == owner))
                        jar = work / f"{app}-{i}.jar"
                        translate_rail(data, app, jar)
                        jars[app][label] = jar
            dipo, gpm = jars["HKMC_DiPO"], jars["HKMC_GPM"]
            pairs = matching_pairs(dipo, gpm)
            # Internal S2 inputs are no longer settings.conf entries. Verify
            # the current gates and always exercise the complete modern rail.
            defaults = members["files/settings-default.conf"].splitlines()
            self.assertFalse(any(line.startswith((b"cp_theme=", b"cp_climate=")) for line in defaults))
            run_owner_profiles(self, work, [
                ({"dipo": a, "gpm": b}, [harness, stubs, dipo[a], gpm[b], Path(sdk).resolve()])
                for a, b in pairs
            ], legacy="0")
            carplay = build.host_library("d-carplay", "DCarPlay")
            for a, b in pairs:
                with self.subTest(dipo=a, gpm=b):
                    # 같은 펌웨어에 복원되는 두 앱만 결합한다. 각 프로세스는 자신의 공통 클래스가 앞선다.
                    paths = [harness, stubs, dipo[a], gpm[b], Path(sdk).resolve()]
                    run_test(paths, "kr.danpung.cpc.CarPlayPolicyTest", ["--layout-only", carplay], work, check_jni=True)
                    run_test([*paths, shipped_binder], "kr.danpung.cpc.DipoBinderPortTest", directory=work)
                    run_test([harness, stubs, gpm[b], dipo[a], Path(sdk).resolve()],
                             "kr.danpung.dnative.HostDAaTest", ["--climate-only"], work)
