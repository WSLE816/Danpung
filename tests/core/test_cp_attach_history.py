"""실제 시작 응답과 같은 선택의 AP 지연 복구. 모든 소켓은 루프백에만 연다."""
import os
import shutil
import subprocess
import tempfile
import unittest

from tests.core.carplay_host_fixture import compile_host

from pathlib import Path
from . import test_cp_bootstrap_guard as base


class FieldAttachHistory(unittest.TestCase):
    def setUp(self):
        self.archive = os.environ.get("DANPUNG_CP_TEST_ARCHIVE")
        if not self.archive:
            self.skipTest("INCOMPLETE 출고 설치 ZIP 필요")

    def test_cp37_setup_view_areas_match_info(self):
        from .carplay_guest_fixture import run_guest
        run_guest(self.archive, "cp37-view-areas")

    def replay_dex(self, app, case):
        import zipfile
        from tools import package_format
        from .test_cp33_dclimate_rail import archive_dex
        with zipfile.ZipFile(self.archive) as outer:
            members = package_format.read_zip(outer.read("packages/danpung.zip"))
        self.replay_restored(app, case, archive_dex(self.archive, members, app))

    def replay_restored(self, app, case, restored):
        import zipfile
        from tools import build
        from .test_cp33_dclimate_rail import translate_rail
        from .test_cp_connection_history import android_jar
        repo = Path(__file__).resolve().parents[2]
        sdk = android_jar()
        self.assertIsNotNone(sdk, "API 18 android.jar 필요")
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            api, fixtures = work / "compile-only", work / "fixtures"
            if case == "bootstrap":
                stub_files = []
                for name, content in base.STUBS.items():
                    path = work / "stubs" / name
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_text(content, encoding="utf-8")
                    stub_files.append(path)
                # 공개 서명을 컴파일할 때만 제품 소스를 쓴다. 실행할 테마와 무선 정책 클래스는 복원 JAR이 제공한다.
                product = [base.CPTHEME_JAVA / n for n in ("DanpungTheme.java", "CpLayoutDiag.java", "StartSession.java")]
                build.compile_java([*product, base.WIRELESS_JAVA, *stub_files], api, [sdk])
                build.compile_java([Path(__file__).with_name("BootstrapModeReplay.java")], fixtures, [api, sdk])
                for cls in (api / "kr/danpung/cpc").glob("*.class"):
                    if cls.name.startswith(("DanpungTheme", "StartSession")):
                        cls.unlink()
                (api / "kr/danpung/usbexisting/WirelessPolicy.class").unlink()
                runtime = [fixtures, None, api, sdk]
                prefixes = ("kr/danpung/cpc/DanpungTheme", "kr/danpung/cpc/StartSession",
                            "kr/danpung/usbexisting/WirelessPolicy")
                main, args = "kr.danpung.cpc.BootstrapModeReplay", []
            else:
                helpers = list((repo / "src/kr-usbwifi-existing").rglob("*.java"))
                build.compile_java(helpers, api, [sdk])
                stubs = list((repo / "tests/wifi/builtin").rglob("*.java"))
                build.compile_java([*stubs, repo / "tests/wifi/android/ApFixture.java",
                                    repo / "tests/wifi/android/BuiltInApTest.java"], fixtures, [api, sdk])
                runtime = [fixtures, None, sdk]
                prefixes = ("kr/danpung/usbexisting/", "kr/danpung/cpc/StartSession")
                main, args = "kr.danpung.usbexisting.BuiltInApTest", [case]
            seen = set()
            for index, (label, dex) in enumerate(restored):
                self.assertNotIn(label, seen)
                seen.add(label)
                jar = work / f"replay-{index}.jar"
                translate_rail(dex, app, jar, prefixes)
                with zipfile.ZipFile(jar) as actual:
                    if case == "bootstrap":
                        for path in prefixes:
                            self.assertIn(path + ".class", actual.namelist())
                runtime[1] = jar
                with self.subTest(app=app, restored=label):
                    subprocess.run([build.jdk("java"), "-cp", os.pathsep.join(map(str, runtime)), main, *args],
                                   cwd=work, check=True, timeout=90)
            self.assertTrue(seen, f"{app} 복원 결과 누락")

    def test_cp37_s1_left_no_assetless_start_session(self):
        from .carplay_guest_fixture import digest, stage
        from tests.climate.iap2_group_guest import run_matrix
        self.replay_dex("HKMC_DiPO", "bootstrap")
        archive = Path(self.archive).resolve()
        chain = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"]).resolve()
        _, guest, qemu, _ = stage(archive, digest(archive.read_bytes()), chain)
        with tempfile.TemporaryDirectory(dir=guest) as temp:
            work = Path(temp)
            (work / "root").symlink_to(guest / "root", target_is_directory=True)
            (work / "host").symlink_to(guest / "host")
            run_matrix(work, qemu)

    def test_cp38_first_pair_builtin_5703(self):
        self.replay_dex("Iap2ServerApp", "--first-pair")

    def test_cp38_active_session_only_observes_ap(self):
        self.replay_dex("HKMC_DiPO", "--session-ap")



