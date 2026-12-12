"""공개 CarPlay 매칭 명세·Rust 상수가 동일 기준 소스 빌드에서 나오는지 대조한다."""
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from private_vault import find_private_vault, native_plans_dir

import build_cp_fingerprints


class CarPlayFingerprintTest(unittest.TestCase):
    def test_reproduce_two_feature_contracts(self):
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        stock = vault / "stock/hyundai/neev/kor/260902/system"
        plans = native_plans_dir()
        if not stock.exists() or not plans.exists():
            self.skipTest("V039 기준 펌웨어 및 소스 빌드 필요")
        with tempfile.TemporaryDirectory() as folder:
            directory = Path(folder)
            source = build_cp_fingerprints.generate(stock, plans, ROOT, directory)
            self.assertEqual(source.encode(), (ROOT / "src/kr-livepatch/native-porter/src/cp_fingerprints.rs").read_bytes())
            for feature, slots in (("carplay-core", 43), ("iap2-session", 10)):
                rel = Path(feature) / "recipe.json"
                data = (directory / rel).read_bytes()
                self.assertEqual(data, (ROOT / "toolchain/native-recipes" / rel).read_bytes())
                spec = json.loads(data)
                self.assertEqual(len(spec["table_bindings"]), slots)
                if feature == "carplay-core":
                    self.assertEqual(spec["table_bindings"][31:],
                                     ["unused", "plt:calloc", "plt:free", "plt:memcpy",
                                      "plt:pthread_cond_signal", "plt:pthread_cond_wait",
                                      "plt:UpTicks", "plt:SocketSetKeepAlive",
                                      "sym:AirPlayReceiverSessionSendCommand", "plt:dispatch_async_f",
                                      "plt:CFRetain", "@command_worker+1"])
                    expected = {"nav_alloc", "nav_initialized", "nav_begin", "nav_copy_full",
                                "nav_copy_partial", "nav_short", "nav_reset", "nav_free",
                                "nav_signal", "nav_wait"}
                    expected.update(("screen_header", "screen_body", "link_begin", "link_bind",
                                     "link_final", "link_ka_init", "link_ka_active", "link_ka_idle",
                                     "link_lp", "link_disconnect", "link_died", "link_teardown_in",
                                     "link_teardown_out", "link_rtsp", "link_audio", "link_frame",
                                     "link_inactive", "link_inactive_log", "appearance", "link_offer", "link_result", "link_timer_end"))
                    calls = {spec["anchors"][s["anchor"]]["name"] for s in spec["sites"]
                             if s["operation"].startswith("Write::Call(")}
                    if any(a["name"]=="appearance lifetime AirPlayReceiverSessionStart" for a in spec["anchors"]):
                        expected.add("appearance_tick")
                    self.assertEqual(calls, expected)
                self.assertTrue(all(a["required_matches"] == 1 for a in spec["anchors"]))
