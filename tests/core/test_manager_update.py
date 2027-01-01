# SPDX-License-Identifier: GPL-3.0-or-later
"""관리 앱의 GitHub 업데이트 부품을 호스트 JVM과 로컬 HTTPS 서버로 검사한다. 인터넷에는 접속하지 않는다."""
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from build import compile_java, javac, jdk  # noqa: E402

MANAGER = ROOT / "toolchain/manager/app/src/kr/danpung/manager"
SOURCES = sorted(MANAGER.glob("Update*.java"))
HOSTS = ("github.com", "api.github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
SAN = "san=" + ",".join("dns:" + host for host in HOSTS)


def keystore(path):
    """시험용 인증 기관과 서버 인증서. 개인키는 시험이 끝나면 지워지는 폴더에만 있다."""
    def make(alias, *options):
        subprocess.run([jdk("keytool"), "-genkeypair", "-keystore", path, "-storetype", "PKCS12", "-storepass", "changeit",
                        "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", f"CN=Danpung test {alias}", *options],
                       check=True, capture_output=True, timeout=120)
    # 호스트와 게스트의 시각 보정으로 발급 직후 정상 인증서가 미래가 되지 않게 한다.
    # 만료 및 미래 인증서 시험에는 아래의 명시적인 날짜를 유지한다.
    valid = ("-startdate", "-1d", "-validity", "3650")
    make("ca", "-ext", "bc:c", *valid)
    signed = ("-signer", "ca")
    make("good", *signed, *valid, "-ext", SAN)
    make("wrong", *signed, *valid, "-ext", "san=dns:other.example,dns:github.com.other.example")
    make("old", *signed, "-startdate", "2015/01/01 00:00:00", "-validity", "365", "-ext", SAN)
    make("future", *signed, "-startdate", "+1y", "-validity", "365", "-ext", SAN)
    make("rogue", *valid, "-ext", SAN)


class ManagerUpdateTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory(prefix="danpung-update-")
        cls.addClassCleanup(temp.cleanup)
        cls.temp = Path(temp.name)
        cls.classes = cls.temp / "classes"
        compile_java([*SOURCES, *(Path(__file__).with_name(name) for name in ("KitKatHttps.java", "ManagerUpdateTest.java"))], cls.classes)
        cls.keys = cls.temp / "keys.p12"
        keystore(cls.keys)

    def run_case(self, case, *args, kitkat=False):
        """kitkat이면 PC의 Java 대신 차량처럼 다시 시도하는 클라이언트로 접속한다."""
        work = self.temp / f"{case}-{kitkat}"
        work.mkdir()
        # PID namespaces can share /tmp and collide on hsperfdata. Keep
        # diagnostic chatter out of this driver's exact stdout contract.
        result = subprocess.run([jdk("java"), "-XX:-UsePerfData", f"-Dkitkat={str(kitkat).lower()}", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp",
                                 str(self.classes), "kr.danpung.manager.ManagerUpdateTest", case, str(work), str(self.keys), *map(str, args)],
                                capture_output=True, encoding="utf-8", errors="replace", timeout=300)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertRegex(result.stdout, rf"^ManagerUpdateTest {case} checks=[1-9][0-9]*\s*$")

    def test_version_order_and_offers(self):
        self.run_case("versions")

    def test_release_list(self):
        self.run_case("catalog")

    def test_network_policy(self):
        self.run_case("network")

    def test_https_requests(self):
        self.run_case("https")

    def test_https_requests_like_the_car(self):
        self.run_case("https", kitkat=True)

    def test_unanswered_connection(self):
        self.run_case("unanswered")

    def test_unanswered_connection_like_the_car(self):
        self.run_case("unanswered", kitkat=True)

    def test_certificates_and_interfaces(self):
        self.run_case("certificates")

    def test_certificates_and_interfaces_like_the_car(self):
        self.run_case("certificates", kitkat=True)

    def test_install_archive(self):
        self.run_case("packages")

    def test_download_and_storage(self):
        self.run_case("store")

    def test_download_and_storage_like_the_car(self):
        self.run_case("store", kitkat=True)

    def test_refused_versions(self):
        self.run_case("refusals")

    def test_free_space(self):
        self.run_case("space")

    def test_space_left_for_the_recorder(self):
        """남기는 공간은 주행 기록과 오류 기록이 멈추는 한계보다 커야 한다. 한계는 DCore 소스에서 읽는다."""
        core = ROOT / "src/d-native/crates/d-core/src"
        limits = [int(re.search(r"if \(0\.\.(\d+)\)\.contains\(&free\)", (core / name).read_text(encoding="utf-8")).group(1))
                  for name in ("supervisor/auxiliary.rs", "ctl/collect/incidents.rs")]
        margin = re.search(r"MARGIN = (\d+) \* 1024 \* 1024;", (MANAGER / "UpdateStore.java").read_text(encoding="utf-8"))
        self.assertGreater(int(margin.group(1)), max(limits))
        # DCore는 설치를 받을 때 같은 여유에 패키지 크기의 네 배와 1 MiB를 더 요구한다. 앱의 UpdateStore.install()과 같아야 한다.
        fill = (core / "ctl/update.rs").read_text(encoding="utf-8")
        self.assertIn(f"const MARGIN_MIB: i64 = {margin.group(1)};", fill)
        # Include the comparison itself and the separate reservation when
        # LivePatch output remains on this partition.
        formula = " ".join(fill.split())
        self.assertIn("let more = if kept { OUTPUTS_MIB - MARGIN_MIB } else { 0 };", formula)
        self.assertIn("if state::free_mib() < MARGIN_MIB + ((left as i64 * 4) >> 20) + 1 + more {", formula)
        self.assertIn("const OUTPUTS_MIB: i64 = 112;", formula)
        app = (MANAGER / "UpdateStore.java").read_text(encoding="utf-8")
        self.assertIn("static long install(long size) { return 4 * size + 1024 * 1024; }", " ".join(app.split()))

    def test_published_archive(self):
        vault = os.environ.get("DANPUNG_PRIVATE")
        dist = os.environ.get("DANPUNG_DIST") or vault and Path(vault, "dist")
        archive = Path(dist or ".") / "danpung-1.0.3-r4-ready/assets/Danpung_1.0.3-r4_Native_Install.zip"
        if not dist or not archive.is_file():
            self.skipTest("DANPUNG_PRIVATE에 공개한 1.0.3-r4 설치 ZIP이 없습니다")
        self.run_case("published", archive)

    def test_java7_and_api18(self):
        """APK 빌드와 같은 Java 7, API 18 조건으로 컴파일한다. 호스트 시험의 Java 8 컴파일은 API 19 호출을 놓친다."""
        jar = next((p for p in (Path(os.environ.get("DANPUNG_ANDROID_JAR", "")),
                                Path.home() / ".cache/danpung/android/android.jar") if p.is_file()), None)
        if jar is None:
            self.skipTest("API 18 android.jar가 없습니다")
        result = javac(["-encoding", "UTF-8", "-source", "7", "-target", "7", "-Xlint:-options", "-bootclasspath", str(jar),
                        "-d", str(self.temp / "api18"), *SOURCES], capture_output=True, encoding="utf-8", errors="replace")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_source_limits(self):
        """통신은 고정된 저장소와 고정된 값만 쓴다. 화면과 Android 연결은 이 부품 밖에 둔다."""
        text = {path.name: path.read_text(encoding="utf-8") for path in SOURCES}
        self.assertGreaterEqual(len(text), 9)
        for name, code in text.items():
            self.assertNotIn("import android.", code, name)
            self.assertNotIn("accept-risk", code, name)
            self.assertNotRegex(code, r"\bandroid\.os\.Build\b|getDeviceId|ANDROID_ID|getMacAddress|java\.util\.prefs", name)
            # 차량 시각은 요청 도중에 바뀔 수 있다. KitKat의 Timer도 차량 시각을 쓴다. 제한 시간은 System.nanoTime()으로 잰다.
            self.assertNotRegex(code, r"java\.util\.Timer|TimerTask", name)
            self.assertEqual("currentTimeMillis" in code, name == "UpdateNetwork.java", name)
        joined = "\n".join(text.values())
        self.assertEqual(set(re.findall(r'"([a-z0-9.-]+\.(?:com|org|net))"', joined)), set(HOSTS))
        self.assertEqual(re.findall(r'"([\w-]+/Danpung)"', joined), ["WSLE816/Danpung"])
        self.assertEqual(re.findall(r'setRequestProperty\("([\w-]+)"', joined),
                         ["User-Agent", "Accept", "Connection", "Accept-Encoding", "Range"])


if __name__ == "__main__":
    unittest.main()
