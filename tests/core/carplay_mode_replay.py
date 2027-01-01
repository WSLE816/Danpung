"""후보와 일치하는 호스트 정적 라이브러리 및 복원 DEX에서 모드·래치를 검사한다."""
from functools import lru_cache
import io
import os
from pathlib import Path
import plistlib
import subprocess
import tempfile
import zipfile

from tests.core.carplay_host_fixture import compile_host

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


@lru_cache(maxsize=3)
def host_results(archive):
    if Path(os.environ["DANPUNG_CP_TEST_ARCHIVE"]).resolve() != Path(archive).resolve():
        raise ValueError("호스트 라이브러리 입력 후보 불일치")
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        probe = work / "replay"
        compile_host(HERE / "carplay_mode_probe.c", probe)
        stock = {"uuid": "Original", "widthPixels": 1920, "heightPixels": 720, "widthPhysical": 292,
                 "heightPhysical": 110, "viewArea": {"widthPixels": 1920, "heightPixels": 720}}
        (work / "stock.bplist").write_bytes(plistlib.dumps({"displays": [stock]}, fmt=plistlib.FMT_BINARY))
        subprocess.run([probe, work], cwd=work, check=True, timeout=30)
        read = lambda name, mode: plistlib.loads((work / f"{name}-{mode}.bplist").read_bytes())
        catalogs = [read("catalog", i) for i in (1, 2)]
        overlays = [read("overlay", i) for i in (1, 2)]
        record = (work / "danpung-cpc.link").read_text(encoding="ascii").splitlines()
        return catalogs, overlays, record


def replay_modes(archive):
    from tests.core.carplay_guest_fixture import run_guest
    catalogs, overlays, _ = host_results(archive)
    for mode, (catalog, patch) in enumerate(zip(catalogs, overlays), 1):
        accessories = catalog["pluginConfigs"][0]["accessories"]
        style, = [a for a in accessories if a["iid"] == 768]
        values = [item["initialValue"] for item in style["services"][0]["characteristics"]]
        if values != (["5Seater"] if mode == 1 else ["DBX"] * 3):
            raise AssertionError((mode, values))
        if mode == 2 and (len(accessories), style["version"]) != (12, "1.1"):
            raise AssertionError("S2 액세서리 또는 스타일 버전 불일치")
        main, panel = patch["displays"][0], patch["displayPanels"][0]
        if (panel["widthPhysical"], panel["heightPhysical"]) != (292, 110):
            raise AssertionError("wide panel dimensions changed")
        if set(main) & {"widthPixels", "heightPixels", "viewArea"} or main["viewAreas"][0]["widthPixels"] != 1920:
            raise AssertionError("wide main display dimensions changed")
    run_guest(archive, "cp34-modes")
    run_guest(archive, "arm-panel-events")
    run_guest(archive, "arm-caps-revoked")
    run_guest(archive, "arm-ax1-geometry")
    run_guest(archive, "arm-layout-latch")


def replay_latch(archive):
    from tests.core.carplay_guest_fixture import run_guest
    _, overlays, record = host_results(archive)
    if "uuid" in overlays[0]["displays"][0]:
        raise AssertionError("S1 메인 화면 UUID 덮어쓰기")
    values = dict(line.split("=", 1) for line in record)
    expected = dict(v="2", gen="17", first_end="4", real_end="2", bg_td_cnt="1", dt_http_ms="41",
                    last_scr_phase="2", last_scr_exp="512", last_scr_got="4", last_scr_err="-6722")
    if len(values) != 28 or len(record) != 28 or any(values.get(k) != v for k, v in expected.items()):
        raise AssertionError(values)
    run_guest(archive, "f09-latch")
    run_guest(archive, "arm-overlap")
    run_guest(archive, "arm-stale-leaf")


BRIDGES = (("HKMC_DiPO", "DCarPlayBridge", ROOT / "src/kr-cpclimate/java/kr/danpung/dnative"),
           ("Iap2ServerApp", "DIap2Bridge", ROOT / "src/kr-lanes"))


def compile_bridges(work, sdk):
    from tools import build
    for app, bridge, folder in BRIDGES:
        api = work / (app + "-api")
        build.compile_java([folder / (bridge + ".java"), ROOT / "src/kr-lanes/NativeFiles.java"], api, [sdk])
        build.compile_java([ROOT / "tests/lanes/RuntimeFixture.java",
                            ROOT / "tests/climate" / f"Host{bridge}Test.java"],
                           work / (app + "-fixture"), [api, sdk])


def replay_fallback(archive):
    from tests.core.carplay_guest_fixture import run_guest
    from tests.core.test_cp33_dclimate_rail import archive_dex, translate_rail
    from tools import check
    sdk = Path(os.environ["DANPUNG_ANDROID_JAR"]).resolve(strict=True)
    with zipfile.ZipFile(archive) as outer, zipfile.ZipFile(io.BytesIO(outer.read("packages/danpung.zip"))) as pkg:
        members = {n: pkg.read(n) for n in pkg.namelist()}
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        compile_bridges(work, sdk)
        for app, bridge, _ in BRIDGES:
            name, harness = "Host" + bridge + "Test", work / (app + "-fixture")
            count = 0
            for count, (_, data) in enumerate(archive_dex(archive, members, app), 1):
                jar = work / f"{app}-{count}.jar"
                roots = None if app == "HKMC_DiPO" else ("kr/danpung/dnative/" + bridge, "kr/danpung/dnative/NativeFiles")
                translate_rail(data, app, jar, roots=roots)
                check.run_test([harness, jar, sdk], "kr.danpung.dnative." + name, directory=work)
            if not count:
                raise AssertionError("후보 DEX 복원 결과 누락 " + app)
    for mode in ("cp35-fallback", "iap2-bind", "iap2-deferred"):
        run_guest(archive, mode)
