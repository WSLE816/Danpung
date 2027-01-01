"""장시간 연결 진단의 속도 제한, 비식별 출력, 파일 보존을 DCore에서 검증한다."""
import os
from pathlib import Path
import shutil
import subprocess
import time
import tempfile
import unittest

RUNTIME = Path(__file__).resolve().parents[2] / "packaging/runtime/dp-manager"


class DisconnectCaptureTest(unittest.TestCase):
    def setUp(self):
        from tests.core.logd_archive_fixture import native_logd
        if os.name != "posix":
            self.skipTest("Linux DCore 필요")
        self.root=Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.engine=native_logd(self.root)
        self.base=self.root/"data/nemesis/danpung-log"
        self.segment=self.base/"seg/s000001"
        self.segment.mkdir(parents=True)
        self.props=self.root/"props"
        self.props.mkdir()
        self.env=dict(os.environ,DANPUNG_ROOT=str(self.root),DANPUNG_PROP_MOCK_DIR=str(self.props))


    @staticmethod
    def line(tag, body, stamp="12-01 09:00:00.100"):
        return f"{stamp}  101  202 I {tag:8s}: {body}\n"

    def feed(self, records):
        subprocess.run([*self.engine.prefix(),"logd","detail",self.segment],env=self.env,
                       input=records, text=True, check=True, capture_output=True)
        return (self.segment / "sessions.txt").read_text()

    def test_disconnects_survive_both_exhausted_buckets(self):
        flood = self.line("CarPlay_", "ordinary") * 3100 + self.line("iAP2", "ordinary") * 1600
        incident = self.line("TccCarPlay", "TccCarPlayAudioTinyALSA_ThreadPlayback() : pcm_write failed retry(0)")
        lines = [
            self.line("TccCarPlay", "KeepAlive timed out"),
            self.line("TccCarPlay", "RTSP request failed"),
            self.line("TccCarPlay", "socket error"),
            self.line("AAProjection", "==> onDisconnected retry=true errno=-4 session=Wireless"),
            self.line("hostapd", "wlan0: AP-STA-DISCONNECTED anonymous"),
            self.line("WifiService", "android.net.wifi.WIFI_AP_STATE_CHANGED name=TEST-SECRET"),
            self.line("UsbHostManager", "Removed device TEST-SECRET"),
            self.line("UsbDeviceManager", "unrecognized TEST-SECRET"),
            self.line("ActivityManager", "Process com.daudio.app.dipo (pid 400) has died."),
            self.line("ActivityManager", "Process unknown.app (pid 401) has died."),
            self.line("CarPlay_", "[ CarPlayService ] onSessionFinalized() : transportType(2)"),
            self.line("iAP2", "[ CarPlayService ] onSessionFailed()"),
            self.line("AAProjection", "GalReceiver : ByeByeRequest from phone, reason: 1234567890"),
        ]
        sessions = self.feed(flood + incident * 200 + incident.replace("retry(0)", "retry(1)")
                             + incident * 3 + "".join(lines))
        for entry in ("proto=cp ev=audio why=pcm_write a=0", "ev=audio why=pcm_write a=1",
                      "ev=transport why=keepalive", "ev=transport why=rtsp", "ev=transport why=socket",
                      "proto=aa ev=end why=disconnect a=-4 b=1 c=2", "proto=wifi ev=link why=peer_down",
                      "proto=wifi ev=ap why=state_notice", "proto=usb ev=bus why=detach",
                      "proto=proc ev=exit why=died a=1", "proto=cp ev=end why=finalized a=2"):
            self.assertEqual(sessions.count(entry), 1, entry)
        stats = dict(row.split("=", 1) for row in (self.segment / "detail.stats").read_text().splitlines())
        self.assertGreater(int(stats["rate_dropped"]), 0)
        self.assertGreater(int(stats["rate_dropped_iap2"]), 0)
        self.assertEqual(stats["signal_repeats"], "202")
        self.assertEqual(sessions.count("proto=proc"), 1)
        self.assertNotIn("why=failed", sessions)
        self.assertIn("why=byebye_phone a=-1", sessions)
        self.assertNotIn("1234567890", sessions)
        # Also try fresh raw tokens: broad USB/Wi-Fi tags are exclusively numeric.
        self.feed(self.line("UsbHostManager", "ordinary TEST-SECRET", "12-01 09:10:00.100"))
        for path in self.segment.glob("*.txt*"):
            self.assertNotIn("TEST-SECRET", path.read_text())

    def test_full_session_ring_reopens_without_stats_and_priority_pruning(self):
        previous = self.segment / "sessions.txt"
        previous.write_text("old\n" * 1024)
        self.feed(self.line("CarPlay_", "[ CarPlayService ] onSessionFailed()"))
        self.assertEqual((self.segment / "sessions.txt.1").read_text().count("\n"), 1024)
        self.assertEqual(previous.read_text().count("\n"), 1)
        (self.segment / "seg.kib").write_text("1 0\n")
        self.start_recorder()
        self.assertTrue(previous.exists())
        self.assertTrue((self.segment/"sessions.txt.1").is_file())

    def test_global_fault_pages_survive_segment_deletion_and_normal_activity(self):
        root=self.base
        journal=root/"faults"
        journal.mkdir()
        segment=self.segment
        def replay(lines):
            subprocess.run([*self.engine.prefix(),"logd","detail",segment],input=lines,
                           env=self.env,text=True,capture_output=True,check=True)
        replay(self.line("TccCarPlay", "pcm_write failed retry(0)"))
        shutil.rmtree(segment)
        segment = root / "seg/s000002"
        segment.mkdir()
        replay(self.line("CarPlay_", "[ CarPlayService ] startCarPlay()") * 2050
               + self.line("CarPlay_", "[ CarPlayService ] onSessionFinalized()") * 1030)
        audio = (journal / "fault-audio.txt").read_text()
        self.assertIn("seg=s000001", audio)
        self.assertEqual(audio.count("\n"), 1)
        for filename, rows in (("fault-cp-end.txt.1", 512), ("fault-cp-end.txt", 6)):
            lines = (journal / filename).read_bytes().splitlines(keepends=True)
            self.assertEqual(len(lines), rows)
            self.assertTrue(all(len(row) <= 128 for row in lines))
        self.assertEqual(len(list(journal.iterdir())), 3)

    def wait(self, predicate):
        end=time.monotonic()+15
        while time.monotonic()<end:
            if predicate():
                return
            self.assertIsNone(self.recorder.poll())
            time.sleep(.02)
        self.fail("DCore 표본 기록 대기 시간 초과")

    def start_recorder(self):
        rings=self.root/"dev/log"
        rings.mkdir(parents=True)
        for role in ("main","system"):
            fifo=rings/role
            os.mkfifo(fifo)
            fd=os.open(fifo,os.O_RDWR)
            self.addCleanup(os.close,fd)
        (self.root/"data/property").mkdir()
        for key,value in (("ro.build.product","NEEV.KOR.0000.V039.001.260902"),("sys.boot_completed","1"),
                          ("persist.danpung.lane.log","1")):
            (self.props/key).write_text(value)
        # Pre-existing s000001 belongs to the previous recording.
        (self.base/"seq").write_text("1")
        self.recorder=subprocess.Popen([*self.engine.prefix(),"logd","supervise"],
                                     env=dict(self.env,DANPUNG_DEV_LOG_DIR=str(rings)))
        def stop():
            if self.recorder.poll() is None:
                self.recorder.terminate()
                self.recorder.wait(timeout=20)
        self.addCleanup(stop)
        self.active=self.base/"seg/s000002"
        self.wait(lambda:(self.active/"conn.txt").exists())

    def test_wlan_absence_and_projection_policy_are_distinct_and_redacted(self):
        proc = self.root / "proc"
        proc.mkdir()
        (proc / "uptime").write_text("200.00 0")
        net = self.root / "sys/class/net"
        (net / "lo").mkdir(parents=True)
        node = self.root / "sys/bus/usb/devices/2-1"
        node.mkdir(parents=True)
        (node / "idVendor").write_text("0bda")
        (node / "idProduct").write_text("b812")
        (node / "serial").write_text("NEVER_EXPORT")
        prop = self.props / "sys.danpung.wlan"
        prop.write_text("1;199990;missing;off;off;0")
        self.start_recorder()
        conn = self.active / "conn.txt"
        hint = "wifipending v=1 vid=0bda usbpid=b812 family=rtl88x2bu warn=no_wlan"
        self.wait(lambda: hint in conn.read_text())
        self.wait(lambda: "wifiproj v=1 ap=missing aa=off cp=off cpip=0" in conn.read_text())
        (node / "idProduct").write_text("1a2b")  # Mass storage device
        self.wait(lambda: "wifipending v=1 cleared=1" in conn.read_text())
        prop.write_text("1;199995;usb;hit;zero;4")
        self.wait(lambda: "wifiproj v=1 ap=usb aa=hit cp=zero cpip=4" in conn.read_text())
        prop.write_text("1;199995;usb;hit;zero;4;tether")
        self.wait(lambda: "wifiproj v=1 ap=usb aa=hit cp=zero cpip=4 iface=tether" in conn.read_text())
        prop.write_text("1;199996;usb;hit;zero;4;other")
        self.wait(lambda: "wifiproj v=1 ap=usb aa=hit cp=zero cpip=4 iface=other" in conn.read_text())
        prop.write_text("1;199996;stock;zero;hit;6")
        self.wait(lambda: "wifiproj v=1 ap=stock aa=zero cp=hit cpip=6" in conn.read_text())
        log = conn.read_text()
        self.assertEqual(log.count(hint), 1)
        self.assertNotIn("NEVER_EXPORT", log)
        self.assertNotIn("usbpid=1a2b", log)

    def test_health_lease_boundaries_and_live_process_sample(self):
        proc=self.root/"proc"
        dipo=proc/"203"
        (dipo/"fd").mkdir(parents=True)
        (dipo/"stat").write_text("203 (dipo with spaces) S "+"0 "*18+"777 0")
        (dipo/"cmdline").write_bytes(b"com.daudio.app.dipo\0")
        (dipo/"status").write_text("VmRSS: 3072 kB\nThreads: 8\n")
        (dipo/"fd/4").touch()
        (proc/"uptime").write_text("4968000.10 0")
        (self.props/"sys.danpung.grt.ap").write_text("1;0;123;2;4968000102")
        dev=self.root/"sys/class/net/wlx112233445566"
        dev.mkdir(parents=True)
        (dev/"operstate").write_text("up")
        self.start_recorder()
        conn=self.active/"conn.txt"
        self.wait(lambda:"dipo=203/777/1/3072/8" in conn.read_text())
        self.assertIn("wlx:up",conn.read_text())
        self.assertNotIn("112233445566",conn.read_text())
        self.assertIn("lease=0/2/1",conn.read_text())
        for value,up,want in (("1;0;123;2;4968000102","4968000.102","0/2/0"),("1;6;123;2;0","4968000.103","6/2/-"),("1;6;private;2;0","4968000.104","-")):
            (proc/"uptime").write_text(up+" 0")
            (self.props/"sys.danpung.grt.ap").write_text(value)
            self.wait(lambda:f"lease={want} " in conn.read_text())
        self.assertNotIn("private",conn.read_text())

    def test_earlier_resource_snapshot_and_next_sample_survive_link_loss(self):
        wlan=self.root/"sys/class/net/wlan0"
        wlan.mkdir(parents=True)
        (wlan/"operstate").write_text("up")
        (self.props/"sys.danpung.grt.ap").write_text("1;0;123;9;999999999999")
        self.start_recorder()
        self.wait(lambda:"resources v=1" in (self.active/"conn.txt").read_text())
        (self.active/"fault.mark").write_text("12-01 09:00:00.000")
        (wlan/"operstate").write_text("down")
        (self.props/"sys.danpung.grt.ap").write_text("1;6;123;10;0")
        journal=self.base/"faults/fault-context.txt"
        self.wait(lambda:journal.exists() and "r=3 post" in journal.read_text())
        rows=journal.read_text().splitlines()
        self.assertIn("r=3 pre",rows[0]); self.assertIn("lease=0/9/1",rows[0]); self.assertTrue(rows[0].endswith(" w=1"))
        self.assertIn("r=3 post",rows[1]); self.assertIn("lease=6/10/-",rows[1]); self.assertTrue(rows[1].endswith(" w=0"))
        self.assertTrue((self.active/"fault.context").exists())

    def test_bluetooth_dump_is_bounded_and_uses_only_known_values(self):
        bin_dir=self.root/"system/bin"
        bin_dir.mkdir(parents=True)
        dump=bin_dir/"dumpsys"
        source=self.root/"bluetooth"
        source.write_text("  enabled: true\n  state: ON\n  ConnectionState: CONNECTED\n"+"Connected device: TEST-PRIVATE\n"*300+"enabled: false\n")
        dump.write_text('#!/bin/sh\n[ "$1" = bluetooth_manager ] && exec /bin/cat "$DANPUNG_ROOT/bluetooth"\n')
        dump.chmod(0o755)
        self.start_recorder()
        conn=self.active/"conn.txt"
        self.wait(lambda:"btdump v=2" in conn.read_text())
        self.assertIn("enabled=1 state=12 connected_seen=1 cut=1",conn.read_text())
        self.assertNotIn("TEST-PRIVATE",conn.read_text())
