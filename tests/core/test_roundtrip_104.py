"""1.0.4에서 생기거나 형식이 바뀐 기록 줄을 한 번의 기록과 한 번의 USB 저장에 함께 넣어 모두 남는지 확인한다.

줄은 항목별 시험의 실제 작성 함수에서 얻는다. 항목 하나를 빼려면 `NewLinesTest`에서 그 번호가 붙은 곳만 지운다.
"""
import os
from pathlib import Path
import signal
import subprocess
import tempfile

from tests.core import test_climate_exit_record as climate
from tests.core import test_cp_stop_reason as stop
from tests.core import test_roundtrip_audio_samples as audio
from tests.core import test_roundtrip_autoplay as autoplay
from tests.core import test_roundtrip_lane_frame as frames
from tests.core import test_roundtrip_tunnel as tunnel
from tests.core.log_roundtrip import ROOT, LogRoundTrip, java_rows, logcat


VIEW = """package kr.danpung.cpc;
import com.daudio.app.dipo.service.DipoService;
public final class ViewSeed {
    /** 화면 수신기가 생기기 전에 순정의 분할 설정만으로 전체 화면을 판정한 순간. 이어서 시작 표시를 빼고 되돌린다. */
    public static void main(String[] args) throws Exception {
        DipoService.live = new DipoService();
        DanpungClimate.screenWidthPx = 1920;
        DanpungClimate.expectedWidthPx = DanpungClimate.expectedWidth();
        DanpungClimate.reportViewport();
        DanpungClimate.guard = new CrashGuard(new java.io.File(args[0]));
        DanpungClimate.lanes = new VsChannel[2];
        DanpungClimate.guard.admit(System.currentTimeMillis());
        DanpungClimate.guardBusy();
        final long later = VehicleState.monoMs() + 600000L;
        VehicleState.clock = new VehicleState.Clock() {
            @Override public long nowMs() { return later; }
        };
        DanpungClimate.guardTick();
        DanpungClimate.guardBusy();
        for (String line : android.util.Log.LINES) System.out.println("ROW " + line);
    }
}
"""


def view_rows():
    from tools.build import SRC, compile_java, jdk, lane_host_sources, ensure_wireless_host
    ensure_wireless_host()
    jar = Path(os.environ["DANPUNG_ANDROID_JAR"])
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        (work / "ViewSeed.java").write_text(VIEW, encoding="utf-8", newline="\n")
        compile_java(lane_host_sources(stubs_only=True), work / "lanes")
        compile_java([*(SRC / "kr-cpclimate/java").rglob("*.java"), *(SRC / "kr-cptheme/java").rglob("*.java"),
                      SRC / "kr-lanes/DIap2Bridge.java",
                      ROOT / "tests/climate/stubs/com/daudio/app/dipo/service/DipoService.java"],
                     work / "climate", [jar, work / "lanes"])
        # android.jar의 Log는 줄을 남기지 않으므로 모으는 Log를 앞에 둔다.
        compile_java([ROOT / "tests/lanes/stubs/android/util/Log.java"], work / "log")
        path = [work / "log", work / "climate", work / "lanes", jar]
        compile_java([work / "ViewSeed.java"], work / "climate", path)
        run = subprocess.run([jdk("java"), "-cp", os.pathsep.join(map(str, path)), "kr.danpung.cpc.ViewSeed",
                              str(work / "danpung-cpc.guard")],
                             capture_output=True, text=True, timeout=60)
    if run.returncode:
        raise AssertionError(run.stderr)
    heads = [line[4:].split(": ", 1) for line in run.stdout.splitlines() if line.startswith("ROW ")]
    return [(*head.split("/", 1), text) for head, text in heads]


