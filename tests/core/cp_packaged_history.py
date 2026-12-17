"""Fast·Universal·Native ZIP의 실제 파일을 순정 재적용 영수증·설정 보존 결과와 연결한다."""
import hashlib
import io
import json
import os
from pathlib import Path
import sys
import tempfile
from unittest import TestCase
import zipfile

from tests.core.candidate_artifacts import verified_image

ROOT = Path(__file__).resolve().parents[2]
if str(ROOT / "tools") not in sys.path:
    sys.path.insert(0, str(ROOT / "tools"))
from cp_history_check import backend_digest, native_chain_tier, universal_test_receipt, verify_backend_source  # noqa: E402
import package_format as fmt  # noqa: E402

# 전체 체인은 porter-fp, 차종 한정 Fast 시험 체인은 각 추가 프로필의 port 단계를 실행한다.
COMMON_STAGE_NAMES = frozenset({
    "stubs", "java-owner", "owner", "java-delete", "delete", "java-lanes", "lanes", "usbwifi-existing",
    "bluetooth", "dalvik-verify", "aanav-native", "cpcore-native", "iap2-native", "components", "manager",
    "package",
})
STAGE_NAMES = COMMON_STAGE_NAMES | {"porter-fp"}


def scoped_fast_test(receipt):
    return (not fmt.native_receipt(receipt) and not universal_test_receipt(receipt) and not fmt.all_fast_test_receipt(receipt)
            and receipt.get("test_build") is True)


def profile_labels(receipt):
    if not scoped_fast_test(receipt):
        return tuple(fmt.OFFICIAL_PROFILES)
    vehicles = tuple(receipt["vehicles"])
    if vehicles == ("neev040",):
        return ("neev040",)
    if vehicles not in (("neev",), ("neev", "ax1")):
        raise ValueError(f"알 수 없는 시험 패키지 차종 {vehicles}")
    return vehicles + tuple(v + "040" for v in vehicles)


def expected_delta_count(receipt):
    return {1: 7, 2: 14, 4: 28, 9: 47}[len(profile_labels(receipt))]


def profile_dex(chain, stages, receipt, model, app):
    if fmt.native_receipt(receipt):
        path = chain / "package/dex-compare" / ("restored-" + model) / (app + ".dex")
        expected = stages["package"]["dex_comparison"]["profiles"][model][app]["dex_sha256"]
        if stages["porter-fp"]["verify_" + model]["apps"][app]["rebuilt_dex_sha256"] != expected:
            raise AssertionError(f"{model}/{app}: Native와 Java 복원 DEX 불일치")
    elif scoped_fast_test(receipt):
        if model == "neev":
            import rebuild
            path = rebuild._final_dex_map(chain)[app]
            expected = stages["dalvik-verify"]["apps"][app]["dex_sha256"]
        else:
            path = (chain / (model + "-port") / (app + ".rebuilt.dex") if model == "ax1" else
                    chain / (model + "-port") / "dex" / (app + ".dex"))
            expected = stages[model + "-port"]["dex_sha256"][app]
    else:
        path = chain / "porter-fp" / ("verify-" + model) / (app + ".rebuilt.dex")
        expected = stages["porter-fp"]["verify_" + model]["apps"][app]["rebuilt_dex_sha256"]
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise AssertionError(f"{model}/{app} 복원 DEX SHA-256 불일치")
    return data


