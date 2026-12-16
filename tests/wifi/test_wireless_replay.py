"""무선 로그의 순번·시계·AP 임대 분리 및 출력 범위 회귀 검사."""
import json
from pathlib import Path
import tempfile
import unittest
from zipfile import ZipFile

from tools import wireless_replay as wr


STATE = ("ppstate v=1 src=1 seq=2 lost=0 sec=38 ms=201 ev=2 sel=1 gen=1 target=1 phase=1 "
         "confirmed=0 queued=0 other=0 spp=0 cp=1 cps=3 aa=0 aas=0 same=0")
START = ("switchdiag v=1 seq=3 event=6 gen=1 target=0 phase=0 status=-1 "
         "attempt=0 confirmed=0 queued=0 result=4")
SELECT = "connselect v=1 seq=6 sw=4 reason=0 ttype=1 ttransfer=1 ptype=2 ptransfer=1 status=3"


def row(body, clock="00:00:00.000", tag="DanpungPPSwitch", pid=1234):
    return f"12-01 {clock}  {pid}  1234 I {tag}: {body}\n".encode()


class WirelessReplayTest(unittest.TestCase):
    def test_snapshot_contract_matches_logd(self):
        rust = Path(__file__).resolve().parents[2] / "src/d-native/crates/d-core/src/logd/basic.rs"
        self.assertIn(f'const PPSTATE: &[u8] = b"{wr._SCHEMAS["ppstate"]}";', rust.read_text("utf-8"))
        event, = wr.replay([row(STATE)])["events"]
        self.assertEqual((event["site"], event["up_ms"], event["cp"], event["same"]), ("selected", 38201, 1, 0))
        self.assertNotIn("gap", event)  # 구간 중간부터 수집 가능

    def test_gaps_are_local_to_publisher_and_do_not_rewind(self):
        def state(seq, src=1):
            return STATE.replace("seq=2", f"seq={seq}").replace("src=1", f"src={src}")
        events = wr.replay([row(STATE), row(START), row(state(5).replace("lost=0", "lost=2")),
                            row(state(4)), row(state(5)), row(state(6)), row(state(1, 2)), row(state(1), pid=5678)])["events"]
        self.assertEqual([e.get("gap") for e in events], [None, None, 2, None, None, None, None, None])
        self.assertEqual([i for i, e in enumerate(events) if e.get("stale")], [3, 4])
        self.assertEqual(events[2]["lost"], 2)
        self.assertEqual(len({e["publisher"] for e in events}), 4)

    def test_callback_is_not_delegation_and_screen_is_not_frame(self):
        events = wr.replay([
            row(START), row(SELECT, "00:00:00.090"),
            row("systemevent v=1 domain=6 event=32 a=1 b=1 c=0", "00:00:00.350", "PhoneProjection"),
            row(STATE.replace("ev=2", "ev=8"), "00:00:00.400"),
            row("systemevent v=1 domain=2 event=14 a=1 b=0 c=0", "00:00:05.890", "CarPlayService"),
            row(STATE.replace("ev=2", "ev=9").replace("seq=2", "seq=3"), "00:00:05.100"),
        ])["events"]
        self.assertEqual([e["wall_ms"] for e in events], [0, 90, 350, 400, 5890, 0])
        self.assertTrue(events[-1]["wall_reset"])
        self.assertEqual([e["site"] for e in events[2:]], ["spp_callback", "delegate_cp", "cp_screen_callback", "delegate_aa"])

    def test_attach_watch_and_bt_steps_remain_separate(self):
        watch = "connattach v=1 seq=15 gen=4 op=2 result=1 why=0 ms=5900 end=80 go=1080 spp=1100 s2=5400"
        steps = "connbt v=1 seq=15 gen=4 acl=-1 uuid=-1 hfp1=-1 hfp2=-1 rf=5800"
        a, b = wr.replay([row(watch), row(steps)])["events"]
        self.assertEqual((a["spp"], b["rf"]), (1100, 5800))
        self.assertEqual((a["gen"], a["seq"]), (b["gen"], b["seq"]))

    def test_rotations_and_segments_without_duplicate_streams(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "private.zip"
            with ZipFile(path, "w") as z:
                z.writestr("seg/s000001/events.txt", row(SELECT, "00:00:00.010"))
                z.writestr("seg/s000001/events.txt.1", row(START))
                z.writestr("seg/s000001/events-first.txt", row(START))
                z.writestr("seg/s000001/detail.txt", row(START))
                z.writestr("seg/s000002/events.txt", row(STATE))
                z.writestr("seg/s000002/conn.txt", b"up=8.51 connsnap v=1 wifi=- lease=1/3/- arp=2\n")
            first, second = wr.read_log(path)
        self.assertEqual([e["wall_ms"] for e in first["events"]], [0, 10])
        self.assertEqual(second["events"][0]["wall_ms"], 0)
        self.assertEqual(second["lease_changes"][0]["up_ms"], 8510)

    def test_provider_lease_transitions_are_independent(self):
        lines = [f"up={i}.00 connsnap v=1 wifi=- lease={lease} arp=2\n".encode()
                 for i, lease in enumerate(("1/3/-", "0/4/1", "0/4/1", "0/4/0", "0/5/1", "1/5/1"))]
        result = wr.replay(lines + [row("iap2-builtin v=1 channel=149", tag="DanpungExistingAp")])
        self.assertEqual([r["up_ms"] for r in result["lease_changes"]], [0, 1000, 3000, 4000])
        self.assertEqual(result["events"][0]["kind"], "iap2-builtin")
        self.assertEqual(result["rejected"], 1)

    def test_malformed_or_unknown_fields_never_reach_output(self):
        bad = (STATE + " raw=private", STATE.replace("sel=1", "sel=123456789"), STATE.replace("ms=201", "ms=1000"),
               STATE.replace("ev=2", "ev=15"), STATE.replace("same=0", ""), STATE.replace("v=1 src=1", "v=1src=1"),
               STATE.replace("gen=1", "sel=1"), STATE.replace("v=1", "v=2"), STATE.replace("ms=201", "ms=0201"),
               STATE.replace("sel=1", "sel=-0"), STATE.replace("seq=2", " seq=2"))
        result = wr.replay([row(b) for b in bad] + [row(STATE, tag="private"), row("ppdev v=1 seq=1 line=1 no=1 cur=2"),
                                                   row("systemevent v=1 domain=6 event=10 a=2 b=2 c=0", tag="private")])
        self.assertEqual(result, {"events": [], "lease_changes": [], "rejected": len(bad)})
        self.assertNotIn("private", json.dumps(result))