class TripFloorHistory(unittest.TestCase):
    """cp39: iOS 지도 trip 총거리 0.1 km 내림(3,154 -> 3,100 m)을 통과로 오판해 TBT를 지우던 사건. 출고 kr-lanes 소스."""
    lines = None

    @classmethod
    def setUpClass(cls):
        from tools import build
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        out = Path(tmp.name) / "classes"
        build.compile_java(build.lane_host_sources(), out)
        result = subprocess.run([build.jdk("java"), "-cp", str(out), "kr.danpung.HostCpStandardTest", "--cp39"],
                                cwd=tmp.name, capture_output=True, text=True, encoding="utf-8", errors="replace",
                                timeout=120)
        if result.returncode:
            raise AssertionError(result.stdout[-4000:] + result.stderr[-2000:])
        cls.lines = set(result.stdout.splitlines())

    def assert_pass(self, *names):
        for name in names:
            self.assertIn("PASS " + name, self.lines)

    def test_cp39_trip_floor_3154_3100_keeps_turn(self):
        self.assert_pass("cp39-coarse-step-windows", "cp39-floor-3154-derived-leg-shown",
                         "cp39-floor-3154-3100-holds-turn-no-tbtout-type0",
                         "cp39-floor-3154-3100-withdraws-derived-distance-and-ar",
                         "cp39-floor-3100-repeats-keep-turn", "cp39-floor-new-item10-resumes")

    def test_cp39_trip_real_passage_3154_3090_clears(self):
        self.assert_pass("cp39-real-passage-3154-3090-clears")

def verify_frame(test,root):
    cc=os.environ.get("CC") or shutil.which("cc")
    if not cc:test.skipTest("INCOMPLETE C 컴파일러 필요")
    reader=root/"reader"
    compile_host(Path(__file__).with_name("first_attached_frame.c"), reader)
    frame=root/"frame.bin"
    subprocess.run([reader,frame],check=True,timeout=10)
    partial=root/"partial"
    partial.write_bytes(frame.read_bytes()[:-1])
    test.assertNotEqual(subprocess.run([reader,partial],timeout=10).returncode,0)


