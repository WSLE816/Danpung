"""단풍의 JVM 호스트 검사를 실행한다."""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile

if __name__ == "__main__" and sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

# CP10·CP11·F07은 이 모듈의 domain_sources로 ProviderCore만 독립 검증한다.
if __package__:
    from .build import ROOT, SRC, compile_java, domain_sources as domain_sources, ensure_wireless_host, host_library, jdk, lane_host_sources
else:
    from build import ROOT, SRC, compile_java, domain_sources as domain_sources, ensure_wireless_host, host_library, jdk, lane_host_sources


def run_test(class_path, name, args=(), directory=None, *, check_jni=False):
    command = [jdk("java"), *(["-Xcheck:jni"] if check_jni else []),
               "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
               "-cp", os.pathsep.join(map(str, class_path)), name, *map(str, args)]
    result = subprocess.run(command, capture_output=True, text=True, encoding="utf-8", errors="replace", cwd=directory)
    if result.returncode or (check_jni and "WARNING in native method" in result.stdout + result.stderr):
        print(result.stdout[-12000:], result.stderr)
        raise SystemExit(f"실패  {name}")
    lines = result.stdout.strip().splitlines()
    print(f"통과  {name}" + (f"  {lines[-1]}" if lines else ""))


def host_tests(temp):
    classes = temp / "classes"
    tests = ROOT / "tests"
    inputs = lane_host_sources()
    inputs.extend([SRC / "kr-lanes/DanpungAutoProjection.java", tests / "core/HostAutoProjectionTest.java"])
    inputs.extend((tests / "wifi").glob("*.java"))
    stream_fixture = tests / "climate/CpStreamBridgeFixture.java"
    if stream_fixture.is_file():
        inputs.append(stream_fixture)
    inputs.append(tests / "core/CoreFormatsTest.java")
    compile_java(inputs, classes)
    lanes = host_library("d-lanes", "DLanes")
    for case in ("HostLaneFrameTest", "HostStockLanesTest", "dnative.HostJunctionTest", "HostCpJunctionTest", "HostCpBlobTest"):
        run_test([classes], "kr.danpung." + case, [lanes], directory=temp, check_jni=True)
    run_test([classes], "kr.danpung.HostNavShapeTest", [host_library("d-aa", "DAA")],
             directory=temp, check_jni=True)
    run_test([classes], "kr.danpung.HostMainReceiptTest", directory=temp)
    for name in ("HostAutoProjectionTest", "NavigationMessageTest", "HostRouteFilterTest", "HostTunnelTest", "HostTunnelDistanceTest", "HostTunnelMotionTest", "HostPhoneKeyTest", "HostLegacyLanesTest", "HostStockLanesTest", "HostCpStandardTest", "HostHudTest", "HostCpLookupTest",
                 "MediaPopupTest", "HostProjectionNightTest", "HostDLanesInvariantTest", "dnative.HostDLanesFuseTest",
                 "dnative.HostNativeFilesTest"):
        run_test([classes], "kr.danpung." + name, directory=temp)
    for watch in ("active", "denied"):
        run_test([classes], "kr.danpung.HostLogFenceTest", [watch], directory=temp)
    for source in ("aa", "cp"):
        run_test([classes], "kr.danpung.HostHudTest", [source], directory=temp)
    run_test([classes], "kr.danpung.dnative.HostPrimaryBridgeTest", [temp], directory=temp)
    run_test([classes], "kr.danpung.grt.ProviderCoreTest", directory=temp)
    run_test([classes], "kr.danpung.cpc.CoreFormatsTest", directory=temp)


