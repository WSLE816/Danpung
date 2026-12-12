"""CarPlay 관측 기록과 비식별 경계를 mksh 및 ARMv7 DCore에서 대조한다."""
import os
from pathlib import Path
import re
import json
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
if __name__ == "__main__":
    sys.path.insert(0, str(ROOT))
from tests.core import logd_archive_fixture as fixture
from tests.core.test_dlogd_parity import World

PRIVATE_TOKENS = (b"PRIVATE", b"USER_SECRET", b"FIELD_CANARY", b"SECRET_", b"02:AB:",
                  b"02:02:02:02:02:02", b"AA:BB:CC:DD:EE:01", "가짜목적지와가짜기기".encode())


class CarPlayFieldTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if os.name != "posix":
            raise unittest.SkipTest("Linux DCore 필요")
        temp=cls.enterClassContext(tempfile.TemporaryDirectory())
        cls.engine=fixture.native_logd(Path(temp))

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        engines = [self.engine]
        self.worlds = [(engine, World(Path(self.tmp.name) / engine.name))
                       for engine in engines]
        self.segment = self.worlds[0][1].seg()
        self.dir = self.segment

    @staticmethod
    def line(time, tag, body, worker=102):
        return f"12-02 {time}  101 {worker} I {tag}: {body}\n"

    def collect(self, script, rows, directory=None):
        kind = {"logfilter.sh": "basic", "detailfilter.sh": "detail"}[script]
        relative = (directory or self.dir).relative_to(self.segment)
        data = "".join(rows).encode()
        outputs = []
        for engine, world in self.worlds:
            seg = world.seg() / relative
            seg.mkdir(parents=True, exist_ok=True)
            result = engine.run(world, kind, seg, data=data)
            self.assertEqual((result.rc, result.out), (0, b""), (engine.name, result.err))
            files = {}
            for path in world.log.rglob("*"):
                if path.is_file():
                    raw = path.read_bytes()
                    for token in PRIVATE_TOKENS:
                        self.assertFalse(token in raw, (engine.name, path.name, token))
                    # 시계와 uptime은 고정했다. 각 필터 프로세스가 소비한 CPU 틱만 다를 수 있다.
                    if path.name in ("detail.stats", "filter.stats"):
                        raw = re.sub(rb"^(filter_[us]time)=\d+$", rb"\1=*", raw, flags=re.M)
                    files[path.relative_to(world.log).as_posix()] = raw
            outputs.append(files)

    def test_active_session_and_recovery(self):
        start = "[ CarPlayService ] onSessionStarted() : transportType(1)"
        stop = "[ CarPlayService ] onSessionFinalized() : transportType(1)"
        msgs = [
            ("10:00:00.110", "TccCarPlay", "[AirPlay] screen stream timeout - len"),
            ("10:00:01.110", "CarPlayService", start),
            ("10:01:02.110", "TccCarPlay", "[AirPlay] screen stream timeout - len"),
            ("10:01:02.120", "TccCarPlay", "[AirPlay] screen stream timeout - body"),
            ("10:01:02.140", "TccCarPlay", "[AirPlay] Keep alive thread starting"),
            ("10:01:02.160", "TccCarPlay", "[AirPlay] Keep alive thread exit"),
            ("10:01:02.170", "TccCarPlay", "[AirPlay] ### Keep alive start failed: 7"),
            ("10:01:03.110", "TccCarPlay", "[AirPlay] Keep alive thread timeout"),
            ("10:01:05.110", "TccCarPlay", "[AirPlay] Idle timeout after 60 seconds with no audio"),
            ("10:01:06.110", "hostapd", "wlan0: AP-STA-DISCONNECTED " + ":".join(("02", "AB", "EF", "01", "11", "21"))),
            ("10:01:07.110", "TccCarPlay", "[AirPlay] Closing  connection from USER_SECRET"),
            ("10:01:07.120", "TccCarPlay", "[AirPlay] Received TEARDOWN USER_SECRET"),
            ("10:01:08.110", "CarPlayService", "[ CarPlayService ] onScreenTimeout()"),
            ("10:01:08.120", "CarPlay_", "[ u ] onRouteGuidanceUpdate => mDistanceToNextManeuver 15"),
            ("10:01:09.110", "CarPlayService", stop),
            ("10:01:10.110", "CarPlayService", start),
        ]
        self.collect("logfilter.sh", [self.line(*m) for m in msgs])
        events = (self.dir / "events.txt").read_text()
        self.assertEqual(events.count("gen=1 ev=4 "), 1)
        for key in (1, 4, 5, 7, 8, 9, 10, 11, 12, 13, 16):
            self.assertIn(f"gen=2 ev={key} ", events)
        self.assertIn("ev=10 value=60", events)
        self.assertIn("cproute v=1 gen=2 first_ms=67010", events)
        self.assertIn("cplink.gen=3", (self.dir / "live.kv").read_text())
        self.assertIn("cplink.last_fault=2,1,", (self.dir / "live.kv").read_text())
        self.assertNotIn("USER_SECRET", events)
        self.assertNotIn("02:AB", events)
        self.collect("detailfilter.sh", [self.line(*m) for m in msgs])
        sess = (self.dir / "sessions.txt").read_text()
        for cause in ("screen_timeout", "screen_len", "screen_body", "keepalive", "keepalive_start",
                      "keepalive_stop", "keepalive_failed", "idle_audio", "peer_teardown"):
            self.assertIn(f"why={cause}", sess)
        self.assertNotIn("USER_SECRET", sess)

    def test_native_link_summary_and_ap_reasons(self):
        body = ("danpung-cp-link v=1 gen=8 ka_prof=1 ka_err=-2147483648 lp_neg=0 first_end=1 "
                "end_err=-6722 scr_phase=2 scr_exp=512 scr_got=128 scr_err=-6722 grace_try=1 "
                "grace_ok=0 grace_fail=1 grace_cancel=0 dt_scr_end_ms=31000 dt_rtsp_ms=-1 "
                "dt_aud_ms=2147483647 dt_scr_ms=31000")
        msgs = [("CarPlayService", "[ CarPlayService ] onSessionStarted() : transportType(1)"),
                ("hostapd", "wlan0: STA " + ":".join(["02"] * 6) + " IEEE 802.11: Disconnected due to excessive missing ACKs"),
                ("hostapd", "wlan0: STA " + ":".join(["02"] * 6) + " IEEE 802.11: disassociated due to inactivity"),
                ("TccCarPlay", "[AirPlay] " + body)]
        for bad in (body + " private=PRIVATE", body.replace("gen=8", "gen=08"),
                    body.replace("scr_phase=2", "scr_phase=6"), body.replace("ka_err=-2147483648", "ka_err=-2147483649")):
            msgs.append(("TccCarPlay", "[AirPlay] " + bad))
        rows = [self.line(f"10:01:0{i}.040", tag, msg) for i,(tag,msg) in enumerate(msgs)]
        self.collect("logfilter.sh", rows)
        events = (self.dir/"events.txt").read_text()
        self.assertIn("ev=17 value=0", events)
        self.assertIn("ev=18 value=0", events)
        self.assertEqual(events.count("danpung-cp-link v=1"), 1)
        self.assertIn("cplink.native="+body.split(" ",1)[1], (self.dir/"live.kv").read_text())
        self.collect("detailfilter.sh", rows)
        detail = (self.dir/"sessions.txt").read_text()
        for key in ("why=excessive_missing_acks", "why=sta_inactivity", "ev=link why=summary"):
            self.assertIn(key, detail)
        for file in self.dir.iterdir():
            if file.is_file():
                self.assertNotIn(b"PRIVATE",file.read_bytes())
                self.assertNotIn(b"02:02:",file.read_bytes())

    def test_v2_link_fields_and_bounds(self):
        body = ("v=2 gen=1 ka_prof=3 ka_err=0 lp_neg=1 first_end=4 end_err=0 "
                "scr_phase=0 scr_exp=0 scr_got=0 scr_err=0 grace_try=3 grace_ok=1 grace_fail=2 "
                "grace_cancel=0 dt_scr_end_ms=-1 dt_rtsp_ms=0 dt_aud_ms=2 dt_scr_ms=3 "
                "real_end=3 real_end_err=-2147483648 bg_td_cnt=2147483647 last_scr_phase=5 "
                "last_scr_exp=2147483647 last_scr_got=0 last_scr_err=2147483647 "
                "dt_http_ms=-1 dt_ka3_ms=2147483647")
        invalid = [body.replace(before, after) for before, after in (
            ("v=2", "v=1"), ("v=2", "v=3"), ("real_end=3", "real_end=4"),
            ("last_scr_phase=5", "last_scr_phase=6"), ("bg_td_cnt=2147483647", "bg_td_cnt=-1"),
            ("last_scr_exp=2147483647", "last_scr_exp=2147483648"), ("last_scr_got=0", "last_scr_got=00"),
            ("real_end_err=-2147483648", "real_end_err=-2147483649"),
            ("last_scr_err=2147483647", "last_scr_err=2147483648"), ("dt_http_ms=-1", "dt_http_ms=-2"),
            ("dt_ka3_ms=2147483647", "dt_ka3_ms=-0"), ("dt_http_ms=-1", "dt_http_ms=FIELD_CANARY"),
            ("real_end=3 real_end_err=-2147483648", "real_end_err=-2147483648 real_end=3"),
        )]
        invalid += [body.rsplit(" ", 1)[0], body + " dt_http_ms=-1", body + " USER_SECRET",
                    body.replace("gen=1", "gen=" + "1" * 769)]
        rows = [self.line("10:02:01.100", "TccCarPlay", "[AirPlay] danpung-cp-link " + msg)
                for msg in [body, *invalid]]
        self.collect("logfilter.sh", rows)
        self.collect("detailfilter.sh", rows)
        events = (self.dir / "events.txt").read_text()
        self.assertEqual(events.count("danpung-cp-link "), 1)
        self.assertIn("danpung-cp-link " + body, events)
        self.assertIn("cplink.native=" + body, (self.dir / "live.kv").read_text())
        sessions = (self.dir / "sessions.txt").read_text()
        self.assertEqual(sessions.count("why=summary"), 1)
        self.assertIn(body, sessions)
        self.assert_private_tokens_absent("FIELD_CANARY", "USER_SECRET")

    def assert_private_tokens_absent(self, *tokens):
        for file in self.dir.rglob("*"):
            if file.is_file():
                data = file.read_bytes()
                for token in tokens:
                    self.assertNotIn(token.encode(), data, file.name)

    def test_recording_mid_session_and_oem_end_codes(self):
        mac = ":".join(["02", "AB", "00", "00", "00", "01"])
        rows = [
            self.line("10:03:00.001", "hostapd", "AP-STA-DISCONNECTED " + mac),
            self.line("10:03:00.002", "CarPlayService", "[ CarPlayService ] onScreenStarted()"),
            self.line("10:03:00.003", "CarPlayService", "[ CarPlayService ] onScreenTimeout()"),
            self.line("10:03:00.004", "CarPlay_", "[AirPlay] Teardown FIELD_CANARY " + mac),
            self.line("10:03:00.005", "TccCarPlay", "[AirPlay] ### Failure: -6722 USER_SECRET"),
            self.line("10:03:00.006", "TccCarPlay", "[AirPlay] AirPlay session ended: Dur=12 Reason=-6753"),
        ]
        for teardown in ("recv teardown ", "RTSP request: teardown ", "RTSP request teardown ",
                         "[RTSP] Teardown RTSP/1.0 ", "Received TEARDOWN "):
            rows.append(self.line("10:03:00.006", "TccCarPlay", teardown + "FIELD_CANARY"))
        for wrong_status in ("-67220", "-6722invalid", "-6722.1"):
            rows.append(self.line("10:03:00.007", "TccCarPlay", "### Failure: " + wrong_status + " FIELD_CANARY"))
        for bad in ("-6753 FIELD_CANARY", "0" + mac, "1+1", "2147483648", "-2147483649", "",
                    "-0", "012", "1 reason=2", "-2" + " " * 600 + "FIELD_CANARY"):
            rows.append(self.line("10:03:00.007", "CarPlay_", "AirPlay session ended: Dur=10 Reason=" + bad))
        rows += [self.line("10:03:01.100", "CarPlayService", "[ CarPlayService ] onSessionFinalized() : transportType(1)"),
                 self.line("10:03:02.100", "CarPlayService", "[ CarPlayService ] onSessionStarted() : transportType(1)"),
                 self.line("10:03:03.100", "TccCarPlay", "[AirPlay] ### Failure: -6722"),
                 self.line("10:03:03.200", "TccCarPlay", "AirPlay session ended: Dur=1 Reason=-2147483648")]
        self.collect("logfilter.sh", rows)
        events = (self.dir / "events.txt").read_text()
        self.assertNotIn("ev=13 ", events)
        for event, value in ((3, 0), (1, 0), (12, 0), (19, 6722), (20, -6753)):
            self.assertIn(f"cplink v=1 gen=1 ev={event} value={value} ", events)
        self.assertEqual(events.count(" ev=12 "), 6)
        self.assertEqual(events.count(" ev=19 "), 2)
        self.assertEqual(events.count(" ev=20 "), 2)
        self.assertIn("cplink v=1 gen=2 ev=20 value=-2147483648 ", events)
        live = (self.dir / "live.kv").read_text()
        self.assertIn("cplink.19=", live)
        self.assertIn("cplink.20=", live)
        self.collect("detailfilter.sh", rows)
        sessions = (self.dir / "sessions.txt").read_text()
        for why, value in (("peer_teardown", 0), ("session_died", 6722), ("session_ended", -6753)):
            self.assertIn(f"why={why} a={value} ", sessions)
        self.assertEqual(sessions.count("why=session_died "), 2)
        self.assertEqual(sessions.count("why=session_ended "), 2)
        self.assertIn("why=session_ended a=-2147483648 ", sessions)
        self.assert_private_tokens_absent("USER_SECRET", "FIELD_CANARY", mac)

    def test_owner_and_bluetooth_fixed_records(self):
        mac = ":".join(["02"] * 6)
        owner = "DanpungPPOwner"
        bt = "DanpungBt"
        # 기본 수집기의 실제 logcat 구독도 함께 검사한다.
        tags = json.loads(self.engine.raw("logd","--spec").out)["basic"]["tags"]
        self.assertIn(["DanpungBt","I"],tags)
        cases = [(owner, f"cp video command={cmd} submitted={ok}", f"cpvideo v=1 cmd={cmd} ok={ok}")
                 for cmd in range(5) for ok in range(2)]
        cases += [(owner, f"cp auto first_frame_retry {why} gen=17", f"cpauto v=1 op=3 why={i}")
                  for i, why in enumerate(("blocked", "lost_screen", "fg_changed"), 1)]
        cases += [(owner, msg, f"ppowner v=1 event={i}") for i, msg in enumerate((
            "cp queued attach skipped while aa active", "cp auto attach skipped while aa active",
            "cp ignored stale comp4 disconnect during pending bt attach",
        ), 91)]
        cases += [(bt, msg, f"btguard v=1 ev={i}") for i, msg in enumerate((
            "skip cp 0x834 during wpp/android connect", "skip 2nd bt auto-connect during aa",
            "skip auto cp spp open during aa", "skip bond cp spp open during aa",
            "stop 0xb8a retry cap while btcm disconnecting", "defer 0xb8a while btcm busy or hfp disconnecting",
            "relisten ended listener cleared", "spp connect armed 0xb8a for queued iS disconnect",
            "spp connect retriggered hfp for connected android",
        ), 1)]
        rows = [self.line("10:04:00.100", tag, msg) for tag, msg, _ in cases]
        for tag, msg, _ in cases:
            rows.append(self.line("10:04:00.200", tag, msg + " FIELD_CANARY " + mac))
        for tag, msg in ((owner, "cp video command=5 submitted=1"), (owner, "cp video command=1 submitted=2"),
                         (bt, "USER_SECRET"), (owner, "cp auto first_frame_retry lost_screen gen=+5")):
            rows.append(self.line("10:04:00.300", tag, msg))
        self.collect("logfilter.sh", rows)
        self.collect("detailfilter.sh", rows)
        events = (self.dir / "events.txt").read_text().splitlines()
        self.assertEqual([line.split(": ", 1)[1] for line in events], [out for _, _, out in cases])
        self.assert_private_tokens_absent("FIELD_CANARY", "USER_SECRET", mac)

    def test_redacted_fields_keep_only_numeric_metadata_across_rotation(self):
        # 직전 실행의 실재 행 수와 동일한 통계를 복원해 두 배포 필터의 회전 경계를 넘는다.
        line_count = 32766
        previous = b"old\n" * line_count
        for _, world in self.worlds:
            seg = world.seg()
            (seg / "detail.txt").write_bytes(previous)
            (seg / "detail.stats").write_text(f"file_lines={line_count}\nfile_bytes={len(previous)}\n")
        token = "가짜목적지와가짜기기"
        msgs = ["mDestinationName", "mCrossroadName", "mAfterManeuverRoadName", "mManeuverDescription",
                "m_destinAtion_name", "m-after-maneuver-road-name", "m CROSSROAD NAME",
                "connectionName", "showDeviceChangeBroadcast() connectionName"]
        rows = [self.line(f"10:00:0{i}.000", "CarPlay_" if i<7 else "PhoneProjection",
                          f"{field}: {token}, 도로={token}; distance=21, direction: 4") for i,field in enumerate(msgs)]
        self.collect("detailfilter.sh", rows)
        files = list(self.dir.glob("detail.txt*"))
        self.assertGreater(len(files), 1)
        all_rows = "".join(p.read_text() for p in files)
        self.assertNotIn(token, all_rows)
        self.assertEqual(all_rows.count("distance=21 direction=4"), len(msgs))

    def test_per_session_audio_summary(self):
        rows = [
            self.line("10:00:00.000", "CarPlayService", "[ CarPlayService ] onSessionStarted() : transportType(1)"),
            self.line("10:01:02.100", "CarPlay_", "[ DipoService ] --< StartAudio : NaviSound - DIPOALT"),
            self.line("10:01:02.110", "TccCarPlay", " [AirPlay] Alt audio setting up OPUS/48000/1"),
            self.line("10:01:02.115", "TccCarPlay", " [TccCarPlayAudioTinyALSA] TccCarPlayAudioTinyALSA_ThreadPlayback() Start : Stream Type(101) channels(2) rate(48000) periodSize(256) periodCount(2)"),
            self.line("10:01:02.220", "TccCarPlay", " [AirPlay] Alt: Buffering complete, 80 ms (3840), 100000 ticks late"),
            self.line("10:01:03.220", "TccCarPlay", " [AirPlay] Alt: Re-buffering: 80 ms buffered"),
            self.line("10:01:03.250", "TccCarPlay", " [TccCarPlayAudioTinyALSA] TccCarPlayAudioTinyALSA_ThreadPlayback() : pcm_write failed retry(0)"),
            self.line("10:01:03.260", "TccCarPlay", " [TccCarPlayAudioTinyALSA] TccCarPlayAudioTinyALSA_ThreadPlayback() : pcm_write failed retry(1)", worker=999),
            self.line("10:01:04.100", "TccCarPlay", " [AirPlay] danpung-nav-audio v=1 mode=2 hz=48000 ch=1 rebuf=1 grace=1  "),
            self.line("10:01:04.200", "CarPlayService", "[ CarPlayService ] onSessionFinalized() : transportType(1)"),
        ]
        for script,artifact in (("logfilter.sh","live.kv"), ("detailfilter.sh","sessions.txt")):
            self.collect(script, rows)
            text = (self.dir/artifact).read_text()
            self.assertIn("codec=1 hz=48000 ch=1 alt_starts=1 alt_rebuf=1 alt_grace=1 alt_pcm_retry0=1 alt_pcm_retry1=0",text)
            self.assertIn("alt_first_buf_min_ms=120 alt_first_buf_max_ms=120",text)

    def test_nav_worker_callback_and_session_identity(self):
        session = "[ CarPlayService ] onSessionStarted() : transportType(1)"
        finalized = session.replace("onSessionStarted", "onSessionFinalized")
        cb = "[ CarPlayService ] onAudioStreamStart() : streamType({}) audioType(0) sampleRate(48000)"
        stopped = "[ CarPlayService ] onAudioStreamStop() : streamType(101)"
        worker = "[TccCarPlayAudioTinyALSA] TccCarPlayAudioTinyALSA_ThreadPlayback()"
        failed = worker + " : pcm_write failed retry(0)"
        def log(pid, tid, tag, body):
            return f"12-02 10:01:01.000 {pid} {tid} I {tag}: {body}\n"
        svc, tiny = "CarPlayService", "TccCarPlay"
        rows = [log(10, 20, svc, session), log(10, 30, svc, cb.format(101)),
                log(10, 30, tiny, failed), log(10, 30, tiny, failed), log(10, 30, tiny, failed),
                log(10, 29, tiny, failed), log(99, 30, tiny, failed),
                log(10, 30, svc, cb.format(102)), log(10, 30, tiny, failed),
                log(10, 30, svc, cb.format(101)), log(10, 31, svc, stopped),
                log(10, 30, tiny, failed), log(10, 34, tiny, worker + " Stop : Stream Type(101)"),
                log(10, 20, svc, finalized),
                log(10, 21, svc, session), log(10, 30, tiny, failed),
                log(10, 30, svc, cb.format(101).replace("48000", "bogus")), log(10, 30, tiny, failed),
                log(10, 30, svc, cb.format(101)), log(10, 30, svc, cb.format(100)), log(10, 30, tiny, failed),
                log(10, 30, svc, cb.format(101)), log(10, 30, tiny, failed),
                log(10, 21, svc, finalized), log(12, 22, svc, session), log(12, 30, svc, cb.format(101)),
                log(10, 21, svc, finalized), log(10, 30, svc, stopped), log(12, 30, tiny, failed),
                log(12, 23, svc, session), log(12, 30, svc, cb.format(101)), log(12, 22, svc, finalized),
                log(12, 30, tiny, failed), log(12, 23, svc, finalized)]
        for script, artifact in (("logfilter.sh", "events.txt"), ("detailfilter.sh", "sessions.txt")):
            self.collect(script, rows)
            results = [r for r in (self.dir / artifact).read_text().splitlines() if "alt_pcm_retry0=" in r]
            for generation, retries in ((1, 3), (2, 1), (4, 1)):
                self.assertTrue(any(f"gen={generation} " in r and f"alt_pcm_retry0={retries} " in r
                                    for r in results), (script, generation, results))

    def test_automatic_audio_policy_is_numeric_and_codec_is_observed(self):
        rows = [
            self.line("10:00:00.000", "CarPlayService", "[ CarPlayService ] onSessionStarted() : transportType(1)"),
            self.line("10:00:00.005", "TccCarPlay", "[AirPlay] Alt audio setting up OPUS/48000/1"),
            self.line("10:00:00.010", "TccCarPlay", "danpung-nav-audio v=2 policy=2 codec=1 hz=48000 ch=1 rebuf=1 grace=3 wake=2"),
            self.line("10:00:00.020", "TccCarPlay", "danpung-nav-audio v=2 policy=2 codec=2 hz=48000 ch=2 rebuf=7 grace=9 wake=1"),
            self.line("10:00:00.030", "TccCarPlay", "danpung-nav-audio v=2 policy=2 codec=1 hz=48000 ch=1 rebuf=1 grace=3 wake=2 private-text"),
            self.line("10:00:00.040", "CarPlayService", "[ CarPlayService ] onSessionFinalized() : transportType(1)"),
        ]
        for script, artifact in (("logfilter.sh", "live.kv"), ("detailfilter.sh", "sessions.txt")):
            self.collect(script, rows)
            result = (self.dir / artifact).read_text()
            self.assertIn("codec=1 hz=48000 ch=1", result)
            self.assertIn("native_rebuf=1 policy=2 wake=2", result)
            self.assertIn("alt_grace=3", result)
            self.assertNotIn("private-text", result)

    def test_nav_audio_v3_short_reads_and_initial_target(self):
        rows = [
            self.line("10:00:00.000", "CarPlayService", "[ CarPlayService ] onSessionStarted() : transportType(1)"),
            self.line("10:00:00.010", "TccCarPlay",
                      "danpung-nav-audio v=3 policy=2 codec=1 hz=48000 ch=1 rebuf=1 grace=3 wake=2 part=4 full=1 init_ms=180"),
            self.line("10:00:00.020", "TccCarPlay",
                      "danpung-nav-audio v=3 policy=2 codec=1 hz=48000 ch=1 rebuf=0 grace=1 wake=1 part=2 full=0 init_ms=200"),
            self.line("10:00:00.030", "TccCarPlay",
                      "danpung-nav-audio v=3 policy=2 codec=1 hz=48000 ch=1 rebuf=0 grace=0 wake=0 part=9 full=9 init_ms=120001"),
            self.line("10:00:00.040", "TccCarPlay",
                      "danpung-nav-audio v=3 policy=2 codec=1 hz=48000 ch=1 rebuf=0 grace=0 wake=0 part=9 full=9"),
            self.line("10:00:00.050", "CarPlayService", "[ CarPlayService ] onSessionFinalized() : transportType(1)"),
        ]
        for script, artifact in (("logfilter.sh", "live.kv"), ("detailfilter.sh", "sessions.txt")):
            self.collect(script, rows)
            result = (self.dir / artifact).read_text()
            self.assertIn("native_rebuf=1 policy=2 wake=3 part=6 full=1 init_ms=200", result, script)
            self.assertNotIn("init_ms=120001", result)
        legacy = [rows[0], self.line("10:00:00.010", "TccCarPlay",
                                     "danpung-nav-audio v=2 policy=1 codec=2 hz=44100 ch=2 rebuf=0 grace=0 wake=1"), rows[-1]]
        self.dir = self.dir / "legacy"
        self.dir.mkdir()
        self.collect("logfilter.sh", legacy)
        self.assertIn("policy=1 wake=1 part=-1 full=-1 init_ms=-1", (self.dir / "live.kv").read_text())

    def test_connbt_cpsessx_detach_and_stock_route_are_numeric(self):
        rows = [
            self.line("10:04:00.100", "DanpungPPSwitch", "connbt v=1 seq=7 gen=3 acl=120 uuid=-1 hfp1=900 hfp2=1500 rf=2100"),
            self.line("10:04:00.110", "DanpungPPSwitch", "connbt v=1 seq=8 gen=3 acl=10000000 uuid=-1 hfp1=-1 hfp2=-1 rf=-1"),
            self.line("10:04:00.120", "DanpungPPSwitch", "connbt v=1 seq=9 gen=3 acl=1 uuid=1 hfp1=1 hfp2=1 rf=1 SECRET_PHONE"),
            self.line("10:04:00.200", "DanpungPPOwner", "cpsessx v=1 seq=11 n=2 okn=1 ce=1"),
            self.line("10:04:00.210", "DanpungPPOwner", "cpsessx v=1 seq=12 n=2 okn=1 ce=2"),
            self.line("10:04:00.300", "DanpungPPOwner", "cp theme bootstrap failed; detached half-open comp4 iap2"),
            self.line("10:04:00.310", "DanpungPPOwner", "cp theme guard tripped; detached half-open comp4 iap2"),
            self.line("10:04:00.320", "DanpungPPOwner", "cp keepbt passed disable"),
            self.line("10:04:01.100", "CarPlay_", "[ DipoService ] onChangeNaviRoute() status:3"),
            self.line("10:04:01.110", "CarPlay_", "[ DipoService ] onChangeNaviRoute() status:12"),
            self.line("10:04:01.200", "CarPlay_", "[ DipoService ] setOemNaviSound() false"),
            self.line("10:04:01.300", "CarPlay_", "[ DipoService ] stopOemNaviGuide() "),
            self.line("10:04:01.400", "CarPlay_", "[ DipoService ] onChangeNaviMode() TurnByTurn: ENABLE"),
            self.line("10:04:01.410", "CarPlay_", "[ DipoService ] onChangeNaviMode() TurnByTurn: SAME"),
        ]
        self.collect("logfilter.sh", rows)
        events = (self.dir / "events.txt").read_text()
        self.assertIn("connbt v=1 seq=7 gen=3 acl=120 uuid=-1 hfp1=900 hfp2=1500 rf=2100", events)
        self.assertIn("cpsessx v=1 seq=11 n=2 okn=1 ce=1", events)
        for body in ("seq=8 ", "seq=9 ", "seq=12 ", "SECRET_PHONE"):
            self.assertNotIn(body, events)
        owner = [line.split(" ppowner ", 1)[1] for line in events.splitlines() if " ppowner " in line]
        self.assertEqual(owner, ["v=1 event=89", "v=1 event=90", "v=1 event=21"])
        for body in ("domain=9 event=4 a=3 ", "domain=9 event=5 a=0 ", "domain=9 event=6 a=0 ", "domain=9 event=7 a=1 "):
            self.assertIn("systemevent v=1 " + body, events)
        self.assertNotIn("a=12 ", events)
        self.assertEqual(events.count("domain=9 event=7 "), 1)

    def test_wired_pcm_counts_wakes_without_claiming_opus_grace(self):
        rows = [
            self.line("10:00:00.000", "CarPlayService", "[ CarPlayService ] onSessionStarted() : transportType(0)"),
            self.line("10:00:00.010", "TccCarPlay", "danpung-nav-audio v=2 policy=1 codec=2 hz=44100 ch=2 rebuf=0 grace=0 wake=1"),
            self.line("10:00:00.020", "CarPlayService", "[ CarPlayService ] onSessionFinalized() : transportType(0)"),
        ]
        for script, artifact in (("logfilter.sh", "live.kv"), ("detailfilter.sh", "sessions.txt")):
            self.collect(script, rows)
            result = (self.dir / artifact).read_text()
            self.assertIn("codec=2 hz=44100 ch=2", result)
            self.assertIn("alt_grace=0", result)
            self.assertIn("native_rebuf=0 policy=1 wake=1", result)

    def test_history_retry_recent_bounded_and_private(self):
        world=self.worlds[0][1]
        root=world.root/"data/nemesis"
        props=world.root/"props"
        props.mkdir()
        (props/"ro.build.product").write_text("NEEV.KOR.0000.V039.001.260902")
        (props/"sys.boot_completed").write_text("1")
        (root/"apps/danpung").mkdir(parents=True,exist_ok=True)
        logfile=root/"nemesis.log"
        logs = ["PRIVATE SENSITIVE DATA! " + "x"*512+"\n"]*550
        for idx in range(12):
            logs.append(f"2026-12-01 10:22:33 queue: job {idx+1} install danpung rc=0\n")
        logs += ["2026-12-01 10:22:34 queue: job 42 (install danpung) interrupted by a reboot inside a hook\n",
                 "2026-12-01 10:22:35 queue: job 42 install danpung rc=4\n",
                 "2026-12-01 10:22:36 queue: job 42 install danpung rc=0\n",
                 "2026-12-01 10:22:37 queue: job 42 install danpung rc=42 PRIVATE_PATH\n",
                 "2026-12-01 10:22:38 queue: job 41 install other rc=5\n"]
        logfile.write_text("".join(logs))
        def run():
            env=dict(world.env(True),DANPUNG_PROP_MOCK_DIR=str(props))
            prefix = ["unshare", "-Ur"] if os.geteuid() else []
            output=subprocess.check_output([*prefix,*self.engine.prefix(),"ctl","livepatch-status"],env=env,text=True)
            return "\n".join(s for s in output.splitlines() if s.startswith(("nemesis.history=","nemesis_history_rows=")))
        result=run()
        self.assertEqual(result.count("nemesis.history="),8)
        for token in ("state=interrupted", "rc=4 state=failed", "rc=0 state=success"):
            self.assertIn(token,result)
        self.assertNotIn("PRIVATE",result)
        logfile.rename(root/"private")
        logfile.symlink_to(root/"private")
        self.assertEqual(run().strip(),"nemesis_history_rows=0")

    def test_routesub_and_cpdiag_stage14_15_validation(self):
        rows = []
        idx = 0
        def add(tag, body):
            nonlocal idx
            idx += 1
            rows.append(self.line(f"10:02:{idx // 10:02d}.{idx % 10}00", tag, body))

        for op in range(1, 6):
            add("DanpungPPOwner", f"routesub v=1 gen={op} op={op} ok={1 if op != 4 else -1}")
        for bad in (
            "routesub v=1 gen=1 op=0 ok=1",
            "routesub v=1 gen=1 op=6 ok=1",
            "routesub v=1 gen=1 op=4 ok=2",
            "routesub v=1 gen=1 op=4 ok=1 SECRET_ROUTE",
        ):
            add("DanpungPPOwner", bad)

        add("DanpungCpLanes", "cpdiag v=1 seq=1 stage=14 comp=5 index=0 count=3 state=1 rem=3100 m=49 derived=0")
        add("DanpungCpLanes", "cpdiag v=1 seq=2 stage=14 comp=5 index=3 count=6 state=1 rem=2800 m=21 derived=1")
        for bad in (
            "cpdiag v=1 seq=3 stage=14 comp=5 index=0 count=3 state=1 rem=3100 m=49",
            "cpdiag v=1 seq=4 stage=14 comp=5 index=0 count=3 state=1 rem=3100 m=49 derived=2",
            "cpdiag v=1 seq=5 stage=14 comp=5 index=0 count=3 state=1 rem=3100 m=49 derived=-1",
            "cpdiag v=1 seq=6 stage=14 comp=5 index=0 count=3 state=1 rem=3100 m=49 derived=1 SECRET_ROAD",
        ):
            add("DanpungCpLanes", bad)

        valid_s15 = (
            "cpdiag v=1 seq=10 stage=15 comp=-1 index=-1 kind=0 in=-1 out=0 why=0",
            "cpdiag v=1 seq=11 stage=15 comp=5 index=0 kind=3 in=67 out=67 why=0",
            "cpdiag v=1 seq=12 stage=15 comp=65535 index=65535 kind=5 in=65535 out=65535 why=4",
        )
        for body in valid_s15:
            add("DanpungCpLanes", body)
        for bad in (
            "cpdiag v=1 seq=20 stage=15 comp=-2 index=0 kind=3 in=67 out=67 why=0",
            "cpdiag v=1 seq=21 stage=15 comp=65536 index=0 kind=3 in=67 out=67 why=0",
            "cpdiag v=1 seq=22 stage=15 comp=5 index=-2 kind=3 in=67 out=67 why=0",
            "cpdiag v=1 seq=23 stage=15 comp=5 index=0 kind=-1 in=67 out=67 why=0",
            "cpdiag v=1 seq=24 stage=15 comp=5 index=0 kind=6 in=67 out=67 why=0",
            "cpdiag v=1 seq=25 stage=15 comp=5 index=0 kind=3 in=-2 out=67 why=0",
            "cpdiag v=1 seq=26 stage=15 comp=5 index=0 kind=3 in=67 out=-1 why=0",
            "cpdiag v=1 seq=27 stage=15 comp=5 index=0 kind=3 in=67 out=65536 why=0",
            "cpdiag v=1 seq=28 stage=15 comp=5 index=0 kind=3 in=67 out=67 why=-1",
            "cpdiag v=1 seq=29 stage=15 comp=5 index=0 kind=3 in=67 out=67 why=5",
            "cpdiag v=1 seq=30 stage=15 comp=5 index=0 kind=03 in=67 out=67 why=0",
            "cpdiag v=1 seq=31 stage=15 comp=5 index=0 kind=3 in=67 out=67 why=0 SECRET_TURN",
            "cpdiag v=1 seq=32 stage=15 comp=5 index=0 kind=3 in=67 out=67",
        ):
            add("DanpungCpLanes", bad)

        self.collect("logfilter.sh", rows)
        events = (self.dir / "events.txt").read_text()
        navlog = (self.dir / "navlog.txt").read_text()
        for op in range(1, 6):
            ok = 1 if op != 4 else -1
            self.assertIn(f"routesub v=1 gen={op} op={op} ok={ok}", events)
        self.assertEqual(events.count("routesub v=1 "), 5)
        self.assertIn("cpdiag v=1 seq=1 stage=14 comp=5 index=0 count=3 state=1 rem=3100 m=49 derived=0", navlog)
        self.assertIn("cpdiag v=1 seq=2 stage=14 comp=5 index=3 count=6 state=1 rem=2800 m=21 derived=1", navlog)
        self.assertEqual(navlog.count("stage=14 "), 2)
        self.assertNotIn("stage=14 ", events)
        for body in valid_s15:
            self.assertIn(body, events)
        self.assertEqual(events.count("stage=15 "), len(valid_s15))
        self.assertNotIn("stage=15 ", navlog)
        for out_file in self.dir.iterdir():
            if out_file.is_file():
                raw = out_file.read_bytes()
                for forbidden in (b"SECRET_ROUTE", b"SECRET_ROAD", b"SECRET_TURN", b"op=0", b"op=6", b"kind=6", b"why=5"):
                    self.assertNotIn(forbidden, raw, (out_file.name, forbidden))

    def test_aaver_validation_live_ring_and_pii_rejection(self):
        valid = [
            "aaver v=1 seq=1 ev=1 compat=0 state=-1 why=0",
            "aaver v=1 seq=2 ev=2 compat=1 state=2 why=1",
            "aaver v=1 seq=3 ev=3 compat=1 state=3 why=2",
            "aaver v=1 seq=4 ev=4 compat=0 state=4 why=3",
            "aaver v=1 seq=5 ev=5 compat=1 state=0 why=4",
            "aaver v=1 seq=99999999 ev=6 compat=0 state=2 why=7",
        ]
        invalid = [
            "aaver v=2 seq=10 ev=1 compat=0 state=0 why=0",
            "aaver v=1 seq=0 ev=1 compat=0 state=0 why=0",
            "aaver v=1 seq=01 ev=1 compat=0 state=0 why=0",
            "aaver v=1 seq=11 ev=0 compat=0 state=0 why=0",
            "aaver v=1 seq=12 ev=7 compat=0 state=0 why=0",
            "aaver v=1 seq=13 ev=1 compat=2 state=0 why=0",
            "aaver v=1 seq=14 ev=1 compat=0 state=-2 why=0",
            "aaver v=1 seq=15 ev=1 compat=0 state=5 why=0",
            "aaver v=1 seq=16 ev=1 compat=0 state=0 why=8",
            "aaver v=1 seq=17 ev=1 compat=1 state=2 why=4 AA:BB:CC:DD:EE:01",
            "aaver v=1 seq=18 ev=1 compat=1 state=2 why=4 SECRET_SSID",
            "aaver v=1 seq=19 ev=1 compat=1 state=2",
        ]
        rows = [self.line(f"10:03:00.{100 + i:03d}", "DanpungPPSwitch", body) for i, body in enumerate(valid + invalid)]
        # own_line guard must reject any aaver payload under DanpungLane/DanpungCpLanes tags.
        rows.append(self.line("10:03:00.900", "DanpungLane", "aaver v=1 seq=77 ev=1 compat=0 state=0 why=0 SECRET_LANE"))
        rows.append(self.line("10:03:00.910", "DanpungCpLanes", "aaver v=1 seq=78 ev=1 compat=0 state=0 why=0"))
        self.collect("logfilter.sh", rows)
        events = (self.dir / "events.txt").read_text()
        live = (self.dir / "live.kv").read_text()
        for body in valid:
            self.assertIn(body, events)
            self.assertIn(body, live)
        self.assertEqual(events.count("aaver v=1 "), len(valid))
        for out_file in self.dir.iterdir():
            if out_file.is_file():
                raw = out_file.read_bytes()
                for forbidden in (b"AA:BB:CC:DD:EE:01", b"SECRET_SSID", b"SECRET_LANE", b"ev=7", b"why=8", b"seq=77", b"seq=78"):
                    self.assertNotIn(forbidden, raw, (out_file.name, forbidden))

    def test_alt_audio_wait_usec_and_bounded_burst_exemption(self):
        wait_prefix = "[TccCarPlayAudioTinyALSA] AudioStreamEventWait() : streamType"
        rows = [
            self.line("10:04:00.100", "TccCarPlay", f"{wait_prefix}(101) 0 usec with 0/0x0"),
            self.line("10:04:00.110", "TccCarPlay", f"{wait_prefix}(101) 12345 usec with 0/0x0"),
            self.line("10:04:00.120", "TccCarPlay", f"{wait_prefix}(101) 999999999 usec with 0/0x0"),
            # Same-minute error must still emit ev=audio why=wait_status (not shadowed by wait_usec).
            self.line("10:04:00.130", "TccCarPlay", f"{wait_prefix}(101) 50000 usec with -6722/0xffffe5be"),
            # Stream 100 status-0 stays quiet; malformed/out-of-range status-0/non-zero lines rejected.
            self.line("10:04:00.140", "TccCarPlay", f"{wait_prefix}(100) 4500 usec with 0/0x0"),
            self.line("10:04:00.150", "TccCarPlay", f"{wait_prefix}(101) 1000000000 usec with 0/0x0"),
            self.line("10:04:00.160", "TccCarPlay", f"{wait_prefix}(101) 123 usec with 0/0x1"),
            self.line("10:04:00.170", "TccCarPlay", f"{wait_prefix}(101) 123 usec with 55/0x0"),
            self.line("10:04:00.180", "TccCarPlay", f"{wait_prefix}(101) 123 usec with 0/extra/0x0"),
            self.line("10:04:00.190", "TccCarPlay", f"{wait_prefix}(101) SECRET_WAIT usec with 0/0x0"),
        ]
        # Second 10:05:00: exhaust 3000-line burst bucket, then test all 7 Alt-audio milestones + 16/s cap.
        rows += [self.line("10:05:00.001", "CarPlay_", "ordinary tbt burst")] * 3100
        milestones = [
            ("CarPlayService", "[ CarPlayService ] onAudioStreamStart() : streamType(101) audioType(0) sampleRate(48000)"),
            ("CarPlayService", "[ CarPlayService ] onAudioStreamStop() : streamType(101)"),
            ("CarPlay_", "[ DipoService ] startAudio : NaviSound - DIPOALT"),
            ("TccCarPlay", "[AirPlay] Alt audio setting up OPUS/48000/1"),
            ("TccCarPlay", "[AirPlay] Alt: Buffering complete, 80 ms (3840), 100 ticks late"),
            ("TccCarPlay", "[TccCarPlayAudioTinyALSA] TccCarPlayAudioTinyALSA_ThreadPlayback() Start : Stream Type(101) channels(2) rate(48000) periodSize(256) periodCount(2)"),
            ("TccCarPlay", f"{wait_prefix}(101) 777 usec with 0/0x0"),
            ("TccCarPlay", "[AirPlay] danpung-nav-audio v=2 policy=2 codec=1 hz=48000 ch=1 rebuf=0 grace=0 wake=1"),
        ]
        for idx, (tag, body) in enumerate(milestones):
            rows.append(self.line(f"10:05:00.{200 + idx:03d}", tag, body))
        # Spoofed tag must NOT receive ALT_EXEMPT_SEC exemption when bucket is empty.
        rows.append(self.line("10:05:00.300", "OtherTag", "CarPlay_: NaviSound - DIPOALT SPOOF_ALT"))
        # 12 more DIPOALT lines in the same second: only 8 fit (8 + 8 = 16/s cap); 4 must be rate-dropped.
        rows += [self.line("10:05:00.500", "CarPlay_", "[ DipoService ] --< StartAudio : NaviSound - DIPOALT")] * 12
        # Next second 10:05:01 resets ALT_EXEMPT_SEC: drain the 60 refilled tokens, then send 20 DIPOALT lines -> 16 kept.
        rows += [self.line("10:05:01.001", "CarPlay_", "ordinary tbt burst next sec")] * 70
        rows += [self.line("10:05:01.500", "CarPlay_", "[ DipoService ] startAudio : NaviSound - DIPOALT")] * 20

        self.collect("detailfilter.sh", rows)
        sess = (self.dir / "sessions.txt").read_text()
        detail = (self.dir / "detail.txt").read_text()
        for want in (
            "proto=cp ev=pcm why=wait_usec a=0 b=101 c=1",
            "proto=cp ev=pcm why=wait_usec a=12345 b=101 c=2",
            "proto=cp ev=pcm why=wait_usec a=999999999 b=101 c=3",
            "proto=cp ev=pcm why=wait_usec a=777 b=101 c=4",
            "proto=cp ev=audio why=wait_status a=-6722 b=101 c=1",
        ):
            self.assertIn(want, sess)
        stats = dict(row.split("=", 1) for row in (self.dir / "detail.stats").read_text().splitlines())
        pcm_counts = [int(x) for x in stats["pcm_counts_v1"].split()]
        self.assertEqual(len(pcm_counts), 40)
        self.assertEqual(pcm_counts[1], 4)
        self.assertEqual(pcm_counts[24], 1)
        self.assertNotIn("a=4500 b=100", sess)
        self.assertNotIn("1000000000", sess)
        self.assertNotIn("a=55 b=101", sess)
        self.assertNotIn("a=123 b=101", sess)
        self.assertNotIn("SECRET_WAIT", sess)
        self.assertNotIn("SPOOF_ALT", detail)

        sec0_lines = [r for r in detail.splitlines() if r.startswith("12-02 10:05:00.")]
        sec1_lines = [r for r in detail.splitlines() if r.startswith("12-02 10:05:01.")]
        for marker in (
            "onAudioStreamStart() : streamType(101)",
            "onAudioStreamStop() : streamType(101)",
            "startAudio : NaviSound - DIPOALT",
            "Alt audio setting up OPUS/48000/1",
            "Alt: Buffering complete, 80 ms",
            "Start : Stream Type(101)",
            "AudioStreamEventWait() : streamType(101) 777 usec",
            "danpung-nav-audio v=2",
        ):
            self.assertTrue(any(marker in r for r in sec0_lines), f"missing {marker} in 10:05:00")
        self.assertEqual(sum(1 for r in sec0_lines if "--< StartAudio : NaviSound - DIPOALT" in r), 8)
        self.assertEqual(sum(1 for r in sec1_lines if "startAudio : NaviSound - DIPOALT" in r), 16)

    def test_wait_usec_isolated_from_wait_status_counter_and_budget(self):
        wait_prefix = "[TccCarPlayAudioTinyALSA] AudioStreamEventWait() : streamType(101)"

        def run_case(name, rows):
            seg = self.dir / name
            seg.mkdir()
            self.collect("detailfilter.sh", rows, seg)
            sess = (seg / "sessions.txt").read_text()
            stats = dict(row.split("=", 1) for row in (seg / "detail.stats").read_text().splitlines())
            counts = [int(x) for x in stats["pcm_counts_v1"].split()]
            self.assertEqual(len(counts), 40)
            return sess, counts

        # 1. Error-free wait_usec prompts leave pcm_counts_v1[24] == 0.
        healthy_rows = [
            self.line(f"10:06:00.{100 + i:03d}", "TccCarPlay", f"{wait_prefix} {1000 + i} usec with 0/0x0")
            for i in range(5)
        ]
        sess_ok, counts_ok = run_case("healthy_only", healthy_rows)
        self.assertEqual(counts_ok[1], 5)
        self.assertEqual(counts_ok[24], 0)
        self.assertNotIn("why=wait_status", sess_ok)

        # 2. 3 healthy wait_usec + 1 error -> wait_status emits c=1 and pcm_counts_v1[24] == 1.
        mixed_rows = [
            self.line(f"10:07:00.{100 + i:03d}", "TccCarPlay", f"{wait_prefix} {2000 + i} usec with 0/0x0")
            for i in range(3)
        ] + [
            self.line("10:07:00.200", "TccCarPlay", f"{wait_prefix} 50000 usec with -6722/0xffffe5be"),
        ]
        sess_mix, counts_mix = run_case("three_plus_one", mixed_rows)
        self.assertIn("proto=cp ev=audio why=wait_status a=-6722 b=101 c=1", sess_mix)
        self.assertEqual(counts_mix[1], 3)
        self.assertEqual(counts_mix[24], 1)

        # 3. >20 healthy prompts in one minute must not starve wait_status(101) or clobber its counter.
        burst_rows = [
            self.line(f"10:08:00.{100 + i:03d}", "TccCarPlay", f"{wait_prefix} {3000 + i} usec with 0/0x0")
            for i in range(25)
        ] + [
            self.line("10:08:00.500", "TccCarPlay", f"{wait_prefix} 50000 usec with -6722/0xffffe5be"),
        ] + [
            self.line(f"10:08:00.{600 + i:03d}", "TccCarPlay", f"{wait_prefix} {4000 + i} usec with 0/0x0")
            for i in range(3)
        ]
        sess_burst, counts_burst = run_case("over_20_healthy", burst_rows)
        self.assertEqual(sess_burst.count("proto=cp ev=pcm why=wait_usec "), 20)
        self.assertIn("proto=cp ev=pcm_sum why=wait_usec a=4002 b=101 c=28", sess_burst)
        self.assertIn("proto=cp ev=audio why=wait_status a=-6722 b=101 c=1", sess_burst)
        self.assertEqual(counts_burst[1], 28)
        self.assertEqual(counts_burst[24], 1)


def load_tests(loader, tests, pattern):
    if os.name != "nt":
        return tests

    def carplay_field_wsl():
        env = os.environ.copy()
        forwarding = list(filter(None, env.get("WSLENV", "").split(":")))
        for key in ("DANPUNG_CP_TEST_ARCHIVE", "DANPUNG_DCORE_BIN", "DANPUNG_TEST_QEMU", "QEMU_ARM", "MKSH"):
            if key in env and key not in {entry.partition("/")[0] for entry in forwarding}:
                forwarding.append(key + ("/p" if Path(env[key]).drive else ""))
        env["WSLENV"] = ":".join(forwarding)
        subprocess.run(["wsl.exe", "--cd", str(ROOT), "--exec", "env", "PYTHONDONTWRITEBYTECODE=1",
                        "python3", "-I", "-B", "tests/core/" + Path(__file__).name, "-v"], env=env,
                       check=True, timeout=300)
    return unittest.TestSuite([unittest.FunctionTestCase(carplay_field_wsl)])


if __name__ == "__main__":
    unittest.main()
