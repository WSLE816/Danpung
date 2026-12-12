"""Verify the V039 AV input and mode diagnostics using synthetic private metadata."""
import os
from pathlib import Path
from tests.core.test_dlogd_parity import rust_engine
import subprocess
import tempfile
import unittest


MANAGER = Path(__file__).resolve().parents[2] / "packaging/runtime/dp-manager"
SECRET = "SYNTHETIC_PRIVATE_MEDIA"
STAMP = "01-01 09:22:00.100"
CALLER = ("ClusterManager.java(326)::onUpdateClusterWithArtistInfo - "
          "onUpdateClusterWithArtistInfo::mode = DIPO, track = 1, seconds = -2147483648, "
          "title = " + SECRET + ", artist = " + SECRET + ", isUserInput = ")
ACCEPT = "updateClusterWithArtistInfo::mode = DIPO,seconds = 0, title = "
HU = "updateClusterWithArtistInfo()::with HU_UserInput(0x01)"


def log(body, tag="ClusterService", level="D", stamp=STAMP):
    return f"{stamp}  111  222 {level} {tag}: {body}\n"


class HudMediaObservationTest(unittest.TestCase):
    def setUp(self):
        if os.name != "posix":
            self.skipTest("Linux DCore 필요")
        engine, error = rust_engine()
        self.assertIsNotNone(engine,error)
        self.dcore = engine.prefix()
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.segment = Path(tmp.name)

    def collect(self, lines):
        subprocess.run([*self.dcore, "logd", "detail", self.segment],
                       input=lines, text=True, check=True, capture_output=True)
        for file in self.segment.iterdir():
            self.assertNotIn(SECRET.encode(), file.read_bytes(), file.name)
        return (self.segment / "sessions.txt").read_text()

    def test_caller_gate_payload_marker_and_unknown_source(self):
        lines = log(CALLER + "true", "ClusterManager")
        # Delimiter-like contents and >512 bytes must not change the final stock boolean.
        lines += log(ACCEPT + SECRET * 32 + ", user input = true, artist = " + SECRET + ", user input = false")
        lines += log(ACCEPT + SECRET + ", artist = x, user input = true") + log(HU)
        lines += log("updateClusterWithArtistInfo::mode = DIPO, current mode = GPM", level="E")
        lines += log("updateClusterWithArtistInfo()::mode = DIPO, power off(false) or av off(true)", level="W")
        lines += log("updateClusterWithArtistInfo::call status(true) / TMU call status(false)")
        lines += log("updateClusterWithArtistInfo::mode = DIPO, current mode = " + SECRET, level="E")
        lines += log(ACCEPT.replace("DIPO", "GPM") + SECRET + ", artist = x, user input = true")
        lines += log(SECRET, "ClusterManager") + log(SECRET, level="E")
        lines += log(CALLER + SECRET, "ClusterManager") + log(HU, level="W")
        rows = self.collect(lines)
        self.assertEqual(len(rows.splitlines()), 9)
        self.assertIn("proto=aa ev=hud_av why=accepted a=1", rows)
        for expected in ("caller a=1 b=-1 c=-1", "accepted a=0 b=-1 c=-1", "accepted a=1",
                         "proto=av ev=hud_av why=hu_bit a=1", "mode a=-1 b=116", "off a=-1 b=0 c=1",
                         "proto=av ev=hud_av why=call a=-1 b=1 c=0", "mode a=-1 b=-1"):
            self.assertIn(expected, rows)
        self.assertTrue(all(row.endswith(" w=111.222") for row in rows.splitlines()))

    def test_ignores_unrelated_traffic_and_preserves_both_inputs_before_budget(self):
        noise = log("ordinary event", "Iap2Service", "I") * 3100
        tick = log(ACCEPT + SECRET + ", artist = x, user input = false")
        rows = self.collect(noise + tick * 35 + log(CALLER + "true", "ClusterManager")
                            + log(ACCEPT + SECRET + ", artist = x, user input = true") + log(HU)
                            + log(ACCEPT + SECRET + ", artist = x, user input = false", stamp="01-01 09:23:00.000"))
        self.assertEqual(rows.count("why=accepted a=0"), 13)
        self.assertIn("why=accepted a=1", rows)
        self.assertIn("why=caller a=1", rows)
        self.assertIn("why=hu_bit a=1", rows)
        stats = (self.segment / "detail.stats").read_text()
        self.assertIn("hud_av_dropped=23\n", stats)
        self.assertIn("rate_dropped=100\n", stats)

    def test_stock_player_modes_use_independent_quotas_and_never_export_metadata(self):
        lines = ""
        for mode, current in (("USB Audio", "BLUETOOTH STREAMING"), ("BLUETOOTH STREAMING", "DIPO")):
            lines += log(CALLER.replace("DIPO", mode) + "true", "ClusterManager")
            payload = ACCEPT.replace("DIPO", mode) + SECRET * 40 + ", artist = " + SECRET + ", user input = "
            lines += log(payload + "false") * 14 + log(payload + "true")
            lines += log(f"updateClusterWithArtistInfo::mode = {mode}, current mode = {current}", level="E")
            lines += log(f"updateClusterWithArtistInfo()::mode = {mode}, power off(true) or av off(false)", level="W")
        for mode in ("FM1", "AM", SECRET):
            lines += log(CALLER.replace("DIPO", mode) + "true", "ClusterManager")
            lines += log(ACCEPT.replace("DIPO", mode) + "DIPO,seconds = 0, title = " + SECRET + ", artist = x, user input = true")
            lines += log(f"updateClusterWithArtistInfo::mode = {mode}, current mode = USB Audio", level="E")
            lines += log(f"updateClusterWithArtistInfo()::mode = {mode}, power off(true) or av off(false)", level="W")
        lines += log(ACCEPT + SECRET + ", artist = x, user input = false")
        rows = self.collect(lines).splitlines()
        self.assertEqual(len(rows), 33)
        for mode, current in ((49, 54), (54, 115)):
            identified = [row for row in rows if f" m={mode} w=" in row]
            self.assertEqual(len(identified), 16)
            self.assertTrue(all(" proto=stock ev=hud_av " in row for row in identified))
            self.assertEqual(sum("why=accepted a=0 " in row for row in identified), 12)
            for match in ("why=caller a=1", "why=accepted a=1", f"why=mode a=-1 b={current}", "why=off a=-1 b=1 c=0"):
                self.assertTrue(any(match in row for row in identified))
        self.assertIn("proto=cp ev=hud_av why=accepted a=0 b=-1 c=-1 w=111.222", rows[-1])
        self.assertIn("hud_av_dropped=4\n", (self.segment / "detail.stats").read_text())

    def test_plain_and_artist_player_apis_use_same_mode_and_input_contract(self):
        lines = ""
        for mode in ("USB Audio", "BLUETOOTH STREAMING", "DIPO", "GPM"):
            wrapper = ("ClusterManager.java(287)::onUpdateClusterInfo - "
                       f"onUpdateClusterInfo::mode = {mode}, track = 1, seconds = -1, isUserInput = ")
            lines += log(wrapper + "true", "ClusterManager")
            lines += log(f"updateClusterInfo::mode = {mode},seconds = 0, title = {SECRET}, user input = false")
            lines += log(f"updateClusterInfo::mode = {mode}, current mode = NAVIGATION", level="E")
            lines += log(f"updateClusterInfo()::mode = {mode}, power off(false) or av off(true)", level="W")
        lines += log("updateClusterInfo::call status(false) / TMU call status(true)")
        lines += log("updateClusterInfo()::with HU_UserInput(0x01)")
        rows = self.collect(lines).splitlines()
        self.assertEqual(len(rows), 18)
        for source in ("m=49", "m=54", "proto=cp", "proto=aa"):
            source_rows = [row for row in rows if source in row]
            for event in ("caller a=1", "accepted a=0", "mode a=-1 b=96", "off a=-1 b=0 c=1"):
                self.assertTrue(any(event in row for row in source_rows))
        self.assertIn("proto=av ev=hud_av why=call a=-1 b=0 c=1", rows[-2])
        self.assertIn("proto=av ev=hud_av why=hu_bit a=1", rows[-1])

    def test_reconnect_chronology_and_classified_media_are_numeric_only(self):
        lines = log("[ CarPlayService ] onSessionFailed()", "CarPlayService")
        lines += log("<> handleBtcmReceivedEvent::: HFP-ACTION_CONNECTION_STATE_CHANGED - peer, N: 2, P:1, R: 0", "BTCMService")
        lines += log("<> handleBtcmReceivedEvent::: A2DP-ACTION_CONNECTION_STATE_CHANGED - peer, N: 2, P:1, R: 0", "BTCMService")
        lines += log("[ CarPlayService ] onSessionCreated()", "CarPlayService")
        lines += log("[ DipoService ] onChangeScreenMode() Screen: DISABLE mIsBorrowScreenByScreenOff : false", "CarPlay_")
        lines += log("[ DipoService ] onPlayStartCommand() start DipoActivity", "CarPlay_")
        lines += log("cp recovery hold screen", "DanpungPPOwner") + log("cp recovery hold vehicle audio mode=2", "DanpungPPOwner")
        lines += log(" AudioFocus  requestAudioFocus() from android.media.AudioManager@01com.daudio.app.radio.Listener " + SECRET, "MediaFocusControl")
        lines += log("[ DipoService ] requestMusicStart() mIsMusicAudioFocusGained: true", "CarPlay_")
        lines += log("[ DipoService ] ==========================>mMusicAudioFocusListener AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, borrowMainAudio Start", "CarPlay_")
        lines += log("media v=1 src=2 kind=2 input=0 auto=0", "DanpungMedia", "I")
        lines += log("media v=1 src=1 kind=3 input=1 auto=0", "DanpungMedia", "I")
        lines += log("media v=1 src=1 kind=3 input=1 auto=0 " + SECRET, "DanpungMedia")
        lines += log("[ DipoService ] onMediaReceiveTitle() : " + SECRET, "CarPlay_")
        lines += log("Receiver : ==> onMediaMetadata: song = " + SECRET + ", album = other", "AAProjection")
        lines += log("[VCRM] writeSongInfo(" + SECRET + ")", "AAProjection")
        lines += log("[ a ] =============> update AVWidget FILENAME : " + SECRET, "CarPlay_")
        rows = self.collect(lines)
        for field in ("ev=end why=failed", "ev=profile why=hfp a=2", "ev=profile why=a2dp a=2", "ev=created",
                      "ev=screen why=mode a=0", "ev=screen why=play_command", "ev=auto why=hold_screen",
                      "ev=auto why=hold_source", "ev=focus why=request a=8", "ev=focus why=held a=1",
                      "ev=focus why=lost", "proto=cp ev=media_input why=classified a=2 b=0 c=0",
                      "proto=aa ev=media_input why=classified a=3 b=1 c=0"):
            self.assertIn(field, rows)
        self.assertEqual(rows.count("media_input"), 2)

    def test_basic_filter_keeps_fixed_recovery_decisions(self):
        lines = log("cp recovery hold screen", "DanpungPPOwner", "I")
        lines += log("cp recovery hold vehicle audio mode=2", "DanpungPPOwner", "I")
        lines += log("cp auto enter fallback Z(0) gen=3", "DanpungPPOwner", "I")
        lines += log("cp auto play sent gen=3 retry=0 main=1", "DanpungPPOwner", "I")
        subprocess.run([*self.dcore, "logd", "basic", self.segment],
                       input=lines, text=True, check=True, capture_output=True)
        result = (self.segment/"events.txt").read_text()
        for fields in ("op=1 why=1", "op=2 why=2", "op=1 why=2", "op=2 why=3"):
            self.assertIn("cpauto v=1 "+fields, result)

    def test_numeric_media_v2_rejects_unexpected_names_values_and_suffixes(self):
        body = ("media v=2 src=2 raw_src=2 changed=1 active=1 state=1 has_pos=0 dur_ok=0 "
                "key_ms=-1 kind=4 why=7 input=1 auto=0 keys=32 titles=49")
        current = body + " dir=2 phone_titles=3"
        lines = log(body, "DanpungMedia") + log(current, "DanpungMedia")
        for bad in (body + " " + SECRET, body.replace("raw_src=2", "raw_src=" + SECRET),
                    body.replace("keys=32", "keys=00032"), body.replace("kind=4", "kind=5"),
                    body.replace("titles=49", "titles=1234567"), body.replace("state=1", "wrong=1"),
                    body.replace("key_ms=-1", "key_ms=100000"),
                    current.replace("dir=2", "dir=3"), current.replace("phone_titles=3", "phone_titles="+SECRET)):
            lines += log(bad, "DanpungMedia")
        rows = self.collect(lines).splitlines()
        self.assertEqual(len(rows), 2)
        self.assertIn("proto=cp ev=media_input why=decision a=4 b=1 c=0", rows[0])
        self.assertTrue(rows[0].endswith(body[len("media v=2 "):]))
        self.assertTrue(rows[1].endswith("dir=2 phone_titles=3"))
        subprocess.run([*self.dcore, "logd", "basic", self.segment],
                       input=lines.replace(" D DanpungMedia:", " I DanpungMedia:"),
                       text=True, capture_output=True, check=True)
        basic = (self.segment / "events.txt").read_text()
        self.assertEqual(basic.count("media v=2"), 2)
        self.assertIn(body, basic)
        self.assertIn(current, basic)
        self.assertNotIn(SECRET, basic)

    def test_tp_filename_diagnostics_are_numeric_only_and_zero_pii(self):
        lines = ""
        # Exact OEM ClusterService format (period + space, no ')' after requested mode), legacy comma, and period+paren
        lines += log("Ignore invalid TP Mode(DIPO. CurrentMode(GPM)", level="E")
        lines += log("Ignore invalid TP Mode(DIPO), CurrentMode(GPM)", level="E")
        lines += log("Ignore invalid TP Mode(GPM). CurrentMode(GENIE STREAMING)", level="D")
        lines += log(f"Ignore invalid TP Mode({SECRET}. CurrentMode({SECRET})", level="W")
        lines += log(f"updateFilename::Parameters({SECRET}) are same as previous data.", level="W")
        lines += log(f"updateFilename::hasMusicStreamingSignals.. Parameters({SECRET}) are same as previous data.", level="W")
        lines += log(f"updateFileNameWithArtist::Parameters({SECRET}) are same as previous data.", level="W")
        lines += log(f"updateFileNameWithFolder::Parameters({SECRET}) are same as previous data.", level="W")
        lines += log(f"updateFilename::filename is {SECRET}, length is 14", level="D")
        lines += log(f"updateFileNameWithArtist::filename is {SECRET}, length is 12, artist is {SECRET}, artistLength is 7", level="D")
        lines += log(f"updateFileNameWithArtist::filename is {SECRET}, length is 5,  artistName is {SECRET}, length is 13", level="D")
        lines += log(f"updateFileNameWithFolder::filename is {SECRET}, length is 6,  folder is {SECRET}, length is 11", level="D")
        lines += log(f"updateFileNameWithFolder::filename is {SECRET}, length is 18", level="D")
        lines += log(f"updateFileNameWithFolder::filename is {SECRET}, length is {SECRET}", level="D")
        lines += log("updateFilename::sendClearTP() will be called", level="D")
        lines += log("updateFileNameWithArtist::sendClearTP() will be called", level="D")
        lines += log("updateFileNameWithFolder::sendClearTP() will be called", level="D")
        lines += log("convertString is Zero!!!", level="W")
        lines += log("PIO / OPIO model doesn't send TP / userInput.", level="I")
        lines += log("isTPModeValidity  ----> true", level="D")
        lines += log("isTPModeValidity  ----> false", level="D")
        for func_id in (
            "TP_TxHandleCon_H_UHUD_202",
            "TP_TxHandleCon_H_UHUD_203",
            "TP_HU_HFname_HUD_73",
            "TP_TxHandleCon_H_UCLU_44",
            "TP_TxHandleCon_H_UCLU_45",
            "TP_TxHandleCon_H_UCLU_46",
            "TP_TxHandleCon_H_UCLU_14",
            "TP_TxHandleCon_H_UCLU_198",
            "TP_TxHandleCon_H_UCLU_39",
            "TP_TxHandleCon_H_UCLU_10",
            "TP_TxHandleCon_H_UCLU_999",
        ):
            lines += log(f"sendTPPacket::funcID({func_id}), funcValue(-1)", level="E")
        lines += log("sendILPacket::funcID(All_HU_CLU_PE_06), funcValue(-1)", level="E")
        lines += log("TP_TxHandleCon_H_UCLU_44 Cluster protocol is null.", level="E")
        lines += log("sendPacket::Micom is not initialized!!", level="E")
        rows = self.collect(lines).splitlines()
        self.assertEqual(len(rows), 35)
        self.assertFalse(any("why=tp_sent " in r for r in rows), f"false tp_sent emitted: {rows}")
        self.assertFalse(
            any("why=tp_clu_begin " in r and " b=44 " in r for r in rows),
            f"tp_clu_begin must not hardcode b=44: {rows}",
        )
        self.assertEqual(sum(1 for r in rows if r.endswith("proto=av ev=hud_av why=tp_mode a=115 b=116 c=-1 w=111.222")), 2)
        self.assertEqual(sum(1 for r in rows if r.endswith("proto=av ev=hud_av why=tp_same a=1 b=1 c=-1 w=111.222")), 2)
        self.assertEqual(sum(1 for r in rows if r.endswith("proto=av ev=hud_av why=tp_same a=1 b=2 c=-1 w=111.222")), 2)
        self.assertEqual(sum(1 for r in rows if r.endswith("proto=av ev=hud_av why=tp_clear a=1 b=1 c=-1 w=111.222")), 2)
        self.assertEqual(sum(1 for r in rows if r.endswith("proto=av ev=hud_av why=tp_clear a=1 b=2 c=-1 w=111.222")), 1)
        for expected in (
            "proto=av ev=hud_av why=tp_mode a=116 b=131 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_mode a=-1 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_clu_begin a=14 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_hud_begin a=12 b=202 c=7 w=111.222",
            "proto=av ev=hud_av why=tp_hud_begin a=5 b=202 c=13 w=111.222",
            "proto=av ev=hud_av why=tp_hud_begin a=6 b=203 c=11 w=111.222",
            "proto=av ev=hud_av why=tp_hud_begin a=18 b=203 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_hud_begin a=-1 b=203 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_zero a=1 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_reg a=1 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_valid a=1 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_invalid a=0 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=202 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=203 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=73 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=44 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=45 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=46 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=14 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=198 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=39 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=10 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=-2 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=6 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=-3 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=-4 b=-1 c=-1 w=111.222",
        ):
            self.assertTrue(any(row.endswith(expected) for row in rows), f"missing {expected} in {rows}")

    def test_cp20_cluster_hud_tp_diagnostic_split_and_budget(self):
        run_cluster_hud_tp_diagnostic_split_and_budget(self, None, self.dcore)

    def test_korean_streaming_modes_and_oem_names_use_independent_quotas(self):
        cases = (
            ("QQ MUSIC", 56, "MUSIC STREAMING", 130),
            ("MUSIC STREAMING", 130, "GENIE STREAMING", 131),
            ("GENIE", 131, "MELON STREAMING", 132),
            ("GENIE STREAMING", 131, "VIBE STREAMING", 134),
            ("MELON", 132, "FLO", 133),
            ("MELON STREAMING", 132, "QQ MUSIC", 56),
            ("FLO", 133, "GENIE", 131),
            ("VIBE", 134, "MELON", 132),
            ("VIBE STREAMING", 134, "DIPO", 115),
        )
        lines = ""
        for mode, _mid, current, _cid in cases:
            lines += log(CALLER.replace("DIPO", mode) + "true", "ClusterManager")
            lines += log(ACCEPT.replace("DIPO", mode) + SECRET + ", artist = " + SECRET + ", user input = true")
            lines += log(f"updateClusterWithArtistInfo::mode = {mode}, current mode = {current}", level="E")
        # Independent periodic a=0 cap (12/min) per streaming bucket without starving a=1 user skips.
        for mode in ("GENIE STREAMING", "MELON STREAMING"):
            lines += log(ACCEPT.replace("DIPO", mode) + SECRET + ", artist = x, user input = false") * 15
        rows = self.collect(lines).splitlines()
        for _mode, mid, _current, cid in cases:
            self.assertTrue(
                any(f"proto=stock ev=hud_av why=caller a=1 b=-1 c=-1 m={mid} w=111.222" in r for r in rows),
                f"missing stock caller for m={mid}",
            )
            self.assertTrue(
                any(f"proto=stock ev=hud_av why=accepted a=1 b=-1 c=-1 m={mid} w=111.222" in r for r in rows),
                f"missing stock accepted for m={mid}",
            )
            self.assertTrue(
                any(f"proto=stock ev=hud_av why=mode a=-1 b={cid} c=-1 m={mid} w=111.222" in r for r in rows),
                f"missing stock mode mismatch m={mid} b={cid}",
            )
        for mid in (131, 132):
            self.assertEqual(
                sum(1 for r in rows if f"proto=stock ev=hud_av why=accepted a=0 b=-1 c=-1 m={mid} w=111.222" in r),
                12,
            )
        self.assertIn("hud_av_dropped=6\n", (self.segment / "detail.stats").read_text())

    def test_tp_spoofing_attacks_cannot_inject_events_or_leak_pii(self):
        lines = ""
        # Spoofed ", length is 999" and trailing junk inside song/artist/folder titles.
        lines += log(f"updateFilename::filename is {SECRET}, length is 999, length is 014")
        lines += log(f"updateFilename::filename is {SECRET}, length is 999, junk")
        lines += log(f"updateFilename::filename is {SECRET}, length is 12345")
        lines += log(f"updateFilename::filename is {SECRET}, length is -5")
        lines += log(
            f"updateFileNameWithArtist::filename is {SECRET}, length is 999, length is 15, "
            f" artistName is {SECRET}, length is 999, length is 8"
        )
        lines += log(
            f"updateFileNameWithArtist::filename is {SECRET}, length is 12, "
            f"artist is {SECRET}, length is 999, artistLength is 7"
        )
        lines += log(
            f"updateFileNameWithArtist::filename is {SECRET},  artistName is fake, length is 999, "
            f"length is 42,  artistName is {SECRET}, length is 10"
        )
        lines += log(
            f"updateFileNameWithArtist::filename is {SECRET}, length is 5,  artistName is {SECRET}, "
            f" artistName is fake, length is 999, length is 40"
        )
        lines += log(f"updateFileNameWithArtist::filename is {SECRET}, length is 12,  artistName is {SECRET}")
        lines += log(f"updateFileNameWithArtist::filename is {SECRET}, length is 12, artist is {SECRET}, artistLength is {SECRET}")
        lines += log(
            f"updateFileNameWithFolder::filename is {SECRET}, length is 999, length is 19, "
            f" folder is {SECRET}, length is 999, length is 9"
        )
        lines += log(f"updateFileNameWithFolder::filename is {SECRET}, length is 19,  folder is {SECRET}")
        lines += log(f"updateFileNameWithFolder::filename is {SECRET}, length is 999, junk")
        # Spoofed gate/error/same strings embedded inside media titles or Parameters().
        lines += log(f"updateFilename::filename is {SECRET} isTPModeValidity  ----> true, length is 22")
        lines += log(f"updateFilename::filename is {SECRET} sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_44), length is 23")
        lines += log(f"updateFilename::filename is Parameters({SECRET}) are same as previous data., length is 24")
        lines += log(f"updateFilename::Parameters(Ignore invalid TP Mode(DIPO. CurrentMode(GPM) {SECRET}) are same as previous data.", level="W")
        lines += log(f"updateFileNameWithArtist::Parameters(sendTPPacket::funcID(TP_TxHandleCon_H_UHUD_202) {SECRET}) are same as previous data.", level="W")
        lines += log(ACCEPT + SECRET + " isTPModeValidity  ----> true, artist = " + SECRET + ", user input = false")
        rows = self.collect(lines).splitlines()
        self.assertEqual(len(rows), 19)
        self.assertFalse(any("a=999 " in r or "c=999 " in r for r in rows), f"spoofed 999 leaked: {rows}")
        self.assertFalse(any("why=tp_clu_begin " in r and " b=44 " in r for r in rows), f"tp_clu_begin b=44 leaked: {rows}")
        self.assertFalse(any("why=tp_valid " in r for r in rows), f"spoofed tp_valid hijacked: {rows}")
        self.assertFalse(any("why=tp_err " in r for r in rows), f"spoofed tp_err hijacked: {rows}")
        self.assertFalse(any("why=tp_mode " in r for r in rows), f"spoofed tp_mode hijacked: {rows}")
        # Leading zero "014" must parse as base-10 14, not octal 12.
        self.assertIn("why=tp_clu_begin a=14 b=-1 c=-1", rows[0])
        self.assertIn("why=tp_clu_begin a=-1 b=-1 c=-1", rows[1])
        self.assertIn("why=tp_clu_begin a=-1 b=-1 c=-1", rows[2])
        self.assertIn("why=tp_clu_begin a=-1 b=-1 c=-1", rows[3])
        self.assertIn("why=tp_hud_begin a=15 b=202 c=8", rows[4])
        self.assertIn("why=tp_hud_begin a=12 b=202 c=7", rows[5])
        self.assertIn("why=tp_hud_begin a=42 b=202 c=10", rows[6])
        self.assertIn("why=tp_hud_begin a=-1 b=202 c=40", rows[7])
        self.assertIn("why=tp_hud_begin a=12 b=202 c=-1", rows[8])
        self.assertIn("why=tp_hud_begin a=12 b=202 c=-1", rows[9])
        self.assertIn("why=tp_hud_begin a=19 b=203 c=9", rows[10])
        self.assertIn("why=tp_hud_begin a=19 b=203 c=-1", rows[11])
        self.assertIn("why=tp_hud_begin a=-1 b=203 c=-1", rows[12])
        self.assertIn("why=tp_clu_begin a=22 b=-1 c=-1", rows[13])
        self.assertIn("why=tp_clu_begin a=23 b=-1 c=-1", rows[14])
        self.assertIn("why=tp_clu_begin a=24 b=-1 c=-1", rows[15])
        self.assertIn("why=tp_same a=1 b=2 c=-1", rows[16])
        self.assertIn("why=tp_same a=1 b=1 c=-1", rows[17])
        self.assertIn("proto=cp ev=hud_av why=accepted a=0 b=-1 c=-1", rows[18])

    def test_minute_budget_caps_periodic_12_manual_60_and_valid_120(self):
        lines = ""
        lines += log(CALLER + "false", "ClusterManager") * 15
        lines += log(ACCEPT + SECRET + ", artist = x, user input = false") * 15
        lines += log(CALLER + "true", "ClusterManager") * 65
        lines += log(ACCEPT + SECRET + ", artist = x, user input = true") * 65
        lines += log(HU) * 65
        lines += log(f"updateFileNameWithArtist::filename is {SECRET}, length is 10, artist is x, artistLength is 1") * 65
        lines += log(f"updateFilename::filename is {SECRET}, length is 10") * 65
        lines += log("sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_44), funcValue(-1)", level="E") * 65
        lines += log("isTPModeValidity  ----> true") * 125
        # Next minute resets all buckets.
        m_next = "01-01 09:23:00.100"
        lines += log(CALLER + "false", "ClusterManager", stamp=m_next)
        lines += log("isTPModeValidity  ----> true", stamp=m_next)
        rows = self.collect(lines).splitlines()
        m1 = [r for r in rows if r.startswith(STAMP)]
        m2 = [r for r in rows if r.startswith(m_next)]
        self.assertEqual(sum(1 for r in m1 if "why=caller a=0 " in r), 12)
        self.assertEqual(sum(1 for r in m1 if "why=accepted a=0 " in r), 12)
        self.assertEqual(sum(1 for r in m1 if "why=caller a=1 " in r), 60)
        self.assertEqual(sum(1 for r in m1 if "why=accepted a=1 " in r), 60)
        self.assertEqual(sum(1 for r in m1 if "why=hu_bit a=1 " in r), 60)
        self.assertEqual(sum(1 for r in m1 if "why=tp_hud_begin " in r), 60)
        self.assertEqual(sum(1 for r in m1 if "why=tp_clu_begin " in r), 60)
        self.assertEqual(sum(1 for r in m1 if "why=tp_err a=44 " in r), 60)
        self.assertEqual(sum(1 for r in m1 if "why=tp_valid a=1 " in r), 120)
        self.assertEqual(len(m2), 2)
        # Dropped = 3 + 3 + 5*6 + 5 = 41
        self.assertIn("hud_av_dropped=41\n", (self.segment / "detail.stats").read_text())


