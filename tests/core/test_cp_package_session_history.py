"""CP28. ZIP 설정·모델별 설치 결과, AP 제공자와 실제 첫 화면·재연결의 호스트 경계를 확인한다."""
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from tests.core.candidate_artifacts import verified_image
from . import test_cp_bootstrap_guard as b
from .test_cp_attach_history import verify_frame
from .cp_packaged_history import profile_labels, profile_dex, expected_delta_count, scoped_fast_test

HERE=Path(__file__).resolve().parent
ROOT=HERE.parents[1]
sys.path.insert(0,str(ROOT/"toolchain/chain"))


class PackageSessions(unittest.TestCase):
    def test_cp28_package_first_session_ap_and_collection_modes(self):
        from .test_cp_connection_history import android_jar
        sha=lambda raw:hashlib.sha256(raw).hexdigest()
        archive=os.getenv("DANPUNG_CP_TEST_ARCHIVE");chain=os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        shell=os.getenv("MKSH") or shutil.which("mksh");sdk=android_jar()
        if os.name!="posix" or not all([archive,chain,shell,sdk]):
            self.skipTest("INCOMPLETE 검증 ZIP·같은 체인 출력·POSIX mksh·SDK 필요")
        chain=Path(chain);data=Path(archive).read_bytes();stages=json.loads((chain/"chain-receipt.json").read_bytes())["stages"]
        with zipfile.ZipFile(io.BytesIO(data)) as z:
            pack=z.read("packages/danpung.zip");receipt=json.loads(z.read("BUILD_RECEIPT.json"))
        variant=receipt.get("package_variant")
        install_zips=stages["package"].get("install_zips")
        if isinstance(install_zips,dict) and variant in install_zips:
            self.assertEqual(install_zips[variant]["sha256"],sha(data))
        else:
            self.assertEqual(stages["package"]["install_zip_sha256"],sha(data))
        self.assertEqual(sha(pack),receipt["package_sha256"])
        if str(ROOT/"tools") not in sys.path:
            sys.path.insert(0,str(ROOT/"tools"))
        import package_format as fmt
        with zipfile.ZipFile(io.BytesIO(pack)) as z,tempfile.TemporaryDirectory() as tmp:
            tmp=Path(tmp);members={n:z.read(n) for n in ("BUILD","bin/DCore","dp-manager/control.sh","files/settings-default.conf")}
            for k,v in members.items():self.assertEqual(sha(v),receipt["members"][k])
            dex_engine=receipt.get("dex_engine","dex")
            stamped_dipo_outs=set()
            native = fmt.native_receipt(receipt)
            if native:
                self.assertEqual(dex_engine, "exec")
                self.assertFalse(any(n.endswith(".lpd") or n.startswith("files/porter") for n in z.namelist()))
                for gen in ("V039", "V040"):
                    path = f"files/dex-native/{gen}/HKMC_DiPO.dnp"
                    self.assertEqual(sha(z.read(path)), receipt["members"][path])
            elif dex_engine=="exec":
                self.assertEqual(variant,"fast")
                self.assertEqual(receipt.get("fast_delta_count"),expected_delta_count(receipt))
                self.assertFalse(any(n.startswith(("files/porter/", "files/porter-")) for n in z.namelist()))
                inner_members={n:z.read(n) for n in z.namelist() if not n.endswith("/")}
                for line in fmt.lp_table_rows(inner_members,"danpung"):
                    parts=line.split("|")
                    if parts[0]=="odex" and parts[1]=="HKMC_DiPO":
                        self.assertIn(parts[4],z.namelist())
                        stamped_dipo_outs.add(parts[3])
            else:
                for generation in ("v039", "v040"):
                    self.assertIn(f"files/porter-{generation}/delta/HKMC_DiPO.delta", z.namelist())
                self.assertFalse(any(n.endswith(".lpd") for n in z.namelist()))
            provider=next(n for n in z.namelist() if n.endswith("/provider.jar"))
            jar=z.read(provider);self.assertEqual(sha(jar),receipt["members"][provider])
            with zipfile.ZipFile(io.BytesIO(jar)) as j:
                provider_dex=verified_image(j.read("classes.dex"))
                self.assertIn("Lkr/danpung/grt/ProviderCore;",provider_dex.classes)
            out=tmp/"classes";out.mkdir()
            # Compile the real consumer/provider against the SDK. Their runtime calls
            # will use injected RF/clock/socket transport only in the host process.
            wifi=list((ROOT/"src/kr-usbwifi-existing").rglob("*.java"))
            wifi+=list((ROOT/"src/dp-usbwifi").rglob("*.java"))+[ROOT/"tests/wifi/android/ApFixture.java",HERE/"PackageApRuntime.java"]
            subprocess.run(["javac","-encoding","UTF-8","-cp",sdk,"-d",out,*wifi],check=True,timeout=90)
            stubs=dict(b.STUBS)
            del stubs["kr/danpung/cpc/AaDiag.java"]
            stubs["android/util/Log.java"]=stubs["android/util/Log.java"].replace(
                "public static int i(String tag, String msg) { return 0; }",
                'public static boolean sawSession; public static int i(String tag,String msg){if(msg.startsWith("cpsess "))sawSession=true;return 0;}')
            stubs["kr/danpung/cpc/BootstrapGuardTestRunner.java"]=b.HARNESS_JAVA
            src=tmp/"src";sources=[]
            for f,content in stubs.items():
                path=src/f;path.parent.mkdir(parents=True,exist_ok=True);path.write_text(content);sources.append(path)
            sources += [b.CPTHEME_JAVA/n for n in ("StartSession.java","DanpungTheme.java","CpLayoutDiag.java")]
            sources += [ROOT/"src/kr-cpclimate/java/kr/danpung/cpc"/n for n in ("AaDiag.java","CrashGuard.java")]
            sources += [b.CPTHEME_TEST,HERE/"AttachHistory.java",HERE/"PackageSession.java"]
            cp=os.pathsep.join([str(out),str(sdk)])
            subprocess.run(["javac","-encoding","UTF-8","-cp",cp,"-d",out,*sources],check=True,timeout=90)
            # Check that the declared package firmware and rebuilt DEX actually
            # contain the same tested functional entry points for each admitted model.
            desc=z.read("NEMESIS.data").decode()
            nemesis = fmt.parse_ini_strict(desc)[0]["nemesis"]
            if scoped_fast_test(receipt):
                models = ",".join(v.removesuffix("040") + "_kr" for v in receipt["vehicles"])
                self.assertEqual(nemesis["models"], models)
            elif variant=="fast":
                self.assertIn(f"models={fmt.MULTI_VEHICLE_MODELS}\n",desc)
                self.assertNotIn("*.KOR.*.V039.*",desc)
            elif variant in ("universal", "native"):
                self.assertEqual(nemesis["models"], fmt.UNIVERSAL_MODELS)
                expected = fmt.NATIVE_SELECTORS if variant == "native" else fmt.UNIVERSAL_SELECTORS
                self.assertEqual(nemesis["os"], ",".join(expected))
            from .test_f12_dlogd_ctl_lifecycle import ProcessLifecycle
            ProcessLifecycle.setUpClass()
            self.addCleanup(ProcessLifecycle.doClassCleanups)
            import fnmatch
            selectors = nemesis["os"].split(",")
            if variant in ("universal", "native"):
                # Exercise the actual ZIP, including unregistered domestic
                # products. A descriptor match still requires DCore admission.
                for generation in ("V038", "V039", "V040", "V041"):
                    product = f"OTHER.KOR.0000.{generation}.001.261103"
                    allowed = variant == "native" or generation in ("V039", "V040")
                    self.assertEqual(any(fnmatch.fnmatchcase(product, pat) for pat in selectors),
                                     allowed, product)
                    foreign = product.replace(".KOR.", ".EUR.")
                    self.assertFalse(any(fnmatch.fnmatchcase(foreign, pat) for pat in selectors), foreign)
            for label in profile_labels(receipt):
                model = label.removesuffix("040")
                firmware = model.upper() + ".KOR.0000." + ("V040.001.261103" if label.endswith("040") else "V039.001.260902")
                self.assertTrue(any(fnmatch.fnmatchcase(firmware, pat) for pat in selectors), label)
                app = "HKMC_DiPO"
                raw = profile_dex(chain, stages, receipt, label, app)
                if not scoped_fast_test(receipt):
                    row = stages["porter-fp"]["verify_"+label]["apps"][app]
                    self.assertIn(row["reply"], ("ok identical", "ok learned"))
                    self.assertEqual((row["conflicts"], row["refs_differ"], row["renames"]), (0, 0, []))
                    check = stages["porter-fp"]["verify_"+label]["dalvik_verify"][app]
                    self.assertTrue(check["pass"])
                    self.assertEqual(check["violations"], 0)
                if native:
                    self.assertEqual(sha(raw), stages["package"]["dex_comparison"]["profiles"][label][app]["dex_sha256"])
                elif dex_engine=="exec":
                    self.assertIn(hashlib.md5(raw).hexdigest(),stamped_dipo_outs)
                image=verified_image(raw)
                # C-25: the classes exercised below must be inside the DEX this candidate ships for every
                # dex:<App> the binding ledger assigns to this variant (not a fixed class-name guess).
                from cp_history_check import BINDING, load_binding
                bound=load_binding(BINDING)["cp28_package_first_session_ap_and_collection_modes"]
                self.assertIn("dex:"+app,bound["shipped_artifact"].split(";"))
                self.assertEqual(bound["archive_sha_check"],"required")
                self.assertNotIn("Lcom/ev6/cpwl/DanpungProjectionOwner$BtRetention;", image.classes)
                self.assertNotIn(b"keepWirelessBt", raw)
                self.assertIn("Lkr/danpung/cpc/StartSession;",image.classes)
                self.assertIn("Lkr/danpung/usbexisting/ExistingApClient;",image.classes)
                for log in ("off","on"):
                    with self.subTest(profile=label, collect=log):
                        root=tmp/(firmware+log);root.mkdir()
                        self.settings(root,members,firmware,model,log,receipt)
                        subprocess.run(["java","-cp",cp,"kr.danpung.cpc.PackageSession",root,model,log],
                                       cwd=root,check=True,timeout=20)
                        for i in (1,2):
                            episode=root/("session"+str(i))
                            self.assertEqual((episode/"frame.bin").read_bytes()[8],i)
                            verify_frame(self,episode)

    def settings(self,root,members,firmware,model,log,receipt):
        from .test_f12_dlogd_ctl_lifecycle import ProcessLifecycle
        owner = ProcessLifecycle()
        owner.setUp()
        h = owner.f
        try:
            self.assertEqual(h.core.read_bytes(), members["bin/DCore"])
            for key, value in (("ro.build.product", firmware), ("ro.mobis.onebindir", model + "_kr"),
                               ("ro.mobis.targetdir", "/system/onebin/" + model + "_kr")):
                (h.props / key).write_text(value)
            # 첫 연결 전 실제 ZIP의 BUILD와 DCore 설치 훅으로 내부 요청과 사용자 설정을 대조한다.
            (h.app/"BUILD").write_bytes(members["BUILD"])
            (h.nemesis/"danpung-native").mkdir()
            (h.root/"proc/sys/kernel/random/uuid").write_text("abcdef12-3456-4789-abcd-0123456789ab\n")
            post = subprocess.run([*h.command,"hook","post"], env=h.env, text=True,
                                  capture_output=True, timeout=40)
            self.assertEqual(post.returncode, 0, (post.stdout, post.stderr))
            settings = dict(line.split("=", 1) for line in (h.conf/"settings.conf").read_text().splitlines()
                            if "=" in line and not line.startswith("#"))
            trial = receipt.get("test_build") is True
            self.assertEqual(len(settings), 24)
            self.assertEqual(settings["log"], "off")
            self.assertNotIn("cp_climate_theme", settings)
            for key, prop, value in (
                    ("aa_version", "aa.version", "6.1"), ("aa_climate", "aa.climate", "1"),
                    ("cp_climate", "cp.climate", "1"), ("cp_theme", "cp.theme", "1"),
                    ("cp_keepbt", "cp.keepbt", "0"), ("cp_stability", "cp.stab", "1")):
                self.assertNotIn(key, settings)
                self.assertEqual((h.props/("persist.danpung." + prop)).read_text(), value, key)
            self.assertEqual((h.conf/"aa_version").read_bytes(), b"6.1\n")
            self.assertEqual((h.conf/"dev.mode").is_file(), trial)
            self.assertEqual(settings["aa_stock_lanes"], "off")
            self.assertEqual((h.props/"persist.danpung.aa.lanes").read_text(), "0")
            self.assertNotIn("always_lanes", settings)
            self.assertFalse((h.props/"persist.danpung.lanes.always").exists())
            for name in ("cpclimate.on", "cptheme.on"):
                self.assertEqual((h.conf/name).read_bytes(), b"on\n")
            if trial:
                label = receipt["label"]
                self.assertEqual((h.conf/"dev.mode").read_text(), f"v=1 build={label}\n")
                self.assertEqual((h.conf/"dev.origin").read_text(), f"v1 {label} fast-test\n")
                for key, value in (("cp_dock", "left"), ("cp_appearance", "auto"), ("cp_fps", "60")):
                    self.assertEqual(settings[key], value)
            else:
                self.assertEqual(settings["cp_dock"], "auto")
            owner.command("shell", "set", "log", log)
            state = owner.command("native", "ui-state").stdout.splitlines()
            self.assertIn("compat_tier=verified", state)
            self.assertIn("recording=" + ("1" if log == "on" else "0"), state)
            self.assertEqual((h.props/"persist.danpung.log").read_text(), "1" if log == "on" else "0")
            self.assertFalse((h.root/"data/property/persist.danpung.detail.log").exists())
            for name in ("cpclimate.on", "cptheme.on"):
                self.assertTrue((h.conf/name).is_file())
            shutil.copytree(h.conf, root/"data/nemesis/danpung-control")
            (root/"props").mkdir()
            for prop in h.props.iterdir():
                if prop.is_file() and prop.stat().st_size:
                    shutil.copyfile(prop, root/"props"/prop.name)
        finally:
            owner.doCleanups()
