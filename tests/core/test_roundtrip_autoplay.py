"""TD-021. AA 자동 재생이 끝난 이유가 기록, USB ZIP, 오디오 시간표까지 남는지 확인한다."""
from tests.core.log_roundtrip import ROOT, LogRoundTrip, java_rows, logcat


SEED = """package kr.danpung;
import android.os.SystemProperties;
import java.util.ArrayList;
public final class AutoPlaySeed {
    /** 실제 예약과 재생 함수를 돌려 결과마다 한 번씩 남긴다. */
    public static void main(String[] args) throws Exception {
        DanpungLane.root = java.nio.file.Files.createTempDirectory("play").toFile().getPath() + "/";
        SystemProperties.set("sys.danpung.recent", "1");
        for (int on = 0; on < 2; on++) {
            SystemProperties.set(DanpungLog.KEY, String.valueOf(on));
            DanpungLog.reset();
            HostAutoProjectionTest.logging = true;
            for (int part = 0; part < 7; part++) {
                HostAutoProjectionTest.ROWS.clear();
                HostAutoProjectionTest.Fake f = new HostAutoProjectionTest.Fake();
                f.noPlay = part == 1;
                f.playing = part == 2;
                f.denied = part == 3;
                f.blocked = part == 4 ? 5 : 0;
                if (part == 6) f.stock = new HostAutoProjectionTest.Stock("play");
                DanpungAutoProjection.onGpmStatus(f.a, 6);
                android.os.SystemClock.T += 1600;
                if (part == 5) DanpungAutoProjection.onGpmStatus(f.a, 1);
                if (f.tasks.containsKey(1600L)) f.fire(1600);
                if (f.tasks.containsKey(1500L)) f.fire(1500);
                for (String row : new ArrayList<String>(HostAutoProjectionTest.ROWS)) DanpungLane.metric("aa", row);
            }
        }
    }
}
"""
RESULTS = [1, 3, 2, 9, 10, 7, 8, 5, 0]
LABELS = {"aa_play_sent", "aa_play_off", "aa_play_already", "aa_play_retry", "aa_play_refused",
          "aa_play_blocked", "aa_play_cancelled", "aa_play_failed"}


class AutoPlayRoundTripTest(LogRoundTrip):
    def test_every_outcome_reaches_usb_and_the_audio_timeline(self):
        rows = java_rows("AutoPlaySeed", SEED, [ROOT / "src/kr-lanes/DanpungAutoProjection.java",
                                                ROOT / "tests/core/HostAutoProjectionTest.java",
                                                ROOT / "tests/lanes/HostNativeRunner.java",
                                                ROOT / "tests/lanes/HostLaneLibrary.java", ROOT / "tests/lanes/RuntimeFixture.java"], lane_jni=True)
        rows = [row for row in rows if "aaplay" in row[2]]
        self.assertEqual([int(text.split(" res=")[1].split()[0]) for _, _, text in rows], RESULTS * 2)
        self.assertTrue(all(text.startswith("dp src=aa aaplay v=1 gen=") for _, _, text in rows[:9]), rows[0])
        self.assertTrue(all(" src=aa aaplay v=1 gen=" in text for _, _, text in rows[9:]), rows[9])
        # 많은 이벤트가 뒤따르면 앞 파일이 .1로 교체된다. 그 뒤에도 줄이 남아야 한다.
        filler = [("I", "DanpungLane", f"dp src=aa aaaudio v=1 seq={n} ch=20 mode=2 frames=24 aac=1 buf=0")
                  for n in range(1, 2101)]
        stored = self.store(logcat(rows + filler))
        self.assertIn("events.txt.1", stored)
        files = self.export()
        for _, _, text in rows:
            body = text[text.index("aaplay"):]
            self.assertKept(" src=aa " + body, files, "s000001/events.txt.1", "s000001/detail.txt")
        self.assertFalse(any("aaplay" in content for name, content in files.items() if "navlog.txt" in name))
        timeline = files["audio-timeline.txt"]
        for label in LABELS:
            self.assertEqual(timeline.count(" " + label + "\n"), 4 if label == "aa_play_retry" else 2, timeline)

    def test_focus_request_kind_is_only_in_detail(self):
        kinds = ["GAIN(1)", "GAIN_TRANSIENT(2)", "GAIN_TRANSIENT_MAY_DUCK(3)", "RELEASE(4)"]
        texts = ["AudioFocusManager : ==> onAudioFocusRequest (MD->HU), request = " + kind for kind in kinds]
        # aaplay에 드러나지 않는 포커스 통지는 이 순정 줄로 확인한다.
        texts.append("AudioFocusManager : ==> setPhoneFocusState (HU->MD), focusState = GAIN(1), unsolicited = true")
        self.store(logcat([("I", "AAProjection", text) for text in texts]))
        files = self.export()
        for text in texts:
            self.assertKept(text, files, "s000001/detail.txt")
        timeline = files["audio-timeline.txt"]
        self.assertEqual(timeline.count(" aa_focus_gain\n"), 3, timeline)
        self.assertEqual(timeline.count(" aa_focus_release\n"), 1, timeline)


if __name__ == "__main__":
    import unittest
    unittest.main()