class AttachHistory(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if os.name!="posix":
            raise unittest.SkipTest("INCOMPLETE Android 파일 권한·원자적 갱신에는 POSIX 호스트 필요")
        if not shutil.which("javac") or not shutil.which("java"):
            raise unittest.SkipTest("INCOMPLETE JDK 필요")
        tmp=tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        root=Path(tmp.name)
        cls.out=root/"classes"
        cls.out.mkdir()
        sources=[]
        files=dict(base.STUBS)
        files["android/os/SystemProperties.java"]=files["android/os/SystemProperties.java"].replace(
            "public static synchronized void set", """
    public static String get(String key,String fallback) {
        String value=get(key);return value.isEmpty()?fallback:value;
    }
    public static int getInt(String key,int fallback) {
        try { return Integer.parseInt(get(key)); } catch (NumberFormatException e) { return fallback; }
    }
    public static synchronized void set""")
        files["android/os/SystemClock.java"]=files["android/os/SystemClock.java"].replace(
            "public static long elapsedRealtime", "public static long uptimeMillis() { return nowMs; } public static long elapsedRealtime")
        files["kr/danpung/cpc/BootstrapGuardTestRunner.java"]=base.HARNESS_JAVA
        for rel,text in files.items():
            p=root/rel
            p.parent.mkdir(parents=True,exist_ok=True)
            p.write_text(text,encoding="utf-8")
            sources.append(p)
        sources.append(base.WIRELESS_JAVA)
        sources.append(Path(__file__).resolve().parents[1] / "lanes/stubs/android/os/FileObserver.java")
        sources.extend(base.CPTHEME_JAVA/n for n in ("StartSession.java","DanpungTheme.java","CpLayoutDiag.java"))
        lanes=Path(__file__).resolve().parents[2]/"src/kr-lanes"
        sources.extend([lanes/"NativeFiles.java",lanes/"DIap2Bridge.java",lanes/"DanpungThemeGate.java",lanes/"DanpungLog.java"])
        sources.extend([base.CPTHEME_TEST,Path(__file__).with_name("AttachHistory.java")])
        subprocess.run(["javac","-encoding","UTF-8","-d",cls.out,*sources],check=True,timeout=120)

    def replay(self,case):
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["java","-cp",self.out,"kr.danpung.cpc.AttachHistory",case,tmp],check=True,timeout=15)
            if case.startswith(("start","failure")) or case=="dhcp":
                verify_frame(self,Path(tmp))

    def test_cp09_encoded_response_matches_listening_peer(self):
        self.replay("encoded")

    def test_f04_delayed_ap_address_reaches_selected_phone(self):
        cc=os.getenv("CC") or shutil.which("cc")
        if not cc:self.skipTest("INCOMPLETE iAP2 송신 호스트 컴파일러 필요")
        core=Path(__file__).resolve().parent
        span = core.parents[1] / "src/kr-cptheme/native/item_span.rs"
        checker = self.out / "iap2-span"
        subprocess.run(["rustc", "--edition=2021", "--test", span, "-o", checker], check=True, timeout=120)
        subprocess.run([checker], check=True, timeout=30)
        bridge=self.out/"iap2-link"
        compile_host(core/"notify_start_session.c", bridge)
        # /proc/PID/cmdline 판독에도 실제 Linux PID를 사용한다.
        owner=subprocess.Popen(["com.daudio.app.dipo","120"], executable=shutil.which("sleep"))
        def stop_owner():
            owner.terminate()
            owner.wait(timeout=5)
        self.addCleanup(stop_owner)
        archive=os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        for delay in (0,2000,2400,3000):
            with self.subTest(address_delay_ms=delay), tempfile.TemporaryDirectory() as tmp:
                packet=Path(tmp)/"selected-packet"
                options=["-Dtest.iap2.packet="+str(packet)] if archive and delay==0 else []
                subprocess.run(["java",*options,"-Dtest.dipo.pid="+str(owner.pid),"-Dbridge="+str(bridge),"-Ddelay="+str(delay),"-cp",self.out,
                                "kr.danpung.cpc.AttachHistory","delay",tmp],check=True,timeout=30)
                if options:
                    from .carplay_iap2_packet import check_rejected_packet
                    check_rejected_packet(archive,packet.read_bytes())

    def test_revoked_external_and_republished_builtin(self):
        self.replay("revoked")

    def test_cp01_one_selection_first_frame(self):
        self.replay("start")

    def test_cp01_registration_retry_first_frame(self):
        self.replay("start-retry")

    def test_cp07_two_boots_three_first_failures(self):
        # The exact first missing stage was not captured. Drive both independent
        # failure boundaries, withdraw the reply, then recover on the other boot.
        self.replay("boot1")
        self.replay("failure3")

    def test_cp08_dhcp_and_listen_without_accept(self):
        self.replay("dhcp")

    def test_cp12_duplicate_failure_and_stock_fallback(self):
        self.replay("restart-guard")
        from . import cp_owner_history as h
        # The carrier-side half-open comp=4 path reuses a real Bridge attach only
        # after the worker reported the two distinct failures.
        run=h.OwnerHistory("runTest")
        h.OwnerHistory.setUpClass()
        try:h.replay("test28_halfOpenComp4ThemeBootstrapRecovery")(run)
        finally:h.OwnerHistory.doClassCleanups()


