"""검증한 NEEV V039 DEX 일곱 개를 V040 순정에 이식하고 전체 메서드 차분을 검증한다."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import shutil
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT / "toolchain/chain"), str(ROOT / "tools")]
import common
import dalvik_verify as dv
import package_format as fmt
import porter_stage as ps
import rebuild
from common import read_json, require, sha256_file, write_json
from port_neev040_reflection import V040_PHONE_LAYOUT, verify_navi, verify_phone
from v040_inputs import NEEV_ID, check_v040_inputs


def run_port(tools, stock039, stock040, chain, work, *, jni_elfs=None,
             profile_id=NEEV_ID, ref039_dir=None, ref040_dir=None,
             skip_ref040_pack: bool = False):
    donor = rebuild._final_dex_map(chain)
    stages = read_json(chain / "chain-receipt.json")["stages"]
    require(stages["dalvik-verify"]["pass"], "V039 Dalvik 검증 필요")
    verified = stages["dalvik-verify"]["apps"]
    hashes = {name: digest for report in verified.values()
              for name, digest in report.get("jni_bindings", {}).get("elf_sha256", {}).items()}
    if jni_elfs is None:
        directory = Path(os.environ.get("DANPUNG_D_NATIVE_DIR", chain / "d-native"))
        jni_elfs = rebuild.d_native_elfs(directory, hashes)
    require({name: sha256_file(elf) for name, elf in jni_elfs.items()} == hashes,
            "V039 검증 후 JNI ELF 변경")
    specs = dv.jni_specs_by_app(jni_elfs)
    for app, path in donor.items():
        require(sha256_file(path) == stages["dalvik-verify"]["apps"][app]["dex_sha256"],
                f"V039 검증 후 DEX 변경 {app}")
    edited039 = rebuild._collect_edited_methods(stages)
    check_v040_inputs(stock040, profile_id)
    work.mkdir(parents=True)
    common.ensure_case_sensitive_dir(work)
    final = work / "dex"
    final.mkdir()
    donor_hashes = {app: sha256_file(path) for app, path in donor.items()}
    if profile_id != NEEV_ID:
        require(ref040_dir is not None, "다른 차종 이식에는 같은 빌드의 NEEV V040 기준 팩이 필요합니다")
        require(read_json(ref040_dir / "donor-dex.json") == donor_hashes,
                "NEEV V040 기준 팩의 V039 입력 DEX가 다릅니다")
        return port_from_v040(tools, stock040, work, ref040_dir, specs, profile_id,
                              skip_ref040_pack=skip_ref040_pack)
    def script(name, *args):
        common.run_cmd([sys.executable, "-X", "utf8", "-I", "-B", ROOT / "tools" / name, *args],
                       log_path=work / (name + ".log"), env=tools.env_with_libs())

    def iap():
        assigned = specs["Iap2ServerApp"]
        receipt = ["--lanes-receipt", chain / "java-lanes/compile/compile-receipt.json"] if assigned else []
        if "libDLanes.so" in assigned:
            receipt.extend(["--lanes-elf", assigned["libDLanes.so"]])
        if stages["usbwifi-existing"]["apps"]["Iap2ServerApp"]["closure"].get("pruned_methods"):
            receipt.extend(["--closure-receipt", chain / "chain-receipt.json"])
        if "libDCarPlay.so" in assigned:
            receipt.extend(["--carplay-elf", assigned["libDCarPlay.so"]])
        if "libDWireless.so" in assigned:
            receipt.extend(["--wireless-elf", assigned["libDWireless.so"]])
        script("port_neev040_iap2.py", "--stock", stock040, "--profile-id", profile_id, "--java", tools.java,
               "--cp", tools.smali_cp, "--donor", donor["Iap2ServerApp"],
               "--donor-sha256", stages["usbwifi-existing"]["apps"]["Iap2ServerApp"]["dex_sha256"],
               *receipt, "--out", work / "iap")
        shutil.copyfile(work / "iap/Iap2ServerApp.dex", final / "Iap2ServerApp.dex")

    # iap는 V039 donor만 사용하므로 ref039 생성과 동시에 병렬 시작한다.
    with ThreadPoolExecutor(max_workers=3) as pool:
        f_iap = pool.submit(iap)
        if ref039_dir is None:
            cls, pack, _, _, _ = ps.build_reference_pack(
                tools, stock039, donor, work / "ref039", edited039,
                allow_committed_reuse=skip_ref040_pack,
            )
        else:
            pins = read_json(ref039_dir / "porter-pins.json")
            require({app: row["output_sha256"] for app, row in pins["reference_dex"].items()} == donor_hashes,
                    "V039 기준 팩의 원본 DEX가 다릅니다")
            cls, pack = checked_pack(ref039_dir, pins)

        def apps():
            script("port_neev040_apps.py", "--stock039", stock039, "--stock040", stock040, "--profile-id", profile_id,
                   "--pack", pack, "--java", tools.java, "--smali-cp", tools.smali_cp, "--out", work / "apps",
                   "--skip-dalvik-subset",
                   *(arg for elf in jni_elfs.values() for arg in ("--jni-elf", elf)))
            for app in ("Bluetooth", "HKMC_DiPO", "HKMC_GPM"):
                shutil.copyfile(work / "apps" / (app + ".dex"), final / (app + ".dex"))

        def remaining():
            batches = [
                ("btsettings", ["HKMC_BtSettings"]),
                ("phone-navi", ["PhoneProjection", "HKMC_Navi_ExSL"]),
            ]

            def _serve_batch(item):
                tag, app_list = item
                sub_work = work / f"serve-{tag}"
                ps.verify_porter_serve(tools, cls, pack, stock040, app_list, sub_work,
                                       verify_dalvik=False, jni_specs_by_app=specs)
                for app in app_list:
                    shutil.copyfile(sub_work / (app + ".rebuilt.dex"), final / (app + ".dex"))

            with ThreadPoolExecutor(max_workers=len(batches)) as serve_pool:
                list(serve_pool.map(_serve_batch, batches))
            verify_phone((final / "PhoneProjection.dex").read_bytes())
            verify_navi((final / "HKMC_Navi_ExSL.dex").read_bytes())

        futures = [f_iap, pool.submit(apps), pool.submit(remaining)]
        for job in futures:
            job.result()
    report = verify_port(tools, stock040, work, cls, specs, profile_id,
                         skip_ref040_pack=skip_ref040_pack)
    write_json(work / "donor-dex.json", donor_hashes)
    return report


def checked_pack(directory, pins):
    pack = directory / "pack"
    files = {p.relative_to(pack).as_posix(): p for p in pack.rglob("*") if p.is_file()}
    require(files.keys() == pins["files"].keys() and len(files) == 28, "기준 팩 28파일 누락 또는 추가")
    for name, path in files.items():
        require(sha256_file(path) == pins["files"][name]["sha256"], f"기준 팩 파일 변경: {name}")
    return directory / "porter-build/classes", pack


def port_from_v040(tools, stock040, work, ref040_dir, specs, profile_id, *,
                   skip_ref040_pack: bool = False):
    pins = read_json(ref040_dir / "porter-pins.json")
    require(pins["profile_id"] == NEEV_ID and pins["package_version"] == fmt.PACKAGE_VERSION,
            "NEEV V040 기준 팩 식별자 또는 버전 불일치")
    cls, pack = checked_pack(ref040_dir / "ref040", pins)
    served = ps.verify_porter_serve(tools, cls, pack, stock040, fmt.PORTER_APPS, work / "serve",
                                    verify_dalvik=False, jni_specs_by_app=specs)
    for app in fmt.PORTER_APPS:
        shutil.copyfile(work / "serve" / (app + ".rebuilt.dex"), work / "dex" / (app + ".dex"))
    model, = (k for k, pid in fmt.OFFICIAL_PROFILES.items() if pid == profile_id)
    verify_phone((work / "dex/PhoneProjection.dex").read_bytes(), layout=V040_PHONE_LAYOUT[model])
    verify_navi((work / "dex/HKMC_Navi_ExSL.dex").read_bytes())
    report = verify_port(tools, stock040, work, cls, specs, profile_id,
                         skip_ref040_pack=skip_ref040_pack)
    report["v040_reference_serve"] = served
    return report


def fast_reference_rows(tools, stock040, work, pins):
    """Pin test Fast deltas to the NEEV reference DEX bytes before porter normalization."""
    rows = {}
    for app, ref in pins["reference_dex"].items():
        stock = (stock040 / ref["stock_rel"]).read_bytes()
        patched = (work / "dex" / (app + ".dex")).read_bytes()
        require(common.sha256_bytes(stock) == ref["stock_sha256"] and
                common.sha256_bytes(patched) == ref["output_sha256"], f"V040 기준 입출력 지문 불일치 {app}")
        delta = common.create_lpd(stock, patched, tools.bsdiff_path)
        require(common.apply_lpd(stock, delta) == patched, f"V040 기준 LPD1 복원 불일치 {app}")
        rows[app] = {"stock_md5": ref["stock_md5"], "pkg_delta": f"patches/{app}.{ref['stock_md5'][:8]}.lpd",
                     "delta_sha256": common.sha256_bytes(delta), "out_md5": ref["out_md5"],
                     "output_sha256": ref["output_sha256"]}
    return rows


_ORIG_DIFF_TARGET_EDITED_METHODS = ps._diff_target_edited_methods


def _diff_methods_in_memory(tools, stock040: Path, dex_map: dict[str, Path], work: Path) -> dict[str, dict[str, set[str]]]:
    """Neev040Apps diff-methods로 7개 앱의 API 17 메서드 차분을 단일 JVM 메모리에서 일괄 계산한다(디스크 .smali 0건)."""
    import port_neev040_apps as pna

    cls_dir = pna.ensure_neev040_classes(tools.java, tools.smali_cp, tools.cache)
    cp = os.pathsep.join([str(cls_dir), tools.smali_cp])
    diff_dir = work / "diff"
    diff_dir.mkdir(parents=True, exist_ok=True)
    out_json = diff_dir / "diff-all.json"
    common.run_cmd([
        tools.java, *common.java_base_opts(), "-Xmx2560m", "-cp", cp,
        "porter.Neev040Apps", "diff-methods", stock040, out_json,
        *(f"{app}={dex_map[app]}" for app in fmt.PORTER_APPS if app in dex_map),
    ], log_path=diff_dir / "diff-all.log")
    raw = read_json(out_json)
    return {app: {c: set(ms) for c, ms in raw[app].items()} for app in fmt.PORTER_APPS}


def verify_port(tools, stock040, work, cls, jni_specs_by_app, profile_id=NEEV_ID, *,
                skip_ref040_pack: bool = False):
    dex = {app: work / "dex" / (app + ".dex") for app in fmt.PORTER_APPS}
    if tools is not None and ps._diff_target_edited_methods is _ORIG_DIFF_TARGET_EDITED_METHODS:
        edited = _diff_methods_in_memory(tools, stock040, dex, work)
    else:
        edited = {app: ps._diff_target_edited_methods(tools, cls, stock040 / "app" / (app + ".odex"),
                                                      stock040 / "framework", stock040 / "app", path,
                                                      work / "diff" / app)
                  for app, path in dex.items()}
    require("handleMessage(Landroid/os/Message;)V" in edited["Bluetooth"][
        "Lcom/broadcom/bt/service/btcmservice/t;"], "Bluetooth t.handleMessage 변경 범위 누락")
    report = dv.verify_all_apps(dex, stock040, edited_methods_by_app=edited,
                                jni_specs_by_app=jni_specs_by_app, fail_on_error=False)
    write_json(work / "dalvik-verify.json", report)
    require(report["pass"] and all(not r["unresolved_fields"] and not r["unresolved_methods"]
                                   for r in report["apps"].values()), "V040 Dalvik 검증 실패")
    classes = None
    if not skip_ref040_pack:
        _, _, files, _, classes = ps.build_reference_pack(tools, stock040, dex, work / "ref040",
                                                          edited, firmware="261103")
        pins = ps.build_porter_pins_doc(stock040, dex, files,
                                        existing_pins_path=ROOT / "profiles" / profile_id / "porter-pins.json")
        pins["profile_id"] = profile_id
        write_json(work / "porter-pins.json", pins)
        if profile_id == NEEV_ID:
            write_json(work / "fast-reference-rows.json", fast_reference_rows(tools, stock040, work, pins))
    return {
        "pass": True,
        **({"delta_classes": classes} if classes is not None else {}),
        "ref040_pack_skipped": bool(skip_ref040_pack),
        "dalvik_verify": report["apps"],
        "dex_sha256": {app: sha256_file(path) for app, path in dex.items()},
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("stock039", "stock040", "chain039", "out"):
        parser.add_argument("--" + key, type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--profile-id", default=NEEV_ID)
    parser.add_argument("--ref039-dir", type=Path)
    parser.add_argument("--ref040-dir", type=Path)
    parser.add_argument("--skip-ref040-pack", action="store_true",
                        help="Dalvik 7/7·JNI·reflection 검증은 유지하고 미사용 V040 Universal 포터 레퍼런스 팩 생성만 생략")
    args = parser.parse_args()
    require(not args.out.exists() and not any(args.out.is_relative_to(p) for p in
            (ROOT, args.stock039, args.stock040, args.chain039)), "새 외부 출력 경로 필요")
    result = run_port(common.ToolEnv(common.default_cache_dir()), args.stock039, args.stock040,
                      args.chain039, args.out, profile_id=args.profile_id,
                      ref039_dir=args.ref039_dir, ref040_dir=args.ref040_dir,
                      skip_ref040_pack=args.skip_ref040_pack)
    write_json(args.out / "receipt.json", result)