def run_cluster_hud_tp_diagnostic_split_and_budget(test_case, detailfilter_path, shell):
    """Verify HUD vs Cluster TP split, tp_valid/tp_err, stock Korean streaming modes, budget, and zero PII."""
    failures = []
    with tempfile.TemporaryDirectory() as tmp:
        seg = Path(tmp)
        lines = ""
        # 1. HUD vs Cluster tp_* split + stock/legacy title+artist/folder lengths + spoofed ", length is " titles (zero PII).
        lines += log(f"updateFileNameWithArtist::filename is {SECRET}, length is 12, artist is {SECRET}, artistLength is 7")
        lines += log(f"updateFileNameWithArtist::filename is {SECRET}, length is 5,  artistName is {SECRET}, length is 13")
        lines += log(f"updateFileNameWithFolder::filename is {SECRET}, length is 6,  folder is {SECRET}, length is 11")
        lines += log(f"updateFileNameWithFolder::filename is {SECRET}, length is 18")
        lines += log(f"updateFilename::filename is {SECRET}, length is 14")
        lines += log(f"updateFilename::filename is {SECRET}, length is 999, artist is {SECRET}, length is {SECRET}")
        lines += log(f"updateFilename::filename is {SECRET}, length is 999, length is 14")
        lines += log(f"updateFileNameWithArtist::Parameters({SECRET}) are same as previous data.")
        lines += log(f"updateFilename::Parameters({SECRET}) are same as previous data.")
        lines += log("updateFileNameWithFolder::sendClearTP() will be called")
        lines += log("updateFilename::sendClearTP() will be called")
        # 2. Pre-send validity gate: isTPModeValidity true/false.
        lines += log("isTPModeValidity  ----> true")
        lines += log("isTPModeValidity  ----> false")
        # 3. sendTPPacket / sendILPacket error branch -> tp_err (never false tp_sent).
        lines += log("sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_44), funcValue(-1)", level="E")
        lines += log("sendTPPacket::funcID(TP_TxHandleCon_H_UCLU_45), funcValue(-1)", level="E")
        lines += log("sendTPPacket::funcID(TP_TxHandleCon_H_UHUD_202), funcValue(-1)", level="E")
        lines += log("sendTPPacket::funcID(TP_TxHandleCon_H_UHUD_203), funcValue(-1)", level="E")
        lines += log("sendTPPacket::funcID(TP_HU_HFname_HUD_73), funcValue(-1)", level="E")
        lines += log("sendTPPacket::funcID(TP_UNKNOWN_999), funcValue(-1)", level="E")
        lines += log("sendILPacket::funcID(All_HU_CLU_PE_06), funcValue(-1)", level="E")
        lines += log("Cluster protocol is null.", level="E")
        lines += log("Micom is not initialized!!", level="E")
        # 4. Stock Korean streaming modes (GENIE/MELON/FLO/VIBE) -> proto=stock with m=130..139.
        for mode in ("GENIE", "MELON", "FLO", "VIBE"):
            lines += log(CALLER.replace("DIPO", mode) + "true", "ClusterManager")
            lines += log(ACCEPT.replace("DIPO", mode) + SECRET + ", artist = " + SECRET + ", user input = true")

        # 5. Per-minute budget in a fresh minute under heavy periodic a=0 load:
        #    30 periodic a=0 updates stay capped at 12, while 20 manual skips (including 60 tp_valid) are ALL preserved.
        m2 = "01-01 09:25:00.100"
        lines += log(ACCEPT + SECRET + ", artist = x, user input = false", stamp=m2) * 30
        for _ in range(20):
            lines += log(CALLER + "true", "ClusterManager", stamp=m2)
            lines += log(ACCEPT + SECRET + ", artist = x, user input = true", stamp=m2)
            lines += log(HU, stamp=m2)
            lines += log(f"updateFileNameWithArtist::filename is {SECRET}, length is 10, artist is x, artistLength is 1", stamp=m2)
            lines += log(f"updateFilename::filename is {SECRET}, length is 10", stamp=m2)
            lines += log("isTPModeValidity  ----> true", stamp=m2) * 3

        command = [*shell, "logd", "detail", str(seg)] if detailfilter_path is None else [str(shell), str(detailfilter_path), str(seg)]
        subprocess.run(command,
                       input=lines, text=True, check=True, capture_output=True, timeout=30)
        for out_file in seg.iterdir():
            if SECRET.encode() in out_file.read_bytes():
                failures.append(f"PII leak detected in {out_file.name}")
        rows = (seg / "sessions.txt").read_text(encoding="utf-8").splitlines()
        m1_rows = [r for r in rows if r.startswith(STAMP)]
        m2_rows = [r for r in rows if r.startswith(m2)]

        if any("why=tp_sent " in r for r in rows):
            failures.append("false why=tp_sent emitted instead of tp_err")
        if any("why=tp_clu_begin " in r and " b=44 " in r for r in rows):
            failures.append("tp_clu_begin hardcoded b=44 instead of source-agnostic b=-1")
        for expected in (
            "proto=av ev=hud_av why=tp_hud_begin a=12 b=202 c=7 w=111.222",
            "proto=av ev=hud_av why=tp_hud_begin a=5 b=202 c=13 w=111.222",
            "proto=av ev=hud_av why=tp_hud_begin a=6 b=203 c=11 w=111.222",
            "proto=av ev=hud_av why=tp_hud_begin a=18 b=203 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_clu_begin a=14 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_clu_begin a=-1 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_same a=1 b=1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_same a=1 b=2 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_clear a=1 b=1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_clear a=1 b=2 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_valid a=1 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_invalid a=0 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=44 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=45 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=202 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=203 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=73 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=-2 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=6 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=-3 b=-1 c=-1 w=111.222",
            "proto=av ev=hud_av why=tp_err a=-4 b=-1 c=-1 w=111.222",
        ):
            if not any(r.endswith(expected) for r in m1_rows):
                failures.append(f"missing {expected}")
        if any("why=tp_clu_begin a=999 " in r for r in m1_rows):
            failures.append("spoofed ', length is 999' leaked into tp_clu_begin")

        stock_callers = [r for r in m1_rows if "proto=stock ev=hud_av why=caller a=1 " in r]
        stock_accepts = [r for r in m1_rows if "proto=stock ev=hud_av why=accepted a=1 " in r]
        if len(stock_callers) != 4 or len(stock_accepts) != 4:
            failures.append(f"stock Korean streaming modes not captured: callers={len(stock_callers)} accepts={len(stock_accepts)}")

        c_a0 = sum(1 for r in m2_rows if "why=accepted a=0 " in r)
        c_call1 = sum(1 for r in m2_rows if "why=caller a=1 " in r)
        c_acc1 = sum(1 for r in m2_rows if "why=accepted a=1 " in r)
        c_hu = sum(1 for r in m2_rows if "why=hu_bit a=1 " in r)
        c_hud = sum(1 for r in m2_rows if "why=tp_hud_begin " in r)
        c_clu = sum(1 for r in m2_rows if "why=tp_clu_begin " in r)
        c_val = sum(1 for r in m2_rows if "why=tp_valid a=1 " in r)
        if c_a0 != 12:
            failures.append(f"periodic a=0 budget mismatch: got {c_a0}, expected 12")
        if (c_call1, c_acc1, c_hu, c_hud, c_clu, c_val) != (20, 20, 20, 20, 20, 60):
            failures.append(
                f"manual skip budget dropped events under periodic a=0 load: "
                f"caller={c_call1}/20 accepted={c_acc1}/20 hu={c_hu}/20 hud={c_hud}/20 clu={c_clu}/20 valid={c_val}/60"
            )
    if failures:
        test_case.fail(" | ".join(failures))
