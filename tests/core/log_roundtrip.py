"""로그 줄 왕복 시험 도구. 작성 함수 → DCore 기록기 → 저장 파일 → USB ZIP을 실제 코드로 지난다.

새 줄을 추가할 때 이 파일은 고치지 않는다. `tests/core/test_roundtrip_<이름>.py`를 만들어
`LogRoundTrip`을 상속한다. Java가 쓰는 줄은 `java_rows()`로 얻어 `store()`와 `export()`에 넘긴다.
DCore가 직접 쓰는 줄은 `test_roundtrip_audio_samples.py`처럼 그 기능을 실제로 돌려 저장한 뒤 `export()`를 부른다.
기록기나 내보내기가 줄을 버리거나 고치면 `assertKept()`가 어느 파일에서 사라졌는지 알려 준다.
"""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

# 시험용 Log가 모은 줄을 그대로 꺼낸다. 작성 함수는 각 시험의 Java 원문이 부른다.
DUMP = """package kr.danpung;
public final class RoundTripDump {
    public static void main(String[] args) throws Exception {
        Class.forName(args[0]).getMethod("main", String[].class).invoke(null, (Object) new String[0]);
        java.io.PrintStream out = new java.io.PrintStream(System.out, true, "UTF-8");
        for (String line : android.util.Log.LINES) out.println("ROW " + line);
    }
}
"""


def java_rows(name, source, extra=(), *, lane_jni=False):
    """`kr.danpung.<name>.main()`이 남긴 줄을 (등급, 태그, 본문)으로 돌려준다."""
    from tools.build import compile_java, jdk, lane_host_main, lane_host_sources
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        for stem, text in ((name, source), ("RoundTripDump", DUMP)):
            (work / f"{stem}.java").write_text(text, encoding="utf-8", newline="\n")
        inputs = [*lane_host_sources(stubs_only=True), *extra, *work.glob("*.java")]
        compile_java(inputs, work / "classes")
        main = ["kr.danpung.RoundTripDump", "kr.danpung." + name]
        if lane_jni:
            main = lane_host_main(*main)
        run = subprocess.run([jdk("java"), *(["-Xcheck:jni"] if lane_jni else []),
                              "-Dfile.encoding=UTF-8", "-cp", str(work / "classes"), *main],
                             cwd=work if lane_jni else None, capture_output=True, timeout=60)
    if run.returncode or (lane_jni and b"WARNING in native method" in run.stdout + run.stderr):
        if lane_jni:
            raise AssertionError((run.stdout + run.stderr)[-12000:].decode("utf-8", "replace"))
        raise AssertionError(run.stderr.decode("utf-8", "replace"))
    rows = []
    for line in run.stdout.decode("utf-8").splitlines():
        if line.startswith("ROW "):
            head, text = line[4:].split(": ", 1)
            level, tag = head.split("/", 1)
            rows.append((level, tag, text))
    return rows


def logcat(rows, ms=240, pid=1234, tid=5678):
    """logcat 줄로 만든다. 밀리초와 번호의 기본값은 전화번호 모양이 되지 않게 골랐다."""
    return "".join(f"12-22 20:{9 + n // 60:02}:{n % 60:02}.{ms:03} {pid} {tid} {level} {tag}: {text}\n"
                   for n, (level, tag, text) in enumerate(rows))


@unittest.skipUnless(sys.platform.startswith("linux"), "Linux의 DCore와 QEMU 필요")
class LogRoundTrip(unittest.TestCase):
    def setUp(self):
        from tests.core.test_storage_export import StorageExportTest
        self.car = StorageExportTest()
        self.addCleanup(self.car.doCleanups)
        self.car.setUp()
        self.addCleanup(self.car.tearDown)
        self.logs = self.car.nemesis / "danpung-log"
        self.seg = self.logs / "seg/s000001"
        self.seg.mkdir(parents=True)
        self.exports = 0

    def store(self, text, kinds=("basic", "detail")):
        """실제 기록기에 넣고 저장된 파일을 돌려준다. 파일 교체도 기록기가 직접 한다."""
        from tests.core.test_r3_field_diagnostics_and_pii import resolve_arm_dcore
        env = {**os.environ, "DANPUNG_ROOT": str(self.car.root), "DANPUNG_LOGD_DATE": "12-22 20:10:00"}
        for kind in kinds:
            run = subprocess.run([*resolve_arm_dcore(), "logd", kind, str(self.seg)], input=text.encode(),
                                 env=env, capture_output=True, timeout=120)
            self.assertEqual(run.returncode, 0, run.stderr)
        return {file.name: file.read_text("utf-8") for file in sorted(self.seg.glob("*.txt*"))}

    def export(self):
        """USB ZIP의 텍스트 항목을 {경로: 내용}으로 돌려준다."""
        self.exports += 1
        archive = self.car.collect(self.exports).root
        return {name: archive.read(name).decode("utf-8", "replace") for name in archive.namelist()
                if ".txt" in name or name.endswith(".log")}

    def assertKept(self, text, files, *names):
        """본문이 지정한 파일마다 한 줄 이상 원문 그대로 있어야 한다."""
        for name in names:
            found = [row for path, body in files.items() if path.endswith(name) for row in body.splitlines()]
            self.assertTrue(any(row.endswith(text) for row in found), f"{name}에 없음: {text}\n" + "\n".join(found[-5:]))