class PackagedHistory(TestCase):
    def test_cp28_firmware_specific_reflection_targets(self):
        archive = os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
        chain = os.environ.get("DANPUNG_CP_CHAIN_RECEIPT")
        if not archive or not chain:
            self.skipTest("INCOMPLETE 설치 ZIP과 일치하는 NEEV 복원 체인 필요")
        from port_neev040_reflection import _strings, verify_navi, verify_phone
        from dalvik_verify import _iter_method_ops

        receipt = Path(chain)
        stages = json.loads(receipt.read_bytes())["stages"]
        with zipfile.ZipFile(archive) as outer:
            build = json.loads(outer.read("BUILD_RECEIPT.json"))
            members = fmt.read_zip(outer.read("packages/danpung.zip"))
        stage = stages["package"]
        variant = build["package_variant"]
        expected = (stage["install_zip_sha256"] if scoped_fast_test(build) else
                    stage["install_zips"][variant]["sha256"])
        self.assertEqual(hashlib.sha256(Path(archive).read_bytes()).hexdigest(), expected)
        for model in profile_labels(build):
            v040 = model.endswith("040")
            def rebuilt(app):
                data = profile_dex(receipt.parent, stages, build, model, app)
                if build["package_variant"] == "fast":
                    outputs = {line.split("|")[3] for line in fmt.lp_table_rows(members, "danpung")
                               if line.split("|")[1] == app}
                    self.assertIn(hashlib.md5(data).hexdigest(), outputs)
                return data

            dex = verified_image(rebuilt("Iap2ServerApp"))
            service = "Lcom/tcc/iap2server/Iap2Service;"
            helper = "Lkr/danpung/usbexisting/DanpungExistingAp;"
            obj = "Ljava/lang/Object;"
            arg = "(Ljava/lang/Object;)Z"
            if v040:
                lock, handle, queue, handle_field = "ag", "ad", "dA", "cS"
                consumer, bridge, send = "w", "f", "aI"
            else:
                lock, handle, queue, handle_field = "getmLock", "getmHandleIap2", "mMsgQueue", "mHandleIap2"
                consumer, bridge, send = "Iap2Service$MsgConsumer", "access$1300", "OnSendWifiInformation"
            watched = {"getmLock", "getmHandleIap2", "mMsgQueue", "ag", "ad", "dA"}
            for name, expected in (("iap2Send", [lock, handle]), ("tryOfferIap12", [queue])):
                method = dex.classes[helper].methods[name, arg]
                self.assertEqual([s for s, _, _ in _strings(dex, method) if s in watched], expected)
            svc = dex.classes[service]
            for name, field, typ in ((lock, "mLock", obj), (handle, handle_field, "J")):
                method = svc.methods[name, "()" + typ]
                self.assertEqual(method.access_flags & 9, 1)  # public instance
                fields, _ = _iter_method_ops(dex, method.code_off)
                self.assertEqual([ref for _, _, ref in fields], [(service, field, typ)])
            self.assertTrue(svc.fields[queue, "Ljava/util/concurrent/BlockingQueue;"].is_static)

            # 큐 소비자 → 서비스 접근자 → Wi-Fi 전송 훅이 실제로 호출되는지 확인한다.
            route = [("Lcom/tcc/iap2server/" + consumer + ";", "run", "()V"),
                     (service, bridge, "(" + service + ")V"), (service, send, "()V"),
                     (helper, "iap2Send", arg)]
            for (cls, name, sig), target in zip(route, route[1:]):
                method = dex.classes[cls].methods[name, sig]
                _, calls = _iter_method_ops(dex, method.code_off)
                self.assertIn(target, [ref for _, _, ref in calls])
            layout = {"ceev": 139, "neev040": 40, "ax1040": 140, "nx4040": 140, "ceev040": 140, "cvev040": 240}.get(model, 39)
            self.assertEqual(verify_phone(rebuilt("PhoneProjection"), layout=layout), 11)
            if v040:
                self.assertEqual(verify_navi(rebuilt("HKMC_Navi_ExSL")), 2)

    def test_cp28_packaged_four_models_cold_and_upgrade(self):
        archive=os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
        chain=os.environ.get("DANPUNG_CP_CHAIN_RECEIPT")
        if not archive or not chain:
            self.skipTest("INCOMPLETE 검증 ZIP과 같은 파일을 시험한 4차종 체인 영수증 필요")
        raw=Path(archive).read_bytes()
        sha=lambda b: hashlib.sha256(b).hexdigest()
        raw_sha=sha(raw)
        chain_receipt=json.loads(Path(chain).read_bytes())
        stages=chain_receipt["stages"]
        with zipfile.ZipFile(io.BytesIO(raw)) as outer:
            inner=outer.read("packages/danpung.zip")
            receipt=json.loads(outer.read("BUILD_RECEIPT.json"))
            outer_members={n:outer.read(n) for n in outer.namelist()}
        required_stages = STAGE_NAMES
        neev_test = scoped_fast_test(receipt)
        universal_test = universal_test_receipt(receipt)
        native = fmt.native_receipt(receipt)
        self.assertEqual(native_chain_tier(chain_receipt), receipt["build_tier"] if native else None)
        full_fast = fmt.all_fast_test_receipt(receipt)
        paired = chain_receipt.get("with_fast_test") is True
        self.assertEqual(chain_receipt.get("universal_test") is True, universal_test or full_fast)
        self.assertEqual(full_fast, paired and receipt.get("package_variant") == "fast")
        if neev_test:
            required_stages = COMMON_STAGE_NAMES | {label + "-port" for label in profile_labels(receipt) if label != "neev"}
        self.assertLessEqual(required_stages,set(stages))
        self.assertTrue(all(x["pass"] for x in stages.values()))
        self.assertEqual(set(outer_members), fmt.OUTER_INSTALL_MEMBERS)
        self.assertEqual(receipt["outer_sources"], 0)
        verify_backend_source(receipt,backend_digest())
        self.assertEqual(sha(inner),receipt["package_sha256"])

        pkg_stage=stages["package"]
        variant=receipt.get("package_variant")
        install_zips=pkg_stage.get("install_zips")
        if isinstance(install_zips,dict) and variant in install_zips:
            self.assertEqual(install_zips[variant]["sha256"],raw_sha)
        else:
            self.assertEqual(pkg_stage["install_zip_sha256"],raw_sha)

        if neev_test:
            for model in profile_labels(receipt):
                result = (stages["dalvik-verify"]["apps"] if model == "neev" else
                          stages[model + "-port"]["dalvik_verify"])
                self.assertEqual(len(pkg_stage["native_results"][model]), 5)
                self.assertEqual(set(result), set(fmt.PORTER_APPS))
                self.assertTrue(all(x["pass"] and x["violations"] in (0, []) for x in result.values()))
        else:
            fp=stages["porter-fp"]
            self.assertEqual(fp["file_count"],28)
            native_by_var=pkg_stage.get("native_results_by_variant")
            if native:
                labels = profile_labels(receipt)
                self.assertEqual(set(install_zips), {"native"})
                self.assertEqual(set(native_by_var), {"native"})
                self.assertEqual(set(native_by_var["native"]), set(labels))
                self.assertNotIn("fast_deltas", pkg_stage)
                self.assertEqual(pkg_stage["install_zip_sha256"], raw_sha)
                pre = pkg_stage["native_preinstall"]
                self.assertEqual(pre["dcore_sha256"], receipt["members"]["bin/DCore"])
                self.assertEqual(set(pre["profiles"]), set(labels))
                comparison = pkg_stage["dex_comparison"]
                self.assertEqual(comparison["java_matches"], 63)
                self.assertEqual(comparison["arm_sha256"], receipt["members"][fmt.DEX_NATIVE_TOOL])
                self.assertEqual(comparison["index_sha256"], receipt["members"][fmt.DEX_NATIVE_INDEX])
                self.assertEqual(set(comparison["profiles"]), set(labels))
                for model in labels:
                    selected = pre["profiles"][model]
                    self.assertEqual(selected["selected"], "v040" if model.endswith("040") else "v039")
                    self.assertEqual(selected["native_rules"], 14)
                    self.assertTrue(selected["damaged_rule_rejected"])
                    self.assertEqual(selected["preinstall_runs"], 4)
                    self.assertEqual(len(set(selected["products"])), 4)
                    self.assertEqual(set(comparison["profiles"][model]), set(fmt.PORTER_APPS))
            if variant == "universal" or (install_zips and "universal" in install_zips):
                labels = profile_labels(receipt)
                pre = pkg_stage["universal_preinstall"]
                self.assertEqual(pre["dcore_sha256"], receipt["members"]["bin/DCore"])
                self.assertEqual(set(pre["profiles"]), set(labels))
                self.assertEqual(set(native_by_var["universal"]), set(labels))
                if universal_test and not paired:
                    self.assertEqual(set(install_zips), {"universal"})
                    self.assertEqual(pkg_stage["install_zip_sha256"], raw_sha)
                    self.assertEqual(set(native_by_var), {"universal"})
                    self.assertNotIn("fast_preinstall", pkg_stage)
                    self.assertNotIn("fast_matches_universal", pkg_stage)
                else:
                    if paired:
                        self.assertEqual(set(install_zips), {"universal", "fast"})
                        self.assertEqual(set(native_by_var), set(install_zips))
                        self.assertEqual(pkg_stage["install_zip_sha256"], install_zips["universal"]["sha256"])
                    self.assertEqual(set(pkg_stage["fast_matches_universal"]), set(labels))
                    self.assertEqual(native_by_var["universal"], native_by_var["fast"])
                for model in labels:
                    served = pre["profiles"][model]
                    self.assertEqual(served["selected"], "v040" if model.endswith("040") else "v039")
                    self.assertEqual(served["files_equal_to_porter_serve"], 28)
                    self.assertEqual(served["preinstall_runs"], 4)
                    self.assertEqual(len(set(served["products"])), 4)
                    if not universal_test or paired:
                        self.assertEqual(pkg_stage["fast_matches_universal"][model], list(fmt.PORTER_APPS))
                        fast = pkg_stage["fast_preinstall"]["profiles"][model]
                        self.assertEqual(fast["selected"], "exec")
                        self.assertEqual(fast["products"], served["products"])
            native_map=native_by_var[variant] if isinstance(native_by_var,dict) and variant in native_by_var else pkg_stage["native_results"]
            for model in profile_labels(receipt):
                self.assertEqual(len(native_map[model]),5)
                dv=fp["verify_"+model]["dalvik_verify"]
                self.assertEqual(set(dv), set(fmt.PORTER_APPS))
                self.assertTrue(all(x["pass"] and x["violations"]==0 for x in dv.values()))

        with zipfile.ZipFile(io.BytesIO(inner)) as pkg, tempfile.TemporaryDirectory() as tmp:
            names=pkg.namelist()
            self.assertEqual(len(names),len(set(names)))
            members={n:pkg.read(n) for n in names}
            self.assertEqual({n:sha(b) for n,b in members.items()},receipt["members"])
            meta=fmt.validate_nemesis_meta(members["NEMESIS.data"],members)
            self.assertFalse([n for n in names if n.startswith("files/native-porter/")
                              and n.rsplit("/",1)[-1] not in fmt.NATIVE_RUNTIME_NAMES])
            for role in fmt.LP_ROLES:
                info=fmt.lp_table(members,role)
                self.assertEqual(info["version"],fmt.PACKAGE_VERSION)
            dex_rows=fmt.lp_table_rows(members,"danpung")
            dex_engine=receipt.get("dex_engine",meta["dex_engine"])
            self.assertEqual(meta["dex_engine"],dex_engine)
            nemesis_data=members["NEMESIS.data"]
            sections,_=fmt.parse_ini_strict(nemesis_data.decode("utf-8"))
            if native:
                from .candidate_artifacts import native_outputs
                self.assertEqual(dex_engine, "exec")
                self.assertEqual(receipt["build_tier"], meta["build_tier"])
                self.assertEqual(meta["fast_delta_count"], 0)
                self.assertEqual(dex_rows, [])
                self.assertEqual(fmt.native_dex_index(members), members[fmt.DEX_NATIVE_INDEX])
                self.assertEqual(receipt["payload_sha256"], fmt.payload_sha256(members))
                self.assertEqual(sections["nemesis"]["models"], fmt.UNIVERSAL_MODELS)
                self.assertEqual(sections["nemesis"]["os"], ",".join(fmt.UNIVERSAL_SELECTORS))
                self.assertFalse(any(n.endswith(".lpd") or n.startswith("files/porter") for n in names))
                for app in fmt.PORTER_APPS:
                    outputs = native_outputs(archive, members, app)
                    self.assertEqual(tuple(m for m, _ in outputs), profile_labels(receipt))
            elif dex_engine=="exec":
                count = expected_delta_count(receipt)
                self.assertEqual(variant,"fast")
                self.assertEqual(receipt.get("fast_delta_count"),count)
                self.assertEqual(meta["fast_delta_count"],count)
                self.assertFalse(any(n.startswith(("files/porter/", "files/porter-")) for n in names))
                lpds=[n for n in names if n.endswith(".lpd")]
                self.assertEqual(len(lpds),count)
                self.assertEqual(len(dex_rows),count)
                self.assertTrue(all(n.startswith("patches/") and any(n.startswith(f"patches/{app}.") for app in fmt.PORTER_APPS) for n in lpds))
                if neev_test:
                    vehicles = receipt["vehicles"]
                    if vehicles == ["neev040"]:
                        selectors = fmt.NEEV040_SELECTORS
                        expected_models = "neev_kr"
                    elif "ax1" in vehicles:
                        selectors = fmt.NEEV_AX1_SELECTORS
                        expected_models = ",".join(v + "_kr" for v in vehicles)
                    else:
                        selectors = fmt.NEEV_SELECTORS
                        expected_models = ",".join(v + "_kr" for v in vehicles)
                    self.assertEqual(sections["nemesis"]["models"], expected_models)
                    self.assertEqual(sections["nemesis"]["os"], ",".join(selectors))
                else:
                    self.assertEqual(sections["nemesis"]["models"],fmt.MULTI_VEHICLE_MODELS)
                    self.assertEqual(sections["nemesis"]["os"],",".join(fmt.MULTI_VEHICLE_SELECTORS))
                self.assertIn(b"hook pre", members["scripts/pre.sh"])
                self.assertIn(b"variant=fast",members["BUILD"])
                if "build_tier" in receipt:
                    self.assertEqual(receipt["build_tier"], "fast-test" if neev_test or full_fast else "official-release")
                    self.assertIn(f"tier={receipt['build_tier']}".encode("ascii"), members["BUILD"])
                if "payload_sha256" in receipt:
                    self.assertEqual(receipt["payload_sha256"], fmt.payload_sha256(members))
            else:
                self.assertIn(variant,(None,"universal"))
                for generation, key in (("v039", "pack_files"), ("v040", "v040_pack_files")):
                    prefix = "files/porter-" + generation + "/"
                    packed = {n[len(prefix):]: sha(members[n]) for n in names if n.startswith(prefix)}
                    self.assertEqual(len(packed), 28)
                    self.assertEqual(packed, {k:v["sha256"] for k,v in fp[key].items()})
                self.assertFalse(any(n.endswith(".lpd") for n in names))
                self.assertEqual(dex_rows,[])
                if variant=="universal":
                    self.assertEqual(sections["nemesis"]["models"],fmt.UNIVERSAL_MODELS)
                    self.assertEqual(sections["nemesis"]["os"],",".join(fmt.UNIVERSAL_SELECTORS))
                    self.assertIn(b"variant=universal",members["BUILD"])
                    self.assertEqual(receipt["build_tier"], "fast-test" if universal_test else "official-release")
                    self.assertEqual(receipt["build_tier"], meta["build_tier"])
                    self.assertEqual(receipt["payload_sha256"], fmt.payload_sha256(members))
                else:
                    self.assertIn(b"models=neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr",nemesis_data)
            from .test_cpcc_layout_storage import CarPlayLayoutStorageTest
            for test in ("test_canonical_file_replacement_and_fallback", "test_defaults_update_and_removal_preserve_regular_slots"):
                with self.subTest(storage=test):
                    case = CarPlayLayoutStorageTest(test)
                    case.setUp()
                    try:
                        self.assertEqual(case.fixture.packaged_core, members["bin/DCore"])
                        getattr(case, test)()
                    finally:
                        case.doCleanups()
