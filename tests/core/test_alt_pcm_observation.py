"""DCore 상세 필터에서 차량 오디오 사건과 표본 상한을 검증한다."""
from pathlib import Path
import os
from tests.core.test_dlogd_parity import rust_engine
import subprocess
import tempfile
import unittest


PLAY = "[TccCarPlayAudioTinyALSA] TccCarPlayAudioTinyALSA_ThreadPlayback()"
WAIT = "[TccCarPlayAudioTinyALSA] AudioStreamEventWait() : streamType(101) 4500 usec with "


def line(body, tid=201, pid=100, tag="TccCarPlay", minute="01", second="12.345"):
    return f"01-01 09:{minute}:{second} {pid} {tid} I {tag}: {body}\n"


def start(stream, tid, pid=100):
    return line(f"{PLAY} Start : Stream Type({stream}) channels(2) rate(48000) periodSize(256) periodCount(2)", tid, pid)


def failure(attempt, tid, pid=100, **kw):
    return line(f"{PLAY} : pcm_write failed retry({attempt})", tid, pid, **kw)


class AltPcmObservationTest(unittest.TestCase):
    def setUp(self):
        if os.name != "posix":
            self.skipTest("Linux DCore 필요")
        engine, error = rust_engine()
        self.assertIsNotNone(engine,error)
        self.dcore = engine.prefix()
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.segment = Path(directory.name)

    def collect(self, lines):
        subprocess.run([*self.dcore, "logd", "detail", self.segment], input=lines, text=True,
                       check=True, capture_output=True)
        return (self.segment / "sessions.txt").read_text()

    def test_worker_identity_overlap_and_lifecycle(self):
        log = "".join((start(101, 11), start(102, 12), failure(0, 11), failure(1, 12),
                       failure(0, 11, 101), line(f"{PLAY} Stop : Stream Type(101)", 11, 101),
                       line("[ CarPlayService ] onSessionFinalized()", tag="CarPlay_"),
                       failure(0, 11), start(100, 11), failure(1, 11)))
        rows = self.collect(log)
        for fields in ("pcm_write a=0 b=101 c=1 w=0.1", "pcm_write a=1 b=102 c=1 w=0.2",
                       "pcm_write a=0 b=-1 c=1 w=0.3", "worker_stop a=0 b=101 c=1 w=0.3",
                       "pcm_write a=0 b=-1 c=2 w=0.4", "pcm_write a=1 b=100 c=1 w=0.5"):
            self.assertIn(fields, rows)

    def test_pre_budget_signed_values_and_errors(self):
        noise = line("ordinary") * 3100
        events = (start(101, 11) + failure(0, 11)
                  + line("[ DipoService ] --< StartAudio : NaviSound - DIPOALT", tag="CarPlay_")
                  + line("[AirPlay] Alt: Buffering complete, 100 ms (4800), +485667 ticks late")
                  + line("[AirPlay] Alt: Buffering complete, 100 ms (4800), -10 ticks late")
                  + line(f"{PLAY} : retry pcm_open(SYNTHETIC)... count(3)", 11)
                  + line(f"{PLAY} : pcm device open failed(400 usec)", 11)
                  + line(WAIT + "0/0x0") + line(WAIT + "-6709/0xFFFFE5CB")
                  + line(WAIT + "123456789/0x0") + line(f"{PLAY} : pcm_write failed retry(1)", tag="iAP2"))
        rows = self.collect(noise + events)
        for fields in ("pcm_write a=0 b=101", "navi_start a=1 b=101", "alt_late a=485667 b=101",
                       "alt_late a=-10 b=101", "pcm_open_retry a=3 b=101", "pcm_open_fail a=-1 b=101",
                       "wait_status a=-6709 b=101"):
            self.assertIn(fields, rows)
        self.assertNotIn("SYNTHETIC", rows)
        self.assertNotIn("123456789", rows)
        self.assertEqual(rows.count("why=wait_status"), 1)
        self.assertNotIn("pcm_write a=1", rows)

    def test_flood_counts_and_restart(self):
        first = start(101, 11) + failure(0, 11) * 1999 + failure(1, 11)
        rows = self.collect(first)
        self.assertIn("ev=pcm_sum why=pcm_write a=0 b=101 c=1999", rows)
        self.assertIn("ev=audio why=pcm_write a=1 b=101 c=1", rows)
        self.assertLessEqual(len(rows.splitlines()), 4)
        updated = self.collect(first + failure(0, 11, minute="02"))
        self.assertIn("pcm_write a=0 b=-1 c=1 w=1.1", updated)
        self.assertEqual(updated.count("ev=pcm_sum why=pcm_write a=0 b=101"), 1)
        counts = dict(row.split("=", 1) for row in (self.segment / "detail.stats").read_text().splitlines())
        self.assertEqual(list(map(int, counts["pcm_counts_v1"].split()))[27:29], [1999, 1])

    def test_late_ticks_cover_the_stock_u64_format(self):
        prefix = "[AirPlay] Alt: Buffering complete, 100 ms (4800), "
        ticks = ("0", "99999999", "100000000", "+10000000000", "18446744073709551615", "-00012")
        invalid = ("18446744073709551616", "123456789012345678901", "++1", "2s", "x")
        rows = self.collect("".join(line(prefix + value + " ticks late") for value in ticks + invalid)
                            + line(prefix.replace("4800", "untrusted") + "1234 ticks late"))
        self.assertEqual(rows.count("why=alt_late"), len(ticks))
        for value in ("0", "99999999", "100000000", "10000000000", "18446744073709551615", "-12"):
            self.assertIn("why=alt_late a=" + value + " b=101", rows)

    def test_typed_service_callback_is_scoped_to_its_emitter(self):
        callback = "[ CarPlayService ] onAudioStreamStart() : streamType(101) audioType(0) sampleRate(48000)"
        fake = callback.replace("48000", "unexpected")
        stop = "[ CarPlayService ] onAudioStreamStop() : streamType(101)"
        rows = self.collect(line(fake, 9, tag="CarPlayService") + failure(0, 9)
                            + line(callback, 10, tag="CarPlayService") + failure(0, 10)
                            + failure(0, 11) + line(stop, 12, tag="CarPlayService") + failure(1, 10))
        self.assertIn("why=pcm_write a=0 b=101 c=1", rows)
        self.assertIn("why=pcm_write a=0 b=-1 c=2", rows)
        self.assertIn("why=pcm_write a=1 b=-1 c=1", rows)
        self.assertNotIn("unexpected", rows)