def climate_tests(temp, android_jar):
    src_classes = temp / "climate-src"
    classes = temp / "climate"
    src_inputs = list((SRC / "kr-cpclimate/java").rglob("*.java"))
    src_inputs.extend((SRC / "dp-climate-binder/kr").rglob("*.java"))
    src_inputs.extend(SRC / "kr-lanes" / (name + ".java") for name in
                      ("DanpungAaClimateClient", "DanpungCcProto", "DanpungCarControl"))
    src_inputs.append(SRC / "kr-lanes/stubs/com/google/android/projection/protocol/GalReceiver.java")
    src_inputs.append(ROOT / "tests/climate/stubs/com/google/android/projection/protocol/VendorExtensionBase.java")
    # CarPlay 브리지·정책·테마: Iap2ServerApp 전용 DIap2Bridge와 테마·진단도 같은 JVM 시험으로 검사한다.
    src_inputs.append(SRC / "kr-lanes/DIap2Bridge.java")
    src_inputs.extend((SRC / "kr-cptheme/java").rglob("*.java"))
    dependencies = [android_jar, temp / "classes"]  # DanpungCcGuard, DanpungLane and DanpungLog from host_tests()
    compile_java(src_inputs, src_classes, dependencies)
    test_inputs = [p for p in (ROOT / "tests/climate").rglob("*.java") if p.name != "UiSyncPanelHistory.java"]
    # ProjectionNight now receives the stock map's palette. The SDK receiver's
    # constructor throws "Stub!" on a host JVM, even for static policy queries.
    test_inputs.append(ROOT / "tests/lanes/stubs/android/content/BroadcastReceiver.java")
    test_inputs.append(ROOT / "tests/core/CarPlayViewportTest.java")
    compile_java(test_inputs, classes, [src_classes, *dependencies])
    test_cp = [classes, src_classes, *dependencies]
    carplay = host_library("d-carplay", "DCarPlay")
    power = temp / "cp-power"
    power.mkdir()
    subprocess.run([jdk("java"), "-Xverify:all", "-cp", os.pathsep.join(map(str, test_cp)),
                    "kr.danpung.cpc.CarPlayPolicyTest", "--power-only", str(carplay)], cwd=temp, check=True,
                   env=dict(os.environ, DANPUNG_HUB_HOST_MOCK=str(power)), timeout=30)
    control = host_library("d-aa", "DAA")
    for name in ("kr.danpung.AaControlLayoutTest", "kr.danpung.AaControlWireTest", "kr.danpung.AaControlStateTest",
                 "kr.danpung.AaListenRefreshTest"):
        run_test(test_cp, name, [control], directory=temp, check_jni=True)
    run_test(test_cp, "kr.danpung.cpc.AaClimateRailTest", [control, carplay], directory=temp, check_jni=True)
    run_test(test_cp, "kr.danpung.cpc.CarPlayPolicyTest", [carplay], directory=temp, check_jni=True)
    # Only this JVM observes logcat. Keep the normal KitKat/API-18 class path intact.
    metrics = temp / "incident-logcat"
    compile_java([ROOT / "tests/lanes/stubs/android/util/Log.java", ROOT / "tests/core/HostIncidentSignals.java"],
                 metrics, test_cp)
    run_test([metrics, *test_cp], "kr.danpung.HostIncidentSignals", [control], directory=temp, check_jni=True)
    for name in ("kr.danpung.dnative.HostDCarPlayBridgeTest", "kr.danpung.dnative.HostDIap2BridgeTest",
                 "kr.danpung.cpc.CarPlayViewportTest",
                 "kr.danpung.cpc.BplistUiSyncTest",
                 "kr.danpung.cpc.DipoBinderPortTest"):
        run_test(test_cp, name, directory=temp)
    run_test(test_cp, "kr.danpung.cpc.VehicleStateTest",
             [carplay,
              SRC / "d-native/crates/d-carplay/src/vehicle-images.zip"], directory=temp, check_jni=True)
    run_test([classes, src_classes, temp / "classes", android_jar], "kr.danpung.dnative.HostDAaTest",
             [ROOT, "--android-rail"], directory=temp)


def wifi_android_tests(temp, android_jar):
    classes = temp / "wifi-android"
    inputs = list((SRC / "dp-usbwifi").rglob("*.java"))
    inputs.extend((SRC / "kr-usbwifi-existing").rglob("*.java"))
    inputs.append(ROOT / "docs/technical/examples/connection/Message.java")
    inputs.extend((ROOT / "tests/wifi/android").rglob("*.java"))
    inputs.extend(ROOT / "tests/wifi/builtin" / rel for rel in
                  ("android/os/ServiceManager.java", "com/hkmc/gpm/IGpmInterfaces.java"))
    compile_java(inputs, classes, [android_jar])
    for name in ("kr.danpung.grt.SystemProbeExternalTest", "kr.danpung.grt.UsbProviderCompatibilityTest",
                 "kr.danpung.usbexisting.WirelessSwitchRegressionTest",
                 "kr.danpung.usbexisting.SwitchStateTest", "kr.danpung.usbexisting.IapNativeHealthTest",
                 "kr.danpung.usbexisting.DiscoveryParityTest", "kr.danpung.usbexisting.ApDeadlineTest"):
        run_test([classes, android_jar], name, directory=temp)
    power = temp / "power"
    power.mkdir()
    subprocess.run([jdk("java"), "-Xverify:all", "-cp", os.pathsep.join(map(str, [classes, android_jar])),
                    "kr.danpung.usbexisting.PowerCycleTest"], env=dict(os.environ, DANPUNG_HUB_HOST_MOCK=str(power)),
                   cwd=temp, check=True, timeout=40)
    subprocess.run([jdk("java"), "-Djava.library.path=" + str(temp), "-cp",
                    os.pathsep.join(map(str, [classes, android_jar])),
                    "kr.danpung.usbexisting.WirelessSwitchRegressionTest", "no-native"],
                   cwd=temp, check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android-jar", type=Path, help="공조 IPC 및 무선 전환 호스트 검사에 사용할 Android SDK API 18의 android.jar")
    parser.add_argument("--cp-history-receipt", type=Path, help="누적 CP 시험 결과 JSON을 기록할 경로")
    args = parser.parse_args()
    ensure_wireless_host()
    with tempfile.TemporaryDirectory() as temp:
        host_tests(Path(temp))
        if args.android_jar:
            android_jar = args.android_jar.resolve()
            climate_tests(Path(temp), android_jar)
            wifi_android_tests(Path(temp), android_jar)
    env = dict(os.environ)
    if args.android_jar:
        env["DANPUNG_ANDROID_JAR"] = str(args.android_jar.resolve())
    subprocess.run([sys.executable, "-I", "-B", ROOT / "tests/wifi/test_builtin_ap.py", "-v"],
                   cwd=ROOT, env=env, check=True)
    command = [sys.executable, "-I", "-B", ROOT / "tools/cp_history_check.py"]
    archive = env.get("DANPUNG_CP_TEST_ARCHIVE")
    if archive:
        command.extend(["--archive", archive])
        ledger = env.get("DANPUNG_CP_HISTORY_LEDGER")
        if ledger:
            command.extend(["--strict-all-engines", "--ledger", ledger])
    if args.cp_history_receipt:
        command.extend(["--receipt", args.cp_history_receipt.resolve()])
    subprocess.run(command, cwd=ROOT, env=env, check=True)
