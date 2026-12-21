"""테마와 화면 전환의 호스트 경계. 각 시험은 실제 C 또는 Java 구현을 호출한다."""
import hashlib
import io
import json
import os
import plistlib
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

from tests.core.candidate_artifacts import verified_image
from tools.package_format import read_fast_delta
from tests.core.carplay_host_fixture import compile_host
from tests.core.logd_archive_fixture import logd_members, qemu_arm

import zipfile

ROOT=Path(__file__).resolve().parents[2]
CLIMATE=ROOT/"tests/climate"


class DisplayHistory(unittest.TestCase):
    def c_run(self, source, inputs=((),)):
        if not sys.platform.startswith("linux"):
            self.skipTest("INCOMPLETE Linux의 파일 잠금·경과시계 시험")
        cc=os.getenv("CC") or shutil.which("cc")
        cached=Path.home()/".cache/danpung/zig/zig-x86_64-linux-0.17.1/zig"
        cmd=[cc] if cc else [str(cached),"cc"] if cached.is_file() else []
        if not cmd:
            self.skipTest("INCOMPLETE 허용된 호스트 C 컴파일러 필요")
        with tempfile.TemporaryDirectory() as name:
            work=Path(name);exe=work/"replay"
            compile_host(source, exe)
            for i,args in enumerate(inputs):
                with self.subTest(case=args):
                    run=work/str(i);run.mkdir()
                    subprocess.run([exe,*args],cwd=run,check=True,timeout=20)

    def test_cp13_paired_features_setup_and_compact_display(self):
        self.c_run(CLIMATE/"cp_pair_native.c")
        self.c_run(CLIMATE/"cp_appearance_native.c")

    def test_cp26_partial_teardown_and_explicit_final(self):
        self.c_run(Path(__file__).with_name("cp_teardown_history.c"),
                   [(x,) for x in ("partial","whole","server","control","lp")])

    def test_f08_appearance_response_and_audio_scope(self):
        self.c_run(CLIMATE/"cp_appearance_native.c")
        base=os.getenv("DANPUNG_F08_BASELINE_AUDIO")
        candidate=os.getenv("DANPUNG_F08_CANDIDATE_AUDIO")
        from tests.core.carplay_guest_fixture import native_output_pins, pinned_native_bytes, restored_native_path
        out = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        pins = native_output_pins(out, archive)
        name = "libCarPlayAudio.so"
        if candidate:
            pinned_native_bytes(candidate, name, pins)
        if out or archive:
            candidate = restored_native_path(out, archive, name)
            pinned_native_bytes(candidate, name, pins)
        if not base or not candidate or not Path(base).is_file():
            self.skipTest("INCOMPLETE 비교할 배포본·후보 NEEV Audio 출력 필요")
        env=dict(os.environ)
        if path:=env.get("DANPUNG_UNICORN_PATH"):
            env["PYTHONPATH"]=path
        subprocess.run([sys.executable,"-B",Path(__file__).with_name("cp_audio_transition_arm.py"),
                        base,candidate],check=True,timeout=45,stdout=subprocess.DEVNULL,env=env)

    def test_f08_three_appearance_targets_and_callbacks(self):
        self.c_run(CLIMATE/"cp_appearance_native.c",[(),("v2-setting",)])

    def test_f08_info_night_mode_and_stock_scalar_codes(self):
        with tempfile.TemporaryDirectory() as temp:
            exe=Path(temp)/"appearance"
            compile_host(CLIMATE/"cp_appearance_native.c", exe)
            for setting, night in ((0,-1),(0,0),(0,1),(1,1),(2,0)):
                for scalar in (False, 7, "numeric", {"vendor": 1}):
                    stock={"nightMode": scalar, "appearanceDefault": scalar,
                           "displays": [{"uuid":"Stock_Main","widthPixels":1920,"heightPixels":720}]}
                    raw=subprocess.check_output([exe,"overlay",str(setting),str(night)],
                                                input=plistlib.dumps(stock,fmt=plistlib.FMT_BINARY))
                    overlay=plistlib.loads(raw)
                    self.assertNotIn("appearanceDefault",overlay)
                    desired=night if not setting else setting-1
                    if desired < 0:
                        self.assertNotIn("nightMode",overlay)
                    else:
                        self.assertIs(overlay["nightMode"],bool(desired))

    def compile_ui_sync(self, tmp):
        home=os.getenv("JAVA_HOME")
        j=Path(home)/"bin" if home else None
        ext=".exe" if os.name=="nt" else ""
        java=(j/("java"+ext) if j and (j/("java"+ext)).is_file() else shutil.which("java"))
        javac=(j/("javac"+ext) if j and (j/("javac"+ext)).is_file() else shutil.which("javac"))
        if not java or not javac:
            self.skipTest("INCOMPLETE UiSync 패널 JVM 시험에 JDK 필요")
        cp=ROOT/"src/kr-cpclimate/java/kr/danpung/cpc"
        dnative=ROOT/"src/kr-cpclimate/java/kr/danpung/dnative"
        subprocess.run([javac,"-encoding","UTF-8","-d",tmp,cp/"OpackCodec.java",
                        ROOT/"src/kr-lanes/NativeFiles.java",
                        cp/"CpAppearance.java",dnative/"DCarPlayBridge.java",
                        CLIMATE/"CpStreamBridgeFixture.java",
                        CLIMATE/"UiSyncPanelHistory.java"], check=True,timeout=45)
        return java, javac

    def test_f08_ui_sync_plugin_display_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            java, _ = self.compile_ui_sync(tmp)
            subprocess.run([java,"-cp",tmp,"kr.danpung.cpc.UiSyncPanelHistory"],check=True,timeout=15)

    def test_f08_phone_appearance_notification_ack_and_numeric_log(self):
        with tempfile.TemporaryDirectory() as tmp:
            java, javac = self.compile_ui_sync(tmp)
            def replay(log_value, *args):
                result = subprocess.run([java, f"-Dpersist.danpung.log={log_value}", "-cp", tmp,
                                         "kr.danpung.cpc.UiSyncPanelHistory", *args],
                                        capture_output=True, text=True, check=True, timeout=15)
                return [line for line in result.stdout.splitlines() if line.startswith("DanpungTheme ")]

            stubs = {
                "SystemProperties": """package android.os;
public class SystemProperties {
    public static int getInt(String key, int fallback) { return Integer.getInteger(key, fallback); }
}""",
                "Log": """package android.util;
public class Log {
    public static int i(String tag, String message) { System.out.println(tag + " " + message); return 0; }
}""",
            }
            sources = []
            for name, code in stubs.items():
                path = Path(tmp) / (name + ".java")
                path.write_text(code, encoding="utf-8", newline="\n")
                sources.append(path)
            subprocess.run([javac, "-d", tmp, *sources], check=True, timeout=45)
            self.assertEqual(replay(0), [])
            codes = [(0,1), (9,-1), (99,99), (-1,-1), (99,99), (1,0)]
            for args, sequence in (((), range(1, 7)), (("wrap-seq",), (2147483647, 1, 2, 3, 4, 5))):
                self.assertEqual(replay(1, *args), [
                    f"DanpungTheme cpuisync v=1 seq={seq} cmd=19 ui={ui} map={map_code}"
                    for seq, (ui, map_code) in zip(sequence, codes)
                ])

    def test_f08_appearance_and_compact_log_privacy(self):
        cached = Path.home()/".cache/danpung/privacy-mksh-R43/mksh"
        shell = os.getenv("MKSH") or (cached if cached.is_file() else shutil.which("mksh"))
        if not shell:
            self.skipTest("INCOMPLETE Android 로그 필터용 mksh 필요")
        valid = [
            ("DanpungTheme", "cpuisync v=1 seq=8 cmd=19 ui=99 map=-1"),
            ("DanpungLane", "aacompact v=1 seq=9 vid=1280x768 reg=800x480 surf=800x480 dpi=216"),
            ("TccCarPlay", "### danpung-info-appear night=0 set=1 stock_nm=-1 stock_ad=89"),
            ("TccCarPlay", "### danpung-appearance target=2 mode=0 setting=1 serial=3 status=-6735"),
        ]
        rows = []
        for tag, body in valid:
            prefix = {"TccCarPlay": "[AirPlay] ",
                      "DanpungLane": "2026-12-05 10:00:00.000 t=231 up=1 src=aa "}.get(tag, "")
            for msg in (body, body + " private=FIELD_CANARY", body.replace("=", "=FIELD_CANARY", 1)):
                rows.append(f"12-05 10:00:00.001 12 13 I {tag}: {prefix}{msg}\n")
        rows.append("12-05 10:00:00.001 12 13 I DanpungLane: src=aa outside_lane_schema FIELD_CANARY\n")
        payload = "".join(rows).encode()
        from tests.core.test_dlogd_parity import R3Oracle, World
        qemu = qemu_arm()
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            members = logd_members((), with_dcore=True)
            exe = work / "DCore"
            exe.write_bytes(members["DCore"])
            exe.chmod(0o755)
            oracle = R3Oracle(str(shell))
            for kind, output in (("basic", "events.txt"), ("detail", "detail.txt")):
                with self.subTest(kind=kind):
                    logs = []
                    for label in ("mksh", "qemu-arm"):
                        world = World(work / f"{label}-{kind}")
                        seg = world.seg()
                        if label == "mksh":
                            out = oracle.run(world, kind, seg, data=payload, timeout=30)
                            self.assertEqual(out.rc, 0, out)
                        else:
                            subprocess.run([qemu, exe, "logd", kind, seg], input=payload,
                                           env=world.env(True), check=True, timeout=30)
                        retained = (seg / output).read_bytes()
                        for _, body in valid:
                            self.assertEqual(retained.count(body.encode()), 1, (label, body))
                        for artifact in seg.rglob("*"):
                            if artifact.is_file():
                                self.assertNotIn(b"FIELD_CANARY", artifact.read_bytes(), (label, artifact.name))
                        logs.append(retained)
                    self.assertEqual(logs[0], logs[1], output)
                    print(f"f08 bin/DCore={hashlib.sha256(members['DCore']).hexdigest()} logd {kind} "
                          f"rows={len(rows)} valid={len(valid)} canary=0 {output}={hashlib.sha256(logs[1]).hexdigest()} "
                          "mksh=qemu-arm", flush=True)

    def test_f08_post_uisync_appearance_resync_and_initial_day_mode(self):
        if not sys.platform.startswith("linux"):
            self.skipTest("INCOMPLETE Linux C 컴파일러 및 POSIX 파일 잠금 시험 필요")
        cc=os.getenv("CC") or shutil.which("cc")
        cached=Path.home()/".cache/danpung/zig/zig-x86_64-linux-0.17.1/zig"
        cmd=[cc] if cc else [str(cached),"cc"] if cached.is_file() else []
        if not cmd:
            self.skipTest("INCOMPLETE 허용된 호스트 C 컴파일러 필요")
        if str(ROOT/"toolchain/chain") not in sys.path:
            sys.path.insert(0,str(ROOT/"toolchain/chain"))
        import dalvik_verify as dv
        from . import test_dipo_owner as owner
        from .test_cp_bt_listener_history import Listener, Ref
        from .test_cp_lifecycle_history import _chain_matches_archive
        from .test_cp33_dclimate_rail import archive_dex
        from tools.build import jdk

        archive=os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env=os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        failures=[]

        self.c_run(CLIMATE/"cp_appearance_native.c", [("post-uisync-resync",)])

        # Part (b-1): Java DanpungProjectionOwner.consumeInitialNightMode(Object) lifecycle check (reflection-safe on r2).
        driver="""\
package com.ev6.cpwl;
import java.lang.reflect.Method;
import static com.ev6.cpwl.OwnerRegressionSuite.*;

public final class InitialNightModeTest {
    public static void main(String[] args) throws Exception {
        Method consume;
        try {
            consume = DanpungProjectionOwner.class.getMethod("consumeInitialNightMode", Object.class);
        } catch (NoSuchMethodException e) {
            System.err.println("FAIL: missing DanpungProjectionOwner.consumeInitialNightMode(Object)");
            System.exit(1);
            return;
        }
        reset(false);
        Object svcA = new Object();
        Object svcB = new Object();
        check(!Boolean.TRUE.equals(consume.invoke(null, svcA)), "before activation must be false");
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        check(Boolean.TRUE.equals(consume.invoke(null, svcA)), "1st consume after cpAutoActivated must be true");
        check(!Boolean.TRUE.equals(consume.invoke(null, svcA)), "2nd consume in same session must be false");
        check(!Boolean.TRUE.equals(consume.invoke(null, svcB)), "other service instance must be false");
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        DanpungProjectionOwner.cpAutoFinalized(svcA);
        check(!Boolean.TRUE.equals(consume.invoke(null, svcA)), "cpAutoFinalized must clear pending initial night mode");
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        DanpungProjectionOwner.finalized(cp, 1);
        check(!Boolean.TRUE.equals(consume.invoke(null, svcA)), "finalized must clear pending initial night mode");
        DanpungProjectionOwner.cpAutoActivated(svcA, 1);
        check(Boolean.TRUE.equals(consume.invoke(null, svcA)), "new session activation re-arms 1x initial night mode");
        check(!Boolean.TRUE.equals(consume.invoke(null, svcA)), "2nd consume after reconnect must be false");
        System.out.println("initial_night_mode_owner=ok");
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            jwork=Path(tmp)
            files=dict(owner.STUBS)
            files["com/ev6/cpwl/OwnerRegressionSuite.java"]=owner.TEST_MAIN_JAVA
            files["com/ev6/cpwl/InitialNightModeTest.java"]=driver
            paths=[owner.ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java", owner.OWNER_SRC,owner.DELETE_SRC]
            for rel,data in files.items():
                p=jwork/rel
                p.parent.mkdir(parents=True,exist_ok=True)
                p.write_text(data,encoding="utf-8",newline="\n")
                paths.append(p)
            subprocess.run([jdk("javac"),"-encoding","UTF-8","-Xlint:none","-d",str(jwork),*map(str,paths)],
                           check=True,timeout=120)
            proc=subprocess.run([jdk("java"),"-cp",str(jwork),"com.ev6.cpwl.InitialNightModeTest"],
                                cwd=jwork,capture_output=True,text=True,timeout=30)
            if proc.returncode!=0:
                failures.append("owner-java: "+(proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}"))

        # Part (b-2): Candidate HKMC_DiPO.dex / HKMC_DiPO.delta DipoService initial setNightMode(false) bypass VM check.
        DIPO_CLS="Lcom/daudio/app/dipo/service/DipoService;"
        EB_CLS="Lcom/daudio/app/dipo/e/b;"
        OWNER_CLS="Lcom/ev6/cpwl/DanpungProjectionOwner;"

        class NightModeVm(Listener):
            def __init__(self, dex, dipo_ref):
                super().__init__(dex)
                self.dipo_ref=dipo_ref
                self.initial_pending=True
                self.sent_modes=[]
                self.logs=[]
            def exec(self, kind, name, proto, args, entry=0, init=None, bounds=None):
                off=self.d.classes[kind].methods[name,proto].code_off
                nreg,narg,_,_=struct.unpack_from("<4H",self.d.data,off)
                count=struct.unpack_from("<I",self.d.data,off+12)[0]
                unit=struct.unpack_from("<%dH"%count,self.d.data,off+16)
                regs=[0]*nreg
                assert narg==len(args)
                regs[-narg:]=args
                pc=entry
                result=0
                for _ in range(400):
                    ins=unit[pc];op=ins&255;ab=ins>>8;a=ab&15;b=ab>>4
                    size=dv._INSN_WIDTH[op]
                    if op==0x0e:return
                    elif op in (0x0a,0x0c):regs[ab]=result
                    elif op==0x12:regs[a]=(b-16) if (b&8) else b
                    elif op==0x1a:regs[ab]=self.d.strings[unit[pc+1]]
                    elif op==0x22:regs[ab]=Ref(self.d.types[unit[pc+1]])
                    elif op==0x28:pc+=(ab-256) if (ab&128) else ab;continue
                    elif op==0x29:
                        off16=unit[pc+1];pc+=(off16-65536) if (off16&32768) else off16;continue
                    elif op in (0x32,0x33,0x38,0x39):
                        if op==0x32:branch=regs[a]==regs[b]
                        elif op==0x33:branch=regs[a]!=regs[b]
                        else:branch=(regs[ab]==0)==(op==0x38)
                        if branch:
                            off16=unit[pc+1];pc+=(off16-65536) if (off16&32768) else off16;continue
                    elif op in (0x54,0x55):
                        _,key,_=self.d.field_ids[unit[pc+1]]
                        regs[a]=regs[b].fields.get(key,0)
                    elif op in (0x5b,0x5c):
                        _,key,_=self.d.field_ids[unit[pc+1]]
                        regs[b].fields[key]=regs[a]
                    elif op==0x62:
                        regs[ab]="DipoService"
                    elif op in (0x6e,0x70,0x71):
                        packed=unit[pc+2];ids=[(packed>>(4*i))&15 for i in range(4)]+[a]
                        result=self.invoke(self.d.method_ids[unit[pc+1]],[regs[k] for k in ids[:b]])
                    else:
                        raise AssertionError(("NightModeVm unhandled opcode",name,pc,hex(op)))
                    pc+=size
                raise AssertionError("unbounded DipoService nightMode method")
            def invoke(self, ref, args):
                owner_cls,mname,proto=ref
                if ref==(OWNER_CLS,"cpAppearanceNight","(Ljava/lang/Object;Z)Z"):
                    assert args[0] is self.dipo_ref
                    return args[1]  # Vehicle-following setting in this duplicate-suppression test.
                if owner_cls==OWNER_CLS and mname=="consumeInitialNightMode" and proto=="(Ljava/lang/Object;)Z":
                    if args[0] is self.dipo_ref and self.initial_pending:
                        self.initial_pending=False
                        return 1
                    return 0
                if owner_cls==EB_CLS and mname=="setNightMode" and proto=="(Z)V":
                    self.sent_modes.append(bool(args[1]))
                    return 0
                if owner_cls=="Lcom/daudio/app/dipo/a/a;" and mname in ("d","i","w","e"):
                    self.logs.append(args[1])
                    return 0
                if owner_cls=="Ljava/lang/StringBuilder;":
                    return args[0]
                raise AssertionError(("NightModeVm unexpected invoke",ref))

        def verify_dipo_dex(dex_bytes, label, *, v040=False):
            dex=verified_image(dex_bytes)
            if OWNER_CLS not in dex.classes or ("consumeInitialNightMode","(Ljava/lang/Object;)Z") not in dex.classes[OWNER_CLS].methods:
                failures.append(f"{label}: missing DanpungProjectionOwner.consumeInitialNightMode(Object)Z")
                return
            for mname,proto in (("setNightMode","(Z)V"),("a","(Lcom/daudio/app/dipo/service/DipoService;Z)V")):
                night, sender = ("hL","fI") if v040 else ("hJ","fH")
                dipo=Ref(DIPO_CLS,**{night:0,sender:Ref(EB_CLS)})
                vm=NightModeVm(dex,dipo)
                vm.exec(DIPO_CLS,mname,proto,[dipo,0])
                if vm.sent_modes!=[False]:
                    failures.append(f"{label}: {mname}(false) did not bypass initial duplicate SKIP: sent={vm.sent_modes}")
                    continue
                vm.exec(DIPO_CLS,mname,proto,[dipo,0])
                if vm.sent_modes!=[False]:
                    failures.append(f"{label}: {mname}(false) 2nd call failed to preserve duplicate SKIP: sent={vm.sent_modes}")
                    continue
                vm.exec(DIPO_CLS,mname,proto,[dipo,1])
                vm.exec(DIPO_CLS,mname,proto,[dipo,1])
                vm.exec(DIPO_CLS,mname,proto,[dipo,0])
                if vm.sent_modes!=[False,True,False] or dipo.fields[night]!=0:
                    failures.append(f"{label}: {mname} day/night transitions mismatch: sent={vm.sent_modes} {night}={dipo.fields[night]}")

        verified_dipo=False
        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env),archive):
            chain_dir=Path(chain_env)
            dex_path=next((p for p in (
                chain_dir/"porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir/"usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ) if p.is_file()),None)
            if dex_path is not None:
                verify_dipo_dex(dex_path.read_bytes(),f"chain:{dex_path.name}")
                verified_dipo=True

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                members = {name: inner.read(name) for name in inner.namelist()}
            # Fast identifies stock by its full ODEX MD5. Universal uses the profile
            # labels and rebuilt DEX digests recorded by the porter for this ZIP.
            v040_inputs = {
                json.loads(profile.read_bytes())["stock"]["app/HKMC_DiPO.odex"]["md5"]
                for profile in (ROOT / "profiles").glob("*/*/kor/261103/profile.json")
            }
            count = 0
            for label, data in archive_dex(archive, members, "HKMC_DiPO"):
                if label in members:
                    v040 = read_fast_delta(members, label)[8:24].hex() in v040_inputs
                else:
                    v040 = label in {"neev040", "ax1040", "nx4040", "cvev040", "ceev040"}
                verify_dipo_dex(data, label, v040=v040)
                count += 1
            self.assertGreater(count, 0, "후보 HKMC_DiPO 복원 누락")
            verified_dipo = True

        if not verified_dipo:
            stage_src=(ROOT/"toolchain/chain/dex_stages.py").read_text(encoding="utf-8")
            if "consumeInitialNightMode" not in stage_src:
                failures.append("dex_stages.py: missing DipoService consumeInitialNightMode hook")

        if failures:
            self.fail(" | ".join(failures))