class OwnerAttachHistory(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from . import test_dipo_owner as owner
        if not shutil.which("javac") or not shutil.which("java"):
            raise unittest.SkipTest("INCOMPLETE JDK 필요")
        tmp=tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.root=Path(tmp.name)
        files=dict(owner.STUBS)
        files["com/tcc/iap2/IIap2Service.java"]=files["com/tcc/iap2/IIap2Service.java"].replace(
            "boolean Iap2SvcNowPlayingStart();", "boolean Iap2SvcNowPlayingStart();\n"
            "default boolean Iap2SvcTelephonyStartCallState(){return false;}\n"
            "default boolean Iap2SvcTelephonyStartUpdates(){return false;}")
        files["com/ev6/cpwl/OwnerRegressionSuite.java"]=owner.TEST_MAIN_JAVA
        sources=[owner.ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java", owner.OWNER_SRC,owner.DELETE_SRC,Path(__file__).with_name("OwnerAttachHistory.java")]
        for rel,text in files.items():
            p=cls.root/rel;p.parent.mkdir(parents=True,exist_ok=True)
            p.write_text(text,encoding="utf-8");sources.append(p)
        subprocess.run(["javac","-encoding","UTF-8","-d",cls.root,*sources],check=True,timeout=120)

    def replay(self,case):
        subprocess.run(["java","-cp",self.root,"com.ev6.cpwl.OwnerAttachHistory",case],
                       cwd=self.root,check=True,timeout=30)

    def test_cp02_registration_accept_reject_cancel_expire(self):
        self.replay("registration")

    def test_cp03_reboot_and_same_phone_reconnect(self):
        self.replay("restart")

    def test_f05_handoff_with_and_without_bluetooth(self):
        self.replay("handoff")

    def test_f07_advertised_ap_matches_peer_and_preserves_usb(self):
        if os.name!="posix":self.skipTest("INCOMPLETE POSIX 시작 응답 게시 필요")
        # Require actual peer acceptance on external -> revoked -> builtin before
        # delivering the wired-phone transitions in DiPO's independent process.
        AttachHistory.setUpClass()
        try:AttachHistory("test_revoked_external_and_republished_builtin").replay("revoked")
        finally:AttachHistory.doClassCleanups()
        self.replay("usb")

    def test_f06_deleted_android_new_profile_first_iphone_frame(self):
        AttachHistory.setUpClass()
        try:
            with tempfile.TemporaryDirectory() as tmp:
                subprocess.run(["java","-cp",self.root,"com.ev6.cpwl.OwnerAttachHistory",
                                "profile",AttachHistory.out,tmp],cwd=self.root,check=True,timeout=30)
                verify_frame(self,Path(tmp))
        finally:AttachHistory.doClassCleanups()


class SwitchAttachHistory(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from .test_cp_connection_history import android_jar,host,ROOT
        cls.jar=android_jar()
        if not cls.jar:raise unittest.SkipTest("INCOMPLETE Android API 18 JAR 필요")
        tmp=tempfile.TemporaryDirectory();cls.addClassCleanup(tmp.cleanup)
        cls.out=Path(tmp.name)/"classes"
        paths=list((ROOT/"src/dp-usbwifi").rglob("*.java"))+list((ROOT/"src/kr-usbwifi-existing").rglob("*.java"))
        paths+=[ROOT/"docs/technical/examples/connection/Message.java",Path(__file__).with_name("AttachSwitchHistory.java")]
        paths+=list((ROOT/"tests/wifi/android").rglob("*.java"))
        paths.extend(ROOT / "tests/wifi/builtin" / rel for rel in
                     ("android/os/ServiceManager.java", "com/hkmc/gpm/IGpmInterfaces.java"))
        host.compile_java(paths,cls.out,[cls.jar])

    def replay(self,case):
        subprocess.run(["java","-cp",os.pathsep.join(map(str,(self.out,self.jar))),
                        "kr.danpung.usbexisting.AttachSwitchHistory",case],check=True,timeout=30)

    def test_cp10_provider_restart_with_pending_selection(self):
        self.replay("provider")

    def test_cp16_first_tap_next_phone_after_failed_stop(self):
        self.replay("first")

    def test_cp18_delayed_timer_after_other_phone_wins(self):
        self.replay("late")