class NewLinesTest(LogRoundTrip):
    def climate_exit(self):
        """실제 공조 서버의 도우미를 신호로 끝내고 (출력 줄, 저장된 기록)을 돌려준다."""
        car = climate.ClimateExitRecordTest.helper(self)
        car.private_runtime()
        record, launches = car.ctrl / "d_climate.exit", car.root / "child-launches"
        car.state(car.client(1), lambda w: w[23] & 0x100)
        os.kill(int(launches.read_text().splitlines()[-1]), signal.SIGSEGV)
        car.until(lambda: record.is_file() and " n=1\n" in record.read_text())
        saved = record.read_text()
        car.until(lambda: " stage=exit " in (car.root / "stderr").read_text())
        return [row.split("DanpungClimate: ", 1)[1] for row in (car.root / "stderr").read_text().splitlines()
                if " stage=exit " in row], saved

    def test_every_new_line_reaches_one_usb_archive(self):
        rows, expected = [], []

        def add(files, found, body=lambda text: text):
            self.assertTrue(found, files)
            rows.extend(found)
            expected.extend((body(text), files) for _, _, text in found)

        # TD-021
        play = java_rows("AutoPlaySeed", autoplay.SEED, [ROOT / "src/kr-lanes/DanpungAutoProjection.java",
                                                         ROOT / "tests/core/HostAutoProjectionTest.java",
                                                         ROOT / "tests/lanes/HostNativeRunner.java",
                                                         ROOT / "tests/lanes/HostLaneLibrary.java", ROOT / "tests/lanes/RuntimeFixture.java"], lane_jni=True)
        add(("events.txt", "detail.txt"), [row for row in play if "aaplay" in row[2]],
            lambda text: " src=aa " + text[text.index("aaplay"):])
        # TD-060. 호출한 메서드 이름은 전부터 가린다. 프레임을 되살리는 값은 mode=부터다.
        add(("navlog.txt", "detail.txt"), [row for row in frames.frame_rows()
                                           if row[1] == "DanpungLane" and " len=" in row[2]],
            lambda text: text[text.index(" mode="):])
        # TD-057
        add(("navlog.txt", "detail.txt"), [row for row in [*tunnel.aa_rows(), *tunnel.cp_rows()]
                                           if row[2].startswith("tunnelhud ")])
        (self.car.props / "persist.danpung.tunnel").write_text("1")
        # TD-018
        with tempfile.TemporaryDirectory() as work:
            add(("events.txt", "detail.txt"), [("I", "DanpungPPOwner", text) for text in stop.stop_rows(Path(work))])
        sentences = stop.sentences()
        rows.extend(("I", "DanpungPPOwner", text) for text in sentences)
        # TD-066
        views = view_rows()
        add(("detail.txt",), [row for row in views if row[2].startswith("cpview ")])
        self.assertEqual(rows[-1][2], "cpview v=1 panel=1920 video=0 view=wide")
        # TD-078
        add(("events.txt", "detail.txt"), [row for row in views if row[2].startswith("cpcguard ")])
        self.assertEqual([row[2] for row in rows[-2:]], ["cpcguard v=1 gen=0 ev=3 why=2", "cpcguard v=1 gen=0 ev=4"])
        # TD-013
        control = self.car.nemesis / "danpung-control"
        control.mkdir(exist_ok=True)
        output, saved = self.climate_exit()
        add(("events.txt", "detail.txt"), [("I", "DanpungClimate", text) for text in output])
        (control / "d_climate.exit").write_text(saved)
        # TD-014
        dipo = self.car.root / "data/data/com.daudio.app.dipo/files"
        dipo.mkdir(parents=True)
        (dipo / "danpung-cpc.setup").write_text("2 7 7 1 1 3 1 1 1 1 1 4 3 1\n")
        (dipo / "danpung-cpc.streams").write_text("2 3 1 1 0 0 0 0 0 0\n")
        # TD-012
        samples = audio.AudioSampleRoundTripTest.sample(self)

        # TD-011. 모든 줄의 시각을 전화번호로 오인되던 .040으로 둔다.
        stored = self.store(logcat(rows, ms=40))
        (self.seg / "audio.txt").write_text("\n".join([*samples, ""]), encoding="utf-8", newline="\n")
        files = self.export()
        for text, names in expected:
            self.assertKept(text, stored, *names)
            self.assertKept(text, files, *("s000001/" + name for name in names))
        for name in ("events.txt", "detail.txt", "navlog.txt", "audio.txt"):
            body = files["seg/s000001/" + name]
            for mark in ("<WITHHELD>", "<value-redacted>"):
                self.assertEqual([row for row in body.splitlines() if mark in row], [], name)
        owner = [row for row in files["seg/s000001/events.txt"].splitlines()
                 if " DanpungPPOwner: " in row and "cpstop " not in row]
        self.assertEqual(len(owner), len(sentences))
        self.assertEqual(files["seg/s000001/audio.txt"].splitlines(), samples)
        info = files["sysinfo.txt"].splitlines()
        for text in ("persist.danpung.tunnel=1", "climbexit=" + saved.strip(),
                     "cpclimsrc=v1 offer=7 en=7 mode=2 streams=3 old=0"):
            self.assertIn(text, info)
        for label in autoplay.LABELS:
            self.assertIn(" " + label + "\n", files["audio-timeline.txt"])

    def test_error_record_names_the_version_and_the_access_point(self):
        """TD-055, TD-054. 업데이트 뒤 재부팅하기 전에 연결이 끊긴 순서다. 접속 변화의 이름 일곱 가지를 모두 지난다."""
        car, sta = self.car, "13:24:59:A4:B3:C2"
        gone = f"wlan0: STA {sta} IEEE 802.11: "
        names = {"wifi_missing_acks": gone + "disconnected due to excessive missing ACKs",
                 "wifi_inactive": gone + "disassociated due to inactivity",
                 "wifi_disassociated": gone + "disassociated",
                 "wifi_peer_down": f"wlan0: AP-STA-DISCONNECTED {sta} peer=LEGACY",
                 "wifi_deauth_all": "wlan0: Deauthenticate all stations", "wifi_ap_down": "wlan0: AP-DISABLED "}
        ping = ("GalReceiver : AA ping timed out!! [3000]ms has been passed.\n"
                "mTimeoutChecker mLastPingSentTimeMs =3338613")
        rows = [(50000 + 200 * n, "hostapd", text) for n, text in enumerate(names.values())]
        rows += [(52330, "AAProjection", ping, 5), (55100, "hostapd", f"wlan0: AP-STA-CONNECTED {sta} peer=LEGACY")]
        car.install_package("1.0.3-r4", "10000000-0000-4000-8000-000000000001")

        def update_then_lose_the_link(send):
            car.install_package("1.0.4-r0", "20000000-0000-4000-8000-000000000002")
            for row in rows:
                send(row)

        self.assertEqual(car.simulate_projection([], while_live=update_then_lose_the_link), "")
        archive = car.collect(1)
        meta, = [path.read_text() for path in (archive / "incidents").glob("*/incident.meta")]
        self.assertIn("build=1.0.4-r0\nreboot_pending=1\nboot_build=1.0.3-r4\n", meta)
        for name in names:
            self.assertIn(f"pre.{name}=1,", meta)
        self.assertIn("post.wifi_peer_up=1,", meta)
        for item in archive.root.infolist():
            self.assertNotIn(b"A4:B3", archive.root.read(item), item.filename)


if __name__ == "__main__":
    import unittest
    unittest.main()
