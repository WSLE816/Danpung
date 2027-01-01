"""TD-060. 계기판으로 보낸 차선 프레임이 저장 파일과 USB ZIP에서 되살릴 수 있게 남는지 확인한다."""
import re

from tests.core.log_roundtrip import ROOT, LogRoundTrip, java_rows, logcat


SEED = """package kr.danpung;
import android.os.SystemProperties;
import android.util.Log;
public final class LaneFrameSeed {
    static byte[] frame(int length, int lanes, int seed) {
        byte[] f = new byte[length];
        f[0] = (byte) 0xf1; f[1] = (byte) lanes; f[2] = (byte) (seed & 7);
        for (int k = 0; k < lanes; k++) {
            f[3 + k] = (byte) 0x15;
            for (int j = 0; j < 3; j++) f[19 + 3 * k + j] = (byte) (1 + (k + j + seed) % 8);
        }
        return f;
    }
    static void out(String name, byte[] before, byte[] after) {
        Log.i("Frame", name + " " + kr.danpung.dnative.DLanesCodec.describe(5, before) + " " + (after == null ? "-" : kr.danpung.dnative.DLanesCodec.describe(5, after)));
    }
    static void stock(String name, byte[] f) {
        DanpungLane.naviDataGate(new Object(), f, false);
        out(name, f, null);
    }
    public static void main(String[] args) throws Exception {
        java.io.File data = java.nio.file.Files.createTempDirectory("lane").toFile();
        DanpungLane.root = data.getPath() + "/";
        SystemProperties.set(DanpungLog.KEY, "1");
        DanpungLog.reset();
        byte[] f = frame(81, 3, 1), before = f.clone();
        DanpungLane.packCarPlayLanes(f, new int[] {1, 0, 0}, new int[] {f[19] | DanpungLane.ARROW_HIGHLIGHT, 0, 0},
                new int[3], new int[3]);
        out("cp", before, f);
        byte[] clear = DanpungLane.clearFrame(null);
        DanpungLane.cpClear(clear);
        out("clear", clear, null);
        DanpungLane.aaClear(clear);
        out("aa", clear, null);
        byte[] held = frame(81, 4, 6);
        if (DanpungLane.naviDataGate(new Object(), held, true) != null) throw new AssertionError("sent");
        out("held", held, null);
        stock("full", frame(81, 8, 2));
        stock("wide", frame(81, 12, 3));
        byte[] tail = frame(81, 2, 4);
        for (int i = 60; i < 81; i++) tail[i] = (byte) (i * 7);
        stock("tail", tail);
        stock("short", frame(28, 3, 5));
    }
}
"""


def restore(text):
    """기록된 값만으로 (원래 프레임, 바꿔 보낸 프레임)을 다시 만든다."""
    pairs = dict(word.split("=", 1) for word in text.split() if "=" in word)

    def lanes(frame, states, arrows):
        for k, state in enumerate(filter(None, states.split(","))):
            frame[3 + k] = int(state, 16)
        for k, codes in enumerate(filter(None, arrows.split(","))):
            frame[19 + 3 * k:22 + 3 * k] = bytes(int(c, 16) for c in codes.split("."))

    size = int(pairs["len"])
    before = bytearray(size)
    before[0], before[1] = int(pairs["b0"], 16), int(pairs["n"])
    lanes(before, pairs.get("st", ""), pairs.get("ar", ""))
    for item in pairs["other"].split(",") if pairs["other"] != "-" else ():
        at, value = item.split(":")
        before[int(at)] = int(value, 16)
    if "out.st" not in pairs:
        return before.hex(), "-"
    after = bytearray(size)
    after[0], after[2] = 0xf1, int(pairs["out.b2"], 16)
    after[1] = len(list(filter(None, pairs["out.st"].split(","))))
    lanes(after, pairs["out.st"], pairs["out.ar"])
    return before.hex(), after.hex()


def frame_rows():
    fixtures = ROOT / "tests/lanes"
    return java_rows("LaneFrameSeed", SEED,
                     [fixtures / "HostNativeRunner.java", fixtures / "HostLaneLibrary.java", fixtures / "RuntimeFixture.java"], lane_jni=True)


class LaneFrameRoundTripTest(LogRoundTrip):
    def test_every_sent_frame_can_be_rebuilt_from_usb(self):
        rows = frame_rows()
        frames = [tuple(text.split()) for _, tag, text in rows if tag == "Frame"]
        self.assertEqual([name for name, _, _ in frames], ["cp", "clear", "aa", "held", "full", "wide", "tail", "short"])
        logged = [(level, tag, text) for level, tag, text in rows if tag == "DanpungLane" and " len=" in text]
        self.assertEqual(len(logged), len(frames))
        self.store(logcat(logged))
        # 앱이 따로 쓰는 파일에는 logcat과 같은 본문이 들어간다.
        own = self.car.root / "data/data/com.daudio.app.dipo/files/danpung-lane.log"
        own.parent.mkdir(parents=True)
        own.write_text("".join(text + "\n" for _, _, text in logged), encoding="utf-8", newline="\n")
        files = self.export()
        names = [next(name for name in files if name.endswith(end))
                 for end in ("s000001/navlog.txt", "s000001/detail.txt", "/cp.log")]
        for name in names:
            found = [row for row in files[name].splitlines() if " len=" in row]
            self.assertEqual(len(found), len(frames), name + "\n" + files[name])
            for (label, before, after), row in zip(frames, found):
                with self.subTest(file=name, frame=label):
                    self.assertEqual(restore(row), (before, after), row)
                    self.assertIsNone(re.search(r"[0-9a-f]{40}", row))
                    # 보내지 않은 프레임은 이 표시로만 구별된다.
                    self.assertEqual(row.endswith(" gate=block"), label == "held", row)
                    self.assertEqual(" src=aa " in row, label == "aa", row)


if __name__ == "__main__":
    import unittest
    unittest.main()
